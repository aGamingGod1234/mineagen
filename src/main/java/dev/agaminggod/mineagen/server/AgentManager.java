package dev.agaminggod.mineagen.server;

import dev.agaminggod.mineagen.compat.McCompat;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentDeathSnapshot;
import dev.agaminggod.mineagen.agent.AgentGameMode;
import dev.agaminggod.mineagen.agent.AgentEntityLocation;
import dev.agaminggod.mineagen.agent.AgentEntityRecoveryTarget;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentIdentity;
import dev.agaminggod.mineagen.agent.AgentProfile;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.agent.AgentRegistry;
import dev.agaminggod.mineagen.agent.AgentTransition;
import dev.agaminggod.mineagen.agent.goal.GoalPredicate;
import dev.agaminggod.mineagen.agent.goal.GoalSpec;
import dev.agaminggod.mineagen.server.goal.PendingGoalDraft;
import dev.agaminggod.mineagen.server.goal.GoalDraftChoice;
import dev.agaminggod.mineagen.server.goal.GoalDraftResolution;
import dev.agaminggod.mineagen.server.goal.GoalCompilation;
import dev.agaminggod.mineagen.server.goal.GoalCompiler;
import dev.agaminggod.mineagen.server.goal.GoalInventoryCapacity;
import dev.agaminggod.mineagen.server.goal.GoalPredicateWorldValidator;
import dev.agaminggod.mineagen.server.goal.GoalSpecRequestSink;
import dev.agaminggod.mineagen.server.goal.GoalSubmission;
import dev.agaminggod.mineagen.server.goal.GoalSubmissionFlow;
import dev.agaminggod.mineagen.server.goal.DraftIntent;
import dev.agaminggod.mineagen.agent.AgentEntity;
import dev.agaminggod.mineagen.server.conversation.ConversationEvent;
import dev.agaminggod.mineagen.server.conversation.ModelTaskAdoption;
import dev.agaminggod.mineagen.server.conversation.PendingConversationWake;
import dev.agaminggod.mineagen.server.pov.AgentControlReservations;
import dev.agaminggod.mineagen.server.pov.PovSessionRuntime;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import dev.agaminggod.mineagen.compat.McEntityTypes;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.waypoints.WaypointStyleAsset;
import net.minecraft.world.waypoints.WaypointStyleAssets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AgentManager {
	private static final Logger LOGGER = LoggerFactory.getLogger(AgentManager.class);
	private static final Map<MinecraftServer, AgentManager> INSTANCES = WorldMemory.perWorld(new WeakHashMap<>());
	private static final int AGENT_TICKET_RADIUS = 2;
	/** A search looks this many chunks round the one the bot was in; within the ticket's radius, so the ticket loads them all. */
	private static final int RECOVERY_CHUNK_RADIUS = 1;
	private static final long PLAYER_SPAWN_TIMEOUT_MS = 10_000L;
	private static final int MAX_PLAYER_NAME_ALLOCATION_ATTEMPTS = 64;
	private static final long VANILLA_DEATH_REMOVAL_GRACE_MS = 1_000L;
	private static final long RECOVERY_RETRY_DELAY_MS = 30_000L;
	private static final long CANCELLED_SPAWN_RETENTION_MS = 120_000L;
	private static final long LOCATION_PERSIST_INTERVAL_MS = 1_000L;
	private static final long IDENTITY_RECONCILIATION_INTERVAL_MS = 1_000L;
	private static final String LEGACY_HIDDEN_AGENT_TEAM = "arenaagents_hidden";
	private static final TicketType AGENT_TICKET_TYPE = new TicketType(
			TicketType.NO_TIMEOUT,
			TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE
	);

	private final MinecraftServer server;
	private final AgentSavedData savedData;
	private final GoalCompiler goalCompiler = new GoalCompiler();
	// Lazily created: verification fixtures allocate managers without running field initializers.
	private ModelTaskAdoption.SpokenRequests spokenRequests;
	private ModelTaskAdoption.Requesters modelTaskRequesters;
	private final Map<AgentId, AgentChunkTicket> chunkTickets = new LinkedHashMap<>();
	private final Map<AgentChunkTicket, Integer> chunkTicketReferences = new LinkedHashMap<>();
	private final Map<AgentId, Long> pendingPlayerSpawns = new LinkedHashMap<>();
	private final Map<AgentId, VanillaRespawnAttempt> pendingVerifiedRespawns = new LinkedHashMap<>();
	private final Map<AgentId, Long> lastLocationPersistenceEpochMs = new LinkedHashMap<>();
	private Map<AgentId, Long> legacyBodyLookupAtEpochMs = new LinkedHashMap<>();
	private Map<AgentId, WorldIdentityApplication> worldIdentityApplications = new LinkedHashMap<>();
	private Map<AgentId, OfflineAgentPlayers.LegacyBodyMigration> pendingLegacyMigrations = new LinkedHashMap<>();
	private Set<AgentId> pendingLegacyCanonicalRemovals = new LinkedHashSet<>();
	private Map<AgentId, ServerPlayer> retainedDeadPlayers = new LinkedHashMap<>();
	/** The ground kept loaded for a bot on its way back into the world, until its body stands there. Created lazily. */
	private Map<AgentId, Set<AgentChunkTicket>> recoveryGround;
	private final Set<AgentId> pendingAgentRegistrations = ConcurrentHashMap.newKeySet();
	// Items each body carried at its last death, so "get my gear back" can name them. Memory only; created lazily.
	private Map<AgentId, List<String>> itemsAtLastDeath;
	private final Set<AgentId> pendingEntityRecoveries = new LinkedHashSet<>();
	private final PendingSpawnCancellationLedger cancelledPlayerSpawns =
			new PendingSpawnCancellationLedger(CANCELLED_SPAWN_RETENTION_MS);
	private final Set<AgentId> seenPlayers = new LinkedHashSet<>();
	private final AtomicBoolean releaseStarted = new AtomicBoolean();
	private AgentRuntimeHooks runtimeHooks = AgentRuntimeHooks.NO_OP;

	private AgentManager(MinecraftServer server) {
		this.server = Objects.requireNonNull(server, "server must not be null");
		this.savedData = AgentSavedData.get(server);
		this.savedData.setRuntimeHooks(new ForwardingRuntimeHooks());
		prunePersistentMembership();
	}

	public static synchronized AgentManager get(MinecraftServer server) {
		return INSTANCES.computeIfAbsent(
				Objects.requireNonNull(server, "server must not be null"),
				AgentManager::new
		);
	}

	/** A name read must not initialize a manager while players are joining or leaving. */
	public static synchronized Optional<String> playerDisplayName(ServerPlayer player) {
		AgentManager manager = INSTANCES.get(player.level().getServer());
		if (manager == null) return Optional.empty();
		return manager.records().stream()
				.filter(record -> OfflineAgentPlayers.isManagedFakePlayer(player, record.agentId(), record.profile()))
				.map(record -> AgentIdentity.displayNameTag(record.profile())).findFirst();
	}

	public static synchronized void release(MinecraftServer server) {
		AgentManager manager = INSTANCES.remove(server);
		if (manager != null) manager.releaseOwnedState();
	}

	private synchronized Map<AgentId, List<String>> itemsAtLastDeath() {
		if (itemsAtLastDeath == null) itemsAtLastDeath = new ConcurrentHashMap<>();
		return itemsAtLastDeath;
	}

	private synchronized Map<AgentId, ServerPlayer> retainedDeadPlayers() {
		if (retainedDeadPlayers == null) retainedDeadPlayers = new LinkedHashMap<>();
		return retainedDeadPlayers;
	}

	private synchronized Map<AgentId, OfflineAgentPlayers.LegacyBodyMigration> pendingLegacyMigrations() {
		if (pendingLegacyMigrations == null) pendingLegacyMigrations = new LinkedHashMap<>();
		return pendingLegacyMigrations;
	}

	private synchronized Map<AgentId, Long> legacyBodyLookupAtEpochMs() {
		if (legacyBodyLookupAtEpochMs == null) legacyBodyLookupAtEpochMs = new LinkedHashMap<>();
		return legacyBodyLookupAtEpochMs;
	}

	private synchronized Map<AgentId, Set<AgentChunkTicket>> recoveryGround() {
		if (recoveryGround == null) recoveryGround = new LinkedHashMap<>();
		return recoveryGround;
	}

	private synchronized Map<AgentId, WorldIdentityApplication> worldIdentityApplications() {
		if (worldIdentityApplications == null) worldIdentityApplications = new LinkedHashMap<>();
		return worldIdentityApplications;
	}

	private synchronized Set<AgentId> pendingLegacyCanonicalRemovals() {
		if (pendingLegacyCanonicalRemovals == null) pendingLegacyCanonicalRemovals = new LinkedHashSet<>();
		return pendingLegacyCanonicalRemovals;
	}

	private void releaseOwnedState() {
		releaseOnce(
			releaseStarted,
				runtimeHooks::onServerStopping,
				this::persistLiveAgentLocations,
				this::releasePendingVerifiedRespawns,
				() -> retainedDeadPlayers().clear(),
				this::releaseChunkTickets,
				() -> List.copyOf(recoveryGround().keySet()).forEach(this::releaseRecoveryGround),
				() -> savedData.setRuntimeHooks(AgentRuntimeHooks.NO_OP),
				() -> AgentInputRuntime.release(server)
		);
	}

	static void releaseOnce(AtomicBoolean releaseStarted, Runnable... cleanupSteps) {
		Objects.requireNonNull(releaseStarted, "release state must not be null");
		if (!releaseStarted.compareAndSet(false, true)) return;
		runCleanupSteps(cleanupSteps);
	}

	private static void runCleanupSteps(Runnable... cleanupSteps) {
		Objects.requireNonNull(cleanupSteps, "cleanup steps must not be null");
		RuntimeException primaryFailure = null;
		for (Runnable cleanup : cleanupSteps) {
			try {
				Objects.requireNonNull(cleanup, "cleanup step must not be null").run();
			} catch (RuntimeException failure) {
				if (primaryFailure == null) primaryFailure = failure;
				else if (primaryFailure != failure) primaryFailure.addSuppressed(failure);
			}
		}
		if (primaryFailure != null) throw primaryFailure;
	}

	public void setRuntimeHooks(AgentRuntimeHooks runtimeHooks) {
		this.runtimeHooks = Objects.requireNonNull(runtimeHooks, "runtimeHooks must not be null");
	}

	public AgentRecord summon(
			ServerLevel level,
			Vec3 position,
			String provider,
			String model,
			String reasoning,
			String serviceTier,
			Optional<String> userName,
			AgentGameMode gameMode
	) {
		Objects.requireNonNull(level, "level must not be null");
		Objects.requireNonNull(position, "position must not be null");
		long now = System.currentTimeMillis();
		AgentRegistry registry = savedData.registry();
		List<String> livePlayerNames = server.getPlayerList().getPlayers().stream()
				.map(player -> player.getGameProfile().name())
				.toList();
		AgentRecord created;
		int allowed = AgentServerRuntime.agentLimit(server);
		synchronized (registry) {
			// The owner's limit holds for new agents only; the ones already here stay.
			if (registry.records().size() >= allowed) throw new AgentDomainException("AGENT_LIMIT_REACHED", "Agent limit reached: " + allowed);
			created = allocatePlayerName(livePlayerNames, unavailableNames ->
					runtimeHooks.withinPublicationBoundary(() -> {
					AgentRecord record = registry.create(
							provider, model, reasoning, serviceTier, userName, gameMode, now, unavailableNames);
					pendingAgentRegistrations.add(record.agentId());
					return record;
				}), this::isPersistedPlayerNameReserved,
				rejected -> runtimeHooks.withinPublicationBoundary(() -> {
					registry.remove(rejected.agentId());
					pendingAgentRegistrations.remove(rejected.agentId());
					OfflineAgentPlayers.invalidateIdentity(rejected.agentId());
					return null;
				}));
		}
		AgentRecord finalCreated = created;
		legacyBodyLookupAtEpochMs().remove(finalCreated.agentId());
		worldIdentityApplications().remove(finalCreated.agentId());
		try {
			runtimeHooks.validateProfile(finalCreated.profile());
			OfflineAgentPlayers.spawn(
					server,
					finalCreated.agentId(),
					finalCreated.profile(),
					position,
					0.0F,
					0.0F,
					level.dimension(),
					gameMode
			);
			pendingPlayerSpawns.put(finalCreated.agentId(), now + PLAYER_SPAWN_TIMEOUT_MS);
			return finalCreated;
		} catch (RuntimeException exception) {
			releaseChunkTicket(finalCreated.agentId());
			pendingEntityRecoveries.remove(finalCreated.agentId());
			OfflineAgentPlayers.find(server, finalCreated.agentId(), finalCreated.profile()).ifPresent(OfflineAgentPlayers::remove);
			if (pendingPlayerSpawns.remove(finalCreated.agentId()) != null) {
				cancelledPlayerSpawns.record(finalCreated.agentId(), finalCreated.profile(), System.currentTimeMillis());
			}
			synchronized (registry) {
				runtimeHooks.withinPublicationBoundary(() -> {
					try {
						registry.remove(finalCreated.agentId());
					} catch (AgentDomainException ignored) {
						// The record may already have been removed by a failing integration hook.
					} finally {
						pendingAgentRegistrations.remove(finalCreated.agentId());
						OfflineAgentPlayers.invalidateIdentity(finalCreated.agentId());
					}
					return null;
				});
			}
			throw exception;
		}
	}

	/** A dedicated server guards the ground around its spawn point from everyone but operators, and nothing else tells its owner. */
	private void tellAboutSpawnProtection(ServerPlayer agent) {
		if (spawnProtectionTold || !server.isUnderSpawnProtection(agent.level(), agent.blockPosition(), agent)) return;
		spawnProtectionTold = true;
		String told = CommandVoice.spawnProtected(agent.getGameProfile().name());
		LOGGER.warn("{}", told);
		tellOperators(told);
	}

	private boolean spawnProtectionTold;

	/** Whether anybody who may give commands was there to read it. */
	private boolean tellOperators(String line) {
		boolean heard = false;
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (!(player instanceof carpet.patches.EntityPlayerMPFake) && GoalControl.mayControl(player.createCommandSourceStack())) {
				player.sendSystemMessage(net.minecraft.network.chat.Component.literal(line));
				heard = true;
			}
		}
		return heard;
	}

	/** Once per death: an agent with a task and an AI decides about its respawn itself, any other lies there until a person acts. */
	void tellAboutWaitingDead() {
		long now = System.currentTimeMillis();
		boolean thinking = AgentServerRuntime.automationAvailable(server);
		List<AgentRecord> records = records();
		deathsTold.keySet().retainAll(records.stream().map(AgentRecord::agentId).toList());
		for (AgentRecord record : records) {
			if (!waitsForAPerson(record, thinking, now) || AgentControlReservations.isReserved(server, record.agentId())
					|| pendingVerifiedRespawns.containsKey(record.agentId())) continue;
			long diedAt = record.deathSnapshot().orElseThrow().diedAtEpochMs();
			if (Long.valueOf(diedAt).equals(deathsTold.get(record.agentId()))) continue;
			if (tellOperators(CommandVoice.waitsDead(CommandVoice.Who.of(displayName(record), record)))) deathsTold.put(record.agentId(), diedAt);
		}
	}

	static boolean waitsForAPerson(AgentRecord record, boolean thinking, long now) {
		return record.state() == dev.agaminggod.mineagen.agent.AgentLifecycleState.DEAD
				&& record.respawnPolicy() == dev.agaminggod.mineagen.agent.RespawnPolicy.PAUSE_UNTIL_RESPAWN
				&& (record.currentGoal().isEmpty() || !thinking)
				&& record.deathSnapshot().filter(death -> now - death.diedAtEpochMs() >= WAITING_DEAD_MS).isPresent();
	}

	private static final long WAITING_DEAD_MS = 30_000L;
	private final Map<AgentId, Long> deathsTold = new LinkedHashMap<>();

	boolean hasPendingPlayerName(String name) {
		return cancelledPlayerSpawns.active(System.currentTimeMillis()).stream().anyMatch(entry ->
				dev.agaminggod.mineagen.agent.AgentIdentity.playerName(entry.agentId(), entry.profile()).equalsIgnoreCase(name));
	}

	private boolean isPersistedPlayerNameReserved(String name) {
		return hasPendingPlayerName(name) || carpet.patches.EntityPlayerMPFake.isSpawningPlayer(name)
				|| AgentPlayerNameReservations.isReserved(
				server, name);
	}

	static AgentRecord allocatePlayerName(List<String> livePlayerNames,
			java.util.function.Function<List<String>, AgentRecord> create,
			Predicate<String> reserved, java.util.function.Consumer<AgentRecord> reject) {
		List<String> unavailable = new java.util.ArrayList<>(livePlayerNames);
		for (int attempt = 0; attempt < MAX_PLAYER_NAME_ALLOCATION_ATTEMPTS; attempt++) {
			AgentRecord candidate = create.apply(List.copyOf(unavailable));
			boolean accepted = false;
			try {
				String name = AgentIdentity.playerName(candidate.agentId(), candidate.profile());
				if (!reserved.test(name)) {
					accepted = true;
					return candidate;
				}
				unavailable.add(name);
			} finally {
				if (!accepted) reject.accept(candidate);
			}
		}
		throw new AgentDomainException("AGENT_NAME_ALLOCATION_EXHAUSTED",
				"Could not allocate an unused player name after 64 candidates; choose another agent name");
	}

	public AgentTransition startConversationWakeAtomically(
			ConversationEvent event,
			GoalSpec spec,
			BiConsumer<PendingConversationWake, Runnable> publicationBarrier
	) {
		Objects.requireNonNull(event, "event must not be null");
		Objects.requireNonNull(publicationBarrier, "publicationBarrier must not be null");
		AgentControlReservations.requireUnreserved(server, event.agentId());
		PendingConversationWake[] staged = { null };
		PendingConversationWake[] previousWake = { null };
		try {
			BiConsumer<AgentTransition, Runnable> barrier = (transition, commit) -> {
						PendingConversationWake wake = PendingConversationWake.create(event, transition);
						previousWake[0] = savedData.stageConversationWakeReplacingPrior(wake).orElse(null);
						staged[0] = wake;
						publicationBarrier.accept(wake, commit);
					};
			AgentRecord current = savedData.registry().require(event.agentId());
			return current.state().isActive() || current.state() == dev.agaminggod.mineagen.agent.AgentLifecycleState.PAUSED
					? savedData.registry().replaceAtomically(event.agentId(), spec, System.currentTimeMillis(), barrier)
					: savedData.registry().startAtomically(event.agentId(), spec, System.currentTimeMillis(), barrier);
		} catch (RuntimeException exception) {
			if (staged[0] != null) savedData.rollbackConversationWake(staged[0].transactionId());
			if (previousWake[0] != null) savedData.stageConversationWake(previousWake[0]);
			throw exception;
		}
	}

	public List<PendingConversationWake> pendingConversationWakes() {
		return savedData.conversationWakes();
	}

	public boolean acknowledgeConversationWake(UUID transactionId, AgentId agentId, long goalRevision) {
		return savedData.acknowledgeConversationWake(transactionId, agentId, goalRevision);
	}

	public Optional<PendingConversationWake> pendingConversationWake(AgentId agentId) {
		return savedData.conversationWake(agentId);
	}

	public void stageGoalDraft(PendingGoalDraft draft) {
		savedData.stageGoalDraft(draft);
	}

	public List<PendingGoalDraft> goalDrafts() {
		return savedData.goalDrafts();
	}

	public Optional<PendingGoalDraft> goalDraft(UUID draftId) {
		return savedData.goalDraft(draftId);
	}

	public PendingGoalDraft updateGoalDraftProposal(
			UUID draftId,
			AgentId agentId,
			dev.agaminggod.mineagen.agent.goal.GoalPredicate predicate
	) {
		return savedData.updateGoalDraftProposal(draftId, agentId, predicate);
	}

	public boolean removeGoalDraft(UUID draftId) {
		return savedData.removeGoalDraft(draftId);
	}

	public Optional<GoalDraftResult> resolveGoalDraft(
			UUID draftId,
			UUID actorId,
			boolean operator,
			GoalDraftChoice choice
	) {
		return resolveGoalDraft(draftId, actorId, operator, choice, "");
	}

	public Optional<GoalDraftResult> resolveGoalDraft(
			UUID draftId,
			UUID actorId,
			boolean operator,
			GoalDraftChoice choice,
			String advisoryRoute
	) {
		Objects.requireNonNull(draftId, "draftId must not be null");
		Objects.requireNonNull(advisoryRoute, "advisoryRoute must not be null");
		PendingGoalDraft draft = savedData.goalDraft(draftId).orElse(null);
		if (draft == null) return Optional.empty();
		GoalDraftResolution.Operation operation = GoalDraftResolution.authorize(draft, actorId, operator, choice);
		if (operation == GoalDraftResolution.Operation.CANCEL) {
			savedData.removeGoalDraft(draftId);
			return Optional.of(new GoalDraftResult(operation, draft.agentId(), Optional.empty()));
		}
		AgentRecord record = savedData.registry().require(draft.agentId());
		AgentControlReservations.requireUnreserved(server, draft.agentId());
		if (!draft.matches(record)) throw new AgentDomainException("STALE_GOAL_DRAFT", "Goal draft no longer matches the target goal revision");
		GoalPredicate predicate = draft.proposedPredicate().orElseThrow();
		validateGoalDraftTranslation(draft, predicate);
		if (GoalPredicateWorldValidator.requiresLiveLevel(predicate)) {
			GoalPredicateWorldValidator.validate(
					GoalPredicateWorldValidator.requireLevel(server, draft.dimensionId()), predicate);
		}
		GoalSpec spec = GoalSpec.create(
				draft.originalRequest(), predicate, draft.createdAtTick());
		validateGoalForActivation(spec);
		long now = System.currentTimeMillis();
		AgentTransition transition = switch (operation) {
			case START -> savedData.registry().start(draft.agentId(), spec, advisoryRoute, now);
			case REPLACE -> savedData.registry().replace(draft.agentId(), spec, advisoryRoute, now);
			case QUEUE -> savedData.registry().queue(draft.agentId(), spec, advisoryRoute, now);
			case CANCEL -> throw new AssertionError("cancel handled above");
		};
		savedData.removeGoalDraft(draftId);
		return Optional.of(new GoalDraftResult(operation, draft.agentId(), Optional.of(transition)));
	}

	public Optional<GoalDraftResult> activateTranslatedManagerDraft(PendingGoalDraft draft) {
		return activateTranslatedManagerDraft(draft, "");
	}

	public Optional<GoalDraftResult> activateTranslatedManagerDraft(PendingGoalDraft draft, String advisoryRoute) {
		Objects.requireNonNull(draft, "draft must not be null");
		if (draft.intent() != DraftIntent.TRANSLATE_START && draft.intent() != DraftIntent.TRANSLATE_QUEUE
				&& draft.intent() != DraftIntent.TRANSLATE_REPLACE) {
			return Optional.empty();
		}
		Optional<GoalDraftResult> result = resolveGoalDraft(
				draft.draftId(), draft.requestingPlayerId(), currentGoalAuthority(draft.requestingPlayerId()), GoalDraftChoice.CONFIRM, "");
		result.flatMap(GoalDraftResult::transition).flatMap(transition -> transition.after().currentGoal())
				.ifPresent(goal -> modelTaskRequesters().draftActivated(draft.agentId(), draft.draftId(), goal.goalId()));
		return result;
	}

	public void validateGoalDraftTranslation(PendingGoalDraft draft, GoalPredicate predicate) {
		Objects.requireNonNull(draft, "draft must not be null");
		Objects.requireNonNull(predicate, "predicate must not be null");
		draft.translationConstraint().validate(predicate, draft.dimensionId());
		RegistryAccess registries = server == null ? RegistryAccess.EMPTY : server.registryAccess();
		GoalCompiler compiler = goalCompiler == null ? new GoalCompiler() : goalCompiler;
		compiler.supportedTranslationConstraintFor(draft.originalRequest(), registries).validate(predicate, draft.dimensionId());
		if ((draft.intent() == DraftIntent.TRANSLATE_START || draft.intent() == DraftIntent.TRANSLATE_QUEUE
				|| draft.intent() == DraftIntent.TRANSLATE_REPLACE)
				&& compiler.translationRequiresOperatorConfirmation(draft.originalRequest(), registries, draft.candidateIds())
				&& !GoalCompiler.requiresConfirmationOnEveryPath(predicate)) {
			throw new AgentDomainException("GOAL_TRANSLATION_REQUIRES_CONFIRMATION",
					"This open or subjective task needs operator confirmation before it can be marked complete");
		}
	}

	public GoalPredicate normalizeGoalDraftTranslation(PendingGoalDraft draft, GoalPredicate predicate) {
		Objects.requireNonNull(draft, "draft must not be null");
		Objects.requireNonNull(predicate, "predicate must not be null");
		GoalCompiler compiler = goalCompiler == null ? new GoalCompiler() : goalCompiler;
		return compiler.normalizeTranslatedPredicate(draft.originalRequest(), predicate,
				server == null ? RegistryAccess.EMPTY : server.registryAccess());
	}

	static void validateGoalDraftPredicate(
			GoalPredicate predicate,
			RegistryAccess registries,
			Predicate<String> advancementExists
	) {
		Objects.requireNonNull(registries, "registries must not be null");
		Registry<Item> items = registries.lookup(Registries.ITEM).orElse(BuiltInRegistries.ITEM);
		Registry<EntityType<?>> entities = registries.lookup(Registries.ENTITY_TYPE)
				.orElse(BuiltInRegistries.ENTITY_TYPE);
		validateLiveGoalIdentifiers(
				predicate,
				id -> contains(items, id),
				id -> contains(entities, id),
				advancementExists
		);
		GoalInventoryCapacity.validateTranslated(predicate, registries);
	}

	public void validateGoalForActivation(GoalSpec spec) {
		Objects.requireNonNull(spec, "spec must not be null");
		GoalPredicate predicate = spec.completion();
		if (GoalPredicateWorldValidator.requiresLiveLevel(predicate)) {
			GoalPredicateWorldValidator.validate(server, predicate);
		}
		RegistryAccess registries = server == null ? RegistryAccess.EMPTY : server.registryAccess();
		validateGoalDraftPredicate(
				predicate,
				registries,
				id -> {
					if (server == null) return false;
					Identifier identifier = Identifier.tryParse(id);
					return identifier != null && server.getAdvancements().get(identifier) != null;
				}
		);
	}

	static void validateLiveGoalIdentifiers(
			GoalPredicate predicate,
			Predicate<String> itemExists,
			Predicate<String> entityExists,
			Predicate<String> advancementExists
	) {
		Objects.requireNonNull(predicate, "predicate must not be null");
		Objects.requireNonNull(itemExists, "itemExists must not be null");
		Objects.requireNonNull(entityExists, "entityExists must not be null");
		Objects.requireNonNull(advancementExists, "advancementExists must not be null");
		switch (predicate) {
			case GoalPredicate.InventoryContains value -> requireLiveIdentifier(
					itemExists.test(value.itemId()), "item", value.itemId());
			case GoalPredicate.InventoryContainsAny value -> value.itemIds().forEach(
					itemId -> requireLiveIdentifier(itemExists.test(itemId), "item", itemId));
			case GoalPredicate.EntityKilledByAgent value -> requireLiveIdentifier(
					entityExists.test(value.entityType()), "entity type", value.entityType());
			case GoalPredicate.AdvancementGranted value -> {
				requireLiveIdentifier(
						advancementExists.test(value.advancementId()), "advancement", value.advancementId());
			}
			case GoalPredicate.BlockMatches value -> GoalPredicateWorldValidator.validateBlockProperties(
					value.blockId(), value.properties());
			case GoalPredicate.AllOf value -> value.predicates().forEach(
					child -> validateLiveGoalIdentifiers(child, itemExists, entityExists, advancementExists));
			case GoalPredicate.AnyOf value -> value.predicates().forEach(
					child -> validateLiveGoalIdentifiers(child, itemExists, entityExists, advancementExists));
			default -> { }
		}
	}

	private static boolean contains(Registry<?> registry, String value) {
		Identifier identifier = Identifier.tryParse(value);
		return identifier != null && registry.containsKey(identifier);
	}

	private static void requireLiveIdentifier(boolean exists, String type, String value) {
		if (!exists) {
			throw new AgentDomainException(
					"UNKNOWN_GOAL_IDENTIFIER",
					type + " does not exist on this server: " + value
			);
		}
	}

	public record GoalDraftResult(
			GoalDraftResolution.Operation operation,
			AgentId agentId,
			Optional<AgentTransition> transition
	) {
		public GoalDraftResult {
			Objects.requireNonNull(operation, "operation must not be null");
			Objects.requireNonNull(agentId, "agentId must not be null");
			transition = Objects.requireNonNull(transition, "transition must not be null");
		}
	}

	public AgentTransition rearmConversationWake(PendingConversationWake wake) {
		Objects.requireNonNull(wake, "wake must not be null");
		return savedData.registry().rearmConversationWake(
				wake.event().agentId(), wake.goalRevision(), wake.goal().goalId(), System.currentTimeMillis()
		);
	}

	public AgentTransition stop(String selector) {
		AgentRecord record = resolve(selector);
		// No task to pause, but a detached self-preservation action may be running: stop it, leaving lifecycle and revision.
		if (dev.agaminggod.mineagen.agent.AgentLifecycleReducer.isDetachedActionState(record.state())) {
			cancelDetachedAction(record.agentId(), "Stopped by an operator");
			return new AgentTransition(record, record, true, false);
		}
		return savedData.registry().stop(record.agentId(), System.currentTimeMillis());
	}

	public boolean cancelDetachedAction(AgentId agentId, String reason) {
		boolean cancelled = runtimeHooks.cancelDetachedAction(agentId, reason);
		if (server != null) findAgentPlayer(agentId).ifPresent(OfflineAgentPlayers::stop);
		return cancelled;
	}

	public AgentTransition resume(String selector) {
		AgentRecord record = resolve(selector);
		AgentControlReservations.requireUnreserved(server, record.agentId());
		return savedData.registry().resume(record.agentId(), System.currentTimeMillis());
	}

	public GoalSubmission submitGoal(
			String selector,
			String prompt,
			ServerLevel sourceLevel,
			Optional<UUID> requestingPlayerId,
			GoalSubmission.Operation operation,
			GoalSpecRequestSink requestSink
	) {
		AgentRecord record = resolve(selector);
		AgentControlReservations.requireUnreserved(server, record.agentId());
		Objects.requireNonNull(requestingPlayerId, "requestingPlayerId must not be null");
		Objects.requireNonNull(operation, "operation must not be null");
		Objects.requireNonNull(requestSink, "requestSink must not be null");
		GoalCompilation compilation = compileGoalResult(prompt, sourceLevel);
		return GoalSubmissionFlow.route(
				GoalCompiler.withAdvisoryPlan(compilation),
				spec -> switch (operation) {
					case START -> savedData.registry().start(record.agentId(), spec, System.currentTimeMillis());
					case QUEUE -> savedData.registry().queue(record.agentId(), spec, System.currentTimeMillis());
				},
				() -> translatedSubmissionDraft(record, prompt, sourceLevel, requestingPlayerId, operation),
				this::stageGoalDraft,
				requestSink
		);
	}

	/** Player messages Minecraft delivered to each agent; takeTask must name one of them. */
	public synchronized ModelTaskAdoption.SpokenRequests spokenRequests() {
		if (spokenRequests == null) spokenRequests = new ModelTaskAdoption.SpokenRequests();
		return spokenRequests;
	}

	private synchronized ModelTaskAdoption.Requesters modelTaskRequesters() {
		if (modelTaskRequesters == null) modelTaskRequesters = new ModelTaskAdoption.Requesters();
		return modelTaskRequesters;
	}

	/** Applies a model's takeTask through submitGoal, so it behaves exactly as a typed goal from the requesting player. */
	public ModelTaskAdoption.Outcome adoptModelTask(AgentId agentId, ModelTaskAdoption.TaskRequest request, GoalSpecRequestSink requestSink) {
		AgentRecord record = savedData.registry().require(Objects.requireNonNull(agentId, "agentId must not be null"));
		if (record.goalRevision() != request.goalRevision()) {
			// A newer goal (e.g. speech routing started the same message) is already running.
			if (record.state().isActive()) {
				return ModelTaskAdoption.Outcome.accepted("TASK_ALREADY_ACTIVE", "A task is already running; continue with it.", record.goalRevision());
			}
			throw new AgentDomainException("STALE_REVISION", "My task changed before this request arrived; check again.");
		}
		ModelTaskAdoption.requireSpokenBy(spokenRequests().find(agentId, request.conversationSequence()),
				request.requesterId(), record.goalRevision(), request.request());
		ServerPlayer requester = server.getPlayerList().getPlayer(request.requesterId());
		if (requester == null) {
			throw new AgentDomainException("REQUESTER_OFFLINE", "The player who asked is no longer online.");
		}
		ModelTaskAdoption.requireRequestedOperation(request.request(), request.resume());
		ModelTaskAdoption.Operation operation = ModelTaskAdoption.operation(
				record.state(), request.resume(), GoalControl.mayControl(requester.createCommandSourceStack()),
				AgentControlReservations.isReserved(server, agentId));
		AgentControlReservations.requireUnreserved(server, agentId);
		if (operation == ModelTaskAdoption.Operation.RESUME) {
			AgentTransition resumed = savedData.registry().resume(agentId, System.currentTimeMillis());
			spokenRequests().consume(agentId, request.conversationSequence());
			return ModelTaskAdoption.Outcome.accepted("TASK_RESUMED", "Resumed the paused task.", resumed.after().goalRevision());
		}
		GoalSubmission submission = submitGoal(agentId.toString(), request.request(), requester.level(),
				Optional.of(request.requesterId()), GoalSubmission.Operation.START, requestSink);
		spokenRequests().consume(agentId, request.conversationSequence());
		if (submission.transition().isPresent()) {
			AgentRecord started = submission.transition().orElseThrow().after();
			started.currentGoal().ifPresent(goal -> modelTaskRequesters().startedGoal(agentId, goal.goalId(), request.requesterId()));
			return ModelTaskAdoption.Outcome.accepted("TASK_STARTED", "Started the task.", started.goalRevision());
		}
		modelTaskRequesters().pendingDraft(agentId, submission.pendingDraft().orElseThrow().draftId(), request.requesterId());
		return ModelTaskAdoption.Outcome.pending("TASK_TRANSLATING",
				"Minecraft is turning this into a checkable goal; it starts by itself once validated.", record.goalRevision());
	}

	private boolean currentGoalAuthority(UUID playerId) {
		if (PendingGoalDraft.SYSTEM_REQUESTER_ID.equals(playerId)) return true;
		ServerPlayer player = server == null ? null : server.getPlayerList().getPlayer(playerId);
		return player != null && GoalControl.mayControl(player.createCommandSourceStack());
	}

	private PendingGoalDraft translatedSubmissionDraft(
			AgentRecord record,
			String prompt,
			ServerLevel sourceLevel,
			Optional<UUID> requestingPlayerId,
			GoalSubmission.Operation operation
	) {
		UUID requester = PendingGoalDraft.requesterId(requestingPlayerId);
		List<String> candidateIds = draftCandidateIds(record, prompt,
				goalCompiler.candidateIdsFor(prompt, server.registryAccess(), liveAdvancementTitles()));
		var constraint = goalCompiler.supportedTranslationConstraintFor(prompt, server.registryAccess());
		constraint.requireCatalog(candidateIds);
		return new PendingGoalDraft(
				UUID.randomUUID(), record.agentId(), requester, prompt,
				sourceLevel.dimension().identifier().toString(),
				candidateIds, constraint, Optional.empty(),
				operation == GoalSubmission.Operation.START ? DraftIntent.TRANSLATE_START : DraftIntent.TRANSLATE_QUEUE,
				server.getTickCount(), record.goalRevision(), PendingGoalDraft.expectedGoalIdFor(record)
		);
	}

	private Map<String, String> liveAdvancementTitles() {
		LinkedHashMap<String, String> titles = new LinkedHashMap<>();
		for (var advancement : server.getAdvancements().getAllAdvancements()) {
			titles.put(
					advancement.id().toString(),
					advancement.value().display().map(display -> McCompat.advancementTitle(display).getString()).orElse("")
			);
		}
		return Map.copyOf(titles);
	}

	private GoalCompilation compileGoalResult(String prompt, ServerLevel sourceLevel) {
		return goalCompiler.compile(
				prompt,
				server.registryAccess(),
				server.getTickCount(),
				id -> server.getAdvancements().get(net.minecraft.resources.Identifier.parse(id)) != null,
				Objects.requireNonNull(sourceLevel, "sourceLevel must not be null")
		);
	}

	public AgentTransition steer(String selector, String prompt) {
		AgentRecord record = resolve(selector);
		AgentControlReservations.requireUnreserved(server, record.agentId());
		return savedData.registry().steer(record.agentId(), GoalCompiler.requireWords(prompt), System.currentTimeMillis());
	}

	private VanillaRespawnAttempt beginVanillaRespawn(AgentId agentId) {
		AgentRecord record = savedData.registry().require(Objects.requireNonNull(agentId, "agentId must not be null"));
		if (record.state() != dev.agaminggod.mineagen.agent.AgentLifecycleState.DEAD) {
			throw new AgentDomainException("AGENT_NOT_DEAD", "Only a dead agent can be respawned");
		}
		runtimeHooks.validateProfile(record.profile());
		try {
			AgentDeathSnapshot death = record.deathSnapshot().orElseThrow(
					() -> new AgentDomainException("DEATH_SNAPSHOT_MISSING", "Dead agent has no persisted vanilla respawn facts")
			);
			OfflineAgentPlayers.VanillaRespawnTarget target = OfflineAgentPlayers.resolveVanillaRespawn(server, death);
			long now = System.currentTimeMillis();
			VanillaRespawnAttempt attempt = new VanillaRespawnAttempt(
					record, target, now + VANILLA_DEATH_REMOVAL_GRACE_MS, now + PLAYER_SPAWN_TIMEOUT_MS);
			Optional<ServerPlayer> existing = findAgentPlayer(record.agentId());
			if (existing.isPresent()) {
				ServerPlayer player = existing.orElseThrow();
				AgentInputRuntime.clear(server, record.agentId());
				AgentRespawnSpawnPolicy.ExistingPlayerAction action = AgentRespawnSpawnPolicy.existingPlayerAction(
						retainedDeadPlayers().get(record.agentId()) == player,
						player.isAlive()
				);
				switch (action) {
					case RESPAWN_CONNECTED_PLAYER -> {
						ServerPlayer replacement = OfflineAgentPlayers.respawnConnected(player);
						retainedDeadPlayers().remove(record.agentId(), player);
						attempt.connectedRespawn = true;
						attempt.spawnRequested = true;
						attempt.deadlineEpochMs = now + PLAYER_SPAWN_TIMEOUT_MS;
						if (!OfflineAgentPlayers.isManagedFakePlayer(
								replacement, record.agentId(), record.profile())) {
							throw new AgentDomainException("PLAYER_SPAWN_FAILED", "Vanilla respawn changed the managed player identity");
						}
					}
					case REMOVE_STALE_PLAYER -> {
						attempt.removalRequested = true;
						OfflineAgentPlayers.remove(player);
					}
					case WAIT_FOR_NATURAL_REMOVAL -> { }
				}
				pendingPlayerSpawns.put(record.agentId(), attempt.deadlineEpochMs());
			} else {
				retainedDeadPlayers().remove(record.agentId());
				requestVanillaRespawnPlayer(attempt, now);
			}
			return attempt;
		} catch (RuntimeException exception) {
			rollbackVanillaRespawn(record);
			throw exception;
		}
	}

	public boolean verifyVanillaRespawn(VanillaRespawnAttempt attempt, long nowEpochMs) {
		Objects.requireNonNull(attempt, "attempt must not be null");
		if (!savedData.registry().require(attempt.deadRecord().agentId()).equals(attempt.deadRecord())) {
			throw new AgentDomainException("STALE_RESPAWN_ATTEMPT", "Dead lifecycle changed during respawn");
		}
		Optional<ServerPlayer> found = findAgentPlayer(attempt.deadRecord().agentId());
		if (!attempt.connectedRespawn) {
			RespawnRemovalDecision removal = respawnRemovalDecision(
					attempt.spawnRequested,
					attempt.removalRequested,
					found.isPresent(),
					nowEpochMs,
					attempt.removalGraceDeadlineEpochMs,
					attempt.deadlineEpochMs
			);
			attempt.deadlineEpochMs = removal.deadlineEpochMs();
			if (removal.requestRemoval()) {
				attempt.removalRequested = true;
				OfflineAgentPlayers.remove(found.orElseThrow());
				return false;
			}
		}
		AgentRespawnSpawnPolicy.Decision decision = AgentRespawnSpawnPolicy.decide(
				attempt.spawnRequested, found.isPresent(), nowEpochMs, attempt.deadlineEpochMs()
		);
		switch (decision) {
			case WAIT_FOR_REMOVAL, WAIT_FOR_SPAWN -> { return false; }
			case REQUEST_SPAWN -> {
				requestVanillaRespawnPlayer(attempt, nowEpochMs);
				return false;
			}
			case TIMED_OUT -> throw new AgentDomainException(
					attempt.spawnRequested ? "PLAYER_SPAWN_TIMEOUT" : "PLAYER_REMOVAL_TIMEOUT",
					attempt.spawnRequested
							? "Respawned player did not appear before the deadline"
							: "Dead player did not leave before the respawn deadline"
			);
			case VERIFY_PLAYER -> { }
		}
		ServerPlayer player = found.orElseThrow();
		if (!player.isAlive()) throw new AgentDomainException("PLAYER_SPAWN_FAILED", "Respawned player is not alive");
		if (attempt.connectedRespawn) {
			attempt.verifiedPlayer = player;
			return true;
		}
		Vec3 finalPosition = attempt.target().finalPosition(player);
		if (player.level() != attempt.target().level() || player.position().distanceToSqr(finalPosition) > 1.0E-8D
				|| Math.abs(player.getYRot() - attempt.target().yaw()) > 0.001F || Math.abs(player.getXRot() - attempt.target().pitch()) > 0.001F) {
			boolean moved = player.teleportTo(
					attempt.target().level(), finalPosition.x, finalPosition.y, finalPosition.z,
					Set.of(), attempt.target().yaw(), attempt.target().pitch(), true
			);
			if (!moved) throw new AgentDomainException("PLAYER_SPAWN_VERIFY_FAILED", "Respawned player could not reach the vanilla target");
		}
		if (player.level() != attempt.target().level() || player.position().distanceToSqr(finalPosition) > 1.0E-8D
				|| player.gameMode.getGameModeForPlayer() != attempt.target().gameMode()) {
			throw new AgentDomainException("PLAYER_SPAWN_VERIFY_FAILED", "Respawned player failed physical verification");
		}
		attempt.verifiedPlayer = player;
		return true;
	}

	static RespawnRemovalDecision respawnRemovalDecision(
			boolean spawnRequested,
			boolean removalRequested,
			boolean playerPresent,
			long nowEpochMs,
			long removalGraceDeadlineEpochMs,
			long deadlineEpochMs
	) {
		return new RespawnRemovalDecision(
				!spawnRequested && !removalRequested && playerPresent
						&& nowEpochMs >= removalGraceDeadlineEpochMs,
				deadlineEpochMs
		);
	}

	static record RespawnRemovalDecision(boolean requestRemoval, long deadlineEpochMs) { }

	private void requestVanillaRespawnPlayer(VanillaRespawnAttempt attempt, long nowEpochMs) {
		AgentRecord record = attempt.deadRecord();
		OfflineAgentPlayers.spawn(
				server,
				record.agentId(),
				record.profile(),
				attempt.target().position(),
				attempt.target().yaw(),
				attempt.target().pitch(),
				attempt.target().level().dimension(),
				attempt.target().gameMode()
		);
		attempt.spawnRequested = true;
		attempt.deadlineEpochMs = nowEpochMs + PLAYER_SPAWN_TIMEOUT_MS;
		pendingPlayerSpawns.put(record.agentId(), attempt.deadlineEpochMs);
	}

	public AgentTransition commitVanillaRespawn(
			VanillaRespawnAttempt attempt,
			BiConsumer<AgentTransition, Runnable> publicationBarrier
	) {
		Objects.requireNonNull(publicationBarrier, "publicationBarrier must not be null");
		ServerPlayer player = Objects.requireNonNull(attempt.verifiedPlayer, "respawn must be physically verified before commit");
		Runnable rollbackWorld = () -> { };
		try {
			if (!attempt.connectedRespawn) rollbackWorld = attempt.target().commitWorldEffects();
			AgentEntityLocation location = entityLocation(player);
			AgentTransition transition = savedData.registry().respawnAtomically(
					attempt.deadRecord().agentId(), player.getUUID(), location, System.currentTimeMillis(),
					(prepared, commit) -> {
						restoreChunkTicket(prepared.after());
						try {
							publicationBarrier.accept(prepared, commit);
						} catch (RuntimeException exception) {
							releaseChunkTicket(prepared.after().agentId());
							throw exception;
						}
					}
			);
			pendingPlayerSpawns.remove(attempt.deadRecord().agentId());
			pendingEntityRecoveries.remove(attempt.deadRecord().agentId());
			return transition;
		} catch (RuntimeException exception) {
			rollbackWorld.run();
			if (!attempt.connectedRespawn) rollbackVanillaRespawn(attempt.deadRecord());
			throw exception;
		}
	}

	public void rollbackVanillaRespawn(VanillaRespawnAttempt attempt) {
		if (attempt != null) rollbackVanillaRespawn(attempt.deadRecord());
	}

	private void rollbackVanillaRespawn(AgentRecord deadRecord) {
		releaseChunkTicket(deadRecord.agentId());
		pendingPlayerSpawns.remove(deadRecord.agentId());
		retainedDeadPlayers().remove(deadRecord.agentId());
		AgentInputRuntime.clear(server, deadRecord.agentId());
		OfflineAgentPlayers.find(server, deadRecord.agentId(), deadRecord.profile()).ifPresent(OfflineAgentPlayers::remove);
	}

	public static final class VanillaRespawnAttempt {
		private final AgentRecord deadRecord;
		private final OfflineAgentPlayers.VanillaRespawnTarget target;
		private final long removalGraceDeadlineEpochMs;
		private long deadlineEpochMs;
		private boolean spawnRequested;
		private boolean removalRequested;
		private boolean connectedRespawn;
		private long nextCommitAttemptEpochMs;
		private ServerPlayer verifiedPlayer;

		private VanillaRespawnAttempt(
				AgentRecord deadRecord,
				OfflineAgentPlayers.VanillaRespawnTarget target,
				long removalGraceDeadlineEpochMs,
				long deadlineEpochMs
		) {
			this.deadRecord = deadRecord;
			this.target = target;
			this.removalGraceDeadlineEpochMs = removalGraceDeadlineEpochMs;
			this.deadlineEpochMs = deadlineEpochMs;
		}

		public AgentRecord deadRecord() { return deadRecord; }
		public OfflineAgentPlayers.VanillaRespawnTarget target() { return target; }
		public long deadlineEpochMs() { return deadlineEpochMs; }
	}

	public void reconcileDeaths() {
		long now = System.currentTimeMillis();
		RecoveryAttemptGate recoveryAttempts = new RecoveryAttemptGate();
		tickVerifiedRespawns(now);
		releaseUnneededRecoveryGround();
		for (PendingSpawnCancellationLedger.Cancellation cancellation : cancelledPlayerSpawns.active(now)) {
			try {
				OfflineAgentPlayers.find(server, cancellation.agentId(), cancellation.profile())
						.ifPresent(OfflineAgentPlayers::remove);
			} catch (RuntimeException exception) {
				LOGGER.warn("Could not remove a cancelled player spawn for agent {}", cancellation.agentId(), exception);
			}
		}
		for (AgentRecord record : records()) {
			if (record.state() == dev.agaminggod.mineagen.agent.AgentLifecycleState.DEAD) {
				worldIdentityApplications().remove(record.agentId());
				legacyBodyLookupAtEpochMs().remove(record.agentId());
				ServerPlayer retained = retainedDeadPlayers().get(record.agentId());
				if (retained != null && findAgentPlayer(record.agentId()).filter(player -> player == retained).isEmpty()) {
					retainedDeadPlayers().remove(record.agentId(), retained);
				}
				pendingEntityRecoveries.remove(record.agentId());
				// During a takeover the operator owns every respawn decision.
				if (record.respawnPolicy() == dev.agaminggod.mineagen.agent.RespawnPolicy.RESPAWN_AUTOMATICALLY
						&& !AgentControlReservations.isReserved(server, record.agentId())
						&& !pendingVerifiedRespawns.containsKey(record.agentId())
						&& pendingPlayerSpawns.getOrDefault(record.agentId(), 0L) <= now) {
					try {
						requestVerifiedRespawn(record.agentId());
					} catch (RuntimeException exception) {
						scheduleRecoveryRetry(record.agentId(), now);
						LOGGER.warn("Could not begin automatic respawn for agent {}", record.agentId(), exception);
					}
				}
				continue;
			}
			retainedDeadPlayers().remove(record.agentId());
			if (pendingLegacyCanonicalRemovals().contains(record.agentId())) {
				Optional<ServerPlayer> rejectedCanonical = findAgentPlayer(record.agentId());
				if (rejectedCanonical.isPresent()) {
					try {
						OfflineAgentPlayers.remove(rejectedCanonical.orElseThrow());
					} catch (RuntimeException exception) {
						LOGGER.warn("Could not finish rolling back canonical migration player for agent {}",
								record.agentId(), exception);
					}
					scheduleRecoveryRetry(record.agentId(), now);
					continue;
				}
				pendingLegacyCanonicalRemovals().remove(record.agentId());
			}
			OfflineAgentPlayers.LegacyBodyMigration legacyMigration = pendingLegacyMigrations().get(record.agentId());
			if (legacyMigration == null
					&& pendingPlayerSpawns.getOrDefault(record.agentId(), 0L) > now
					&& findAgentPlayer(record.agentId()).isEmpty()) {
				continue;
			}
			if (legacyMigration == null && legacyBodyLookupDue(record.agentId(), now)) {
				try {
					legacyMigration = OfflineAgentPlayers.stageConnectedLegacyMigration(
							server, record.agentId(), record.profile(), record.entityUuid(),
							OfflineAgentPlayers.uuidsOwnedByOtherAgents(record.agentId(), records())).orElse(null);
					if (legacyMigration != null) pendingLegacyMigrations().put(record.agentId(), legacyMigration);
				} catch (RuntimeException exception) {
					scheduleRecoveryRetry(record.agentId(), now);
					LOGGER.warn("Could not stage legacy player migration for agent {}", record.agentId(), exception);
					continue;
				}
			}
			Optional<ServerPlayer> player = findAgentPlayer(record.agentId());
			if (player.isPresent() && legacyMigration != null) {
				try {
					OfflineAgentPlayers.completeConnectedLegacyMigration(legacyMigration, player.orElseThrow());
					pendingLegacyMigrations().remove(record.agentId(), legacyMigration);
				} catch (RuntimeException exception) {
					pendingLegacyCanonicalRemovals().add(record.agentId());
					try {
						OfflineAgentPlayers.remove(player.orElseThrow());
					} catch (RuntimeException cleanupFailure) {
						exception.addSuppressed(cleanupFailure);
					}
					pendingPlayerSpawns.remove(record.agentId());
					scheduleRecoveryRetry(record.agentId(), now);
					LOGGER.warn("Could not commit legacy player migration for agent {}", record.agentId(), exception);
					continue;
				}
			}
			if (player.isPresent() && player.get().isAlive()) {
				pendingPlayerSpawns.remove(record.agentId());
				if (seenPlayers.add(record.agentId())) tellAboutSpawnProtection(player.get());
				AgentRecord attached = record;
				if (record.entityUuid().filter(player.get().getUUID()::equals).isEmpty()
						|| record.entityLocation().isEmpty()) {
					attached = savedData.registry().attachEntity(
							record.agentId(),
							player.get().getUUID(),
							entityLocation(player.get()),
							now
					);
					lastLocationPersistenceEpochMs.put(record.agentId(), now);
				}
				applyWorldIdentityIfNeeded(player.get(), attached, now);
				trackChunkTicket(record.agentId(), player.get(), now);
				publishPendingRegistration(attached);
				if (pendingEntityRecoveries.remove(record.agentId())
						&& attached.state() == dev.agaminggod.mineagen.agent.AgentLifecycleState.DISCONNECTED) {
					savedData.registry().resume(record.agentId(), now);
				}
			} else if (player.isPresent() && player.get().wonGame) {
				// Left the End: removed until the credits finish and vanilla respawns it with everything; not a death.
				continue;
			} else if (player.isPresent()) {
				AgentInputRuntime.clear(server, record.agentId());
				savedData.registry().die(record.agentId(), deathSnapshot(player.get(), now), now);
			} else {
				worldIdentityApplications().remove(record.agentId());
				long deadline = pendingPlayerSpawns.getOrDefault(record.agentId(), 0L);
				if (deadline > now) continue;
				if (record.entityUuid().isPresent()) {
					releaseChunkTicket(record.agentId());
					AgentInputRuntime.clear(server, record.agentId());
				}
				AgentRecord recoveryTarget = prepareMissingPlayer(savedData.registry(), record,
						seenPlayers.contains(record.agentId()), pendingEntityRecoveries, now);
				if (!recoveryGroundReady(recoveryTarget) || !recoveryAttempts.tryClaim()) continue;
				recoverOfflinePlayer(recoveryTarget, now);
			}
		}
	}

	private boolean legacyBodyLookupDue(AgentId agentId, long now) {
		Map<AgentId, Long> lastChecks = legacyBodyLookupAtEpochMs();
		Long last = lastChecks.get(agentId);
		if (last != null && now >= last && now - last < IDENTITY_RECONCILIATION_INTERVAL_MS) return false;
		lastChecks.put(agentId, now);
		return true;
	}

	private void applyWorldIdentityIfNeeded(ServerPlayer player, AgentRecord record, long now) {
		Map<AgentId, WorldIdentityApplication> applied = worldIdentityApplications();
		WorldIdentityApplication previous = applied.get(record.agentId());
		if (previous != null && previous.player() == player && previous.level() == player.level()
				&& previous.profile().equals(record.profile()) && now >= previous.appliedAtEpochMs()
				&& now - previous.appliedAtEpochMs() < IDENTITY_RECONCILIATION_INTERVAL_MS) return;
		applyWorldIdentity(player, record);
		applied.put(record.agentId(), new WorldIdentityApplication(player, player.level(), record.profile(), now));
	}

	static AgentRecord prepareMissingPlayer(AgentRegistry registry, AgentRecord record,
			boolean seenPlayer, Set<AgentId> pendingRecoveries, long now) {
		// Keep the last attachment until a replacement is observed: detaching loses its dimension and position for retries.
		// Presence comes from the player lookup, never this saved UUID alone.
		if (seenPlayer && record.state().isActive()) {
			AgentTransition disconnected = registry.disconnect(record.agentId(), now);
			pendingRecoveries.add(record.agentId());
			return disconnected.after();
		}
		return record;
	}

	static final class RecoveryAttemptGate {
		private boolean claimed;

		boolean tryClaim() {
			if (claimed) return false;
			claimed = true;
			return true;
		}
	}

	private void prunePersistentMembership() {
		Set<String> currentPlayerNames = new LinkedHashSet<>();
		for (AgentRecord record : records()) {
			currentPlayerNames.add(OfflineAgentPlayers.playerName(record.agentId(), record.profile()));
		}
		PlayerTeam team = server.getScoreboard().getPlayerTeam(LEGACY_HIDDEN_AGENT_TEAM);
		if (team == null) return;
		for (String trackedName : staleHiddenTeamMembers(team.getPlayers(), currentPlayerNames)) {
			server.getScoreboard().removePlayerFromTeam(trackedName, team);
		}
		if (team.getPlayers().isEmpty()) server.getScoreboard().removePlayerTeam(team);
	}

	static List<String> staleHiddenTeamMembers(Iterable<String> trackedNames, Set<String> currentPlayerNames) {
		Objects.requireNonNull(trackedNames, "trackedNames must not be null");
		Set<String> checkedCurrentNames = Set.copyOf(Objects.requireNonNull(
				currentPlayerNames, "currentPlayerNames must not be null"
		));
		List<String> stale = new java.util.ArrayList<>();
		for (String trackedName : trackedNames) {
			if (!checkedCurrentNames.contains(trackedName)) stale.add(trackedName);
		}
		return List.copyOf(stale);
	}

	public AgentRecord requestRespawn(String selector) {
		AgentRecord record = resolve(selector);
		requestVerifiedRespawn(record.agentId());
		return record;
	}

	public VanillaRespawnAttempt requestVerifiedRespawn(AgentId agentId) {
		VanillaRespawnAttempt pending = pendingVerifiedRespawns.get(agentId);
		if (pending != null) return pending;
		long now = System.currentTimeMillis();
		if (pendingPlayerSpawns.getOrDefault(agentId, 0L) > now) {
			throw new AgentDomainException("RESPAWN_ALREADY_PENDING", "The agent player is already respawning");
		}
		return singleFlight(pendingVerifiedRespawns, agentId, () -> beginVanillaRespawn(agentId));
	}

	public boolean cancelVerifiedRespawn(VanillaRespawnAttempt attempt) {
		Objects.requireNonNull(attempt, "attempt must not be null");
		if (!abortPendingVerifiedRespawn(pendingVerifiedRespawns, attempt)) return false;
		rollbackVanillaRespawn(attempt);
		return true;
	}

	static boolean abortPendingVerifiedRespawn(
			Map<AgentId, VanillaRespawnAttempt> pending,
			VanillaRespawnAttempt attempt
	) {
		Objects.requireNonNull(pending, "pending must not be null");
		Objects.requireNonNull(attempt, "attempt must not be null");
		return pending.remove(attempt.deadRecord().agentId(), attempt);
	}

	static <T> T singleFlight(Map<AgentId, T> inFlight, AgentId agentId, Supplier<T> start) {
		Objects.requireNonNull(inFlight, "inFlight must not be null");
		Objects.requireNonNull(agentId, "agentId must not be null");
		Objects.requireNonNull(start, "start must not be null");
		T existing = inFlight.get(agentId);
		if (existing != null) return existing;
		T started = Objects.requireNonNull(start.get(), "start must return an attempt");
		inFlight.put(agentId, started);
		return started;
	}

	public VerifiedRespawnState verifiedRespawnState(VanillaRespawnAttempt attempt) {
		Objects.requireNonNull(attempt, "attempt must not be null");
		AgentId agentId = attempt.deadRecord().agentId();
		AgentRecord current = savedData.registry().require(agentId);
		if (!current.equals(attempt.deadRecord())) {
			return current.state() != dev.agaminggod.mineagen.agent.AgentLifecycleState.DEAD
					&& findAgentPlayer(agentId).filter(ServerPlayer::isAlive).isPresent()
					? VerifiedRespawnState.SUCCEEDED : VerifiedRespawnState.FAILED;
		}
		return pendingVerifiedRespawns.get(agentId) == attempt
				? VerifiedRespawnState.PENDING : VerifiedRespawnState.FAILED;
	}

	public enum VerifiedRespawnState { PENDING, SUCCEEDED, FAILED }

	private void tickVerifiedRespawns(long nowEpochMs) {
		for (Map.Entry<AgentId, VanillaRespawnAttempt> entry : List.copyOf(pendingVerifiedRespawns.entrySet())) {
			AgentId agentId = entry.getKey();
			VanillaRespawnAttempt attempt = entry.getValue();
			if (nowEpochMs < attempt.nextCommitAttemptEpochMs) continue;
			try {
				if (!verifyVanillaRespawn(attempt, nowEpochMs)) continue;
				commitVanillaRespawn(attempt, (transition, commit) -> {
					commit.run();
					runtimeHooks.onTransition(transition);
				});
				pendingVerifiedRespawns.remove(agentId, attempt);
			} catch (RuntimeException exception) {
				boolean replacementAlive = findAgentPlayer(agentId).filter(ServerPlayer::isAlive).isPresent();
				boolean deadRecordCurrent = savedData.registry().require(agentId).equals(attempt.deadRecord());
				if (shouldRetryConnectedRespawn(attempt.connectedRespawn, replacementAlive, deadRecordCurrent)) {
					attempt.nextCommitAttemptEpochMs = nowEpochMs + 1_000L;
					LOGGER.warn("Could not publish connected respawn for agent {}; retrying in place", agentId, exception);
					continue;
				}
				pendingVerifiedRespawns.remove(agentId, attempt);
				rollbackVanillaRespawn(attempt);
				scheduleRecoveryRetry(agentId, nowEpochMs);
				LOGGER.warn("Could not complete verified respawn for agent {}", agentId, exception);
			}
		}
	}

	static boolean shouldRetryConnectedRespawn(
			boolean connectedRespawn,
			boolean replacementAlive,
			boolean deadRecordCurrent
	) {
		return connectedRespawn && replacementAlive && deadRecordCurrent;
	}

	private void releasePendingVerifiedRespawns() {
		Runnable[] cleanupSteps = List.copyOf(pendingVerifiedRespawns.values()).stream()
				.map(attempt -> (Runnable) () -> rollbackVanillaRespawn(attempt))
				.toArray(Runnable[]::new);
		pendingVerifiedRespawns.clear();
		runCleanupSteps(cleanupSteps);
	}

	/** Keeps a managed dead fake player connected so vanilla can replace it without leave/join broadcasts. */
	public boolean retainConnectedDeath(ServerPlayer player) {
		Objects.requireNonNull(player, "player must not be null");
		Optional<AgentRecord> matchedRecord = records().stream()
				.filter(record -> record.state() == dev.agaminggod.mineagen.agent.AgentLifecycleState.DEAD)
				.filter(record -> record.respawnPolicy() != dev.agaminggod.mineagen.agent.RespawnPolicy.REMOVE_ON_DEATH)
				.filter(record -> OfflineAgentPlayers.isManagedFakePlayer(player, record.agentId(), record.profile()))
				.findFirst();
		if (matchedRecord.isEmpty()) return false;
		AgentId agentId = matchedRecord.orElseThrow().agentId();
		OfflineAgentPlayers.retainConnectedDeath(player);
		retainedDeadPlayers().put(agentId, player);
		return true;
	}

	/** Identifiers a goal translation may use: the request's own, or what a refer-back request ("two more", "my gear back") means. */
	public List<String> draftCandidateIds(AgentRecord record, String request, List<String> spoken) {
		if (!GoalCompiler.refersBack(request)) return spoken;
		return dev.agaminggod.mineagen.server.goal.GoalDraftCandidates.ground(spoken, record.currentGoal(),
				itemsAtLastDeath().getOrDefault(record.agentId(), List.of()));
	}

	public boolean captureDeath(ServerPlayer player, DamageSource source) {
		Objects.requireNonNull(player, "player must not be null");
		Objects.requireNonNull(source, "source must not be null");
		Optional<AgentRecord> matchedRecord = records().stream()
				.filter(record -> OfflineAgentPlayers.isManagedFakePlayer(player, record.agentId(), record.profile()))
				.findFirst();
		if (matchedRecord.isEmpty()) return false;
		long now = System.currentTimeMillis();
		String cause;
		try {
			cause = source.getLocalizedDeathMessage(player).getString();
		} catch (RuntimeException ignored) {
			cause = "Agent died";
		}
		AgentInputRuntime.clear(server, matchedRecord.orElseThrow().agentId());
		// Before vanilla drops the inventory: this runs from ALLOW_DEATH.
		itemsAtLastDeath().put(matchedRecord.orElseThrow().agentId(), dev.agaminggod.mineagen.server.goal.GoalStartFacts.heldItemIds(player));
		AgentDeathSnapshot snapshot = deathSnapshot(player, cause, now);
		snapshot = new AgentDeathSnapshot(snapshot.cause(), snapshot.dimensionId(), snapshot.x(), snapshot.y(), snapshot.z(),
				snapshot.respawnDimensionId(), snapshot.respawnX(), snapshot.respawnY(), snapshot.respawnZ(), snapshot.respawnYaw(),
				snapshot.respawnPitch(), snapshot.respawnForced(), snapshot.gameMode(), snapshot.diedAtEpochMs(), snapshot.score(),
				Optional.of(AgentDeathCapture.detail(player, source)));
		return AgentDeathCapture.record(savedData.registry(), player.getUUID(), snapshot, now);
	}

	private static AgentDeathSnapshot deathSnapshot(ServerPlayer player, long now) {
		String cause;
		try {
			cause = player.getCombatTracker().getDeathMessage().getString();
		} catch (RuntimeException ignored) {
			cause = "Agent died";
		}
		return deathSnapshot(player, cause, now);
	}

	private static AgentDeathSnapshot deathSnapshot(ServerPlayer player, String cause, long now) {
		ServerPlayer.RespawnConfig config = player.getRespawnConfig();
		Optional<String> respawnDimension = Optional.empty();
		Optional<Double> respawnX = Optional.empty();
		Optional<Double> respawnY = Optional.empty();
		Optional<Double> respawnZ = Optional.empty();
		Optional<Float> respawnYaw = Optional.empty();
		Optional<Float> respawnPitch = Optional.empty();
		Optional<Boolean> respawnForced = Optional.empty();
		if (config != null) {
			var data = config.respawnData();
			respawnDimension = Optional.of(data.dimension().identifier().toString());
			respawnX = Optional.of((double) data.pos().getX());
			respawnY = Optional.of((double) data.pos().getY());
			respawnZ = Optional.of((double) data.pos().getZ());
			respawnYaw = Optional.of(data.yaw());
			respawnPitch = Optional.of(data.pitch());
			respawnForced = Optional.of(config.forced());
		}
		return new AgentDeathSnapshot(
				cause, player.level().dimension().identifier().toString(), player.getX(), player.getY(), player.getZ(),
				respawnDimension, respawnX, respawnY, respawnZ, respawnYaw, respawnPitch, respawnForced,
				player.gameMode.getGameModeForPlayer().getName(), now, java.util.OptionalInt.of(player.getScore())
		);
	}

	private void applyWorldIdentity(ServerPlayer player, AgentRecord record) {
		PlayerTeam hidden = server.getScoreboard().getPlayerTeam(LEGACY_HIDDEN_AGENT_TEAM);
		if (hidden != null && server.getScoreboard().getPlayersTeam(player.getScoreboardName()) == hidden) {
			server.getScoreboard().removePlayerFromTeam(player.getScoreboardName(), hidden);
		}
		player.setCustomName(Component.literal(AgentIdentity.displayNameTag(record.profile())));
		player.setCustomNameVisible(true);
		String stylePath = "agent/" + record.profile().visualIdentity().transportCode();
		ResourceKey<WaypointStyleAsset> style = ResourceKey.create(
				WaypointStyleAssets.ROOT_ID,
				Identifier.fromNamespaceAndPath("mineagen", stylePath)
		);
		var icon = player.waypointIcon();
		var untintedColor = Optional.of(0xFFFFFFFF);
		if (!style.equals(icon.style) || !untintedColor.equals(icon.color)) {
			var manager = player.level().getWaypointManager();
			manager.untrackWaypoint(player);
			icon.style = style;
			icon.color = untintedColor;
			manager.trackWaypoint(player);
		}
	}

	private record WorldIdentityApplication(ServerPlayer player, ServerLevel level, AgentProfile profile, long appliedAtEpochMs) { }

	private void removeHiddenWorldName(String playerName) {
		PlayerTeam team = server.getScoreboard().getPlayerTeam(LEGACY_HIDDEN_AGENT_TEAM);
		if (team != null && team.getPlayers().contains(playerName)) {
			server.getScoreboard().removePlayerFromTeam(playerName, team);
			if (team.getPlayers().isEmpty()) server.getScoreboard().removePlayerTeam(team);
		}
	}

	private boolean recoverOfflinePlayer(AgentRecord record, long now) {
		Optional<RecoverySpawn> recovery;
		try {
			Optional<AgentEntity> legacy = findAgentEntity(record.agentId());
			if (legacy.isPresent() && legacy.get().level() instanceof ServerLevel legacyLevel) {
				AgentEntity legacyEntity = legacy.get();
				Vec3 legacyPosition = legacyEntity.position();
				AgentRecoverySpawnPolicy.ChunkPosition chunk =
						AgentRecoverySpawnPolicy.chunkContaining(legacyPosition.x, legacyPosition.z);
				AgentEntityLocation legacyLocation = AgentEntityLocation.exact(
						legacyLevel.dimension().identifier().toString(),
						chunk.x(),
						chunk.z(),
						legacyPosition.x,
						legacyPosition.y,
						legacyPosition.z,
						legacyEntity.getYRot(),
						legacyEntity.getXRot()
				);
				legacy.get().discard();
				recovery = findRecoverySpawn(legacyLevel, legacyLocation);
			} else if (record.entityLocation().isPresent()) {
				AgentEntityLocation location = record.entityLocation().orElseThrow();
				recovery = findLevel(location.dimension())
						.flatMap(level -> findRecoverySpawn(level, location));
			} else {
				recovery = Optional.empty();
			}
			if (recovery.isEmpty()) {
				if (!spawnGroundReady(record.agentId())) return false;
				recovery = findOverworldSpawnRecovery();
			}
		} catch (RuntimeException exception) {
			LOGGER.warn("Could not search for a safe recovery position for agent {}", record.agentId().value(), exception);
			scheduleRecoveryRetry(record.agentId(), now);
			return false;
		}
		if (recovery.isEmpty()) {
			LOGGER.warn("No dry supported recovery position is available for agent {}", record.agentId().value());
			scheduleRecoveryRetry(record.agentId(), now);
			return false;
		}
		ServerLevel level = recovery.orElseThrow().level();
		Vec3 position = recovery.orElseThrow().position();
		try {
			OfflineAgentPlayers.spawn(
					server,
					record.agentId(),
					record.profile(),
					position,
					recovery.orElseThrow().yaw(),
					recovery.orElseThrow().pitch(),
					level.dimension(),
					record.profile().gameMode()
			);
			pendingPlayerSpawns.put(record.agentId(), now + PLAYER_SPAWN_TIMEOUT_MS);
			return true;
		} catch (RuntimeException exception) {
			LOGGER.warn("Could not request a recovery player spawn for agent {}", record.agentId().value(), exception);
			scheduleRecoveryRetry(record.agentId(), now);
			return false;
		}
	}

	private void scheduleRecoveryRetry(AgentId agentId, long now) {
		pendingPlayerSpawns.put(agentId, now + RECOVERY_RETRY_DELAY_MS);
	}

	/** Whether the ground {@link #recoverOfflinePlayer} looks at first for this bot is there; asks for it if not. */
	private boolean recoveryGroundReady(AgentRecord record) {
		// Its own place had no safe spot, so the world's spawn was asked for: no second long search before that is there.
		if (recoveryGround().getOrDefault(record.agentId(), Set.of()).contains(spawnGround())
				&& !spawnGroundReady(record.agentId())) return false;
		Optional<AgentEntity> legacy = findAgentEntity(record.agentId());
		if (legacy.isPresent() && legacy.get().level() instanceof ServerLevel level) {
			AgentRecoverySpawnPolicy.ChunkPosition chunk =
					AgentRecoverySpawnPolicy.chunkContaining(legacy.get().getX(), legacy.get().getZ());
			return groundReady(record.agentId(), level, chunk.x(), chunk.z());
		}
		Optional<AgentEntityLocation> location = record.entityLocation();
		Optional<ServerLevel> level = location.flatMap(at -> findLevel(at.dimension()));
		if (level.isEmpty()) return spawnGroundReady(record.agentId());
		return groundReady(record.agentId(), level.orElseThrow(), location.orElseThrow().chunkX(), location.orElseThrow().chunkZ());
	}

	private boolean spawnGroundReady(AgentId agentId) {
		AgentChunkTicket spawn = spawnGround();
		return groundReady(agentId, spawn.level(), spawn.position().x(), spawn.position().z());
	}

	private AgentChunkTicket spawnGround() {
		ServerLevel overworld = server.overworld();
		BlockPos spawn = overworld.getRespawnData().pos();
		return new AgentChunkTicket(overworld, new ChunkPos(spawn.getX() >> 4, spawn.getZ() >> 4));
	}

	/** The nine chunks a recovery search may look at. While one is missing they are loaded beside the game, and the world goes on. */
	private boolean groundReady(AgentId agentId, ServerLevel level, int chunkX, int chunkZ) {
		if (recoveryGroundLoaded(level, chunkX, chunkZ)) return true;
		AgentChunkTicket ticket = new AgentChunkTicket(level, new ChunkPos(chunkX, chunkZ));
		if (recoveryGround().computeIfAbsent(agentId, ignored -> new LinkedHashSet<>()).add(ticket)) {
			retainChunkTicket(ticket);
			LOGGER.info("Loading the ground where agent {} comes back", agentId.value());
		}
		return false;
	}

	static boolean recoveryGroundLoaded(ServerLevel level, int chunkX, int chunkZ) {
		for (int x = chunkX - RECOVERY_CHUNK_RADIUS; x <= chunkX + RECOVERY_CHUNK_RADIUS; x++) {
			for (int z = chunkZ - RECOVERY_CHUNK_RADIUS; z <= chunkZ + RECOVERY_CHUNK_RADIUS; z++) {
				if (level.getChunkSource().getChunkNow(x, z) == null) return false;
			}
		}
		return true;
	}

	/** A bot that stands in the world again holds its own ground; one that died or was removed needs none. */
	private void releaseUnneededRecoveryGround() {
		if (recoveryGround().isEmpty()) return;
		Set<AgentId> missing = new LinkedHashSet<>();
		for (AgentRecord record : records()) {
			if (record.state() != dev.agaminggod.mineagen.agent.AgentLifecycleState.DEAD
					&& findAgentPlayer(record.agentId()).isEmpty()) missing.add(record.agentId());
		}
		for (AgentId agentId : List.copyOf(recoveryGround().keySet())) {
			if (!missing.contains(agentId)) releaseRecoveryGround(agentId);
		}
	}

	private void releaseRecoveryGround(AgentId agentId) {
		Set<AgentChunkTicket> tickets = recoveryGround().remove(agentId);
		if (tickets != null) tickets.forEach(this::releaseChunkTicket);
	}

	private Optional<RecoverySpawn> findOverworldSpawnRecovery() {
		ServerLevel overworld = server.overworld();
		BlockPos spawn = overworld.getRespawnData().pos();
		return findRecoverySpawn(
				overworld,
				spawn.getX() >> 4,
				spawn.getZ() >> 4,
				java.util.OptionalInt.of(spawn.getY())
		);
	}

	private Optional<RecoverySpawn> findRecoverySpawn(
			ServerLevel level,
			int chunkX,
			int chunkZ,
			java.util.OptionalInt preferredY
	) {
		int centerX = (chunkX << 4) + 8;
		int centerZ = (chunkZ << 4) + 8;
		return findRecoverySpawn(level, chunkX, chunkZ, centerX, centerZ, preferredY, 0.0F, 0.0F);
	}

	private Optional<RecoverySpawn> findRecoverySpawn(ServerLevel level, AgentEntityLocation location) {
		Optional<ExactRecoveryCoordinates> exact = exactRecoveryCoordinates(
				location,
				(x, y, z) -> recoveryColumnAt(level, (int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z)).safe()
						&& recoveryBodySafe(level, x, y, z)
		);
		if (exact.isPresent()) {
			ExactRecoveryCoordinates coordinates = exact.orElseThrow();
			return Optional.of(new RecoverySpawn(
					level,
					new Vec3(coordinates.x(), coordinates.y(), coordinates.z()),
					coordinates.yaw(),
					coordinates.pitch()
			));
		}
		float yaw = (float) location.yaw().orElse(0.0D);
		float pitch = (float) location.pitch().orElse(0.0D);
		if (location.hasExactPosition()) {
			return findRecoverySpawn(
					level,
					location.chunkX(),
					location.chunkZ(),
					(int) Math.floor(location.exactX().orElseThrow()),
					(int) Math.floor(location.exactZ().orElseThrow()),
					location.blockY(),
					yaw,
					pitch
			);
		}
		return findRecoverySpawn(
				level,
				location.chunkX(),
				location.chunkZ(),
				(location.chunkX() << 4) + 8,
				(location.chunkZ() << 4) + 8,
				location.blockY(),
				yaw,
				pitch
		);
	}

	static Optional<ExactRecoveryCoordinates> exactRecoveryCoordinates(
			AgentEntityLocation location,
			RecoveryPositionSafety safety
	) {
		Objects.requireNonNull(location, "location must not be null");
		Objects.requireNonNull(safety, "safety must not be null");
		if (!location.hasExactPosition()) return Optional.empty();
		double x = location.exactX().orElseThrow();
		double y = location.exactY().orElseThrow();
		double z = location.exactZ().orElseThrow();
		if (!safety.safe(x, y, z)) {
			return Optional.empty();
		}
		return Optional.of(new ExactRecoveryCoordinates(
				x,
				y,
				z,
				(float) location.yaw().orElse(0.0D),
				(float) location.pitch().orElse(0.0D)
		));
	}

	private Optional<RecoverySpawn> findRecoverySpawn(
			ServerLevel level,
			int chunkX,
			int chunkZ,
			int preferredX,
			int preferredZ,
			java.util.OptionalInt preferredY,
			float yaw,
			float pitch
	) {
		int centerX = Math.max(chunkX << 4, Math.min(((chunkX + 1) << 4) - 1, preferredX));
		int centerZ = Math.max(chunkZ << 4, Math.min(((chunkZ + 1) << 4) - 1, preferredZ));
		Optional<RecoverySpawn> local = findRecoverySpawnInBounds(
				level,
				centerX,
				centerZ,
				chunkX << 4,
				((chunkX + 1) << 4) - 1,
				chunkZ << 4,
				((chunkZ + 1) << 4) - 1,
				preferredY,
				yaw,
				pitch
		);
		if (local.isPresent()) return local;

		int minX = (chunkX - RECOVERY_CHUNK_RADIUS) << 4;
		int maxX = ((chunkX + RECOVERY_CHUNK_RADIUS + 1) << 4) - 1;
		int minZ = (chunkZ - RECOVERY_CHUNK_RADIUS) << 4;
		int maxZ = ((chunkZ + RECOVERY_CHUNK_RADIUS + 1) << 4) - 1;
		return findRecoverySpawnInBounds(level, centerX, centerZ, minX, maxX, minZ, maxZ, preferredY, yaw, pitch);
	}

	private Optional<RecoverySpawn> findRecoverySpawnInBounds(
			ServerLevel level,
			int centerX,
			int centerZ,
			int minX,
			int maxX,
			int minZ,
			int maxZ,
			java.util.OptionalInt preferredY,
			float yaw,
			float pitch
	) {
		return AgentRecoverySpawnPolicy.selectNearestDryPosition(
				centerX, centerZ, minX, maxX, minZ, maxZ,
				(x, z) -> recoveryColumn(level, x, z, preferredY)
		).map(selected -> new RecoverySpawn(
				level,
				Vec3.atBottomCenterOf(new BlockPos(selected.x(), selected.y(), selected.z())),
				yaw,
				pitch
		));
	}

	private AgentRecoverySpawnPolicy.Column recoveryColumn(
			ServerLevel level,
			int x,
			int z,
			java.util.OptionalInt preferredY
	) {
		if (preferredY.isEmpty()) {
			var chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
			if (chunk == null) return new AgentRecoverySpawnPolicy.Column(level.getMinY(), false, false, false, false, false, false, false);
			return recoveryCenteredColumnAt(level, x, chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x & 15, z & 15) + 1, z);
		}
		// Reuse only the successful sample: a chunk load between the two searches can run world tasks,
		// so failed columns must be reconsidered.
		AgentRecoverySpawnPolicy.Column[] sampled = new AgentRecoverySpawnPolicy.Column[1];
		java.util.OptionalInt selected = AgentRecoverySpawnPolicy.selectNearestSafeY(
				preferredY.getAsInt(),
				level.getMinY() + 1,
				level.getMaxY() - 2,
				y -> {
					sampled[0] = recoveryCenteredColumnAt(level, x, y, z);
					return sampled[0].safe();
				}
		);
		if (selected.isEmpty()) {
			return new AgentRecoverySpawnPolicy.Column(
					preferredY.getAsInt(), false, false, false, false, false, false, false);
		}
		return sampled[0];
	}

	private AgentRecoverySpawnPolicy.Column recoveryCenteredColumnAt(ServerLevel level, int x, int y, int z) {
		AgentRecoverySpawnPolicy.Column column = recoveryColumnAt(level, x, y, z);
		if (!column.safe() || recoveryBodySafe(level, x + 0.5D, y, z + 0.5D)) return column;
		return new AgentRecoverySpawnPolicy.Column(y, false, false, false, false, false, false, false);
	}

	static boolean recoveryBodySafe(ServerLevel level, double x, double y, double z) {
		var body = McEntityTypes.PLAYER.getDimensions().makeBoundingBox(x, y, z);
		var border = level.getWorldBorder();
		if (body.minY < level.getMinY() || body.maxY > level.getMaxY()
				|| body.minX < border.getMinX() || body.maxX > border.getMaxX()
				|| body.minZ < border.getMinZ() || body.maxZ > border.getMaxZ()) return false;
		// Vanilla's collision iterator includes a one-block halo for protruding
		// shapes. hasChunk only proves ticket eligibility, not completed loading;
		// getChunkNow proves every queried chunk is resident without scheduling work.
		var halo = body.inflate(1.000001D);
		for (int chunkX = ((int) Math.floor(halo.minX)) >> 4; chunkX <= ((int) Math.floor(halo.maxX)) >> 4; chunkX++) {
			for (int chunkZ = ((int) Math.floor(halo.minZ)) >> 4; chunkZ <= ((int) Math.floor(halo.maxZ)) >> 4; chunkZ++) {
				if (level.getChunkSource().getChunkNow(chunkX, chunkZ) == null) return false;
			}
		}
		if (!level.noBlockCollision(null, body)) return false;
		for (BlockPos position : BlockPos.betweenClosed(
				BlockPos.containing(body.minX, body.minY, body.minZ),
				BlockPos.containing(Math.nextDown(body.maxX), Math.nextDown(body.maxY), Math.nextDown(body.maxZ)))) {
			var state = level.getBlockState(position);
			if (state.is(Blocks.FIRE) || state.is(Blocks.SOUL_FIRE) || !state.getFluidState().isEmpty()) return false;
		}
		return true;
	}

	private AgentRecoverySpawnPolicy.Column recoveryColumnAt(ServerLevel level, int x, int y, int z) {
		BlockPos feet = new BlockPos(x, y, z);
		BlockPos floor = feet.below();
		BlockPos head = feet.above();
		var floorState = level.getBlockState(floor);
		var feetState = level.getBlockState(feet);
		var headState = level.getBlockState(head);
		BlockPos floorSupport = floor.below();
		boolean safeFloor = floorState.isFaceSturdy(level, floor, Direction.UP)
				&& !floorState.is(Blocks.CACTUS)
				&& !floorState.is(Blocks.MAGMA_BLOCK)
				&& !floorState.is(Blocks.CAMPFIRE)
				&& !floorState.is(Blocks.SOUL_CAMPFIRE)
				&& !floorState.is(Blocks.POWDER_SNOW);
		boolean stableFloor = !(floorState.getBlock() instanceof FallingBlock)
				|| level.getBlockState(floorSupport).isFaceSturdy(level, floorSupport, Direction.UP);
		return new AgentRecoverySpawnPolicy.Column(
				feet.getY(),
				safeFloor,
				stableFloor,
				level.getFluidState(floor).isEmpty(),
				feetState.getCollisionShape(level, feet).isEmpty()
						&& !feetState.is(Blocks.FIRE) && !feetState.is(Blocks.SOUL_FIRE),
				level.getFluidState(feet).isEmpty(),
				headState.getCollisionShape(level, head).isEmpty()
						&& !headState.is(Blocks.FIRE) && !headState.is(Blocks.SOUL_FIRE),
				level.getFluidState(head).isEmpty()
		);
	}

	private record RecoverySpawn(ServerLevel level, Vec3 position, float yaw, float pitch) {
	}

	record ExactRecoveryCoordinates(double x, double y, double z, float yaw, float pitch) {
	}

	@FunctionalInterface
	interface RecoveryPositionSafety {
		boolean safe(double x, double y, double z);
	}

	public void maintainChunkTickets() {
		long now = System.currentTimeMillis();
		for (AgentRecord record : records()) {
			if (record.state() == dev.agaminggod.mineagen.agent.AgentLifecycleState.DEAD) {
				releaseChunkTicket(record.agentId());
				continue;
			}
			// Saved recovery coordinates don't prove a present body; restoring their ticket would undo reconciliation's release.
			maintainPresentBodyTicket(
					findAgentPlayer(record.agentId()).filter(ServerPlayer::isAlive)
							.filter(player -> record.entityUuid().filter(player.getUUID()::equals).isPresent()),
					player -> trackChunkTicket(record.agentId(), player, now),
					() -> releaseChunkTicket(record.agentId()));
		}
	}

	static <T> void maintainPresentBodyTicket(Optional<T> liveBody, java.util.function.Consumer<T> track, Runnable release) {
		liveBody.ifPresentOrElse(track, release);
	}

	public AgentRecord remove(String selector) {
		AgentRecord record = resolve(selector);
		Optional<ServerPlayer> player = findAgentPlayer(record.agentId());
		OfflineAgentPlayers.LegacyBodyMigration pendingLegacy = pendingLegacyMigrations().get(record.agentId());
		Optional<ServerPlayer> legacyPlayer = pendingLegacy == null
				? OfflineAgentPlayers.findLegacyPlayer(server, record.agentId(), record.profile(), record.entityUuid(),
						OfflineAgentPlayers.uuidsOwnedByOtherAgents(record.agentId(), records()))
				: Optional.of(pendingLegacy.legacyPlayer());
		retainedDeadPlayers().remove(record.agentId());
		itemsAtLastDeath().remove(record.agentId());
		PovSessionRuntime.onAgentRemoved(server, record.agentId());
		// While the agent is still registered, so its firing ends on the real body and its lease is returned.
		dev.agaminggod.mineagen.server.runtime.reflex.ReflexEngine.existing(server).ifPresent(reflexes -> reflexes.forget(record.agentId()));
		AgentInputRuntime.clear(server, record.agentId());
		long terminalRevision = record.goalRevision() == Long.MAX_VALUE
				? Long.MAX_VALUE
				: record.goalRevision() + 1L;
		AgentRecord removed = runtimeHooks.withinPublicationBoundary(() -> deleteAfterRequiredCleanup(
				() -> {
					player.ifPresent(OfflineAgentPlayers::remove);
					legacyPlayer.filter(legacy -> player.filter(legacy::equals).isEmpty())
							.ifPresent(OfflineAgentPlayers::remove);
				},
				() -> AgentRemovalCoordinator.removeRegistryFirst(
						savedData.registry(),
						record.agentId(),
						() -> {
							VanillaRespawnAttempt pendingRespawn = pendingVerifiedRespawns.remove(record.agentId());
							runCleanupSteps(
									// Claim delayed callbacks before rollback consumes their pending entry.
									() -> cancelPendingPlayerSpawn(record, pendingPlayerSpawns,
											cancelledPlayerSpawns, System.currentTimeMillis()),
									() -> {
										if (pendingRespawn != null) rollbackVanillaRespawn(pendingRespawn);
									},
									() -> releaseChunkTicket(record.agentId()),
									() -> pendingAgentRegistrations.remove(record.agentId()),
									() -> pendingEntityRecoveries.remove(record.agentId()),
									() -> pendingLegacyMigrations().remove(record.agentId()),
									() -> pendingLegacyCanonicalRemovals().remove(record.agentId()),
									() -> retainedDeadPlayers().remove(record.agentId()),
									() -> seenPlayers.remove(record.agentId()),
							() -> removeHiddenWorldName(OfflineAgentPlayers.playerName(
											record.agentId(), record.profile()))
							);
						},
						() -> runtimeHooks.onRemoved(record.agentId(), terminalRevision),
						failure -> LOGGER.warn("Post-delete cleanup failed for agent {}", record.agentId(), failure)
				)
		));
		runCleanupSteps(
				() -> lastLocationPersistenceEpochMs.remove(record.agentId()),
				() -> legacyBodyLookupAtEpochMs().remove(record.agentId()),
				() -> worldIdentityApplications().remove(record.agentId()),
				() -> savedData.clearConversationWake(record.agentId()),
				() -> savedData.clearGoalDrafts(record.agentId()),
				() -> savedData.bodiesRemoved(AgentSavedData.bodies(record)),
				() -> OfflineAgentPlayers.invalidateIdentity(record.agentId())
		);
		return removed;
	}

	static void cancelPendingPlayerSpawn(AgentRecord record, Map<AgentId, Long> pending,
			PendingSpawnCancellationLedger cancellations, long now) {
		if (pending.remove(record.agentId()) != null) {
			cancellations.record(record.agentId(), record.profile(), now);
		}
	}

	static <T> T deleteAfterRequiredCleanup(Runnable requiredCleanup, Supplier<T> durableDelete) {
		Objects.requireNonNull(requiredCleanup, "required cleanup must not be null").run();
		return Objects.requireNonNull(durableDelete, "durable delete must not be null").get();
	}

	public boolean toggleAutomaticProgress(String selector) {
		AgentRecord record = resolve(selector);
		boolean enabled = !record.automaticProgress();
		savedData.registry().setAutomaticProgress(record.agentId(), enabled, System.currentTimeMillis());
		return enabled;
	}

	public boolean automaticProgress(AgentId agentId) {
		return savedData.registry().require(agentId).automaticProgress();
	}

	public String displayName(AgentRecord target) {
		Objects.requireNonNull(target, "target must not be null");
		return AgentIdentity.displayNameTag(target.profile());
	}

	public AgentRecord resolve(String selector) {
		return savedData.registry().resolve(selector);
	}

	public List<AgentRecord> records() {
		return savedData.registry().records();
	}

	/** Records already published, or restored through the coordinator handshake, and safe to reference on the wire. */
	public List<AgentRecord> coordinatorVisibleRecords() {
		AgentRegistry registry = savedData.registry();
		synchronized (registry) {
			Set<AgentId> pending = Set.copyOf(pendingAgentRegistrations);
			List<AgentRecord> records = registry.records();
			if (pending.isEmpty()) return records;
			return records.stream().filter(record -> !pending.contains(record.agentId())).toList();
		}
	}

	public boolean isCoordinatorVisible(AgentId agentId) {
		Objects.requireNonNull(agentId, "agentId must not be null");
		return !pendingAgentRegistrations.contains(agentId) && savedData.registry().contains(agentId);
	}

	private void publishPendingRegistration(AgentRecord record) {
		try {
			runtimeHooks.withinPublicationBoundary(() -> {
				if (pendingAgentRegistrations.contains(record.agentId()) && runtimeHooks.onCreated(record)) {
					pendingAgentRegistrations.remove(record.agentId());
				}
				return null;
			});
		} catch (RuntimeException exception) {
			LOGGER.warn("Could not publish verified agent registration for {}", record.agentId(), exception);
		}
	}

	public List<String> selectors() {
		return savedData.registry().selectors();
	}

	public List<String> preferredSelectors() {
		return savedData.registry().preferredSelectors();
	}

	public AgentRegistry registry() {
		return savedData.registry();
	}

	public MinecraftServer server() {
		return server;
	}

	public Optional<AgentEntity> findAgentEntity(AgentId agentId) {
		AgentRecord record = savedData.registry().require(agentId);
		return findEntity(record)
				.filter(AgentEntity.class::isInstance)
				.map(AgentEntity.class::cast)
				.or(() -> findLoadedAgentEntity(agentId));
	}

	public Optional<ServerPlayer> findAgentPlayer(AgentId agentId) {
		AgentRecord record = savedData.registry().require(agentId);
		return OfflineAgentPlayers.find(server, agentId, record.profile());
	}

	private Optional<AgentEntity> findLoadedAgentEntity(AgentId agentId) {
		for (ServerLevel level : server.getAllLevels()) {
			for (Entity entity : level.getAllEntities()) {
				if (entity instanceof AgentEntity agentEntity
						&& agentEntity.getAgentId().filter(agentId::equals).isPresent()) {
					return Optional.of(agentEntity);
				}
			}
		}
		return Optional.empty();
	}

	private Optional<Entity> findEntity(AgentRecord record) {
		Optional<AgentEntityRecoveryTarget> recoveryTarget = AgentEntityRecoveryTarget.from(record);
		if (recoveryTarget.isPresent()) {
			AgentEntityRecoveryTarget target = recoveryTarget.orElseThrow();
			Optional<ServerLevel> level = findLevel(target.location().dimension());
			if (level.isPresent()) {
				Entity entity = level.orElseThrow().getEntity(target.entityUuid());
				if (entity != null) {
					return Optional.of(entity);
				}
			}
		}
		return record.entityUuid().flatMap(this::findEntity);
	}

	private Optional<Entity> findEntity(UUID entityUuid) {
		for (ServerLevel level : server.getAllLevels()) {
			for (Entity entity : level.getAllEntities()) {
				if (entity.getUUID().equals(entityUuid)) {
					return Optional.of(entity);
				}
			}
		}
		return Optional.empty();
	}

	private void restoreChunkTicket(AgentRecord record) {
		AgentEntityRecoveryTarget.from(record).ifPresent(target -> findLevel(target.location().dimension()).ifPresent(level -> {
			AgentChunkTicket current = chunkTickets.get(record.agentId());
			AgentChunkTicket recovered = new AgentChunkTicket(
					level,
					new ChunkPos(target.location().chunkX(), target.location().chunkZ())
			);
			if (recovered.equals(current)) {
				return;
			}
			retainChunkTicket(recovered);
			if (current != null) {
				releaseChunkTicket(current);
			}
			chunkTickets.put(record.agentId(), recovered);
		}));
	}

	private Optional<ServerLevel> findLevel(String dimension) {
		for (ServerLevel level : server.getAllLevels()) {
			if (level.dimension().identifier().toString().equals(dimension)) {
				return Optional.of(level);
			}
		}
		return Optional.empty();
	}

	private static AgentEntityLocation entityLocation(Entity entity) {
		if (!(entity.level() instanceof ServerLevel level)) {
			throw new AgentDomainException("AGENT_LEVEL_INVALID", "Agent is not in a server level");
		}
		ChunkPos position = entity.chunkPosition();
		return AgentEntityLocation.exact(
				level.dimension().identifier().toString(),
				position.x(),
				position.z(),
				entity.getX(),
				entity.getY(),
				entity.getZ(),
				entity.getYRot(),
				entity.getXRot()
		);
	}

	private void trackChunkTicket(AgentId agentId, Entity entity, long nowEpochMs) {
		if (!(entity.level() instanceof ServerLevel level)) {
			throw new AgentDomainException("AGENT_LEVEL_INVALID", "Agent is not in a server level");
		}
		ChunkPos position = entity.chunkPosition();
		AgentChunkTicket current = chunkTickets.get(agentId);
		boolean chunkChanged = current == null || current.level() != level || !current.position().equals(position);
		if (current != null && current.level() == level && current.position().equals(position)) {
			persistEntityLocation(agentId, entity, nowEpochMs, false);
			return;
		}
		AgentChunkTicket next = new AgentChunkTicket(level, position);
		retainChunkTicket(next);
		if (current != null) {
			releaseChunkTicket(current);
		}
		chunkTickets.put(agentId, next);
		persistEntityLocation(agentId, entity, nowEpochMs, chunkChanged);
	}

	private void persistEntityLocation(AgentId agentId, Entity entity, long nowEpochMs, boolean force) {
		long lastPersisted = lastLocationPersistenceEpochMs.getOrDefault(agentId, Long.MIN_VALUE);
		if (!shouldPersistEntityLocation(lastPersisted, nowEpochMs, force)) return;
		savedData.registry().updateEntityLocation(agentId, entityLocation(entity), nowEpochMs);
		lastLocationPersistenceEpochMs.put(agentId, nowEpochMs);
	}

	static boolean shouldPersistEntityLocation(long lastPersistedEpochMs, long nowEpochMs, boolean force) {
		return force || lastPersistedEpochMs == Long.MIN_VALUE
				|| nowEpochMs < lastPersistedEpochMs
				|| nowEpochMs - lastPersistedEpochMs >= LOCATION_PERSIST_INTERVAL_MS;
	}

	private void persistLiveAgentLocations() {
		long now = System.currentTimeMillis();
		for (AgentRecord record : records()) {
			// Carpet may retain a dead body or finish a recovery spawn before its registry commit.
			// Shutdown only flushes the committed living body; it cannot attach or respawn one.
			if (record.state() == dev.agaminggod.mineagen.agent.AgentLifecycleState.DEAD
					|| record.entityUuid().isEmpty()) continue;
			findAgentPlayer(record.agentId())
					.filter(ServerPlayer::isAlive)
					.filter(player -> record.entityUuid().orElseThrow().equals(player.getUUID()))
					.ifPresent(player ->
							persistEntityLocation(record.agentId(), player, now, true));
		}
	}

	private void releaseChunkTicket(AgentId agentId) {
		AgentChunkTicket removed = chunkTickets.remove(agentId);
		if (removed == null) {
			return;
		}
		releaseChunkTicket(removed);
	}

	private void retainChunkTicket(AgentChunkTicket ticket) {
		int references = chunkTicketReferences.getOrDefault(ticket, 0);
		if (references == 0) {
			ticket.level().getChunkSource().addTicketWithRadius(
					AGENT_TICKET_TYPE,
					ticket.position(),
					AGENT_TICKET_RADIUS
			);
		}
		chunkTicketReferences.put(ticket, references + 1);
	}

	private void releaseChunkTicket(AgentChunkTicket ticket) {
		Integer references = chunkTicketReferences.get(ticket);
		if (references == null) {
			return;
		}
		if (references > 1) {
			chunkTicketReferences.put(ticket, references - 1);
			return;
		}
		chunkTicketReferences.remove(ticket);
		ticket.level().getChunkSource().removeTicketWithRadius(
				AGENT_TICKET_TYPE,
				ticket.position(),
				AGENT_TICKET_RADIUS
		);
	}

	private void releaseChunkTickets() {
		Runnable[] cleanupSteps = List.copyOf(chunkTickets.keySet()).stream()
				.map(agentId -> (Runnable) () -> releaseChunkTicket(agentId))
				.toArray(Runnable[]::new);
		runCleanupSteps(cleanupSteps);
	}

	private record AgentChunkTicket(ServerLevel level, ChunkPos position) {
		private AgentChunkTicket {
			Objects.requireNonNull(level, "level must not be null");
			Objects.requireNonNull(position, "position must not be null");
		}
	}

	private final class ForwardingRuntimeHooks implements AgentRuntimeHooks {
		@Override
		public void onTransition(AgentTransition transition) {
			if (transition.cancelAction()) {
				findAgentPlayer(transition.after().agentId()).ifPresent(OfflineAgentPlayers::stop);
			}
			if (transition.after().state() == dev.agaminggod.mineagen.agent.AgentLifecycleState.PLANNING
					&& transition.before().state() != transition.after().state()) {
				AgentChatReporter.planning(AgentManager.this, transition.after());
			}
			runtimeHooks.onTransition(transition);
		}
	}
}
