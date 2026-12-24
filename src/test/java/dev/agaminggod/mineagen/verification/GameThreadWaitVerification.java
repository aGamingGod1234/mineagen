package dev.agaminggod.mineagen.verification;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;

import dev.agaminggod.mineagen.server.AgentServerRuntime;
import dev.agaminggod.mineagen.verification.GameThreadCalls.Call;
import dev.agaminggod.mineagen.verification.GameThreadCalls.Find;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Nothing on the game's own thread may wait: not for a file, the network, another thread, or ground the game is still
 * making. While that thread waits, the whole world stands still. This reads the mod's compiled code from every place the
 * game calls it and fails with the name of a call that can wait and the way there.
 *
 * <p>When it fails: do the work on another thread, or ask only for what is ready. If the wait is right, name the smallest
 * method that holds it in ALLOWED with the reason. It cannot see a plain block read of ground nobody asked about first.
 */
public final class GameThreadWaitVerification {
	/** Right as they are. A place allows everything at and below it, "place > call" only that call, "lock X" the wait for that lock. */
	private static final Map<String, String> ALLOWED = Map.ofEntries(
			Map.entry("AgentServerRuntime.start", "the server starts, nobody plays yet"),
			Map.entry("InterventionAuditHook.serverStarting", "the server starts, nobody plays yet"),
			Map.entry("FixtureServerHost.runIfConfigured", "a test host, before it starts a game"),
			Map.entry("MultiplexedServerBridge.defaultActionJournal", "reads the order record once, when the AI side is first set up"),
			Map.entry("MultiplexedServerBridge.readSecret", "once, when the AI side is first set up"),
			Map.entry("MultiplexedServerBridge.start", "opens the port once, when the AI side is first set up"),
			Map.entry("DurableActionJournal.openPersistentChannel", "opens the order record for the first order of a world, or after a failed write"),
			Map.entry("DurableActionJournal.writeFully", "hands one entry to the system; the disk is forced on a thread of its own"),
			Map.entry("DurableActionJournal.writeLog", "makes the order record for a world's first order, or rewrites it, about once in 16,000 entries"),
			Map.entry("DurableActionJournal.appendFrame > Files.exists", "a world's first order"),
			Map.entry("DurableActionJournal.fileSize", "a world's first order, or a rewrite"),
			Map.entry("DurableActionJournal.recoverFailedAppend", "after a failed write"),
			Map.entry("lock JournalDiskSync.file", "only that rewrite and the stop wait for a running force"),
			Map.entry("lock DurableActionJournal", "the other thread has it only when the AI side connects"),
			Map.entry("DurableActionJournal.close", "saves at the stop"),
			Map.entry("RouteMemory.finishWrites", "saves at the stop"),
			Map.entry("CoordinatorProcessSupervisor.terminateForShutdown", "ends the AI side's process at the stop"),
			Map.entry("CoordinatorProcessSupervisor.OwnedProcessChild.isAlive", "only tests start the AI side this way"),
			Map.entry("CoordinatorProcessSupervisor.OwnedMaintenanceWorker.close", "ends its own thread at the stop"),
			Map.entry("lock FixtureServerHost.lifecycleLock", "a test host, between games"),
			Map.entry("PlayerTextInteraction.FilteredEdit.tick", "asked only once the answer is there")
	);
	/** Not right, but known, with how often it happens. Take a mended one off; one that no longer waits does not fail here. */
	private static final Map<String, String> KNOWN = Map.ofEntries(
			Map.entry("CoordinatorProcessOwnership.sameStart", "every tick, except on Windows: asks the system when the AI side's process began"),
			Map.entry("ProviderApiKeyStore.read", "both key files at every refresh of an open control menu"),
			Map.entry("ProviderApiKeyStore.update", "a player saves or clears a key in the menu"),
			Map.entry("BoatControl.handle", "a player uses the Boat page of the menu: settings files, and starting a browser"),
			Map.entry("BoatAccount.settings", "a sign-in or a machine of Boat is done"),
			Map.entry("CoordinatorProcessSupervisor.isPackageRoot", "at every refresh of an open control menu"),
			Map.entry("RouteMemory.awaitWrites", "after 'save-all flush': up to 30 s for the walked ways of every player"),
			Map.entry("RouteMemory.load", "a player's first tick on this server start: reads their walked ways"),
			Map.entry("Watcher.appendRaw", "with the watch switch on, which only tests use: at every episode and danger row"),
			Map.entry("AgentServerRuntime.explicitSecretObservation", "a server whose AI side is started by hand: every tick asks for the date of the secret's file"),
			Map.entry("VoiceSubsystemRuntime.legacyConfiguration", "the voice side starts, and again at growing pauses while its secret is missing"),
			Map.entry("CoordinatorProcessSupervisor.configureSharedVoiceEndpoint", "the AI side's settings were read anew"),
			Map.entry("CoordinatorProcessSupervisor.acceptOwnedDependencyFingerprint", "a new AI side was found good, or was rolled back"),
			Map.entry("AgentPlayerNameReservations.hasArtifacts", "somebody makes a bot: asks for up to 14 files"),
			Map.entry("OfflineAgentPlayers.copyIdentityFile", "once for a bot of an old version")
	);
	/** Ask Minecraft whether ground is there and then look at it, which stops the game while that ground is still being made. */
	private static final Set<String> KNOWN_GROUND = Set.of(
			"AdvancedInteractionService.requireBlockPreflight", "AgentManager.findRecoverySpawn", "AgentManager.recoveryColumn",
			"BreakExposureEvidence.capture", "DeathSiteSight.facts", "EdgeExposure.glance", "FailureBlocker.blocker", "FarSight.Sight.loadedPath",
			"FurnaceMemory.probe", "HearingPerception.mood", "MinecraftNavigationWorld.acquiredState", "ObservationVisibility.hasLoadedSightPath",
			"PortalFrameSight.observe", "ReadyChunks.state", "SeenTerrain.1.live", "SeenTerrain.feel", "ServerActionExecutor.hiddenBreakTargetMessage",
			"ServerActionExecutor.interactBlock", "ServerDigController.plan", "ServerEscapeController.connectedWater", "ServerEscapeController.standable",
			"ServerObservationCollector.blocks", "ServerObservationCollector.collect", "ServerObservationCollector.hasLoadedChunk",
			"ServerObservationCollector.rawSpatialObservation", "ServerObservationCollector.sightedNow", "ServerObservationCollector.skyOpenAt",
			"ServerObservationCollector.spatialObservation", "ServerRestController.underground", "ServerSpawnerHoldController.inViewFortressSpawner",
			"ServerSpawnerHoldController.seenFortressSpawner", "ServerTravelController.trailGround", "SightedFeatures.sample", "VoidColumn.below"
	);

	private static final Set<String> ALWAYS = Set.of("java/nio/file/Files", "java/io/FileInputStream", "java/io/FileOutputStream",
			"java/io/RandomAccessFile", "java/io/FileReader", "java/io/FileWriter", "java/net/HttpURLConnection", "java/net/URLConnection");
	private static final Map<String, Set<String>> BY_NAME = Map.ofEntries(
			Map.entry("java/nio/channels/FileChannel", Set.of("open", "force", "read", "write", "truncate", "lock", "transferTo", "transferFrom", "map")),
			Map.entry("java/io/File", Set.of("exists", "isFile", "isDirectory", "length", "lastModified", "list", "listFiles", "delete", "mkdir", "mkdirs",
					"renameTo", "createNewFile", "createTempFile", "canRead", "canWrite", "canExecute")),
			Map.entry("java/net/Socket", Set.of("<init>", "connect")),
			Map.entry("java/net/ServerSocket", Set.of("<init>", "bind", "accept")),
			Map.entry("java/nio/channels/SocketChannel", Set.of("open", "connect", "read", "write")),
			Map.entry("java/nio/channels/ServerSocketChannel", Set.of("open", "bind", "accept")),
			Map.entry("java/net/http/HttpClient", Set.of("send", "close", "awaitTermination")),
			Map.entry("java/net/InetAddress", Set.of("getByName", "getAllByName", "getLocalHost", "isReachable", "getCanonicalHostName")),
			Map.entry("java/net/InetSocketAddress", Set.of("getHostName")),
			Map.entry("java/net/URL", Set.of("openStream", "getContent")),
			Map.entry("java/lang/ProcessBuilder", Set.of("start")),
			Map.entry("java/lang/Runtime", Set.of("exec")),
			Map.entry("java/lang/Process", Set.of("waitFor", "descendants", "children", "info")),
			Map.entry("java/lang/ProcessHandle", Set.of("descendants", "children", "allProcesses", "info")),
			Map.entry("java/lang/Class", Set.of("getResourceAsStream")),
			Map.entry("java/lang/ClassLoader", Set.of("getResourceAsStream", "getResources")),
			Map.entry("java/util/zip/ZipFile", Set.of("<init>")),
			Map.entry("java/util/jar/JarFile", Set.of("<init>")),
			Map.entry("java/lang/Object", Set.of("wait")),
			Map.entry("java/lang/Thread", Set.of("sleep", "join")),
			Map.entry("java/util/concurrent/locks/LockSupport", Set.of("park", "parkNanos", "parkUntil"))
	);

	static boolean waits(Call call) {
		if (ALWAYS.contains(call.owner())) return true;
		Set<String> named = BY_NAME.get(call.owner());
		// A socket made without an address connects to nothing yet.
		if (named != null) return named.contains(call.name()) && !(call.owner().endsWith("Socket") && call.type().equals("()V"));
		if (call.name().equals("managedBlock")) return true;
		if (!call.owner().startsWith("java/util/concurrent/")) return false;
		return switch (call.name()) {
			case "await", "awaitUninterruptibly", "acquire", "acquireUninterruptibly", "take", "awaitTermination", "awaitQuiescence", "invokeAll",
					"invokeAny", "lock", "lockInterruptibly", "exchange", "transfer", "join", "awaitAdvance", "arriveAndAwaitAdvance" -> true;
			case "get" -> call.owner().endsWith("Future") || call.owner().endsWith("FutureTask");
			case "poll", "offer", "tryLock", "tryAcquire" -> call.type().contains("TimeUnit");
			case "put" -> call.owner().endsWith("Queue") || call.owner().endsWith("Deque");
			case "close" -> call.owner().contains("Executor");
			default -> false;
		};
	}

	/**
	 * Minecraft answers yes for ground it is still making and stops for it at the first look there; the height of such
	 * ground stops at once. {@code getChunkNow} does neither.
	 */
	static boolean stopsForGround(Call call) {
		if (!call.owner().startsWith("net/minecraft/")) return false;
		return switch (call.name()) {
			case "hasChunk", "hasChunkAt", "hasChunksAt", "isLoaded", "getChunk" -> true;
			case "getHeight", "getHeightmapPos" -> call.type().contains("Heightmap") && !call.owner().endsWith("Chunk");
			default -> false;
		};
	}

	/** A thread that waits on an object lets go of its lock meanwhile. */
	private static final Predicate<Call> WITH_A_LOCK = call -> waits(call) && !call.owner().equals("java/lang/Object");
	private static final Predicate<Call> ANY = call -> waits(call) || stopsForGround(call);

	public static int run() {
		int checks = samples();
		GameThreadCalls code = read(AgentServerRuntime.class, "");
		assertTrue(code.methods() > 10_000, "the whole mod was read, not " + code.methods() + " methods");
		Set<String> named = new HashSet<>(ALLOWED.keySet());
		assertTrue(KNOWN.keySet().stream().allMatch(named::add) && KNOWN_GROUND.stream().allMatch(named::add), "no place is both allowed and known");
		List<Find> finds = code.find(ANY, WITH_A_LOCK, named);
		if (!finds.isEmpty()) throw new AssertionError("The game's own thread can wait here:\n" + told(finds));
		List<String> idle = ALLOWED.keySet().stream().filter(place -> !place.contains(" ") && !code.waitsBelow(place, ANY)).sorted().toList();
		assertEquals(List.of(), idle, "every allowed place still waits for something");
		return checks + 4;
	}

	/** The check itself, on a small mod with one of each. */
	private static int samples() {
		GameThreadCalls code = read(GameThreadWaitSamples.class, "dev/agaminggod/mineagen/verification/GameThreadWaitSamples");
		List<String> found = new ArrayList<>();
		for (Find find : code.find(ANY, WITH_A_LOCK, Set.of("GameThreadWaitSamples.allowed"))) found.add(find.key());
		assertEquals(GameThreadWaitSamples.EXPECTED, found, "each wait of the sample mod is named, and nothing else");
		return 1;
	}

	private static GameThreadCalls read(Class<?> beside, String only) {
		try {
			return new GameThreadCalls(Path.of(beside.getProtectionDomain().getCodeSource().getLocation().toURI()), only);
		} catch (java.io.IOException | URISyntaxException unreadable) {
			throw new AssertionError("the compiled code could not be read", unreadable);
		}
	}

	private static String told(List<Find> finds) {
		StringBuilder text = new StringBuilder();
		for (Find find : finds) text.append(find.key()).append("\n    ").append(String.join("\n    ", find.path())).append('\n');
		return text.toString();
	}

	/** Lists what is found, without failing: {@code all} for every place, else only those not named here. An optional second word is another build's classes folder. */
	public static void main(String[] arguments) throws Exception {
		boolean all = arguments.length > 0 && arguments[0].equals("all");
		long begun = System.nanoTime();
		GameThreadCalls code = arguments.length > 1 ? new GameThreadCalls(Path.of(arguments[1]), "") : read(AgentServerRuntime.class, "");
		Set<String> named = new HashSet<>(ALLOWED.keySet());
		if (!all) {
			named.addAll(KNOWN.keySet());
			named.addAll(KNOWN_GROUND);
		}
		List<Find> finds = code.find(ANY, WITH_A_LOCK, named);
		System.out.println(told(finds) + finds.size() + " finds in " + code.methods() + " methods, " + (System.nanoTime() - begun) / 1_000_000 + " ms");
	}

	private GameThreadWaitVerification() { }
}
