package dev.agaminggod.mineagen.server;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import dev.agaminggod.mineagen.agent.AgentConstants;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentLifecycleState;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.agent.AgentRegistry;
import dev.agaminggod.mineagen.agent.AgentRegistrySnapshotCodec;
import dev.agaminggod.mineagen.agent.AgentTransition;
import dev.agaminggod.mineagen.server.conversation.PendingConversationWake;
import dev.agaminggod.mineagen.server.conversation.PendingConversationWakeCodec;
import dev.agaminggod.mineagen.server.goal.PendingGoalDraft;
import dev.agaminggod.mineagen.server.goal.PendingGoalDraftCodec;
import dev.agaminggod.mineagen.server.goal.AgentKillLedger;
import dev.agaminggod.mineagen.server.goal.AgentKillLedgerCodec;
import dev.agaminggod.mineagen.server.goal.OperatorConfirmationLedger;
import dev.agaminggod.mineagen.server.goal.OperatorConfirmationLedgerCodec;
import dev.agaminggod.mineagen.server.goal.SurvivalProgressLedger;
import dev.agaminggod.mineagen.server.goal.SurvivalProgressLedgerCodec;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AgentSavedData extends SavedData {
	private static final Logger LOGGER = LoggerFactory.getLogger(AgentSavedData.class);
	private static final String PAYLOAD_FIELD = "payload";
	private static final String PAYLOAD_CHUNKS_FIELD = "payload_chunks";
	private static final String CONVERSATION_WAKES_FIELD = "conversation_wakes";
	private static final String GOAL_DRAFTS_FIELD = "goal_drafts";
	private static final String KILL_LEDGER_CHUNKS_FIELD = "kill_ledger_chunks";
	private static final String SURVIVAL_PROGRESS_CHUNKS_FIELD = "survival_progress_chunks";
	private static final String OPERATOR_CONFIRMATION_CHUNKS_FIELD = "operator_confirmation_chunks";
	private static final AgentRegistrySnapshotCodec SNAPSHOT_CODEC = new AgentRegistrySnapshotCodec();
	private static final PendingConversationWakeCodec WAKE_CODEC = new PendingConversationWakeCodec();
	private static final PendingGoalDraftCodec DRAFT_CODEC = new PendingGoalDraftCodec();
	private static final AgentKillLedgerCodec KILL_LEDGER_CODEC = new AgentKillLedgerCodec();
	private static final SurvivalProgressLedgerCodec SURVIVAL_PROGRESS_CODEC = new SurvivalProgressLedgerCodec();
	private static final OperatorConfirmationLedgerCodec OPERATOR_CONFIRMATION_CODEC = new OperatorConfirmationLedgerCodec();
	private static final Codec<List<String>> WAKE_LIST_CODEC = ChunkedSavedPayload.boundedStringListCodec(
			AgentConstants.MAX_CONFIGURED_AGENTS, 256 * 1_024, 16 * 1_024 * 1_024,
			"Persisted conversation wakes"
	);
	private static final Codec<List<String>> DRAFT_LIST_CODEC = ChunkedSavedPayload.boundedStringListCodec(
			AgentConstants.MAX_CONFIGURED_AGENTS * 2, 256 * 1_024, 16 * 1_024 * 1_024,
			"Persisted goal drafts"
	);
	public record PendingDragonKill(UUID dragonId, String dimension, AgentId agentId, UUID goalId) {
		private static final Codec<PendingDragonKill> CODEC = RecordCodecBuilder.create(instance -> instance.group(
				Codec.STRING.xmap(UUID::fromString, UUID::toString).fieldOf("dragonId").forGetter(PendingDragonKill::dragonId),
				Codec.STRING.fieldOf("dimension").forGetter(PendingDragonKill::dimension),
				Codec.STRING.xmap(AgentId::parse, AgentId::toString).fieldOf("agentId").forGetter(PendingDragonKill::agentId),
				Codec.STRING.xmap(UUID::fromString, UUID::toString).fieldOf("goalId").forGetter(PendingDragonKill::goalId)
		).apply(instance, PendingDragonKill::new));
		boolean matches(AgentRecord record) {
			return record != null && agentId.equals(record.agentId())
					&& record.currentGoal().map(goal -> goal.goalId().equals(goalId)).orElse(false);
		}
	}
	private static final Codec<AgentSavedData> CODEC = RecordCodecBuilder.create(instance -> instance.group(
			ChunkedSavedPayload.legacyCodec().optionalFieldOf(PAYLOAD_FIELD, "").forGetter(data -> ""),
			ChunkedSavedPayload.chunksCodec().optionalFieldOf(PAYLOAD_CHUNKS_FIELD, List.of()).forGetter(data -> ChunkedSavedPayload.split(data.encodePayload())),
			WAKE_LIST_CODEC.optionalFieldOf(CONVERSATION_WAKES_FIELD, List.of()).forGetter(AgentSavedData::encodeConversationWakes),
			DRAFT_LIST_CODEC.optionalFieldOf(GOAL_DRAFTS_FIELD, List.of()).forGetter(AgentSavedData::encodeGoalDrafts),
			ChunkedSavedPayload.chunksCodec().optionalFieldOf(KILL_LEDGER_CHUNKS_FIELD, List.of()).forGetter(AgentSavedData::encodeKillLedger),
			ChunkedSavedPayload.chunksCodec().optionalFieldOf(SURVIVAL_PROGRESS_CHUNKS_FIELD, List.of()).forGetter(AgentSavedData::encodeSurvivalProgress),
			ChunkedSavedPayload.chunksCodec().optionalFieldOf(OPERATOR_CONFIRMATION_CHUNKS_FIELD, List.of()).forGetter(AgentSavedData::encodeOperatorConfirmations),
			PendingDragonKill.CODEC.listOf(0, 4096).optionalFieldOf("pending_dragon_kills", List.of()).forGetter(data -> List.copyOf(data.pendingDragonKills.values())),
			Codec.STRING.xmap(UUID::fromString, UUID::toString).listOf().optionalFieldOf("removed_bodies", List.of()).forGetter(data -> List.copyOf(data.removedBodies)),
			Codec.BOOL.optionalFieldOf("gone_for_good", false).forGetter(data -> data.goneForGood),
			Codec.STRING.xmap(UUID::fromString, UUID::toString).listOf().optionalFieldOf("player_bodies", List.of()).forGetter(data -> List.copyOf(data.playerBodies))
	).apply(instance, AgentSavedData::decodePayload));
	public static final SavedDataType<AgentSavedData> TYPE = new SavedDataType<>(
			Identifier.fromNamespaceAndPath("mineagen", "codex_agents"),
			AgentSavedData::new,
			CODEC,
			DataFixTypes.SAVED_DATA_COMMAND_STORAGE
	);

	private final AgentRegistry registry;
	private final Map<UUID, PendingDragonKill> pendingDragonKills = new LinkedHashMap<>();
	private final Map<AgentId, PendingConversationWake> conversationWakes = new LinkedHashMap<>();
	private final Map<UUID, PendingGoalDraft> goalDrafts = new LinkedHashMap<>();
	private final AgentKillLedger killLedger;
	private final SurvivalProgressLedger survivalProgress;
	private final OperatorConfirmationLedger operatorConfirmations;
	private AgentRuntimeHooks runtimeHooks = AgentRuntimeHooks.NO_OP;
	/** The bodies of agents that were removed: their player files still lie in the world. */
	private final Set<UUID> removedBodies = new LinkedHashSet<>();
	private boolean goneForGood;
	/** Bodies of agents, here or gone, that a real player came in with too: their files are that player's. */
	private final Set<UUID> playerBodies = new LinkedHashSet<>();
	/** What this version could not read of the saved file. */
	private List<String> leftOut = List.of();

	public AgentSavedData() {
		this(new AgentRegistry.Snapshot(
				AgentConstants.SCHEMA_VERSION,
				AgentConstants.DEFAULT_AGENT_LIMIT,
				AgentConstants.DEFAULT_QUEUE_LIMIT,
				List.of()
		));
	}

	private AgentSavedData(AgentRegistry.Snapshot snapshot) {
		this(snapshot, List.of(), List.of(), AgentKillLedger.emptySnapshot(), SurvivalProgressLedger.emptySnapshot(),
				OperatorConfirmationLedger.emptySnapshot(), List.of());
	}

	private AgentSavedData(
			AgentRegistry.Snapshot snapshot,
			List<PendingConversationWake> persistedWakes,
			List<PendingGoalDraft> persistedDrafts,
			AgentKillLedger.Snapshot persistedKillLedger,
			SurvivalProgressLedger.Snapshot persistedSurvivalProgress,
			OperatorConfirmationLedger.Snapshot persistedOperatorConfirmations,
			List<PendingDragonKill> persistedDragonKills
	) {
		for (PendingDragonKill pending : persistedDragonKills) pendingDragonKills.putIfAbsent(pending.dragonId(), pending);
		this.killLedger = new AgentKillLedger(persistedKillLedger, this::setDirty);
		this.survivalProgress = new SurvivalProgressLedger(persistedSurvivalProgress, this::setDirty);
		this.operatorConfirmations = new OperatorConfirmationLedger(persistedOperatorConfirmations, this::setDirty);
		if (persistedWakes.size() > snapshot.maxAgents()) {
			throw new AgentDomainException("INVALID_PERSISTED_CONVERSATION_WAKE", "Persisted conversation wake count exceeds the agent limit");
		}
		Map<AgentId, AgentRecord> records = new LinkedHashMap<>();
		for (AgentRecord record : snapshot.records()) records.put(record.agentId(), record);
		if (persistedDrafts.size() > snapshot.maxAgents() * 2) {
			throw new AgentDomainException("INVALID_PERSISTED_GOAL_DRAFT", "Persisted goal draft count exceeds the bounded limit");
		}
		boolean discardedDraft = false;
		for (PendingGoalDraft draft : persistedDrafts) {
			AgentRecord record = records.get(draft.agentId());
			if (record == null || !draft.matches(record) || goalDrafts.containsKey(draft.draftId())) {
				discardedDraft = true;
				continue;
			}
			goalDrafts.put(draft.draftId(), draft);
		}
		boolean discardedWake = false;
		for (PendingConversationWake wake : persistedWakes) {
			AgentRecord record = records.get(wake.event().agentId());
			if (record == null || !wake.matches(record) || !record.state().isReloadUncertain()
					|| conversationWakes.containsKey(record.agentId())
					|| conversationWakes.values().stream().anyMatch(existing -> existing.transactionId().equals(wake.transactionId()))) {
				discardedWake = true;
				continue;
			}
			conversationWakes.put(record.agentId(), wake);
		}
		boolean recoveredUncertainState = snapshot.records().stream()
				.anyMatch(record -> record.state().isReloadUncertain());
		this.registry = AgentRegistry.restore(
				snapshot,
				this::setDirty,
				this::dispatchTransition,
				System.currentTimeMillis(),
				conversationWakes.keySet()
		);
		if (recoveredUncertainState || discardedWake || discardedDraft) {
			setDirty();
		}
	}

	public static AgentSavedData get(MinecraftServer server) {
		Objects.requireNonNull(server, "server must not be null");
		SavedDataStorage storage = server.overworld().getDataStorage();
		AgentSavedData saved = storage.get(TYPE);
		if (saved == null) {
			// Minecraft reads a file it can't understand as nothing, and the next save would write an empty list over it.
			keepUnread(server, "any agent of this world, so it starts with none");
			return storage.computeIfAbsent(TYPE);
		}
		if (!saved.leftOut.isEmpty()) {
			keepUnread(server, String.join(", ", saved.leftOut));
			saved.leftOut = List.of();
		}
		return saved;
	}

	private static void keepUnread(MinecraftServer server, String what) {
		try {
			Path kept = keepUnread(savedFile(server.getWorldPath(LevelResource.ROOT)));
			if (kept == null) return;
			LOGGER.error("Mineagen could not read {}. The saved file is kept as {}. To get back what is missing, stop the server, put back the "
					+ "Mineagen version you had before, rename that file to codex_agents.dat and start.", what, kept);
		} catch (IOException | RuntimeException exception) {
			LOGGER.error("Mineagen could not read {}, and could not keep a copy of the saved file either", what, exception);
		}
	}

	/** Named after the time the file was written, so the same file is kept once. Null when there is no file: a new world. */
	static Path keepUnread(Path file) throws IOException {
		if (!Files.isRegularFile(file)) return null;
		String written = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(java.time.ZoneId.systemDefault())
				.format(Files.getLastModifiedTime(file).toInstant());
		Path kept = file.resolveSibling("codex_agents-unread-" + written + ".dat");
		if (!Files.exists(kept)) Files.copy(file, kept, StandardCopyOption.COPY_ATTRIBUTES);
		return kept;
	}

	/** Where Minecraft keeps what {@link #TYPE} and the mod's other saved data hold. */
	static Path savedFolder(Path world) {
		return DimensionType.getStorageFolder(Level.OVERWORLD, world).resolve(LevelResource.DATA.id()).resolve(TYPE.id().getNamespace());
	}

	static Path savedFile(Path world) {
		return savedFolder(world).resolve(TYPE.id().getPath() + ".dat");
	}

	synchronized void bodiesRemoved(Collection<UUID> bodies) {
		bodies.stream().filter(body -> !playerBodies.contains(body)).forEach(removedBodies::add);
		goneForGood = false;
		setDirty();
	}

	/**
	 * A real player can come in with an agent's body, for example under its name on a server that does not check accounts.
	 * Its files hold that player's things from then on, whether the agent is still here or long gone.
	 */
	synchronized void playerJoined(UUID body) {
		if (!removedBodies.contains(body) && !bodiesInUse().contains(body)) return;
		removedBodies.remove(body);
		if (playerBodies.add(body)) setDirty();
	}

	/** Nothing of Mineagen is to stay in this world once the server has stopped, unless an agent is here again by then. */
	synchronized void leaveForGood() {
		goneForGood = true;
		setDirty();
	}

	synchronized boolean leavesForGood() {
		return goneForGood && registry.records().isEmpty();
	}

	synchronized Set<UUID> removedBodies() {
		return Set.copyOf(removedBodies);
	}

	private Set<UUID> bodiesInUse() {
		return registry.records().stream().flatMap(record -> bodies(record).stream()).collect(Collectors.toSet());
	}

	static Set<UUID> bodies(AgentRecord record) {
		Set<UUID> bodies = new LinkedHashSet<>();
		bodies.add(OfflineAgentPlayers.offlineUuid(record.agentId(), record.profile()));
		record.entityUuid().ifPresent(bodies::add);
		return bodies;
	}

	public static Path actionJournalPath(MinecraftServer server) {
		Objects.requireNonNull(server, "server must not be null");
		return server.getWorldPath(LevelResource.ROOT).resolve("data").resolve("mineagen-action-journal.json");
	}

	public AgentRegistry registry() {
		return registry;
	}

	public AgentKillLedger killLedger() {
		return killLedger;
	}

	public void stageDragonKill(PendingDragonKill pending) {
		pendingDragonKills.values().removeIf(entry -> !entry.matches(registry.records().stream()
				.filter(record -> record.agentId().equals(entry.agentId())).findFirst().orElse(null)));
		if (pendingDragonKills.size() >= 4096 && !pendingDragonKills.containsKey(pending.dragonId())) {
			throw new AgentDomainException("PENDING_KILL_LIMIT", "Too many pending dragon deaths");
		}
		pendingDragonKills.putIfAbsent(pending.dragonId(), pending);
		setDirty();
	}

	/** Only call for terminal removal; chunk unload and server shutdown retain pending credit. */
	public Optional<AgentId> finishDragonKill(UUID dragonId, String dimension, boolean completed) {
		PendingDragonKill pending = pendingDragonKills.get(dragonId);
		if (pending == null || !pending.dimension().equals(dimension)) return Optional.empty();
		pendingDragonKills.remove(dragonId);
		setDirty();
		AgentRecord record = registry.records().stream().filter(entry -> entry.agentId().equals(pending.agentId())).findFirst().orElse(null);
		return completed && pending.matches(record) ? Optional.of(pending.agentId()) : Optional.empty();
	}

	public SurvivalProgressLedger survivalProgress() {
		return survivalProgress;
	}

	public OperatorConfirmationLedger operatorConfirmations() {
		return operatorConfirmations;
	}

	public void setRuntimeHooks(AgentRuntimeHooks runtimeHooks) {
		this.runtimeHooks = Objects.requireNonNull(runtimeHooks, "runtimeHooks must not be null");
	}

	private String encodePayload() {
		return SNAPSHOT_CODEC.encode(registry.snapshot());
	}

	private synchronized List<String> encodeConversationWakes() {
		return conversationWakes.values().stream().map(WAKE_CODEC::encode).toList();
	}

	private synchronized List<String> encodeGoalDrafts() {
		return goalDrafts.values().stream().map(DRAFT_CODEC::encode).toList();
	}

	private List<String> encodeKillLedger() {
		return ChunkedSavedPayload.split(KILL_LEDGER_CODEC.encode(killLedger.snapshot()));
	}

	private List<String> encodeSurvivalProgress() {
		return ChunkedSavedPayload.split(SURVIVAL_PROGRESS_CODEC.encode(survivalProgress.snapshot()));
	}

	private List<String> encodeOperatorConfirmations() {
		return ChunkedSavedPayload.split(OPERATOR_CONFIRMATION_CODEC.encode(operatorConfirmations.snapshot()));
	}

	private static AgentSavedData decodePayload(
			String legacyPayload,
			List<String> chunks,
			List<String> encodedWakes,
			List<String> encodedDrafts,
			List<String> killLedgerChunks,
			List<String> survivalProgressChunks,
			List<String> operatorConfirmationChunks,
			List<PendingDragonKill> persistedDragonKills,
			List<UUID> removedBodies,
			boolean goneForGood,
			List<UUID> playerBodies
	) {
		List<String> leftOut = new ArrayList<>();
		AgentSavedData saved = new AgentSavedData(
				SNAPSHOT_CODEC.decode(ChunkedSavedPayload.join(legacyPayload, chunks), leftOut::add),
				readEach(encodedWakes, WAKE_CODEC::decode, "a message to an agent", leftOut),
				readEach(encodedDrafts, DRAFT_CODEC::decode, "an unconfirmed task", leftOut),
				readLedger(killLedgerChunks, KILL_LEDGER_CODEC::decode, AgentKillLedger.emptySnapshot(), "the count of kills", leftOut),
				readLedger(survivalProgressChunks, SURVIVAL_PROGRESS_CODEC::decode, SurvivalProgressLedger.emptySnapshot(),
						"the count of nights survived", leftOut),
				readLedger(operatorConfirmationChunks, OPERATOR_CONFIRMATION_CODEC::decode, OperatorConfirmationLedger.emptySnapshot(),
						"the tasks a player confirmed", leftOut),
				persistedDragonKills
		);
		saved.removedBodies.addAll(removedBodies);
		saved.goneForGood = goneForGood;
		saved.playerBodies.addAll(playerBodies);
		saved.leftOut = List.copyOf(leftOut);
		return saved;
	}

	private static <T> List<T> readEach(List<String> encoded, Function<String, T> read, String what, List<String> leftOut) {
		List<T> values = new ArrayList<>(encoded.size());
		for (String one : encoded) {
			try {
				values.add(read.apply(one));
			} catch (RuntimeException unreadable) {
				leftOut.add(what + " (" + unreadable.getMessage() + ")");
			}
		}
		return values;
	}

	private static <T> T readLedger(List<String> chunks, Function<String, T> read, T empty, String what, List<String> leftOut) {
		if (chunks.isEmpty()) return empty;
		try {
			return read.apply(ChunkedSavedPayload.join("", chunks));
		} catch (RuntimeException unreadable) {
			leftOut.add(what + " (" + unreadable.getMessage() + ")");
			return empty;
		}
	}

	/** For checks: what {@link #get} would find in a file that holds this. */
	static Codec<AgentSavedData> codec() {
		return CODEC;
	}

	List<String> leftOut() {
		return leftOut;
	}

	public synchronized void stageGoalDraft(PendingGoalDraft draft) {
		Objects.requireNonNull(draft, "draft must not be null");
		AgentRecord record = registry.records().stream()
				.filter(candidate -> candidate.agentId().equals(draft.agentId()))
				.findFirst()
				.orElse(null);
		if (record == null) {
			throw new AgentDomainException("UNKNOWN_AGENT", "Goal draft target does not exist");
		}
		if (!draft.matches(record)) {
			throw new AgentDomainException("STALE_GOAL_DRAFT", "Goal draft no longer matches the target goal revision");
		}
		if (goalDrafts.containsKey(draft.draftId())) {
			throw new AgentDomainException("DUPLICATE_GOAL_DRAFT", "Goal draft identity already exists");
		}
		goalDrafts.entrySet().removeIf(entry -> entry.getValue().agentId().equals(draft.agentId())
				&& entry.getValue().requestingPlayerId().equals(draft.requestingPlayerId()));
		pruneStaleGoalDrafts();
		if (goalDrafts.size() >= registry.maxAgents() * 2) {
			throw new AgentDomainException("GOAL_DRAFT_LIMIT_REACHED", "Too many pending goal clarifications");
		}
		goalDrafts.put(draft.draftId(), draft);
		setDirty();
	}

	private void pruneStaleGoalDrafts() {
		Map<AgentId, AgentRecord> currentRecords = new LinkedHashMap<>();
		for (AgentRecord record : registry.records()) currentRecords.put(record.agentId(), record);
		boolean removed = goalDrafts.entrySet().removeIf(entry -> {
			PendingGoalDraft pending = entry.getValue();
			AgentRecord current = currentRecords.get(pending.agentId());
			return current == null || !pending.matches(current);
		});
		if (removed) setDirty();
	}

	public synchronized List<PendingGoalDraft> goalDrafts() {
		return List.copyOf(goalDrafts.values());
	}

	public synchronized Optional<PendingGoalDraft> goalDraft(UUID draftId) {
		return Optional.ofNullable(goalDrafts.get(Objects.requireNonNull(draftId, "draftId must not be null")));
	}

	public synchronized PendingGoalDraft updateGoalDraftProposal(
			UUID draftId,
			AgentId agentId,
			dev.agaminggod.mineagen.agent.goal.GoalPredicate predicate
	) {
		Objects.requireNonNull(draftId, "draftId must not be null");
		Objects.requireNonNull(agentId, "agentId must not be null");
		Objects.requireNonNull(predicate, "predicate must not be null");
		PendingGoalDraft draft = goalDrafts.get(draftId);
		if (draft == null) throw new AgentDomainException("UNKNOWN_GOAL_DRAFT", "Goal draft does not exist");
		if (!draft.agentId().equals(agentId)) throw new AgentDomainException("GOAL_DRAFT_AGENT_MISMATCH", "Goal draft belongs to another agent");
		if (!draft.intent().acceptsCoordinatorProposal()) {
			throw new AgentDomainException("GOAL_DRAFT_INTENT_MISMATCH", "Only translation drafts accept coordinator proposals");
		}
		AgentRecord record = registry.records().stream()
				.filter(candidate -> candidate.agentId().equals(agentId)).findFirst()
				.orElseThrow(() -> new AgentDomainException("UNKNOWN_AGENT", "Goal draft target does not exist"));
		if (!draft.matches(record)) throw new AgentDomainException("STALE_GOAL_DRAFT", "Goal draft no longer matches the target goal revision");
		if (draft.proposedPredicate().isPresent()) {
			if (draft.proposedPredicate().orElseThrow().equals(predicate)) return draft;
			throw new AgentDomainException("GOAL_DRAFT_PROPOSAL_CONFLICT", "Goal draft already has a different proposal");
		}
		PendingGoalDraft updated = draft.withProposedPredicate(predicate);
		goalDrafts.put(draftId, updated);
		setDirty();
		return updated;
	}

	public synchronized boolean removeGoalDraft(UUID draftId) {
		boolean removed = goalDrafts.remove(Objects.requireNonNull(draftId, "draftId must not be null")) != null;
		if (removed) setDirty();
		return removed;
	}

	public synchronized void clearGoalDrafts(AgentId agentId) {
		Objects.requireNonNull(agentId, "agentId must not be null");
		if (goalDrafts.entrySet().removeIf(entry -> entry.getValue().agentId().equals(agentId))) setDirty();
	}

	public synchronized void stageConversationWake(PendingConversationWake wake) {
		Objects.requireNonNull(wake, "wake must not be null");
		PendingConversationWake existing = conversationWakes.get(wake.event().agentId());
		if (existing != null) {
			throw new AgentDomainException("CONVERSATION_WAKE_PENDING", "Agent already has a pending conversation wake");
		}
		if (conversationWakes.values().stream().anyMatch(value -> value.transactionId().equals(wake.transactionId()))) {
			throw new AgentDomainException("DUPLICATE_CONVERSATION_WAKE", "Conversation wake transaction already exists");
		}
		conversationWakes.put(wake.event().agentId(), wake);
		setDirty();
	}

	/** A direct new task supersedes the prior goal's durable message, preserving it for rollback. */
	public synchronized Optional<PendingConversationWake> stageConversationWakeReplacingPrior(PendingConversationWake wake) {
		Objects.requireNonNull(wake, "wake must not be null");
		PendingConversationWake previous = conversationWakes.get(wake.event().agentId());
		if (previous == null) {
			stageConversationWake(wake);
			return Optional.empty();
		}
		if (previous.goalRevision() != wake.event().goalRevision()) {
			throw new AgentDomainException("STALE_REVISION", "Prior conversation wake does not match the task being replaced");
		}
		if (conversationWakes.values().stream().anyMatch(value -> value.transactionId().equals(wake.transactionId()))) {
			throw new AgentDomainException("DUPLICATE_CONVERSATION_WAKE", "Conversation wake transaction already exists");
		}
		conversationWakes.put(wake.event().agentId(), wake);
		setDirty();
		return Optional.of(previous);
	}

	public synchronized void rollbackConversationWake(UUID transactionId) {
		Objects.requireNonNull(transactionId, "transactionId must not be null");
		AgentId target = conversationWakes.entrySet().stream()
				.filter(entry -> entry.getValue().transactionId().equals(transactionId))
				.map(Map.Entry::getKey)
				.findFirst()
				.orElse(null);
		if (target != null) {
			conversationWakes.remove(target);
			setDirty();
		}
	}

	public synchronized boolean acknowledgeConversationWake(UUID transactionId, AgentId agentId, long goalRevision) {
		PendingConversationWake wake = conversationWakes.get(Objects.requireNonNull(agentId, "agentId must not be null"));
		if (wake == null) return false;
		if (!wake.transactionId().equals(Objects.requireNonNull(transactionId, "transactionId must not be null"))
				|| wake.goalRevision() != goalRevision) {
			throw new AgentDomainException("CONVERSATION_WAKE_MISMATCH", "Conversation wake acknowledgement does not match the durable transaction");
		}
		if (!wake.acknowledged()) {
			conversationWakes.put(agentId, wake.acknowledge());
			setDirty();
		}
		return true;
	}

	public synchronized Optional<PendingConversationWake> conversationWake(AgentId agentId) {
		return Optional.ofNullable(conversationWakes.get(Objects.requireNonNull(agentId, "agentId must not be null")));
	}

	public synchronized List<PendingConversationWake> conversationWakes() {
		return List.copyOf(conversationWakes.values());
	}

	public synchronized void clearConversationWake(AgentId agentId) {
		if (conversationWakes.remove(Objects.requireNonNull(agentId, "agentId must not be null")) != null) setDirty();
	}

	private void dispatchTransition(AgentTransition transition) {
		clearSupersededConversationWake(transition.after());
		if (transition.before().state() != AgentLifecycleState.DEAD
				&& transition.after().state() == AgentLifecycleState.DEAD) {
			survivalProgress.resetAgent(transition.after().agentId());
		}
		try {
			runtimeHooks.onTransition(transition);
		} catch (RuntimeException exception) {
			LOGGER.error("Agent runtime transition hook failed for {}", transition.after().agentId(), exception);
		}
	}

	private synchronized void clearSupersededConversationWake(AgentRecord record) {
		PendingConversationWake wake = conversationWakes.get(record.agentId());
		if (wake != null && (!wake.matches(record) || !record.state().isActive())) {
			conversationWakes.remove(record.agentId());
			setDirty();
		}
	}
}
