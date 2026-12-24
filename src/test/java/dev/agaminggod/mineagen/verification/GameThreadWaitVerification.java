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
	private static final String SAVED = "Minecraft reads this small file once after a start, at the first use, and keeps it in memory";
	/** Right as they are. A place allows everything at and below it, "place > call" only that call, "lock X" the wait for that lock. */
	private static final Map<String, String> ALLOWED = Map.ofEntries(
			Map.entry("AgentServerRuntime.start", "the server starts, nobody plays yet"),
			Map.entry("InterventionAuditHook.serverStarting", "the server starts, nobody plays yet"),
			Map.entry("FixtureServerHost.runIfConfigured", "a test host, before it starts a game"),
			Map.entry("DurableActionJournal.openPersistentChannel", "opens the order record and checks what is in it: at the first order after a start, after a rewrite or a failed write"),
			Map.entry("DurableActionJournal.writeFully", "hands one entry to the system; the disk is forced on a thread of its own"),
			Map.entry("DurableActionJournal.writeLog", "makes the order record for a world's first order, or rewrites it, about once in 16,000 entries, and forces it to the disk"),
			Map.entry("DurableActionJournal.appendFrame > Files.exists", "a world's first order"),
			Map.entry("DurableActionJournal.fileSize", "a world's first order, or a rewrite"),
			Map.entry("DurableActionJournal.recoverFailedAppend", "after a failed write"),
			Map.entry("lock JournalDiskSync.file", "only that rewrite and closing the record wait for a running force"),
			Map.entry("RouteMemory.finishWrites", "saves at the stop"),
			Map.entry("CoordinatorProcessSupervisor.terminateForShutdown", "ends the AI side's process at the stop"),
			Map.entry("CoordinatorProcessSupervisor.OwnedProcessChild.isAlive", "only tests start the AI side this way"),
			Map.entry("CoordinatorProcessSupervisor.OwnedMaintenanceWorker.close", "ends its own thread at the stop"),
			Map.entry("lock FixtureServerHost.lifecycleLock", "a test host, between games"),
			Map.entry("FixtureServerHost.loadWorldData", "a test host, before it starts a game"),
			Map.entry("AgentSavedData.get", SAVED),
			Map.entry("ObservedWorldIdentity.get", SAVED),
			Map.entry("PovParkedHomes.get", SAVED),
			Map.entry("PovReportOutbox.get", SAVED),
			Map.entry("VoiceConsentChoices.get", SAVED),
			Map.entry("VoiceDirectorSavedData.get", SAVED),
			Map.entry("WorldPlayerNames.get", SAVED),
			Map.entry("AgentVisualIdentity.loadManifest", "once, at the first use of the class: a small file out of the mod's own jar"),
			Map.entry("Switches.load", "once, at the first use of the class: a small file out of the mod's own jar"),
			Map.entry("PlayerTextInteraction.FilteredEdit.tick", "asked only once the answer is there")
	);
	private static final String BRIDGE = "when the link to the AI side is set up: at the start, when its port or secret changed, and at each new try after a failed one: ";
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
			Map.entry("OfflineAgentPlayers.copyIdentityFile", "once for a bot of an old version"),
			Map.entry("OfflineAgentPlayers.stageConnectedLegacyMigration", "once for a bot of an old version"),
			Map.entry("OfflineAgentPlayers.completeConnectedLegacyMigration", "once for a bot of an old version"),
			Map.entry("MultiplexedServerBridge.defaultActionJournal", BRIDGE + "reads the whole order record"),
			Map.entry("MultiplexedServerBridge.readSecret", BRIDGE + "reads the secret's file"),
			Map.entry("MultiplexedServerBridge.start", BRIDGE + "opens the port"),
			Map.entry("DurableActionJournal.close", "at the stop, and " + BRIDGE + "waits for the disk")
	);
	/** Ask Minecraft whether ground is there and then look at it, which stops the game while that ground is still being made. Each is one single call, so whatever is new beside or below it is still named. */
	private static final Set<String> KNOWN_GROUND = Set.of(
			"AdvancedInteractionService.requireBlockPreflight > ServerLevel.hasChunkAt",
			"AgentManager.findRecoverySpawn > ServerLevel.getChunk",
			"AgentManager.recoveryColumn > ServerLevel.getHeightmapPos",
			"BreakExposureEvidence.capture > LevelReader.hasChunkAt",
			"DeathSiteSight.facts > ServerLevel.hasChunkAt",
			"EdgeExposure.glance > Level.hasChunkAt",
			"FailureBlocker.blocker > Level.isLoaded",
			"FarSight.Sight.loadedPath > ServerLevel.hasChunkAt",
			"FurnaceMemory.probe > ServerLevel.hasChunkAt",
			"HearingPerception.mood > ServerLevel.hasChunkAt",
			"MinecraftNavigationWorld.acquiredState > ServerLevel.hasChunk",
			"ObservationVisibility.hasLoadedSightPath > LevelReader.hasChunkAt",
			"ObservationVisibility.hasLoadedSightPath > ServerLevel.hasChunkAt",
			"PlayerTextInteraction.writeSign > ServerLevel.hasChunkAt",
			"PortalFrameSight.observe > ServerLevel.hasChunkAt",
			"ReadyChunks.pending > Level.hasChunkAt",
			"ReadyChunks.ready > Level.hasChunk",
			"ReadyChunks.ready > Level.hasChunkAt",
			"ReadyChunks.state > ServerLevel.hasChunkAt",
			"SeenTerrain.1.live > ServerLevel.hasChunk",
			"SeenTerrain.feel > ServerLevel.hasChunk",
			"ServerActionExecutor.hiddenBreakTargetMessage > Level.isLoaded",
			"ServerActionExecutor.interactBlock > ServerLevel.hasChunkAt",
			"ServerDigController.plan > ServerLevel.getHeight",
			"ServerEscapeController.connectedWater > Level.isLoaded",
			"ServerEscapeController.standable > Level.isLoaded",
			"ServerObservationCollector.blocks > ServerLevel.hasChunkAt",
			"ServerObservationCollector.collect > ServerLevel.getHeight",
			"ServerObservationCollector.hasLoadedChunk > ServerLevel.hasChunkAt",
			"ServerObservationCollector.inspectionSection > ServerLevel.hasChunkAt",
			"ServerObservationCollector.rawSpatialObservation > ServerLevel.hasChunkAt",
			"ServerObservationCollector.sightedNow > ServerLevel.hasChunkAt",
			"ServerObservationCollector.skyOpenAt > Level.getHeight",
			"ServerObservationCollector.spatialObservation > ServerLevel.hasChunkAt",
			"ServerRestController.underground > ServerLevel.getHeight",
			"ServerSpawnerHoldController.inViewFortressSpawner > ServerLevel.hasChunkAt",
			"ServerSpawnerHoldController.seenFortressSpawner > ServerLevel.hasChunkAt",
			"ServerTravelController.trailGround > Level.hasChunkAt",
			"SightedFeatures.sample > ServerLevel.getHeight",
			"SightedFeatures.sample > ServerLevel.hasChunkAt",
			"VoidColumn.below > Level.hasChunkAt"
	);

	private static final Set<String> ALWAYS = Set.of("java/nio/file/Files", "java/io/FileInputStream", "java/io/FileOutputStream",
			"java/io/RandomAccessFile", "java/io/FileReader", "java/io/FileWriter", "java/net/HttpURLConnection", "java/net/URLConnection");
	/** Of a stream nobody can tell a file, a socket or another program from. */
	private static final Set<String> READS = Set.of("read", "readAllBytes", "readNBytes", "readLine", "lines", "skip", "transferTo");
	private static final Set<String> WRITES = Set.of("write", "append", "newLine", "flush", "close");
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
			Map.entry("java/nio/file/Path", Set.of("toRealPath")),
			Map.entry("java/io/InputStream", READS),
			Map.entry("java/io/BufferedInputStream", READS),
			Map.entry("java/io/InputStreamReader", READS),
			Map.entry("java/io/BufferedReader", READS),
			Map.entry("java/io/OutputStream", WRITES),
			Map.entry("java/io/BufferedOutputStream", WRITES),
			Map.entry("java/io/OutputStreamWriter", WRITES),
			Map.entry("java/io/BufferedWriter", WRITES),
			Map.entry("java/io/Writer", WRITES),
			Map.entry("java/util/concurrent/locks/LockSupport", Set.of("park", "parkNanos", "parkUntil"))
	);

	static boolean waits(Call call) {
		if (ALWAYS.contains(call.owner())) return true;
		Set<String> named = BY_NAME.get(call.owner());
		// A socket made without an address connects to nothing yet.
		if (named != null) return named.contains(call.name()) && !(call.owner().endsWith("Socket") && call.type().equals("()V"));
		if (call.name().equals("managedBlock")) return true;
		if (call.owner().startsWith("net/minecraft/")) return usesFiles(call);
		if (!call.owner().startsWith("java/util/concurrent/")) return false;
		return switch (call.name()) {
			case "await", "awaitUninterruptibly", "acquire", "acquireUninterruptibly", "take", "awaitTermination", "awaitQuiescence", "invokeAll",
					"invokeAny", "lock", "lockInterruptibly", "exchange", "transfer", "join", "awaitAdvance", "arriveAndAwaitAdvance", "sleep" -> true;
			case "get" -> call.owner().endsWith("Future") || call.owner().endsWith("FutureTask");
			case "poll", "offer", "tryLock", "tryAcquire" -> call.type().contains("TimeUnit");
			case "put" -> call.owner().endsWith("Queue") || call.owner().endsWith("Deque");
			case "close" -> call.owner().contains("Executor");
			default -> false;
		};
	}

	/** Minecraft's own ways to read or write a world's files. */
	private static boolean usesFiles(Call call) {
		String owner = call.owner().substring(call.owner().lastIndexOf('/') + 1);
		return switch (call.name()) {
			case "saveAllChunks", "saveEverything", "saveAll", "saveAndJoin" -> true;
			case "save" -> !owner.endsWith("Entity") && !call.type().contains("ValueOutput") && !call.type().contains("CompoundTag");
			default -> owner.equals("NbtIo") && (call.type().contains("Ljava/nio/file/Path;") || call.type().contains("Ljava/io/File;"))
					|| owner.startsWith("LevelStorageSource") || owner.endsWith("DataStorage") && (call.name().equals("get") || call.name().equals("computeIfAbsent"));
		};
	}

	/**
	 * Minecraft answers yes for ground it is still making and stops for it at the first look there; the height of such
	 * ground stops at once. {@code getChunkNow} does neither.
	 */
	static boolean stopsForGround(Call call) {
		if (!call.owner().startsWith("net/minecraft/")) return false;
		return switch (call.name()) {
			case "hasChunk", "hasChunkAt", "hasChunksAt", "isLoaded", "loadedAndEntityCanStandOn", "getChunk", "getChunkAt", "getChunkFuture" -> true;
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
		List<String> idle = ALLOWED.keySet().stream().filter(place -> !code.stillWaits(place, ANY, WITH_A_LOCK)).sorted().toList();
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
