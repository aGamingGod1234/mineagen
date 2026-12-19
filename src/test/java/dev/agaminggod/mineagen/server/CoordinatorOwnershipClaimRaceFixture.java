package dev.agaminggod.mineagen.server;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/**
 * One server JVM claiming a shared runtime root. It pauses inside the claim (when the coordinator PID is read for the
 * record) until the verification releases it, so two JVMs can be held at the point where both have checked ownership.
 */
final class CoordinatorOwnershipClaimRaceFixture {
	private CoordinatorOwnershipClaimRaceFixture() {
	}

	public static void main(String[] arguments) throws Exception {
		Path root = Path.of(arguments[0]);
		Path main = Path.of(arguments[1]);
		String launchId = arguments[2];
		Path signals = Path.of(arguments[3]);
		String name = arguments[4];
		Process child = startSleeper(main);
		try {
			String outcome;
			try {
				Files.writeString(signals.resolve(name + ".entering"), "entering", StandardCharsets.UTF_8);
				CoordinatorProcessOwnership.record(root, new PausingProcess(child, signals, name), main,
						"a".repeat(64), launchId, CoordinatorProcessOwnership.SupervisorIdentity.create());
				outcome = "CLAIMED " + child.pid();
			} catch (java.io.IOException conflict) {
				// A rejected launch retires its own coordinator, as the supervisor does after a failed record.
				stopChild(child);
				outcome = "CONFLICT " + child.pid();
			}
			Path pending = signals.resolve(name + ".outcome.tmp");
			Files.writeString(pending, outcome, StandardCharsets.UTF_8);
			Files.move(pending, signals.resolve(name + ".outcome"), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
			awaitFile(signals.resolve("stop"), 60_000L);
		} finally {
			stopChild(child);
		}
	}

	private static Process startSleeper(Path main) throws Exception {
		if (!isWindows()) {
			Process process = new ProcessBuilder(
					"/bin/sh", "-c",
					"trap 'kill $p 2>/dev/null; exit 0' TERM INT; printf R; sleep 60 </dev/null >/dev/null 2>&1 & p=$!; wait $p",
					"_", main.toString()
			).start();
			if (process.getInputStream().read() != 'R') {
				stopChild(process);
				throw new AssertionError("claim race sleeper did not signal readiness");
			}
			return process;
		}
		String javaExecutable = Path.of(System.getProperty("java.home"), "bin", "java.exe").toString();
		return new ProcessBuilder(
				javaExecutable, "-XX:TieredStopAtLevel=1", "-Xms8m", "-Xmx32m",
				"-cp", System.getProperty("java.class.path"),
				CoordinatorProcessFixture.class.getName(), main.toString()
		).start();
	}

	private static void stopChild(Process child) throws InterruptedException {
		if (child == null || !child.isAlive()) return;
		child.destroy();
		if (!child.waitFor(2, TimeUnit.SECONDS)) {
			child.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
			child.destroyForcibly();
			child.waitFor(5, TimeUnit.SECONDS);
		}
	}

	private static boolean isWindows() {
		return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
	}

	private static boolean awaitFile(Path file, long timeoutMs) throws InterruptedException {
		long deadline = System.currentTimeMillis() + timeoutMs;
		while (!Files.exists(file)) {
			if (System.currentTimeMillis() > deadline) return false;
			Thread.sleep(10L);
		}
		return true;
	}

	private static final class PausingProcess extends Process {
		private final Process delegate;
		private final Path signals;
		private final String name;

		PausingProcess(Process delegate, Path signals, String name) {
			this.delegate = delegate;
			this.signals = signals;
			this.name = name;
		}

		@Override
		public long pid() {
			try {
				Files.writeString(signals.resolve(name + ".reached"), "reached", StandardCharsets.UTF_8);
				awaitFile(signals.resolve("release"), 10_000L);
			} catch (Exception exception) {
				throw new IllegalStateException(exception);
			}
			return delegate.pid();
		}

		@Override public ProcessHandle.Info info() { return delegate.info(); }
		@Override public ProcessHandle toHandle() { return delegate.toHandle(); }
		@Override public boolean isAlive() { return delegate.isAlive(); }
		@Override public OutputStream getOutputStream() { return delegate.getOutputStream(); }
		@Override public InputStream getInputStream() { return delegate.getInputStream(); }
		@Override public InputStream getErrorStream() { return delegate.getErrorStream(); }
		@Override public int waitFor() throws InterruptedException { return delegate.waitFor(); }
		@Override public int exitValue() { return delegate.exitValue(); }
		@Override public void destroy() { delegate.destroy(); }
	}
}
