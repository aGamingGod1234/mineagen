package dev.agaminggod.mineagen.server;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class NodeRuntimeLocator {
	static final String PROPERTY = "mineagen.nodePath";
	private static final int MIN_MAJOR_VERSION = 22;
	private static final int MAX_VERSION_OUTPUT_BYTES = 512;
	// Runs off the game thread. A busy PC, or a virus scan of a runtime it just unpacked, can hold the first start for seconds.
	private static final Duration VERSION_PROBE_TIMEOUT = Duration.ofSeconds(10);
	private static final Pattern VERSION = Pattern.compile("^v?(\\d+)(?:\\..*)?\\s*$");
	/** Where an installer puts Node.js for the whole computer. The search path is never asked; tests replace this list. */
	static volatile List<Path> systemPlaces = defaultSystemPlaces();
	private static CacheEntry productionCache;

	private NodeRuntimeLocator() {
	}

	static synchronized LocatedNode locate(Path packageRoot) {
		Path root = requireRoot(packageRoot);
		String explicit = System.getProperty(PROPERTY);
		CacheKey key = cacheKey(root, explicit);
		if (productionCache != null && productionCache.key().equals(key) && stillTrusted(productionCache.node())) {
			return productionCache.node();
		}
		LocatedNode located = locate(root, explicit, NodeRuntimeLocator::probeVersion);
		productionCache = new CacheEntry(key, located);
		return located;
	}

	private static List<Path> defaultSystemPlaces() {
		String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
		if (SystemOwnedFile.isWindows()) return List.of(Path.of("C:\\Program Files\\nodejs\\node.exe"));
		if (os.contains("mac")) {
			return List.of(Path.of("/usr/local/bin/node"), Path.of("/opt/homebrew/bin/node"), Path.of("/opt/local/bin/node"));
		}
		return List.of(Path.of("/usr/bin/node"), Path.of("/usr/local/bin/node"));
	}

	/** The system places when they decide which Node.js runs: nothing is configured and none lies in the package. */
	static List<Path> placesInUse(Path packageRoot) {
		String explicit = System.getProperty(PROPERTY);
		return explicit != null && !explicit.isBlank() || Files.exists(bundledCandidate(packageRoot)) ? List.of() : systemPlaces;
	}

	/** Rights can change without the file changing, so a Node.js from a system place is checked again here; the supervisor watches the rights too. */
	private static boolean stillTrusted(LocatedNode node) {
		if (node.source() != Source.SYSTEM_PLACE) return true;
		try {
			return SystemOwnedFile.resolve(node.executable()).equals(node.executable());
		} catch (SystemOwnedFile.Refused refused) {
			return false;
		}
	}

	private static CacheKey cacheKey(Path root, String explicitPath) {
		String configured = explicitPath == null ? "" : explicitPath.trim();
		Path candidate = bundledCandidate(root);
		if (!configured.isEmpty()) {
			try {
				candidate = Path.of(configured).toAbsolutePath().normalize();
			} catch (RuntimeException ignored) {
				candidate = null;
			}
		}
		StringBuilder identity = new StringBuilder(fileIdentity(candidate));
		for (Path place : placesInUse(root)) identity.append('|').append(fileIdentity(place));
		return new CacheKey(root, configured, identity.toString());
	}

	private static String fileIdentity(Path candidate) {
		if (candidate == null) return "invalid";
		try {
			BasicFileAttributes attributes = Files.readAttributes(candidate, BasicFileAttributes.class);
			return candidate + ":" + attributes.size() + ":" + attributes.lastModifiedTime().toMillis()
					+ ":" + String.valueOf(attributes.fileKey());
		} catch (IOException | RuntimeException failure) {
			return candidate + ":unreadable";
		}
	}

	static LocatedNode locate(Path packageRoot, String explicitPath, Probe probe) {
		return locate(packageRoot, explicitPath, probe, systemPlaces, SystemOwnedFile::resolve);
	}

	static LocatedNode locate(Path packageRoot, String explicitPath, Probe probe, List<Path> places, Trust trust) {
		Path root = requireRoot(packageRoot);
		String configured = explicitPath == null ? "" : explicitPath.trim();
		if (!configured.isEmpty()) {
			Path candidate;
			try {
				candidate = Path.of(configured);
			} catch (RuntimeException exception) {
				throw failure("NODE_RUNTIME_EXPLICIT_INVALID",
						"mineagen.nodePath must name an absolute Node 22+ executable", exception);
			}
			if (!candidate.isAbsolute()) {
				throw failure("NODE_RUNTIME_EXPLICIT_INVALID",
						"mineagen.nodePath must name an absolute Node 22+ executable");
			}
			return inspect(candidate.toAbsolutePath().normalize(), Source.EXPLICIT_PROPERTY, probe);
		}

		Path bundled = bundledCandidate(root);
		if (Files.exists(bundled)) {
			return inspect(bundled, Source.BUNDLED_PROFILE, probe);
		}
		return fromSystemPlaces(bundled, probe, places, trust);
	}

	/** The first Node.js 22+ in a system place that only the system can change. A place that doesn't fit is passed over. */
	private static LocatedNode fromSystemPlaces(Path bundled, Probe probe, List<Path> places, Trust trust) {
		List<String> passedOver = new ArrayList<>();
		boolean tooOld = false;
		for (Path place : places) {
			try {
				return inspect(trust.realFile(place), Source.SYSTEM_PLACE, probe);
			} catch (SystemOwnedFile.Refused refused) {
				if (refused.reason() != SystemOwnedFile.Reason.MISSING) passedOver.add(place + ": " + refused.getMessage());
			} catch (NodeRuntimeFailure unfit) {
				tooOld |= unfit.code().equals("NODE_RUNTIME_VERSION_UNSUPPORTED");
				passedOver.add(place + ": " + unfit.getMessage());
			}
		}
		throw failure(tooOld ? "NODE_RUNTIME_VERSION_UNSUPPORTED" : "NODE_RUNTIME_NOT_FOUND",
				"Node.js 22+ was not found; put it at " + bundled + " or set -Dmineagen.nodePath to its full path"
						+ (passedOver.isEmpty() ? "" : ". Not used: " + String.join("; ", passedOver)));
	}

	private static Path requireRoot(Path packageRoot) {
		if (packageRoot == null) throw new IllegalArgumentException("package root must not be null");
		return packageRoot.toAbsolutePath().normalize();
	}

	private static Path bundledCandidate(Path packageRoot) {
		String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
		return os.contains("win")
				? packageRoot.resolve("runtime/toolchains/node/node.exe")
				: packageRoot.resolve("runtime/toolchains/node/bin/node");
	}

	private static LocatedNode inspect(Path candidate, Source source, Probe probe) {
		if (!Files.isRegularFile(candidate) || !Files.isExecutable(candidate)) {
			throw failure(invalidCode(source), remediation(source) + ": " + candidate);
		}
		String version;
		try {
			version = probe.version(candidate);
		} catch (Exception exception) {
			throw failure(invalidCode(source), "Could not run Node.js --version for " + candidate + " (" + exception.getMessage() + ")", exception);
		}
		Matcher matcher = VERSION.matcher(version == null ? "" : version.trim());
		if (!matcher.matches()) {
			throw failure("NODE_RUNTIME_VERSION_INVALID", "Node.js --version output was not recognized for " + candidate);
		}
		int major;
		try {
			major = Integer.parseInt(matcher.group(1));
		} catch (NumberFormatException exception) {
			throw failure("NODE_RUNTIME_VERSION_INVALID", "Node.js --version output was not recognized for " + candidate, exception);
		}
		if (major < MIN_MAJOR_VERSION) {
			throw failure("NODE_RUNTIME_VERSION_UNSUPPORTED",
					"Node.js 22+ is required; " + candidate + " reports major version " + major);
		}
		return new LocatedNode(candidate, source, major);
	}

	private static String invalidCode(Source source) {
		return switch (source) {
			case EXPLICIT_PROPERTY -> "NODE_RUNTIME_EXPLICIT_INVALID";
			case BUNDLED_PROFILE -> "NODE_RUNTIME_BUNDLED_INVALID";
			case SYSTEM_PLACE -> "NODE_RUNTIME_NOT_FOUND";
		};
	}

	private static String remediation(Source source) {
		return switch (source) {
			case EXPLICIT_PROPERTY -> "Configured Node executable is missing or not executable";
			case BUNDLED_PROFILE -> "Bundled profile Node executable is missing or not executable";
			case SYSTEM_PLACE -> "Installed Node executable is missing or not executable";
		};
	}

	private static String probeVersion(Path executable) throws IOException {
		Process process = new ProcessBuilder(executable.toString(), "--version")
				.redirectErrorStream(true)
				.start();
		ExecutorService readerExecutor = Executors.newSingleThreadExecutor(runnable -> {
			Thread thread = new Thread(runnable, "mineagen-node-version-probe");
			thread.setDaemon(true);
			return thread;
		});
		Future<byte[]> output = readerExecutor.submit(() -> process.getInputStream().readNBytes(MAX_VERSION_OUTPUT_BYTES));
		try {
			if (!process.waitFor(VERSION_PROBE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
				process.destroyForcibly();
				throw new IOException("Node.js --version probe timed out for " + executable);
			}
			byte[] bytes = output.get(VERSION_PROBE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
			if (process.exitValue() != 0) throw new IOException("Node.js --version exited unsuccessfully for " + executable);
			return new String(bytes, StandardCharsets.UTF_8);
		} catch (InterruptedException exception) {
			Thread.currentThread().interrupt();
			throw new IOException("Node.js --version probe was interrupted for " + executable, exception);
		} catch (java.util.concurrent.TimeoutException exception) {
			process.destroyForcibly();
			throw new IOException("Node.js --version output exceeded the probe limit for " + executable, exception);
		} catch (java.util.concurrent.ExecutionException exception) {
			throw new IOException("Node.js --version probe failed for " + executable, exception.getCause());
		} finally {
			process.destroy();
			readerExecutor.shutdownNow();
		}
	}

	private static RuntimeException failure(String code, String message) {
		return new NodeRuntimeFailure(code, message);
	}

	private static RuntimeException failure(String code, String message, Throwable cause) {
		return new NodeRuntimeFailure(code, message, cause);
	}

	enum Source {
		EXPLICIT_PROPERTY,
		BUNDLED_PROFILE,
		SYSTEM_PLACE
	}

	record LocatedNode(Path executable, Source source, int majorVersion) {
		LocatedNode {
			executable = executable.toAbsolutePath().normalize();
			if (majorVersion < MIN_MAJOR_VERSION) throw new IllegalArgumentException("Node version is unsupported");
		}
	}

	private record CacheKey(Path root, String explicitPath, String executableIdentity) {
	}

	private record CacheEntry(CacheKey key, LocatedNode node) {
	}

	@FunctionalInterface
	interface Probe {
		String version(Path executable) throws Exception;
	}

	@FunctionalInterface
	interface Trust {
		/** The real file behind a place, if only the system can change it. */
		Path realFile(Path place) throws SystemOwnedFile.Refused;
	}

	static final class NodeRuntimeFailure extends IllegalStateException {
		private final String code;

		NodeRuntimeFailure(String code, String message) {
			super(message);
			this.code = code;
		}

		NodeRuntimeFailure(String code, String message, Throwable cause) {
			super(message, cause);
			this.code = code;
		}

		public String code() {
			return code;
		}
	}
}
