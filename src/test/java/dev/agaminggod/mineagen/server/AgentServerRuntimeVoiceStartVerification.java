package dev.agaminggod.mineagen.server;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertFalse;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;
import static dev.agaminggod.mineagen.verification.Verify.deleteTree;
import static dev.agaminggod.mineagen.verification.Verify.restoreProperty;
import dev.agaminggod.mineagen.server.bridge.MultiplexedServerBridge;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Verifies fail-closed runtime ticks and manual-secret voice lifecycle transitions. */
public final class AgentServerRuntimeVoiceStartVerification {
	private AgentServerRuntimeVoiceStartVerification() {
	}

	private static final String ISOLATED_FIXTURE = "--isolated-default-secret-fixture";
	private static final String ASSERTION_PREFIX = "VOICE_START_ASSERTIONS=";

	public static void main(String[] arguments) throws Exception {
		if (arguments.length == 1 && ISOLATED_FIXTURE.equals(arguments[0])) {
			try {
				net.minecraft.SharedConstants.tryDetectVersion();
				net.minecraft.server.Bootstrap.bootStrap();
				System.out.println(ASSERTION_PREFIX + verifyInWorkingDirectory());
			} finally {
				try { net.minecraft.util.Util.shutdownExecutors(); } catch (Throwable ignored) { }
			}
			return;
		}
		System.out.println("PASS: " + verify() + " runtime voice start assertions");
	}

	/** Runs in a child JVM in a fresh temporary directory, since it rewrites runtime secrets relative to its working directory. */
	public static int verify() throws Exception {
		Path checkoutBridgeSecret = Path.of("runtime", "bridge-secret.txt").toAbsolutePath();
		Path checkoutVoiceSecret = Path.of("runtime", "voice-secret.txt").toAbsolutePath();
		String bridgeBefore = fingerprint(checkoutBridgeSecret);
		String voiceBefore = fingerprint(checkoutVoiceSecret);
		Path workingDirectory = Files.createTempDirectory("arena-voice-start-fixture");
		try {
			String classPath = java.util.Arrays.stream(System.getProperty("java.class.path").split(java.io.File.pathSeparator))
					.filter(entry -> !entry.isBlank())
					.map(entry -> Path.of(entry).toAbsolutePath().toString())
					.collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator));
			java.util.List<String> command = new java.util.ArrayList<>(java.util.List.of(
					Path.of(System.getProperty("java.home"), "bin", "java").toString(),
					"-XX:TieredStopAtLevel=1", "-Xms64m", "-Xmx512m",
					"--enable-native-access=ALL-UNNAMED"));
			String nodePath = System.getProperty("mineagen.nodePath");
			if (nodePath != null) command.add("-Dmineagen.nodePath=" + nodePath);
			command.addAll(java.util.List.of("-cp", classPath,
					AgentServerRuntimeVoiceStartVerification.class.getName(), ISOLATED_FIXTURE));
			ProcessBuilder builder = new ProcessBuilder(command).directory(workingDirectory.toFile()).redirectErrorStream(true);
			// Default resolution is under test: no inherited explicit secret location may bypass it.
			builder.environment().keySet().removeIf(name -> name.toUpperCase(java.util.Locale.ROOT).contains("SECRET"));
			Process child = builder.start();
			String output;
			try (var stream = child.getInputStream()) {
				output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
			}
			if (!child.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) {
				child.destroyForcibly();
				throw new AssertionError("isolated voice start fixture did not finish");
			}
			assertEquals(0, child.exitValue(), "isolated voice start fixture passes:\n" + output);
			// Bootstrap routes stdout through the game logger, which prefixes each line.
			int assertions = output.lines().filter(line -> line.contains(ASSERTION_PREFIX))
					.mapToInt(line -> Integer.parseInt(line.substring(line.indexOf(ASSERTION_PREFIX) + ASSERTION_PREFIX.length()).trim()))
					.findFirst().orElseThrow(() -> new AssertionError("isolated fixture reported no assertions:\n" + output));
			assertTrue(Files.exists(workingDirectory.resolve("runtime")), "the fixture exercised default runtime secrets in its own directory");
			assertEquals(bridgeBefore, fingerprint(checkoutBridgeSecret), "the checkout bridge secret is untouched");
			assertEquals(voiceBefore, fingerprint(checkoutVoiceSecret), "the checkout voice secret is untouched");
			return assertions + 4;
		} finally {
			deleteTree(workingDirectory);
		}
	}

	/** Size, modification time and content digest; never the secret itself. */
	private static String fingerprint(Path file) throws Exception {
		if (!Files.exists(file)) return "absent";
		byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
		return Files.size(file) + ":" + Files.getLastModifiedTime(file).toMillis() + ":" + java.util.HexFormat.of().formatHex(digest);
	}

	private static int verifyInWorkingDirectory() throws Exception {
		String oldAutoStart = System.getProperty("mineagen.coordinatorAutoStart");
		String oldBridgeSecret = System.getProperty("mineagen.bridgeSecretFile");
		String oldVoiceSecret = System.getProperty("mineagen.voiceSecretFile");
		String oldBridgePort = System.getProperty("mineagen.bridgePort");
		Path defaultBridgeSecret = Path.of("runtime", "bridge-secret.txt");
		Path defaultVoiceSecret = Path.of("runtime", "voice-secret.txt");
		boolean hadDefaultBridgeSecret = Files.exists(defaultBridgeSecret);
		boolean hadDefaultVoiceSecret = Files.exists(defaultVoiceSecret);
		byte[] previousBridgeSecret = hadDefaultBridgeSecret ? Files.readAllBytes(defaultBridgeSecret) : null;
		byte[] previousVoiceSecret = hadDefaultVoiceSecret ? Files.readAllBytes(defaultVoiceSecret) : null;
		CoordinatorProcessSupervisor supervisor = null;
		AgentServerRuntime.BridgeSlot slot = null;
		try {
			Files.createDirectories(defaultBridgeSecret.getParent());
			Files.writeString(defaultBridgeSecret, "b".repeat(32), StandardCharsets.UTF_8);
			Files.writeString(defaultVoiceSecret, "d".repeat(32), StandardCharsets.UTF_8);
			System.setProperty("mineagen.coordinatorAutoStart", "false");
			System.clearProperty("mineagen.bridgeSecretFile");
			System.clearProperty("mineagen.voiceSecretFile");
			System.setProperty("mineagen.bridgePort", Integer.toString(unusedLoopbackPort()));

			supervisor = new CoordinatorProcessSupervisor(
					Path.of("build", "default-secret-voice-game"), Map.of(), () -> 0L,
					null, null, () -> "00000000-0000-0000-0000-000000000901"
			);
			assertFalse(supervisor.configured(), "disabled autostart skips coordinator dependency preparation");
			assertTrue(AgentServerRuntime.voiceConfigurationPrepared(supervisor),
					"readable default voice secret prepares voice without an explicit secret property");
			Object unchangedSecretCache = AgentServerRuntime.explicitSecretCacheEntryForVerification(defaultVoiceSecret);
			for (int index = 0; index < 20; index++) AgentServerRuntime.voiceConfigurationRevision(supervisor);
			assertTrue(unchangedSecretCache == AgentServerRuntime.explicitSecretCacheEntryForVerification(defaultVoiceSecret),
					"unchanged secret metadata reuses its cached fingerprint");

			slot = new AgentServerRuntime.BridgeSlot(System::currentTimeMillis);
			AgentServerRuntime.reconcileBridgeConfiguration(slot, uninitializedManager(), supervisor);
			assertTrue(slot.bridge() != null, "the Java bridge starts from its separate default runtime secret");
			MultiplexedServerBridge adoptionListener = slot.bridge();
			AtomicInteger voiceStarts = new AtomicInteger();
			AtomicInteger voiceCloses = new AtomicInteger();
			AgentServerRuntime.VoiceInitializationGate gate =
					new AgentServerRuntime.VoiceInitializationGate(
							voiceStarts::incrementAndGet, voiceCloses::incrementAndGet
					);
			assertTrue(gate.reconcile(AgentServerRuntime.voiceConfigurationPrepared(supervisor),
					AgentServerRuntime.voiceConfigurationRevision(supervisor)),
					"prepared default runtime secret starts the voice subsystem");
			assertEquals(1, voiceStarts.get(), "voice starts once for the prepared default runtime secret");

			Files.writeString(defaultVoiceSecret, "invalid", StandardCharsets.UTF_8);
			boolean invalidPrepared = AgentServerRuntime.voiceConfigurationPrepared(supervisor);
			assertFalse(invalidPrepared, "invalid default runtime secret keeps voice fail-closed");
			assertTrue(gate.reconcile(invalidPrepared, AgentServerRuntime.voiceConfigurationRevision(supervisor)),
					"invalidating the effective manual secret fences the active voice subsystem");
			assertEquals(1, voiceCloses.get(), "invalid secret transition closes the active voice subsystem once");

			Files.writeString(defaultVoiceSecret, "r".repeat(32), StandardCharsets.UTF_8);
			assertTrue(gate.reconcile(AgentServerRuntime.voiceConfigurationPrepared(supervisor),
					AgentServerRuntime.voiceConfigurationRevision(supervisor)),
					"repairing the effective manual secret restarts voice without restarting Minecraft");
			assertEquals(2, voiceStarts.get(), "valid secret recovery starts one replacement voice subsystem");

			Files.delete(defaultVoiceSecret);
			boolean missingPrepared = AgentServerRuntime.voiceConfigurationPrepared(supervisor);
			assertFalse(missingPrepared, "missing default runtime secret keeps voice fail-closed");
			Object missingSecretCache = AgentServerRuntime.explicitSecretCacheEntryForVerification(defaultVoiceSecret);
			for (int index = 0; index < 20; index++) AgentServerRuntime.voiceConfigurationRevision(supervisor);
			assertTrue(missingSecretCache == AgentServerRuntime.explicitSecretCacheEntryForVerification(defaultVoiceSecret),
					"a missing secret is negatively cached between bounded retries");
			assertTrue(gate.reconcile(missingPrepared, AgentServerRuntime.voiceConfigurationRevision(supervisor)),
					"removing the effective manual secret fences the recovered voice subsystem");
			assertEquals(2, voiceCloses.get(), "missing secret transition closes the recovered voice subsystem once");

			Files.writeString(defaultVoiceSecret, "s".repeat(32), StandardCharsets.UTF_8);
			AgentServerRuntime.ageExplicitSecretCacheForVerification(
					defaultVoiceSecret, AgentServerRuntime.MISSING_SECRET_RECHECK_NANOS + 1L);
			assertTrue(gate.reconcile(AgentServerRuntime.voiceConfigurationPrepared(supervisor),
					AgentServerRuntime.voiceConfigurationRevision(supervisor)),
					"recreating the missing manual secret recovers voice on a later tick");
			assertEquals(3, voiceStarts.get(), "missing secret recovery starts one replacement voice subsystem");
			return 16 + verifyFailedStepKeepsTheLastSave();
		} finally {
			if (slot != null) slot.close();
			if (supervisor != null) supervisor.close();
			restoreProperty("mineagen.coordinatorAutoStart", oldAutoStart);
			restoreProperty("mineagen.bridgeSecretFile", oldBridgeSecret);
			restoreProperty("mineagen.voiceSecretFile", oldVoiceSecret);
			restoreProperty("mineagen.bridgePort", oldBridgePort);
			if (hadDefaultBridgeSecret) Files.write(defaultBridgeSecret, previousBridgeSecret);
			else Files.deleteIfExists(defaultBridgeSecret);
			if (hadDefaultVoiceSecret) Files.write(defaultVoiceSecret, previousVoiceSecret);
			else Files.deleteIfExists(defaultVoiceSecret);
			AgentServerRuntime.clearExplicitSecretCacheForVerification(defaultBridgeSecret);
			AgentServerRuntime.clearExplicitSecretCacheForVerification(defaultVoiceSecret);
		}
	}

	/** Minecraft saves the players and the world after the stopping event, and only when nothing is thrown out of it. */
	private static int verifyFailedStepKeepsTheLastSave() throws ReflectiveOperationException {
		Field unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
		unsafeField.setAccessible(true);
		var server = (net.minecraft.server.MinecraftServer) ((sun.misc.Unsafe) unsafeField.get(null))
				.allocateInstance(net.minecraft.server.dedicated.DedicatedServer.class);
		// Nothing in this manager is set up, so putting it away fails.
		managers().put(server, uninitializedManager());
		var stop = AgentServerRuntime.class.getDeclaredMethod("stop", net.minecraft.server.MinecraftServer.class);
		stop.setAccessible(true);
		Throwable thrown = null;
		try {
			stop.invoke(null, server);
		} catch (java.lang.reflect.InvocationTargetException failure) {
			thrown = failure.getCause();
		}
		assertFalse(managers().containsKey(server), "the stop reached the failing step");
		assertEquals(null, thrown, "a part that fails to stop does not cost the world its last save");
		return 2;
	}

	@SuppressWarnings("unchecked")
	private static Map<net.minecraft.server.MinecraftServer, AgentManager> managers() throws ReflectiveOperationException {
		Field instances = AgentManager.class.getDeclaredField("INSTANCES");
		instances.setAccessible(true);
		return (Map<net.minecraft.server.MinecraftServer, AgentManager>) instances.get(null);
	}

	private static AgentManager uninitializedManager() {
		try {
			Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			field.setAccessible(true);
			sun.misc.Unsafe unsafe = (sun.misc.Unsafe) field.get(null);
			AgentManager manager = (AgentManager) unsafe.allocateInstance(AgentManager.class);
			Field savedData = AgentManager.class.getDeclaredField("savedData");
			unsafe.putObject(manager, unsafe.objectFieldOffset(savedData), new AgentSavedData());
			Field pendingRegistrations = AgentManager.class.getDeclaredField("pendingAgentRegistrations");
			unsafe.putObject(manager, unsafe.objectFieldOffset(pendingRegistrations), new java.util.LinkedHashSet<>());
			return manager;
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError("could not allocate lifecycle-only manager", exception);
		}
	}

	private static int unusedLoopbackPort() throws IOException {
		try (var socket = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
			return socket.getLocalPort();
		}
	}

}
