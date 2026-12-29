package dev.agaminggod.mineagen.server;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentLifecycleState;
import dev.agaminggod.mineagen.control.AgentControlModelOption;
import dev.agaminggod.mineagen.control.AgentControlSnapshot;
import dev.agaminggod.mineagen.server.bridge.MultiplexedServerBridge;
import dev.agaminggod.mineagen.server.bridge.BridgeProtocolException;
import dev.agaminggod.mineagen.server.bridge.CoordinatorStatusSnapshot;
import dev.agaminggod.mineagen.server.bridge.CoordinatorStatusStore;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.server.conversation.DeliveryReceipt;
import dev.agaminggod.mineagen.server.conversation.ServerAgentConversationRouter;
import dev.agaminggod.mineagen.server.voice.VoiceSubsystemRuntime;
import dev.agaminggod.mineagen.server.voice.SpeechReceiver;
import dev.agaminggod.mineagen.server.voice.VoiceConsentChoices;
import dev.agaminggod.mineagen.server.voice.VoiceConsentRegistry;
import dev.agaminggod.mineagen.server.goal.GoalVerificationRuntime;
import dev.agaminggod.mineagen.server.goal.GoalSubmission;
import dev.agaminggod.mineagen.server.perception.ServerObservationCollector;
import dev.agaminggod.mineagen.server.pov.PovSessionRuntime;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime;
import dev.agaminggod.mineagen.world.LoadedKinds;
import dev.agaminggod.mineagen.world.ReadyChunks;
import java.util.Map;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.function.Function;
import java.util.UUID;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import dev.agaminggod.mineagen.world.WorldMutationRevisionAccess;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.core.registries.BuiltInRegistries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AgentServerRuntime {
	private static final Logger LOGGER = LoggerFactory.getLogger(AgentServerRuntime.class);
	private static final Map<MinecraftServer, BridgeSlot> BRIDGE_SLOTS = WorldMemory.perWorld(new ConcurrentHashMap<>());
	private static final Map<MinecraftServer, CoordinatorProcessSupervisor> COORDINATORS = WorldMemory.perWorld(new ConcurrentHashMap<>());
	private static final Map<MinecraftServer, SpeechReceiver> APPLIED_RECEIVERS = WorldMemory.perWorld(new ConcurrentHashMap<>());
	private static final Map<MinecraftServer, VoiceInitializationGate> VOICE_GATES = WorldMemory.perWorld(new ConcurrentHashMap<>());
	private static final Map<MinecraftServer, Map<String, Long>> PLANNING_UPDATES = WorldMemory.perWorld(new ConcurrentHashMap<>());
	private static final Map<MinecraftServer, GoalVerificationRuntime> GOAL_VERIFIERS = WorldMemory.perWorld(new ConcurrentHashMap<>());
	private static final java.util.Set<MinecraftServer> ACTIVE_SERVERS = WorldMemory.perWorld(ConcurrentHashMap.newKeySet());
	private static final Map<Path, CachedExplicitSecretObservation> EXPLICIT_SECRET_OBSERVATIONS = new ConcurrentHashMap<>();
	private static final long PLANNING_UPDATE_INTERVAL_MS = 30_000L;
	private static final long COORDINATOR_STATUS_MAXIMUM_AGE_MS = 2_500L;
	static final long MISSING_SECRET_RECHECK_NANOS = 250_000_000L;
	// Re-read the content at least this often: metadata misses a rotation that keeps size and mtime (cp -p, robocopy).
	static final long EXPLICIT_SECRET_REHASH_INTERVAL_MS = 1_000L;
	static final long EXPLICIT_SECRET_REHASH_NANOS = EXPLICIT_SECRET_REHASH_INTERVAL_MS * 1_000_000L;
	private static final int MIN_EXPLICIT_SECRET_CHARACTERS = 32;
	private static final int MAX_EXPLICIT_SECRET_CHARACTERS = 512;
	private static boolean registered;

	private AgentServerRuntime() {
	}

	public static boolean hasBridge(MinecraftServer server) {
		return bridge(server) != null;
	}

	public static void confirmCurrentGoal(MinecraftServer server, AgentId agentId) {
		GoalVerificationRuntime runtime = GOAL_VERIFIERS.get(server);
		if (runtime == null) {
			throw new dev.agaminggod.mineagen.agent.AgentDomainException(
					"GOAL_VERIFIER_UNAVAILABLE", "Goal verification is not running"
			);
		}
		var goal = AgentManager.get(server).registry().require(agentId).currentGoal()
				.orElseThrow(() -> new dev.agaminggod.mineagen.agent.AgentDomainException(
						"NO_CURRENT_GOAL", "Agent has no current goal to confirm"
				));
		if (!containsOperatorConfirmation(goal.spec().completion())) {
			throw new dev.agaminggod.mineagen.agent.AgentDomainException(
					"FACTUAL_GOAL_NOT_CONFIRMABLE", "Minecraft verifies this goal from in-game facts"
			);
		}
		runtime.confirm(agentId, goal.goalId());
	}

	public static boolean confirmCurrentGoalFromSpeech(MinecraftServer server, AgentId agentId) {
		GoalVerificationRuntime runtime = GOAL_VERIFIERS.get(server);
		return runtime != null && runtime.confirmFromSpeech(agentId);
	}

	private static boolean containsOperatorConfirmation(dev.agaminggod.mineagen.agent.goal.GoalPredicate predicate) {
		if (predicate instanceof dev.agaminggod.mineagen.agent.goal.GoalPredicate.OperatorConfirmed) return true;
		if (predicate instanceof dev.agaminggod.mineagen.agent.goal.GoalPredicate.AllOf all) {
			return all.predicates().stream().anyMatch(AgentServerRuntime::containsOperatorConfirmation);
		}
		if (predicate instanceof dev.agaminggod.mineagen.agent.goal.GoalPredicate.AnyOf any) {
			return any.predicates().stream().anyMatch(AgentServerRuntime::containsOperatorConfirmation);
		}
		return false;
	}

	public static synchronized void register() {
		if (registered) {
			return;
		}
		WorldMemory.register();
		// Takeover sessions drive the agent body through Carpet; install the factory before any session can start.
		dev.agaminggod.mineagen.server.pov.CarpetOperatorBodyController.register();
		// Before the world loads, so the intervention audit knows whether this server is creating it.
		ServerLifecycleEvents.SERVER_STARTING.register(dev.agaminggod.mineagen.server.audit.InterventionAuditHook::serverStarting);
		ServerLifecycleEvents.SERVER_STARTED.register(dev.agaminggod.mineagen.server.audit.InterventionAuditHook::serverStarted);
		ServerLifecycleEvents.SERVER_STARTED.register(AgentServerRuntime::start);
		ServerChunkEvents.CHUNK_LOAD.register((level, chunk, newChunk) ->
				((WorldMutationRevisionAccess) level).mineagen$recordWorldMutation(chunk.getPos().getWorldPosition()));
		ServerChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
			((WorldMutationRevisionAccess) level).mineagen$recordWorldMutation(chunk.getPos().getWorldPosition());
			ReadyChunks.demoted(level, chunk.getPos().pack());
		});
		ServerTickEvents.START_SERVER_TICK.register(AgentServerRuntime::startTick);
		ServerTickEvents.END_SERVER_TICK.register(AgentServerRuntime::endTick);
		dev.agaminggod.mineagen.server.perception.EyeFlightObservation.register();
		// Ground-truth danger audit for logs and reports only; it never reaches the model (see Watcher).
		dev.agaminggod.mineagen.server.watch.Watcher.register();
		// Arrows that already hit a body or its shield, so a shield never turns to a bounce (see StruckShots).
		dev.agaminggod.mineagen.server.runtime.reflex.StruckShots.register();
		ServerLifecycleEvents.BEFORE_SAVE.register((server, flush, force) -> {
			MultiplexedServerBridge bridge = bridge(server);
			if (bridge != null) bridge.worldSaving();
		});
		onServerStopping(AgentServerRuntime::stop);
		GoneForGood.register();
		ServerLifecycleEvents.END_DATA_PACK_RELOAD.register((server, resourceManager, success) ->
				ServerObservationCollector.clearTagCache());
		// Whatever hurts a player counts as an active threat until 30 s pass without another hit.
		dev.agaminggod.mineagen.server.perception.AggressionLedger.register();
		dev.agaminggod.mineagen.server.perception.SeenTerrain.register();
		dev.agaminggod.mineagen.server.perception.RouteMemory.register();
		dev.agaminggod.mineagen.server.perception.LastBreath.register();
		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
			// A watcher left parked over an agent by a crash comes home before its body ticks.
			PovSessionRuntime.onPlayerJoin(handler.getPlayer());
			dev.agaminggod.mineagen.server.audit.InterventionAuditHook.playerJoined(server, handler.getPlayer());
			WorldPlayerNames.get(server).remember(handler.getPlayer().getGameProfile().name(), handler.getPlayer().getUUID());
			AgentPlayerNameReservations.joined(server, handler.getPlayer().getUUID());
			if (!(handler.getPlayer() instanceof carpet.patches.EntityPlayerMPFake)) {
				AgentSavedData.get(server).playerJoined(handler.getPlayer().getUUID());
				applyMicrophoneChoice(server, handler.getPlayer());
			}
			MultiplexedServerBridge bridge = bridge(server);
			if (bridge != null) bridge.replayAgentNotices(handler.getPlayer());
		});
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
			PovSessionRuntime.onPlayerDisconnect(handler.getPlayer());
			VoiceConsentRegistry.playerDisconnected(server, handler.getPlayer().getUUID());
		});
		ServerLivingEntityEvents.ALLOW_DEATH.register((entity, source, damageAmount) -> {
			if (!(entity instanceof net.minecraft.server.level.ServerPlayer player)) return true;
			return AgentDeathCapture.allowVanillaDeath(
					AgentDeathCapture.totemWillSave(player, source),
					() -> AgentManager.get(player.level().getServer()).captureDeath(player, source)
			);
		});
		ServerLivingEntityEvents.AFTER_DEATH.register(AgentServerRuntime::recordAttributedKill);
		PovSessionRuntime.registerEvents();
		LoadedKinds.register();
		net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
			if (!(entity instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon dragon)) return;
			var reason = dragon.getRemovalReason();
			if (reason == null || !reason.shouldDestroy()) return;
			var verifier = GOAL_VERIFIERS.get(level.getServer());
			if (verifier == null) return;
			AgentSavedData.get(level.getServer()).finishDragonKill(dragon.getUUID(), level.dimension().identifier().toString(),
					reason == net.minecraft.world.entity.Entity.RemovalReason.KILLED && dragon.dragonDeathTime >= 200 && dragon.getHealth() <= 0)
					.ifPresent(agentId -> {
					verifier.recordKill(agentId, "minecraft:ender_dragon");
					publishVerifiedKill(level.getServer(), agentId, "minecraft:ender_dragon");
				});
		});
		registered = true;
	}

	private static void start(MinecraftServer server) {
		// Every server start names its gameplay switch set, so a log or a room result says which arm it played.
		LOGGER.info("[mineagen] {}", Switches.describe());
		ServerObservationCollector.clearTagCache();
		AgentManager manager = AgentManager.get(server);
		// Files this world's play asks for later are read here, while nobody plays.
		AgentPlayerNameReservations.readPlayers(server);
		dev.agaminggod.mineagen.server.perception.RouteMemory.readBots(server, manager.records().stream().flatMap(record -> java.util.stream.Stream.concat(
				record.entityUuid().stream(),
				java.util.stream.Stream.of(dev.agaminggod.mineagen.agent.AgentIdentity.offlinePlayerUuid(
						dev.agaminggod.mineagen.agent.AgentIdentity.playerName(record.agentId(), record.profile()))))).toList());
		CoordinatorProcessSupervisor supervisor = COORDINATORS.get(server);
		if (supervisor == null) {
			CoordinatorProcessSupervisor candidate = new CoordinatorProcessSupervisor();
			CoordinatorProcessSupervisor previous = COORDINATORS.putIfAbsent(server, candidate);
			if (previous == null) supervisor = candidate;
			else {
				candidate.close();
				supervisor = previous;
			}
		}
		GoalVerificationRuntime goalVerifier = GOAL_VERIFIERS.computeIfAbsent(server, ignored -> new GoalVerificationRuntime(
				manager.registry(),
				agentId -> manager.findAgentPlayer(agentId).map(dev.agaminggod.mineagen.server.runtime.GoalCompletionVerifier::minecraftFacts),
				server::getTickCount,
				System::currentTimeMillis,
				AgentSavedData.get(server).killLedger(),
				AgentSavedData.get(server).survivalProgress(),
				AgentSavedData.get(server).operatorConfirmations(),
				manager::validateGoalForActivation
		));
		try {
			tryStartBridge(server, manager, supervisor);
		} catch (RuntimeException exception) {
			LOGGER.error(
					"Coordinator bridge is unavailable; summoned agents will remain locally controllable but autonomous planning is disabled",
					exception
			);
		}
	}

	private static void tryStartBridge(
			MinecraftServer server,
			AgentManager manager,
			CoordinatorProcessSupervisor supervisor
	) {
		BridgeSlot slot = BRIDGE_SLOTS.computeIfAbsent(server, ignored -> new BridgeSlot(System::currentTimeMillis));
		reconcileBridgeConfiguration(slot, manager, supervisor);
	}

	static void reconcileBridgeConfiguration(
			BridgeSlot slot,
			AgentManager manager,
			CoordinatorProcessSupervisor supervisor
	) {
		java.util.Objects.requireNonNull(slot, "bridge slot must not be null");
		java.util.Objects.requireNonNull(manager, "manager must not be null");
		String preparedSecret = supervisor == null ? null : supervisor.bridgeSecret();
		if (preparedSecret != null) {
			int port = supervisor.bridgePort();
			slot.reconcile(supervisor.bridgeRevision(), () -> {
				GoalVerificationRuntime goalVerifier = goalVerification(manager);
				return goalVerifier == null
						? MultiplexedServerBridge.withPreparedSecret(manager, port, preparedSecret)
						: MultiplexedServerBridge.withPreparedSecret(manager, port, preparedSecret, goalVerifier);
			});
			return;
		}
		if (supervisor != null && supervisor.snapshot().state() == CoordinatorRecoveryState.STOPPED) {
			slot.reconcile(explicitBridgeRevision(), () -> {
				GoalVerificationRuntime goalVerifier = goalVerification(manager);
				return goalVerifier == null
						? new MultiplexedServerBridge(manager)
						: new MultiplexedServerBridge(manager, goalVerifier);
			});
		}
	}

	private static GoalVerificationRuntime goalVerification(AgentManager manager) {
		MinecraftServer server = manager.server();
		return server == null ? null : GOAL_VERIFIERS.get(server);
	}

	private static long explicitBridgeRevision() {
		String configuredPath = System.getProperty("mineagen.bridgeSecretFile");
		if (configuredPath == null || configuredPath.isBlank()) configuredPath = System.getenv("ARENA_AGENT_BRIDGE_SECRET_FILE");
		String port = System.getProperty("mineagen.bridgePort", Integer.toString(MultiplexedServerBridge.DEFAULT_PORT));
		return java.util.Objects.hash(port, explicitSecretFileRevision(configuredPath, Path.of("runtime", "bridge-secret.txt")));
	}

	private static long explicitSecretFileRevision(String configuredPath, Path fallbackPath) {
		return explicitSecretObservation(configuredPath, fallbackPath).revision();
	}

	private record ExplicitSecretObservation(boolean accepted, long revision) { }
	private record CachedExplicitSecretObservation(
			boolean present,
			long size,
			FileTime lastModified,
			long checkedAtNanos,
			ExplicitSecretObservation observation
	) { }

	private static ExplicitSecretObservation explicitSecretObservation(String configuredPath, Path fallbackPath) {
		Path normalized;
		try {
			Path path = configuredPath == null || configuredPath.isBlank()
					? fallbackPath
					: Path.of(configuredPath);
			normalized = path.toAbsolutePath().normalize();
		} catch (RuntimeException unavailable) {
			return new ExplicitSecretObservation(false, java.util.Objects.hash(
					configuredPath == null || configuredPath.isBlank() ? fallbackPath.toString() : configuredPath,
					unavailable.getClass().getName()
			));
		}
		long now = System.nanoTime();
		CachedExplicitSecretObservation previous = EXPLICIT_SECRET_OBSERVATIONS.get(normalized);
		if (previous != null && !previous.present()
				&& now - previous.checkedAtNanos() < MISSING_SECRET_RECHECK_NANOS) return previous.observation();
		BasicFileAttributes attributes;
		try {
			attributes = Files.readAttributes(normalized, BasicFileAttributes.class);
		} catch (NoSuchFileException missing) {
			ExplicitSecretObservation unavailable = unavailableSecretObservation(normalized, missing);
			cacheExplicitSecret(normalized, new CachedExplicitSecretObservation(false, 0L, null, now, unavailable));
			return unavailable;
		} catch (IOException | RuntimeException unavailable) {
			ExplicitSecretObservation observation = unavailableSecretObservation(normalized, unavailable);
			cacheExplicitSecret(normalized, new CachedExplicitSecretObservation(false, 0L, null, now, observation));
			return observation;
		}
		if (previous != null && previous.present() && previous.size() == attributes.size()
				&& previous.lastModified().equals(attributes.lastModifiedTime())
				&& now - previous.checkedAtNanos() < EXPLICIT_SECRET_REHASH_NANOS) return previous.observation();
		try {
			ExplicitSecretObservation accepted = new ExplicitSecretObservation(true, java.util.Objects.hash(
					normalized, attributes.size(), attributes.lastModifiedTime(),
					explicitSecretContentFingerprint(normalized)
			));
			cacheExplicitSecret(normalized, new CachedExplicitSecretObservation(
					true, attributes.size(), attributes.lastModifiedTime(), now, accepted));
			return accepted;
		} catch (IOException | RuntimeException unavailable) {
			ExplicitSecretObservation rejected = new ExplicitSecretObservation(false, java.util.Objects.hash(
					normalized, attributes.size(), attributes.lastModifiedTime(), unavailable.getClass().getName()
			));
			cacheExplicitSecret(normalized, new CachedExplicitSecretObservation(
					true, attributes.size(), attributes.lastModifiedTime(), now, rejected));
			return rejected;
		}
	}

	private static void cacheExplicitSecret(Path path, CachedExplicitSecretObservation observation) {
		EXPLICIT_SECRET_OBSERVATIONS.put(path, observation);
		if (EXPLICIT_SECRET_OBSERVATIONS.size() > 8) {
			EXPLICIT_SECRET_OBSERVATIONS.keySet().stream().filter(candidate -> !candidate.equals(path)).findAny()
					.ifPresent(EXPLICIT_SECRET_OBSERVATIONS::remove);
		}
	}

	private static ExplicitSecretObservation unavailableSecretObservation(Path path, Exception failure) {
		return new ExplicitSecretObservation(false, java.util.Objects.hash(path, failure.getClass().getName()));
	}

	static void clearExplicitSecretCacheForVerification(Path path) {
		EXPLICIT_SECRET_OBSERVATIONS.remove(path.toAbsolutePath().normalize());
	}

	static Object explicitSecretCacheEntryForVerification(Path path) {
		return EXPLICIT_SECRET_OBSERVATIONS.get(path.toAbsolutePath().normalize());
	}

	static void ageExplicitSecretCacheForVerification(Path path, long deltaNanos) {
		Path normalized = path.toAbsolutePath().normalize();
		EXPLICIT_SECRET_OBSERVATIONS.computeIfPresent(normalized, (key, cached) -> new CachedExplicitSecretObservation(
				cached.present(), cached.size(), cached.lastModified(),
				cached.checkedAtNanos() - deltaNanos, cached.observation()
		));
	}

	static String explicitSecretContentFingerprint(Path path) throws IOException {
		String secret = readAcceptedExplicitSecret(path);
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256")
					.digest(secret.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest);
		} catch (NoSuchAlgorithmException unavailable) {
			throw new IllegalStateException("SHA-256 is unavailable", unavailable);
		}
	}

	private static String readAcceptedExplicitSecret(Path path) throws IOException {
		StringBuilder content = new StringBuilder(MAX_EXPLICIT_SECRET_CHARACTERS);
		StringBuilder pendingWhitespace = new StringBuilder(MAX_EXPLICIT_SECRET_CHARACTERS + 1);
		boolean pendingWhitespaceOverflow = false;
		try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
			char[] buffer = new char[256];
			for (int read; (read = reader.read(buffer)) >= 0; ) {
				for (int index = 0; index < read; index++) {
					char character = buffer[index];
					if (content.isEmpty() && character <= ' ') continue;
					if (character <= ' ') {
						if (pendingWhitespace.length() <= MAX_EXPLICIT_SECRET_CHARACTERS) {
							pendingWhitespace.append(character);
						} else {
							pendingWhitespaceOverflow = true;
						}
						continue;
					}
					if (pendingWhitespaceOverflow
							|| content.length() + pendingWhitespace.length() + 1 > MAX_EXPLICIT_SECRET_CHARACTERS) {
						throw new IOException("Bridge secret exceeds the accepted character limit");
					}
					content.append(pendingWhitespace).append(character);
					pendingWhitespace.setLength(0);
				}
			}
		}
		if (content.length() < MIN_EXPLICIT_SECRET_CHARACTERS) {
			throw new IOException("Bridge secret is shorter than the accepted character limit");
		}
		return content.toString();
	}

	static void reconcilePreparedBridge(
			BridgeSlot slot,
			long revision,
			String preparedSecret,
			Function<String, MultiplexedServerBridge> factory
	) {
		java.util.Objects.requireNonNull(slot, "bridge slot must not be null");
		java.util.Objects.requireNonNull(factory, "bridge factory must not be null");
		if (preparedSecret != null) slot.reconcile(revision, () -> factory.apply(preparedSecret));
	}

	private static void startTick(MinecraftServer server) {
		// First, so every body timer this tick (actions, controllers, bridge admissions) reads this tick's game time.
		dev.agaminggod.mineagen.server.runtime.GameClock.serverTick(server.getTickCount());
		if (!ACTIVE_SERVERS.contains(server)) return;
		MultiplexedServerBridge bridge = bridge(server);
		if (bridge != null) bridge.startTick();
		// Operator takeover input lands before input arbitration, so it is applied the tick it arrives.
		PovSessionRuntime.tick(server);
		// Admission renews/releases leases first. Use-only input must then run before player physics;
		// combined use/attack still arbitrates in Carpet's player-tick hook, once per server tick.
		AgentInputRuntime.tick(server);
	}

	/** Called for each tick of vanilla's empty-server pause, which fires no Fabric tick event; server thread only. */
	public static void emptyPauseTick(MinecraftServer server) {
		if (!ACTIVE_SERVERS.contains(server)) return;
		MultiplexedServerBridge bridge = bridge(server);
		if (bridge != null) bridge.emptyPauseTick();
	}

	private static void endTick(MinecraftServer server) {
		// First, so the operator's view of this tick's physics is not held behind the bridge work below.
		PovSessionRuntime.endTick(server);
		AgentManager manager = AgentManager.get(server);
		CoordinatorProcessSupervisor supervisor = COORDINATORS.get(server);
		MultiplexedServerBridge bridge = bridge(server);
		if (supervisor != null) {
			tryStartBridge(server, manager, supervisor);
			bridge = bridge(server);
			CoordinatorStatusSnapshot status = CoordinatorStatusStore.latest(server).orElse(null);
			boolean coordinatorStatusFresh = bridge != null && bridge.authenticated()
					&& coordinatorStatusFresh(status, System.currentTimeMillis());
			boolean coordinatorReady = coordinatorStatusFresh && status.reconciled();
			supervisor.tickWithBridgeListener(
					bridge != null && bridge.authenticated(),
					bridge == null ? null : bridge.authenticatedLaunchId(),
					bridge == null ? 0L : bridge.authenticatedSessionGeneration(),
					coordinatorReady,
					coordinatorStatusFresh,
					bridge != null
			);
			// A stopped/manual supervisor cannot publish new prepared paths in its tick.
			// Its explicit secret was read above and is observed again next server tick.
			if (supervisor.snapshot().state() != CoordinatorRecoveryState.STOPPED) {
				tryStartBridge(server, manager, supervisor);
				bridge = bridge(server);
			}
			reconcileVoice(server, supervisor);
		}
		MultiplexedServerBridge activeBridge = bridge;
		ACTIVE_SERVERS.add(server);
		manager.reconcileDeaths();
		AgentChatReporter.tick(manager);
		manager.maintainChunkTickets();
		VoiceSubsystemRuntime.tick(server);
		followSpeechReceiver(server);
		if (server.getTickCount() % 20 == 0) {
			tellMicrophoneIsOff(server);
			manager.tellAboutWaitingDead();
		}
		maintainPlanningProgress(manager);
		if (activeBridge != null) activeBridge.endTick();
		verifyGoals(server, manager);
	}

	/** Who gets players' voices on this server, as far as its coordinator's settings say. */
	static SpeechReceiver speechReceiver(MinecraftServer server) {
		CoordinatorProcessSupervisor supervisor = COORDINATORS.get(server);
		return supervisor == null ? SpeechReceiver.UNKNOWN : supervisor.speechReceiver();
	}

	private static void applyMicrophoneChoice(MinecraftServer server, ServerPlayer player) {
		VoiceConsentRegistry.apply(server, player.getUUID(), VoiceConsentChoices.get(server).of(player.getUUID(), speechReceiver(server)));
	}

	/** A yes counts for the receiver it was given for, so a new receiver turns microphones off. Every tick, to be ahead of the new one starting. */
	private static void followSpeechReceiver(MinecraftServer server) {
		SpeechReceiver receiver = speechReceiver(server);
		if (APPLIED_RECEIVERS.put(server, receiver) == receiver) return;
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (!(player instanceof carpet.patches.EntityPlayerMPFake)) applyMicrophoneChoice(server, player);
		}
	}

	/** Waits for voice chat to connect, which is after the join. A player without voice chat is told nothing. */
	private static void tellMicrophoneIsOff(MinecraftServer server) {
		for (UUID playerId : VoiceConsentRegistry.takeUntold(server, id -> VoiceSubsystemRuntime.canReceive(server, id))) {
			ServerPlayer player = server.getPlayerList().getPlayer(playerId);
			if (player == null) continue;
			// Told that it is off, so it stays off: an older yes must not come back with its receiver.
			VoiceConsentChoices.get(server).forget(playerId);
			player.sendSystemMessage(net.minecraft.network.chat.Component.literal(AgentCommands.MICROPHONE_OFF_NOTICE));
		}
	}

	private static void maintainPlanningProgress(AgentManager manager) {
		long now = System.currentTimeMillis();
		Map<String, Long> lastUpdates = PLANNING_UPDATES.computeIfAbsent(manager.server(), ignored -> new HashMap<>());
		java.util.Set<String> planning = new java.util.HashSet<>();
		for (var record : manager.records()) {
			if (record.state() != AgentLifecycleState.PLANNING) continue;
			String agentId = record.agentId().toString();
			planning.add(agentId);
			long last = lastUpdates.getOrDefault(agentId, record.updatedAtEpochMs());
			if (now - last >= PLANNING_UPDATE_INTERVAL_MS) {
				AgentChatReporter.stillPlanning(manager, record);
				lastUpdates.put(agentId, now);
			}
		}
		lastUpdates.keySet().retainAll(planning);
	}

	public static boolean hasPendingReceipts(MinecraftServer server, AgentId agentId) {
		MultiplexedServerBridge bridge = bridge(server);
		if (bridge == null) throw new AgentDomainException("AUTOMATION_UNAVAILABLE", automationStatus(server));
		return bridge.hasPendingReceipts(agentId);
	}

	public static boolean automationAvailable(MinecraftServer server) {
		MultiplexedServerBridge bridge = bridge(server);
		return bridge != null && bridge.authenticated();
	}

	public static String automationStatus(MinecraftServer server) {
		CoordinatorProcessSupervisor supervisor = COORDINATORS.get(server);
		if (supervisor != null && supervisor.failureCode() != null) {
			return CoordinatorProcessSupervisor.SETTINGS_INVALID.equals(supervisor.failureCode())
					? settingsMistakeStatus(supervisor.failureMessage()) : startupFailureStatus(supervisor.failureCode());
		}
		MultiplexedServerBridge bridge = bridge(server);
		if (bridge != null && bridge.authenticated()) return "Automation ready";
		if (bridge == null && portTaken(server)) {
			return "Automation is offline. " + PORT_TAKEN + "Set another bridge.port in mineagen-runtime/runtime/dynamic-agents.json.";
		}
		return waitingStatus(supervisor == null ? null : supervisor.snapshot().state(),
				supervisor != null && supervisor.bridgeSecret() != null, bridge != null);
	}

	static final String PORT_TAKEN = "Another program or server has Mineagen's port. ";
	static final String SETTINGS_MISTAKE = "Settings mistake: ";
	private static final String SETTINGS_FILE = ". File: mineagen-runtime/runtime/dynamic-agents.json";

	private static boolean portTaken(MinecraftServer server) {
		BridgeSlot slot = BRIDGE_SLOTS.get(server);
		return slot != null && "BRIDGE_BIND_FAILED".equals(slot.retry().failureCode());
	}

	/** What is wrong and where, cut to the 160 characters the control snapshot takes. */
	static String settingsMistakeStatus(String reason) {
		String start = "Automation is offline. " + SETTINGS_MISTAKE;
		int room = 160 - start.length() - SETTINGS_FILE.length();
		String what = reason == null || reason.isBlank() ? "see " + CoordinatorProcessSupervisor.COORDINATOR_ERROR_LOG : reason;
		return start + (what.length() <= room ? what : what.substring(0, room - 3) + "...") + SETTINGS_FILE;
	}

	/** The most agents this server's owner allows; never above the game's own limit. */
	public static int agentLimit(MinecraftServer server) {
		CoordinatorProcessSupervisor supervisor = COORDINATORS.get(server);
		return supervisor == null ? dev.agaminggod.mineagen.agent.AgentConstants.DEFAULT_AGENT_LIMIT : supervisor.agentLimit();
	}

	/** The status with no recorded failure and no authenticated coordinator: still starting, or something that needs the player. */
	static String waitingStatus(CoordinatorRecoveryState state, boolean runtimePrepared, boolean bridgeListening) {
		boolean ownsCoordinator = state != null && state != CoordinatorRecoveryState.STOPPED;
		// The bridge opens only once the runtime is prepared. A prepared runtime without a bridge means its port could not open.
		if (ownsCoordinator && (bridgeListening || !runtimePrepared)) return AgentControlSnapshot.STATUS_CONNECTING;
		if (bridgeListening) {
			return "Automation is offline. Minecraft is set not to start the coordinator, and none is connected.";
		}
		return "Automation is offline. Restart Minecraft after checking the bridge setup.";
	}

	private static String startupFailureStatus(String code) {
		if ("NODE_RUNTIME_VERSION_UNSUPPORTED".equals(code)) {
			return "Automation is offline: this computer's Node.js is older than 22. Install Node.js 22+ or set -Dmineagen.nodePath to a newer one, then restart Minecraft.";
		}
		if ("NODE_RUNTIME_EXPLICIT_INVALID".equals(code)) {
			return "Automation is offline: -Dmineagen.nodePath does not lead to a working Node.js 22+. Correct its full path, then restart Minecraft.";
		}
		if (code.startsWith("NODE_RUNTIME")) {
			// The control snapshot rejects a status over 160 characters, which leaves the control center stuck on "Syncing".
			return "Automation is offline: Node.js 22+ not found. Put it in mineagen-runtime/runtime/toolchains/node or set -Dmineagen.nodePath, then restart Minecraft.";
		}
		if ("BRIDGE_SECRET_PATH_CONFLICT".equals(code)) {
			return "Automation is offline. Bridge and voice secret paths must point to the prepared runtime secret.";
		}
		if ("COORDINATOR_RESTART_EXHAUSTED".equals(code)) {
			return "Automation is offline. Coordinator stopped repeatedly; retrying every "
					+ CoordinatorLaunchPolicy.EXHAUSTED_RETRY_MS / 60_000L
					+ " minutes. Check the coordinator error log and runtime/config, or restart Minecraft.";
		}
		return "Automation is offline. Restart Minecraft after checking the coordinator setup.";
	}

	/** Exactly what the coordinator discovered on this machine; empty until it reports. */
	public static List<AgentControlModelOption> modelCatalog(MinecraftServer server) {
		MultiplexedServerBridge bridge = bridge(server);
		return bridge == null ? List.of() : bridge.catalogModels();
	}

	/**
	 * The coordinator's own rows, not the shared catalog's: a single-player host's client puts what its player may see there.
	 */
	static List<dev.agaminggod.mineagen.control.AgentControlProvider> providerRows(MinecraftServer server) {
		MultiplexedServerBridge bridge = bridge(server);
		return bridge == null ? List.of() : bridge.catalogProviders().stream()
				.filter(row -> dev.agaminggod.mineagen.agent.AgentValidators.providerEnabled(row.id())).toList();
	}

	public static void reloadProviderCredentials(MinecraftServer server) {
		CoordinatorProcessSupervisor supervisor = COORDINATORS.get(server);
		if (supervisor != null) supervisor.requestCredentialReload();
		else requestProviderRescan(server);
	}

	public static void requestProviderRescan(MinecraftServer server) {
		MultiplexedServerBridge bridge = bridge(server);
		if (bridge != null) bridge.requestProviderRescan();
	}

	public static void requireAutomation(MinecraftServer server) {
		if (!automationAvailable(server)) {
			throw new AgentDomainException("AUTOMATION_UNAVAILABLE", automationStatus(server));
		}
	}

	private static void verifyGoals(MinecraftServer server, AgentManager manager) {
		GoalVerificationRuntime goalVerifier = GOAL_VERIFIERS.get(server);
		if (goalVerifier == null) return;
		for (var transition : goalVerifier.tick()) {
			transition.after().currentGoal().flatMap(dev.agaminggod.mineagen.agent.AgentGoal::evidence)
					.ifPresent(evidence -> reportProactiveGoalVerification(manager, transition.after(), evidence));
		}
	}

	public static GoalSubmission submitGoal(
			MinecraftServer server,
			String selector,
			String prompt,
			ServerLevel sourceLevel,
			Optional<UUID> requestingPlayerId,
			GoalSubmission.Operation operation
	) {
		requireAutomation(server);
		MultiplexedServerBridge bridge = bridge(server);
		if (bridge == null) throw new AgentDomainException("AUTOMATION_UNAVAILABLE", automationStatus(server));
		return bridge.submitGoal(selector, prompt, sourceLevel, requestingPlayerId, operation);
	}

	public static DeliveryReceipt sendDirectMessage(
			MinecraftServer server,
			ServerPlayer source,
			AgentId recipientAgentId,
			String text
	) {
		requireAutomation(server);
		MultiplexedServerBridge bridge = bridge(server);
		if (bridge == null) throw new AgentDomainException("AUTOMATION_UNAVAILABLE", automationStatus(server));
		return bridge.sendPlayerDirectMessage(source, recipientAgentId, text);
	}

	public static DeliveryReceipt sendTakeoverReport(MinecraftServer server,
			dev.agaminggod.mineagen.server.pov.PovReportOutbox.Report report) {
		requireAutomation(server);
		MultiplexedServerBridge bridge = bridge(server);
		if (bridge == null) throw new AgentDomainException("AUTOMATION_UNAVAILABLE", automationStatus(server));
		return bridge.sendTakeoverReport(report);
	}

	public static DeliveryReceipt sendNativeDirectMessage(
			MinecraftServer server,
			ServerPlayer source,
			AgentId recipientAgentId,
			String text
	) {
		requireAutomation(server);
		MultiplexedServerBridge bridge = bridge(server);
		if (bridge == null) throw new AgentDomainException("AUTOMATION_UNAVAILABLE", automationStatus(server));
		return bridge.sendNativePlayerDirectMessage(source, recipientAgentId, text);
	}

	public static DeliveryReceipt deliverHumanSpeech(
			MinecraftServer server,
			UUID sourcePlayerId,
			String transcript,
			boolean whispering
	) {
		return captureHumanSpeechAudience(server, sourcePlayerId, whispering)
				.map(audience -> deliverHumanSpeech(server, audience, transcript))
				.orElseGet(() -> new DeliveryReceipt(List.of(), List.of()));
	}

	public static Optional<ServerAgentConversationRouter.ProximitySpeechAudience> captureHumanSpeechAudience(
			MinecraftServer server,
			UUID sourcePlayerId,
			boolean whispering
	) {
		if (!VoiceConsentRegistry.granted(server, sourcePlayerId)) {
			return Optional.empty();
		}
		MultiplexedServerBridge bridge = bridge(server);
		if (bridge == null || !bridge.authenticated()) return Optional.empty();
		ServerPlayer source = server.getPlayerList().getPlayer(sourcePlayerId);
		if (source == null) return Optional.empty();
		for (var record : AgentManager.get(server).records()) {
			if (record.entityUuid().filter(sourcePlayerId::equals).isPresent()) {
				return Optional.empty();
			}
		}
		try {
			return Optional.of(bridge.capturePlayerProximitySpeechAudience(source, whispering));
		} catch (AgentDomainException exception) {
			if (exception.code().equals("COORDINATOR_DISCONNECTED")) return Optional.empty();
			throw exception;
		}
	}

	public static DeliveryReceipt deliverHumanSpeech(
			MinecraftServer server,
			ServerAgentConversationRouter.ProximitySpeechAudience audience,
			String transcript
	) {
		if (!VoiceConsentRegistry.granted(server, audience.sourcePlayerId())) {
			return new DeliveryReceipt(List.of(), List.of());
		}
		MultiplexedServerBridge bridge = bridge(server);
		if (bridge == null || !bridge.authenticated()) return new DeliveryReceipt(List.of(), List.of());
		try {
			return bridge.sendPlayerProximitySpeech(audience, transcript);
		} catch (AgentDomainException exception) {
			if (exception.code().equals("COORDINATOR_DISCONNECTED")) {
				return new DeliveryReceipt(List.of(), List.of());
			}
			throw exception;
		}
	}

	private static void reportProactiveGoalVerification(
			AgentManager manager,
			dev.agaminggod.mineagen.agent.AgentRecord record,
			dev.agaminggod.mineagen.agent.goal.GoalEvidence evidence
	) {
		GoalVerificationDedupe dedupe = GoalVerificationDedupe.forServer(manager.server());
		if (!dedupe.goalVerificationChanged(record.agentId(), record.goalRevision(), true, evidence.facts())) return;
		AgentChatReporter.goalVerified(manager, record, evidence.facts());
	}

	private static void recordAttributedKill(net.minecraft.world.entity.LivingEntity entity, net.minecraft.world.damagesource.DamageSource source) {
		ServerPlayer responsible = dev.agaminggod.mineagen.server.runtime.BlockUseAttribution.responsible(source);
		if (responsible == null || responsible.level() != entity.level()) return;
		MinecraftServer server = responsible.level().getServer();
		GoalVerificationRuntime runtime = GOAL_VERIFIERS.get(server);
		if (runtime == null) return;
		for (var record : AgentManager.get(server).records()) {
			if (record.entityUuid().filter(responsible.getUUID()::equals).isEmpty()) continue;
			if (entity instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon dragon) {
				record.currentGoal().ifPresent(goal -> AgentSavedData.get(server).stageDragonKill(new AgentSavedData.PendingDragonKill(
						dragon.getUUID(), dragon.level().dimension().identifier().toString(), record.agentId(), goal.goalId())));
				return;
			}
			String type = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
			runtime.recordKill(record.agentId(), type);
			// The position goes on the wire only for a kill the body saw.
			net.minecraft.core.BlockPos seenAt = dev.agaminggod.mineagen.server.perception.KillSighting.seenAt(responsible, entity);
			publishVerifiedKill(server, record.agentId(), type,
					dev.agaminggod.mineagen.server.perception.KillSighting.enabled() ? seenAt : null);
			return;
		}
	}

	/** Ends what is still running. What the mod remembers about the world is forgotten once it is saved ({@link WorldMemory}). */
	private static void stop(MinecraftServer server) {
		dev.agaminggod.mineagen.server.runtime.GameClock.serverStopped();
		PLANNING_UPDATES.remove(server);
		GOAL_VERIFIERS.remove(server);
		VOICE_GATES.remove(server);
		APPLIED_RECEIVERS.remove(server);
		ACTIVE_SERVERS.remove(server);
		CoordinatorProcessSupervisor supervisor = COORDINATORS.remove(server);
		BridgeSlot bridgeSlot = BRIDGE_SLOTS.remove(server);
		runStopSteps(
				// Ends POV sessions while the manager can still resume taken-over agents.
				() -> PovSessionRuntime.release(server),
				() -> VoiceSubsystemRuntime.close(server),
				() -> VoiceConsentRegistry.clear(server),
				() -> AgentManager.release(server),
				() -> { if (bridgeSlot != null) bridgeSlot.close(); },
				() -> { if (supervisor != null) supervisor.close(); }
		);
	}

	/** Minecraft saves players and the world after this event. An exception escaping any listener skips that save. */
	public static void onServerStopping(ServerLifecycleEvents.ServerStopping listener) {
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> runStopSteps(() -> listener.onServerStopping(server)));
	}

	/** Give every pending cleanup its turn, even if an earlier one failed. */
	public static void runStopSteps(Runnable... steps) {
		for (Runnable step : steps) {
			try {
				step.run();
			} catch (Throwable failure) {
				LOGGER.error("Mineagen shutdown step failed. Continuing so Minecraft can save the world.", failure);
			}
		}
	}

	/** Keeps voice fenced unless the effective secret and configuration are prepared. */
	private static void reconcileVoice(MinecraftServer server, CoordinatorProcessSupervisor supervisor) {
		if (supervisor == null) return;
		VoiceConfigurationSnapshot configuration = voiceConfigurationSnapshot(supervisor);
		boolean prepared = configuration.prepared();
		VoiceInitializationGate gate = VOICE_GATES.get(server);
		if (gate == null) {
			if (!prepared) return;
			gate = VOICE_GATES.computeIfAbsent(server, ignored ->
					new VoiceInitializationGate(
							() -> VoiceSubsystemRuntime.start(server),
							() -> VoiceSubsystemRuntime.close(server)
					)
			);
		}
		try {
			gate.reconcile(prepared, configuration.revision());
		} catch (RuntimeException failure) {
			LOGGER.warn("Voice subsystem reconciliation will retry after coordinator paths are prepared", failure);
		}
	}

	static boolean coordinatorStatusReady(CoordinatorStatusSnapshot status, long nowEpochMs) {
		return coordinatorStatusFresh(status, nowEpochMs) && status.reconciled();
	}

	static boolean coordinatorStatusFresh(CoordinatorStatusSnapshot status, long nowEpochMs) {
		return status != null && status.fresh(nowEpochMs, COORDINATOR_STATUS_MAXIMUM_AGE_MS);
	}

	static boolean voiceConfigurationPrepared(CoordinatorProcessSupervisor supervisor) {
		return voiceConfigurationSnapshot(supervisor).prepared();
	}

	static long voiceConfigurationRevision(CoordinatorProcessSupervisor supervisor) {
		return voiceConfigurationSnapshot(supervisor).revision();
	}

	static record VoiceConfigurationSnapshot(boolean prepared, long revision) { }

	/** Reuses the content fingerprint until the secret file's size or modification time changes, or the rehash interval passes. */
	static VoiceConfigurationSnapshot voiceConfigurationSnapshot(CoordinatorProcessSupervisor supervisor) {
		if (supervisor == null) return new VoiceConfigurationSnapshot(false, 0L);
		ExplicitSecretObservation explicit = supervisor.snapshot().state() == CoordinatorRecoveryState.STOPPED
				? explicitSecretObservation(configuredVoiceSecretFile(), Path.of("runtime", "voice-secret.txt"))
				: new ExplicitSecretObservation(false, 0L);
		boolean prepared = supervisor.configured() || (!configuredVoiceSecretFile().isBlank() && explicit.accepted());
		long revision = java.util.Objects.hash(
				supervisor.voiceConfigurationRevision(), supervisor.sharedSecretRevision(), supervisor.secretPath(),
				configuredVoiceSecretFile(), explicit.revision(), System.getProperty("mineagen.voiceUrl"),
				System.getProperty("mineagen.voiceRequestTimeoutMs")
		);
		return new VoiceConfigurationSnapshot(prepared, revision);
	}

	private static String configuredVoiceSecretFile() {
		return System.getProperty("mineagen.voiceSecretFile", "runtime/voice-secret.txt");
	}

	/** Small lifecycle seam that keeps unprepared startup from permanently selecting NoVoice. */
	static final class VoiceInitializationGate {
		private static final long UNINITIALIZED = Long.MIN_VALUE;
		private final Runnable starter;
		private final Runnable closer;
		private long activeRevision = UNINITIALIZED;

		VoiceInitializationGate(Runnable starter, Runnable closer) {
			this.starter = java.util.Objects.requireNonNull(starter, "voice starter must not be null");
			this.closer = java.util.Objects.requireNonNull(closer, "voice closer must not be null");
		}

		synchronized boolean reconcile(boolean prepared, long desiredRevision) {
			if (!prepared) {
				if (activeRevision == UNINITIALIZED) return false;
				activeRevision = UNINITIALIZED;
				closer.run();
				return true;
			}
			if (activeRevision == desiredRevision) return false;
			if (activeRevision != UNINITIALIZED) {
				activeRevision = UNINITIALIZED;
				closer.run();
			}
			starter.run();
			activeRevision = desiredRevision;
			return true;
		}
	}

	public static void advancementGranted(ServerPlayer player, String advancementId) {
		MinecraftServer server = player.level().getServer();
		MultiplexedServerBridge active = bridge(server);
		if (active == null) return;
		for (var record : AgentManager.get(server).records()) {
			if (record.entityUuid().filter(player.getUUID()::equals).isPresent()) {
				active.publishProgressReceipt(record.agentId(), "advancement_granted", "advancementId", advancementId);
				return;
			}
		}
	}

	private static void publishVerifiedKill(MinecraftServer server, dev.agaminggod.mineagen.agent.AgentId id, String entityType) {
		publishVerifiedKill(server, id, entityType, null);
	}

	/** {@code at} is the block the body saw the mob die on, or null (unseen, the dragon, or the position switched off). */
	private static void publishVerifiedKill(MinecraftServer server, dev.agaminggod.mineagen.agent.AgentId id, String entityType,
			net.minecraft.core.BlockPos at) {
		MultiplexedServerBridge active = bridge(server);
		if (active != null) active.publishKill(id, entityType, at);
	}

	public static boolean requestTaskView(MinecraftServer server, dev.agaminggod.mineagen.agent.AgentId agentId) {
		MultiplexedServerBridge active = bridge(server);
		return active != null && active.requestTaskView(agentId);
	}

	/** The coordinator's latest step line for the agent (planning_state.stepStatus). */
	static String stepStatus(MinecraftServer server, dev.agaminggod.mineagen.agent.AgentId agentId) {
		MultiplexedServerBridge bridge = bridge(server);
		return bridge == null ? null : bridge.stepStatus(agentId);
	}

	/** True while the coordinator says the agent waits for its finished goal to be confirmed (planning_state.waiting). */
	static boolean awaitingConfirmation(MinecraftServer server, dev.agaminggod.mineagen.agent.AgentId agentId) {
		MultiplexedServerBridge bridge = bridge(server);
		return bridge != null && MultiplexedServerBridge.WAITING_OPERATOR_CONFIRMATION.equals(bridge.waiting(agentId));
	}

	private static MultiplexedServerBridge bridge(MinecraftServer server) {
		BridgeSlot slot = BRIDGE_SLOTS.get(server);
		return slot == null ? null : slot.bridge();
	}

	static final class BridgeSlot implements AutoCloseable {
		private final BridgeRetry retry;
		private MultiplexedServerBridge bridge;
		private long activeRevision = Long.MIN_VALUE;
		private long attemptedRevision = Long.MIN_VALUE;
		private boolean closed;

		BridgeSlot(LongSupplier clock) {
			retry = new BridgeRetry(clock);
		}

		synchronized void reconcile(long desiredRevision, Supplier<MultiplexedServerBridge> factory) {
			java.util.Objects.requireNonNull(factory, "bridge factory must not be null");
			if (closed || bridge != null && activeRevision == desiredRevision) return;
			if (bridge != null) {
				bridge.closeAndDrainDisconnect();
				bridge = null;
				activeRevision = Long.MIN_VALUE;
			}
			if (attemptedRevision == desiredRevision && !retry.canAttempt()) return;
			attemptedRevision = desiredRevision;
			MultiplexedServerBridge candidate = null;
			try {
				candidate = java.util.Objects.requireNonNull(factory.get(), "bridge factory returned no bridge");
				candidate.start();
				bridge = candidate;
				activeRevision = desiredRevision;
				retry.recordSuccess();
			} catch (RuntimeException exception) {
				if (candidate != null) candidate.close();
				String code = exception instanceof BridgeProtocolException protocol
						? protocol.code()
						: "JAVA_BRIDGE_START_FAILED";
				if (!code.equals(retry.failureCode())) {
					LOGGER.error("Mineagen's link between the game and its AI did not open [{}]: {}. No agent can think until it does; Mineagen keeps trying.{}",
							code, exception.getMessage(), "BRIDGE_BIND_FAILED".equals(code)
									? " Another program or a second server on this computer has that port: give this one its own bridge.port and voice.port"
											+ " in mineagen-runtime/runtime/dynamic-agents.json." : "");
				}
				retry.recordFailure(code, exception.getMessage());
			}
		}

		synchronized MultiplexedServerBridge bridge() {
			return bridge;
		}

		BridgeRetry retry() {
			return retry;
		}

		@Override
		public synchronized void close() {
			if (closed) return;
			closed = true;
			if (bridge != null) bridge.close();
			bridge = null;
		}
	}

	static final class BridgeRetry {
		private final LongSupplier clock;
		// A loopback bind attempt is cheap, so the Java bridge keeps the capped delays without the coordinator's restart budget.
		private int failures;
		private long nextRetryEpochMs;
		private String failureCode;
		private String failureMessage;

		BridgeRetry(LongSupplier clock) {
			this.clock = java.util.Objects.requireNonNull(clock, "clock must not be null");
		}

		synchronized boolean canAttempt() {
			return clock.getAsLong() >= nextRetryEpochMs;
		}

		synchronized void recordSuccess() {
			failures = 0;
			nextRetryEpochMs = 0L;
			failureCode = null;
			failureMessage = null;
		}

		synchronized void recordFailure(String code, String message) {
			if (failures < Integer.MAX_VALUE) failures++;
			nextRetryEpochMs = clock.getAsLong() + CoordinatorLaunchPolicy.restartDelayMs(failures);
			failureCode = code == null || code.isBlank() ? "JAVA_BRIDGE_START_FAILED" : code;
			failureMessage = message;
		}

		synchronized String failureCode() { return failureCode; }
		synchronized String failureMessage() { return failureMessage; }
		synchronized long nextRetryEpochMs() { return nextRetryEpochMs; }
	}
}
