package dev.agaminggod.mineagen.voiceaddon;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

public final class VoiceAddonVerificationMain {
	private VoiceAddonVerificationMain() {
	}

	public static void main(String[] arguments) throws Exception {
		Throwable failure = null;
		try {
			verifyAll();
		} catch (Throwable verificationFailure) {
			failure = verificationFailure;
			throw verificationFailure;
		} finally {
			// Minecraft's IO pool keeps an idle non-daemon worker alive for 60 s after bootstrapping.
			// Shut it down explicitly (matching VerificationMain) so verifyVoiceAddon exits immediately.
			try {
				net.minecraft.util.Util.shutdownExecutors();
			} catch (Throwable shutdownFailure) {
				if (failure != null) failure.addSuppressed(shutdownFailure);
				else throw shutdownFailure;
			}
		}
	}

	private static void verifyAll() throws Exception {
		net.minecraft.SharedConstants.tryDetectVersion();
		java.util.concurrent.ExecutorService background = java.util.concurrent.Executors.newFixedThreadPool(3, runnable -> {
			Thread thread = new Thread(runnable, "mineagen-voice-verify-worker");
			thread.setDaemon(true);
			return thread;
		});
		java.util.concurrent.Future<Void> bootstrapReady = background.submit(() -> {
			net.minecraft.server.Bootstrap.bootStrap();
			dev.agaminggod.mineagen.control.TestCatalog.install();
			return null;
		});
		java.util.concurrent.Future<Integer> readinessAssertions = background.submit(
				NodeVoiceWorkerIntegrationVerification::verifyReadinessCleanup
		);
		java.util.concurrent.atomic.AtomicBoolean cleanupRequested = new java.util.concurrent.atomic.AtomicBoolean(false);
		java.util.concurrent.atomic.AtomicReference<NodeVoiceWorkerIntegrationVerification.StartedNodeFixture> startedFixture =
				new java.util.concurrent.atomic.AtomicReference<>();
		java.util.concurrent.Future<NodeVoiceWorkerIntegrationVerification.StartedNodeFixture> nodeFixture = background.submit(() -> {
			NodeVoiceWorkerIntegrationVerification.StartedNodeFixture started =
					NodeVoiceWorkerIntegrationVerification.startNodeFixtureAndVerifyBase();
			startedFixture.set(started);
			if (cleanupRequested.get() && startedFixture.compareAndSet(started, null)) {
				started.close();
				return null;
			}
			return started;
		});
		NodeVoiceWorkerIntegrationVerification.StartedNodeFixture activeFixture = null;
		try {
			int assertions = 0;
			assertions += verifyFabricMetadataLoadsOnIntegratedAndDedicatedServers();
			assertions += LegacyVoiceProviderClasspathVerification.verify();
			assertions += MineagenVoiceProviderVerification.verify();
			assertions += MineagenVoiceChatPluginVerification.verify();
			assertions += MineagenVoiceChatPluginVerification.verifyPrivateGroupSpeechIsNotCaptured();
			assertions += VoicechatServerBindingsVerification.verify();
			assertions += ServerSpeechCaptureRegistryVerification.verify();
			assertions += VoicePlaybackCoordinatorVerification.verify();
			assertions += SyntheticPlayerVoiceTransportVerification.verify();
			assertions += SpeechCaptureEngineVerification.verify();
			assertions += HumanSpeechCaptureVerification.verify();
			assertions += VoiceWorkerClientsVerification.verify();
			assertions += VoiceWorkerClientVerification.verify();
			await(bootstrapReady);
			assertions += await(readinessAssertions);
			activeFixture = await(nodeFixture);
			assertions += activeFixture.finishAfterBootstrap();
			System.out.println("PASS: " + assertions + " voice-addon assertions");
		} finally {
			cleanupRequested.set(true);
			if (activeFixture != null) {
				startedFixture.compareAndSet(activeFixture, null);
				activeFixture.close();
			} else {
				try {
					NodeVoiceWorkerIntegrationVerification.StartedNodeFixture late =
							nodeFixture.get(5, java.util.concurrent.TimeUnit.SECONDS);
					if (late != null && startedFixture.compareAndSet(late, null)) late.close();
				} catch (Throwable ignored) {
					nodeFixture.cancel(true);
				}
				NodeVoiceWorkerIntegrationVerification.StartedNodeFixture remaining = startedFixture.getAndSet(null);
				if (remaining != null) remaining.close();
			}
			// Wait for Bootstrap to finish before main() calls Util.shutdownExecutors().
			try { bootstrapReady.get(); } catch (Throwable ignored) { }
			try { readinessAssertions.get(5, java.util.concurrent.TimeUnit.SECONDS); } catch (Throwable ignored) { }
			background.shutdownNow();
		}
	}

	private static <T> T await(java.util.concurrent.Future<T> future) throws Exception {
		try {
			return future.get();
		} catch (java.util.concurrent.ExecutionException execution) {
			Throwable cause = execution.getCause();
			if (cause instanceof Exception exception) throw exception;
			if (cause instanceof Error error) throw error;
			throw new RuntimeException(cause);
		}
	}

	private static int verifyFabricMetadataLoadsOnIntegratedAndDedicatedServers() {
		try (InputStream stream = VoiceAddonVerificationMain.class.getClassLoader()
				.getResourceAsStream("fabric.mod.json")) {
			if (stream == null) throw new AssertionError("Voice addon metadata is missing");
			JsonObject metadata = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8))
					.getAsJsonObject();
			if (!"*".equals(metadata.get("environment").getAsString())) {
				throw new AssertionError("Voice addon must load in an integrated server client JVM");
			}
			if (!">=0.1.0".equals(metadata.getAsJsonObject("depends")
					.get("mineagen").getAsString())) {
				throw new AssertionError("Voice addon must retain the compatible mineagen dependency range");
			}
			String voicechatEntrypoint = metadata.getAsJsonObject("entrypoints")
					.getAsJsonArray("voicechat").get(0).getAsString();
			if (!MineagenVoiceProvider.class.getName().equals(voicechatEntrypoint)) {
				throw new AssertionError("Voice addon entrypoints must share the compatibility provider");
			}
			return 3;
		} catch (java.io.IOException exception) {
			throw new AssertionError("Could not read voice addon metadata", exception);
		}
	}
}
