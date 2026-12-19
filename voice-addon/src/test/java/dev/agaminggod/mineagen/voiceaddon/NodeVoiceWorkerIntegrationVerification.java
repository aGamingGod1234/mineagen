package dev.agaminggod.mineagen.voiceaddon;

import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.server.voice.VoiceRequest;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;

final class NodeVoiceWorkerIntegrationVerification {
	private static final String SECRET = "cross-runtime-voice-verification-secret";
	private static final AgentId AGENT = AgentId.parse("00000000-0000-4000-8000-000000000001");
	private static final UUID PLAYER = UUID.fromString("20000000-0000-4000-8000-000000000001");

	private NodeVoiceWorkerIntegrationVerification() {
	}

	static int verify() throws Exception {
		int cleanupAssertions = verifyReadinessCleanup();
		try (StartedNodeFixture fixture = startNodeFixtureAndVerifyBase()) {
			net.minecraft.SharedConstants.tryDetectVersion();
			net.minecraft.server.Bootstrap.bootStrap();
			dev.agaminggod.mineagen.control.TestCatalog.install();
			return cleanupAssertions + fixture.finishAfterBootstrap();
		}
	}

	static StartedNodeFixture startNodeFixtureAndVerifyBase() throws Exception {
		ProcessBuilder builder = new ProcessBuilder(
				"node", "coordinator/fixtures/voice-worker-cross-runtime-fixture.mjs"
		);
		builder.redirectErrorStream(true);
		builder.environment().put("VOICE_FIXTURE_SECRET", SECRET);
		Process process = builder.start();
		StartedNodeFixture fixture = StartedNodeFixture.open(process, Duration.ofSeconds(10));
		try {
			fixture.verifyBase();
			return fixture;
		} catch (Throwable failure) {
			try {
				fixture.close();
			} catch (Throwable closeFailure) {
				failure.addSuppressed(closeFailure);
			}
			throw failure;
		}
	}

	private static int verify(Process process, Duration readinessTimeout) throws Exception {
		try (StartedNodeFixture fixture = StartedNodeFixture.open(process, readinessTimeout)) {
			fixture.verifyBase();
			net.minecraft.SharedConstants.tryDetectVersion();
			net.minecraft.server.Bootstrap.bootStrap();
			dev.agaminggod.mineagen.control.TestCatalog.install();
			return fixture.finishAfterBootstrap();
		}
	}

	static final class StartedNodeFixture implements AutoCloseable {
		private final Process process;
		private final java.util.concurrent.ExecutorService executor;
		private final BufferedReader output;
		private final Future<String> readyLine;
		private final HttpClient client;
		private final VoiceWorkerClient tts;
		private final SpeechWorkerClient stt;
		private boolean closed;

		private StartedNodeFixture(
				Process process,
				java.util.concurrent.ExecutorService executor,
				BufferedReader output,
				Future<String> readyLine,
				int port
		) {
			this.process = process;
			this.executor = executor;
			this.output = output;
			this.readyLine = readyLine;
			this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
			this.tts = new VoiceWorkerClient(client, URI.create("http://127.0.0.1:" + port + "/v1/tts"), SECRET);
			this.stt = new SpeechWorkerClient(client, URI.create("http://127.0.0.1:" + port + "/v1/stt"), SECRET);
		}

		private static StartedNodeFixture open(Process process, Duration readinessTimeout) throws Exception {
			var executor = Executors.newVirtualThreadPerTaskExecutor();
			BufferedReader output = new BufferedReader(new InputStreamReader(
					process.getInputStream(), StandardCharsets.UTF_8
			));
			Future<String> readyLine = executor.submit(output::readLine);
			try {
				String ready = readyLine.get(readinessTimeout.toMillis(), TimeUnit.MILLISECONDS);
				if (ready == null || !ready.startsWith("READY ")) {
					throw new AssertionError("Node voice fixture did not start: " + ready);
				}
				int port = Integer.parseInt(ready.substring("READY ".length()));
				return new StartedNodeFixture(process, executor, output, readyLine, port);
			} catch (Throwable failure) {
				cleanupResources(process, executor, output, readyLine);
				throw failure;
			}
		}

		private void verifyBase() {
			short[] samples = tts.synthesize(new VoiceRequest(
					AGENT, "Cross-runtime voice test.", "voice.auto.v1", 48, 21L
			)).join();
			assertEquals(480, samples.length, "Node resampling reaches 48 kHz");
			assertEquals(true, samples[100] != 0, "Node PCM survives Java decoding");

			SpeechWorkerClient.Transcript transcript = stt.transcribe(
					PLAYER, 22L, true, new short[] { -1, 0, 1 }
			).join();
			assertEquals("fixture heard 6 bytes", transcript.text(), "Java PCM reaches Node STT route");
			assertEquals(0.88D, transcript.confidence(), "Node confidence reaches Java client");
		}

		int finishAfterBootstrap() throws Exception {
			for (var settings : java.util.Arrays.asList(null,
					new dev.agaminggod.mineagen.server.voice.VoiceProfile("voice.ethan.v1", "dramatic", 1.25, 64),
					dev.agaminggod.mineagen.server.voice.VoiceProfile.inheritingSpeed("voice.auto.v1", "neutral", 48))) {
				VoiceRequest ordinary = dev.agaminggod.mineagen.server.voice.VoiceAsyncChatContractVerification
						.captureOrdinaryReply(settings);
				assertEquals(480, tts.synthesize(ordinary).join().length,
						"ordinary action reaches the fake provider with inherited or saved settings");
			}
			assertEquals(480, tts.synthesize(new VoiceRequest(AGENT, "Explicit speed one.", "voice.auto.v1",
					48, 23L, 1.0, "neutral")).join().length, "an explicit 1.0 override remains explicit");

			process.getOutputStream().write("close\n".getBytes(StandardCharsets.UTF_8));
			process.getOutputStream().flush();
			assertEquals(true, process.waitFor(10, TimeUnit.SECONDS), "Node voice fixture exits cleanly");
			assertEquals(0, process.exitValue(), "Node voice fixture exit code");
			return 10;
		}

		@Override
		public void close() throws Exception {
			if (closed) return;
			closed = true;
			cleanupResources(process, executor, output, readyLine);
		}

		private static void cleanupResources(
				Process process,
				java.util.concurrent.ExecutorService executor,
				BufferedReader output,
				Future<String> readyLine
		) throws Exception {
			// The process must exit before reader/executor cleanup can wait on its stdout.
			try {
				terminate(process);
			} finally {
				readyLine.cancel(true);
				try {
					output.close();
				} finally {
					executor.close();
				}
			}
		}
	}

	private static void terminate(Process process) throws InterruptedException {
		if (process.isAlive()) {
			process.destroy();
			if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly().waitFor();
		}
	}

	static int verifyReadinessCleanup() throws Exception {
		String[] modes = { "early-exit", "invalid-line", "silent" };
		boolean windows = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
		String javaBin = java.nio.file.Path.of(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
		String classPath = java.nio.file.Path.of(
				ReadinessFixture.class.getProtectionDomain().getCodeSource().getLocation().toURI()
		).toString();
		try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
			java.util.List<Future<Integer>> tasks = new java.util.ArrayList<>(modes.length);
			for (String mode : modes) {
				tasks.add(pool.submit(() -> {
					Process child = new ProcessBuilder(
							javaBin, "-XX:TieredStopAtLevel=1", "-Xms8m", "-Xmx32m",
							"-cp", classPath, ReadinessFixture.class.getName(), mode
					).redirectErrorStream(true).start();
					CompletableFuture<Throwable> outcome = new CompletableFuture<>();
					Thread verifier = Thread.ofVirtual().start(() -> {
						try {
							verify(child, Duration.ofMillis(mode.equals("silent") ? 250 : 2_000));
							outcome.complete(null);
						} catch (Throwable failure) {
							outcome.complete(failure);
						}
					});
					try {
						Throwable failure = outcome.get(5, TimeUnit.SECONDS);
						assertEquals(true, mode.equals("silent") ? failure instanceof TimeoutException
								: failure instanceof AssertionError, mode + " preserves readiness failure");
						assertEquals(false, child.isAlive(), mode + " terminates its owned fixture");
						return 3;
					} finally {
						// Only this directly created process is eligible for cleanup, including on regression.
						terminate(child);
						verifier.join(3_000L);
						assertEquals(false, verifier.isAlive(), "readiness verifier cleanup finishes");
					}
				}));
			}
			int total = 0;
			for (Future<Integer> task : tasks) {
				try {
					total += task.get();
				} catch (java.util.concurrent.ExecutionException execution) {
					if (execution.getCause() instanceof Exception e) throw e;
					if (execution.getCause() instanceof Error e) throw e;
					throw new RuntimeException(execution.getCause());
				}
			}
			return total;
		}
	}

	public static final class ReadinessFixture {
		public static void main(String[] args) throws Exception {
			if (args[0].equals("early-exit")) return;
			if (args[0].equals("invalid-line")) System.out.println("NOT_READY");
			Thread.sleep(10_000L);
		}
	}

	private static void assertEquals(Object expected, Object actual, String message) {
		if (!java.util.Objects.equals(expected, actual)) {
			throw new AssertionError(message + ": expected=" + expected + ", actual=" + actual);
		}
	}
}
