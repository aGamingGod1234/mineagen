package dev.agaminggod.mineagen.server.bridge;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.protocol.ActionType;
import dev.agaminggod.mineagen.protocol.ProtocolCodec;
import dev.agaminggod.mineagen.server.runtime.ActionProvenance;
import dev.agaminggod.mineagen.server.runtime.ServerActionObservation;
import dev.agaminggod.mineagen.server.runtime.ServerActionRequest;
import dev.agaminggod.mineagen.server.runtime.ServerActionResult;
import dev.agaminggod.mineagen.server.runtime.ServerActionState;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.zip.CRC32C;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class DurableActionJournal implements AutoCloseable {
	static final int MAX_ENTRIES = 4_096;
	private static final int SCHEMA_VERSION = 1;
	private static final Gson OBSERVATION_CODEC = new GsonBuilder().serializeNulls().create();
	private static final byte[] LOG_HEADER = "AAAJNL2\n".getBytes(StandardCharsets.US_ASCII);
	private static final int FRAME_HEADER_BYTES = Integer.BYTES * 2;
	private static final int MAX_FRAME_BYTES = 64 * 1024 * 1024;
	/** Marks a frame of a file that is forced as a whole before it becomes the journal. */
	private static final long ALL_FORCED = -1L;
	private static final Logger LOGGER = LoggerFactory.getLogger(DurableActionJournal.class);
	private static final Object TOMBSTONE = new Object();
	private final Path path;
	private final int maximumEntries;
	private final int compactionEventLimit;
	private final AppendHook appendHook;
	/** Null for a journal in memory. */
	private final JournalDiskSync diskSync;
	private LinkedHashMap<ActionKey, Entry> entries;
	private final Map<ProvenanceKey, ActionKey> provenanceIndex = new HashMap<>();
	private final LinkedHashSet<ActionKey> acknowledgedKeys = new LinkedHashSet<>();
	private final Map<AgentId, LinkedHashSet<ActionKey>> keysByAgent = new HashMap<>();
	// Only this tick's changes are staged, never a copy of every entry.
	private LinkedHashMap<ActionKey, Object> stagedOverrides;
	private Map<ProvenanceKey, ActionKey> stagedProvenanceAdded;
	private Set<ProvenanceKey> stagedProvenanceRemoved;
	private int stagedSizeDelta;
	private final List<Mutation> pendingTickMutations = new ArrayList<>();
	// Server-thread ACKs survive failed commits, bounded by the retained journal identities.
	private final LinkedHashSet<ActionKey> pendingAcknowledgements = new LinkedHashSet<>();
	private int persistedEventCount;
	private long persistedBytes;
	// Hash committed bytes incrementally; only channel recovery/reopening rereads the prefix.
	private MessageDigest committedPrefix;
	// Only this instance's failed frame may be discarded during a live retry.
	private byte[] failedAppendFrame;
	private FileChannel persistentChannel;
	private long appendCount;
	private long compactionCount;
	private long appendNanos;
	private long slowestAppendNanos;
	private long compactionNanos;
	private long slowestCompactionNanos;
	private boolean closed;

	private record ProvenanceKey(AgentId agentId, UUID logicalGoalId, ActionProvenance provenance) {
		static ProvenanceKey from(ServerActionRequest request, UUID logicalGoalId) {
			return new ProvenanceKey(request.agentId(), logicalGoalId, request.provenance());
		}

		static ProvenanceKey from(Entry entry) {
			return new ProvenanceKey(entry.request().agentId(), entry.logicalGoalId(), entry.request().provenance());
		}
	}

	private DurableActionJournal(Path path, int maximumEntries, int compactionEventLimit, Loaded loaded, AppendHook appendHook,
			JournalDiskSync.Force force) {
		this.path = path;
		this.maximumEntries = maximumEntries;
		this.compactionEventLimit = compactionEventLimit;
		this.appendHook = appendHook;
		this.diskSync = path == null ? null : new JournalDiskSync(path, force, loaded.forcedBytes());
		this.entries = loaded.entries();
		this.persistedEventCount = loaded.eventCount();
		this.persistedBytes = loaded.persistedBytes();
		this.committedPrefix = loaded.committedPrefix();
		rebuildIndices();
	}

	private void rebuildIndices() {
		provenanceIndex.clear();
		acknowledgedKeys.clear();
		keysByAgent.clear();
		for (Map.Entry<ActionKey, Entry> e : entries.entrySet()) {
			ActionKey key = e.getKey();
			Entry entry = e.getValue();
			provenanceIndex.put(ProvenanceKey.from(entry), key);
			if (entry.phase() == Phase.ACKNOWLEDGED) acknowledgedKeys.add(key);
			keysByAgent.computeIfAbsent(key.agentId(), k -> new LinkedHashSet<>()).add(key);
		}
	}

	static DurableActionJournal open(Path path) {
		return open(path, MAX_ENTRIES);
	}

	static DurableActionJournal open(Path path, int maximumEntries) {
		return open(path, maximumEntries, Math.max(128, maximumEntries * 4));
	}

	static DurableActionJournal open(Path path, int maximumEntries, int compactionEventLimit) {
		return open(path, maximumEntries, compactionEventLimit, AppendHook.NONE, JournalDiskSync.Force.DISK);
	}

	static DurableActionJournal open(Path path, int maximumEntries, int compactionEventLimit, AppendHook appendHook,
			JournalDiskSync.Force force) {
		Objects.requireNonNull(path, "path must not be null");
		Objects.requireNonNull(appendHook, "appendHook must not be null");
		Objects.requireNonNull(force, "force must not be null");
		if (maximumEntries <= 0) throw new IllegalArgumentException("maximumEntries must be positive");
		if (compactionEventLimit <= 0) throw new IllegalArgumentException("compactionEventLimit must be positive");
		Path normalized = path.toAbsolutePath().normalize();
		Loaded loaded = read(normalized, maximumEntries);
		if (loaded.legacy()) {
			writeSnapshot(normalized, loaded.entries());
			loaded = read(normalized, maximumEntries);
		} else if (loaded.persistedBytes() >= 0L && Files.exists(normalized)) {
			truncateTail(normalized, loaded.persistedBytes());
		}
		DurableActionJournal journal = new DurableActionJournal(normalized, maximumEntries, compactionEventLimit, loaded, appendHook, force);
		// A process that crashed may have left frames the disk never got.
		if (loaded.persistedBytes() > loaded.forcedBytes() && forced()) journal.diskSync.request(loaded.persistedBytes());
		return journal;
	}

	static DurableActionJournal inMemory() {
		return new DurableActionJournal(null, MAX_ENTRIES, Integer.MAX_VALUE,
				new Loaded(new LinkedHashMap<>(), 0, 0L, 0L, false, newDigest()), AppendHook.NONE, JournalDiskSync.Force.DISK);
	}

	synchronized void accept(ServerActionRequest request, UUID logicalGoalId) {
		Mutation mutation = acceptanceMutation(request, logicalGoalId, false);
		persist(mutation);
	}

	/** Actions stay gated until the next journal group is forced. */
	synchronized void acceptForTick(ServerActionRequest request, UUID logicalGoalId) {
		Mutation mutation = acceptanceMutation(request, logicalGoalId, true);
		stageTickMutation(mutation);
	}

	private Mutation acceptanceMutation(ServerActionRequest request, UUID logicalGoalId, boolean useStaged) {
		Objects.requireNonNull(request, "request must not be null");
		ActionKey key = ActionKey.from(request);
		Entry prior = useStaged ? lookupTickEntry(key) : entries.get(key);
		if (prior != null) {
			if (!prior.request().equals(request) || !Objects.equals(prior.logicalGoalId(), logicalGoalId)) {
				throw new AgentDomainException("ACTION_PROVENANCE_MISMATCH", "Action ID is already bound to a different durable request");
			}
			throw new AgentDomainException("ACTION_REPLAY", "Action ID has already been durably accepted");
		}
		ProvenanceKey pKey = ProvenanceKey.from(request, logicalGoalId);
		ActionKey boundKey = lookupProvenance(pKey, useStaged);
		if (boundKey != null) {
			throw new AgentDomainException("ACTION_REPLAY", "Program step is already bound to action ID " + boundKey.actionId());
		}
		List<ActionKey> removed = admissionRemovals(useStaged);
		Entry accepted = new Entry(request, logicalGoalId, Phase.ACCEPTED, null);
		return new Mutation(removed, List.of(accepted), List.of(), List.of());
	}

	private ActionKey lookupProvenance(ProvenanceKey pKey, boolean useStaged) {
		if (useStaged && stagedOverrides != null) {
			if (stagedProvenanceAdded != null) {
				ActionKey added = stagedProvenanceAdded.get(pKey);
				if (added != null) return added;
			}
			if (stagedProvenanceRemoved != null && stagedProvenanceRemoved.contains(pKey)) {
				return null;
			}
		}
		return provenanceIndex.get(pKey);
	}

	synchronized boolean terminalIfAccepted(ServerActionResult result) {
		Objects.requireNonNull(result, "result must not be null");
		if (entries.get(ActionKey.from(result)) == null) return false;
		terminal(result);
		return true;
	}

	/** Forced at the next tick boundary before it can be published. */
	synchronized boolean terminalIfAcceptedForTick(ServerActionResult result) {
		Objects.requireNonNull(result, "result must not be null");
		ActionKey key = ActionKey.from(result);
		Entry prior = lookupTickEntry(key);
		if (prior == null) return false;
		verifyResult(prior.request(), result);
		if (prior.phase() != Phase.ACCEPTED) {
			if (prior.result().equals(result)) return true;
			throw new AgentDomainException("ACTION_RESULT_REPLAY_CONFLICT", "Action already has a different durable terminal result");
		}
		stageTickMutation(new Mutation(List.of(), List.of(), List.of(result), List.of()));
		return true;
	}

	synchronized void terminal(ServerActionResult result) {
		Objects.requireNonNull(result, "result must not be null");
		ActionKey key = ActionKey.from(result);
		Entry prior = entries.get(key);
		if (prior == null) {
			throw new AgentDomainException("ACTION_JOURNAL_MISSING", "Terminal action has no durable acceptance record");
		}
		verifyResult(prior.request(), result);
		if (prior.phase() != Phase.ACCEPTED) {
			if (prior.result().equals(result)) return;
			throw new AgentDomainException("ACTION_RESULT_REPLAY_CONFLICT", "Action already has a different durable terminal result");
		}
		persist(new Mutation(List.of(), List.of(), List.of(result), List.of()));
	}

	synchronized boolean acknowledge(AgentId agentId, long goalRevision, String actionId) {
		ActionKey key = new ActionKey(agentId, goalRevision, actionId);
		Entry prior = entries.get(key);
		if (prior == null) return false;
		if (prior.phase() == Phase.ACCEPTED) return false;
		if (prior.phase() == Phase.ACKNOWLEDGED) return true;
		persist(new Mutation(List.of(), List.of(), List.of(), List.of(key)));
		return true;
	}

	/** Removal must not erase an action whose acknowledgement has not been forced yet. */
	synchronized boolean hasPendingReceipts(AgentId agentId) {
		Set<ActionKey> keys = keysByAgent.get(agentId);
		if (keys != null && !acknowledgedKeys.containsAll(keys)) return true;
		if (stagedOverrides != null) {
			for (var change : stagedOverrides.entrySet()) {
				if (change.getKey().agentId().equals(agentId) && change.getValue() instanceof Entry entry
						&& entry.phase() != Phase.ACKNOWLEDGED) return true;
			}
		}
		return false;
	}

	/** No durable or replay state changes yet. */
	synchronized boolean queueAcknowledgement(AgentId agentId, long goalRevision, String actionId) {
		ActionKey key = new ActionKey(agentId, goalRevision, actionId);
		Entry entry = entries.get(key);
		if (entry == null || entry.phase() == Phase.ACCEPTED) return false;
		pendingAcknowledgements.add(key);
		return true;
	}

	/** One durable group per tick. A failed append leaves every identity available for retry. */
	synchronized List<ActionKey> flushAcknowledgements() {
		return flushTickGroup();
	}

	synchronized List<ServerActionRequest> stagedAcceptances() {
		if (stagedOverrides == null) return List.of();
		List<ServerActionRequest> staged = new ArrayList<>();
		for (Mutation mutation : pendingTickMutations) {
			for (Entry entry : mutation.put()) {
				ActionKey key = ActionKey.from(entry.request());
				if (entry.phase() != Phase.ACCEPTED || entries.containsKey(key)) continue;
				Entry current = lookupTickEntry(key);
				if (current != null && current.phase() == Phase.ACCEPTED) staged.add(current.request());
			}
		}
		return staged;
	}

	synchronized List<ActionKey> flushTickGroup() {
		if (pendingTickMutations.isEmpty() && pendingAcknowledgements.isEmpty()) return List.of();
		List<ActionKey> completed = pendingAcknowledgements.isEmpty() ? List.of() : List.copyOf(pendingAcknowledgements);
		List<ActionKey> acknowledged = List.of();
		if (!completed.isEmpty()) {
			ArrayList<ActionKey> ackList = new ArrayList<>(completed.size());
			for (ActionKey key : completed) {
				Entry entry = lookupTickEntry(key);
				if (entry != null && entry.phase() == Phase.TERMINAL) ackList.add(key);
			}
			acknowledged = ackList;
		}
		Mutation group = tickGroupMutation(acknowledged);
		if (!group.removed().isEmpty() || !group.put().isEmpty() || !group.terminal().isEmpty() || !group.acknowledged().isEmpty()) {
			persistTickGroup(group);
		}
		pendingTickMutations.clear();
		pendingAcknowledgements.clear();
		clearStaged();
		return completed;
	}

	private void clearStaged() {
		stagedOverrides = null;
		stagedProvenanceAdded = null;
		stagedProvenanceRemoved = null;
		stagedSizeDelta = 0;
	}

	/** The world is about to be saved: the frames of what it holds go to the disk now, not up to a second later. */
	synchronized void worldSaving() {
		if (diskSync != null && !closed) diskSync.hurry();
	}

	/** Converts crash-stranded acceptances with one durable append. */
	synchronized void terminalizeAccepted(Function<ServerActionRequest, ServerActionResult> resultFactory) {
		Objects.requireNonNull(resultFactory, "resultFactory must not be null");
		List<ServerActionResult> terminalized = new ArrayList<>();
		for (Entry entry : entries.values()) {
			if (entry.phase() != Phase.ACCEPTED) continue;
			ServerActionResult result = Objects.requireNonNull(resultFactory.apply(entry.request()), "recovery result must not be null");
			verifyResult(entry.request(), result);
			terminalized.add(result);
		}
		if (!terminalized.isEmpty()) persist(new Mutation(List.of(), List.of(), terminalized, List.of()));
	}

	synchronized boolean rollbackAccepted(ServerActionRequest request) {
		ActionKey key = ActionKey.from(request);
		Entry staged = stagedOverrides == null ? null : lookupTickEntry(key);
		if (staged != null && staged.phase() == Phase.ACCEPTED && staged.request().equals(request)) {
			boolean removed = pendingTickMutations.removeIf(mutation -> mutation.put().stream()
					.anyMatch(entry -> ActionKey.from(entry.request()).equals(key)));
			if (removed) {
				rebuildStagedEntries();
				return true;
			}
		}
		Entry prior = entries.get(key);
		if (prior == null || prior.phase() != Phase.ACCEPTED || !prior.request().equals(request)) return false;
		persist(new Mutation(List.of(key), List.of(), List.of(), List.of()));
		return true;
	}

	synchronized void retainGoal(AgentId agentId, UUID logicalGoalId) {
		List<ActionKey> removed = retainedGoalRemovals(agentId, logicalGoalId, false);
		if (!removed.isEmpty()) persist(new Mutation(removed, List.of(), List.of(), List.of()));
	}

	synchronized void retainGoalForTick(AgentId agentId, UUID logicalGoalId) {
		List<ActionKey> removed = retainedGoalRemovals(agentId, logicalGoalId, true);
		if (!removed.isEmpty()) stageTickMutation(new Mutation(removed, List.of(), List.of(), List.of()));
	}

	private List<ActionKey> retainedGoalRemovals(AgentId agentId, UUID logicalGoalId, boolean useStaged) {
		List<ActionKey> removed = null;
		LinkedHashSet<ActionKey> agentKeys = keysByAgent.get(agentId);
		if (agentKeys != null) {
			for (ActionKey key : agentKeys) {
				Entry current = useStaged ? lookupTickEntry(key) : entries.get(key);
				if (current != null && current.phase() == Phase.ACKNOWLEDGED
						&& !Objects.equals(current.logicalGoalId(), logicalGoalId)) {
					if (removed == null) removed = new ArrayList<>();
					removed.add(key);
				}
			}
		}
		if (useStaged && stagedOverrides != null) {
			for (Map.Entry<ActionKey, Object> e : stagedOverrides.entrySet()) {
				ActionKey key = e.getKey();
				if (!key.agentId().equals(agentId) || entries.containsKey(key)) continue;
				if (e.getValue() instanceof Entry current && current.phase() == Phase.ACKNOWLEDGED
						&& !Objects.equals(current.logicalGoalId(), logicalGoalId)) {
					if (removed == null) removed = new ArrayList<>();
					removed.add(key);
				}
			}
		}
		return removed == null ? List.of() : List.copyOf(removed);
	}

	synchronized void remove(AgentId agentId) {
		List<ActionKey> removed = keysForAgent(agentId, false);
		if (!removed.isEmpty()) persist(new Mutation(removed, List.of(), List.of(), List.of()));
		pendingAcknowledgements.removeIf(key -> key.agentId().equals(agentId));
	}

	synchronized void removeForTick(AgentId agentId) {
		List<ActionKey> removed = keysForAgent(agentId, true);
		if (!removed.isEmpty()) stageTickMutation(new Mutation(removed, List.of(), List.of(), List.of()));
		pendingAcknowledgements.removeIf(key -> key.agentId().equals(agentId));
	}

	private List<ActionKey> keysForAgent(AgentId agentId, boolean useStaged) {
		List<ActionKey> removed = null;
		LinkedHashSet<ActionKey> agentKeys = keysByAgent.get(agentId);
		if (agentKeys != null) {
			for (ActionKey key : agentKeys) {
				if (!useStaged || lookupTickEntry(key) != null) {
					if (removed == null) removed = new ArrayList<>();
					removed.add(key);
				}
			}
		}
		if (useStaged && stagedOverrides != null) {
			for (Map.Entry<ActionKey, Object> e : stagedOverrides.entrySet()) {
				ActionKey key = e.getKey();
				if (key.agentId().equals(agentId) && e.getValue() != TOMBSTONE && !entries.containsKey(key)) {
					if (removed == null) removed = new ArrayList<>();
					removed.add(key);
				}
			}
		}
		return removed == null ? List.of() : List.copyOf(removed);
	}

	synchronized List<Entry> snapshot() {
		return List.copyOf(entries.values());
	}

	synchronized int persistedEventCountForVerification() {
		return persistedEventCount;
	}

	synchronized PerformanceSnapshot performanceSnapshotForVerification() {
		return new PerformanceSnapshot(
				persistedEventCount, persistedBytes, appendCount, compactionCount,
				appendNanos, slowestAppendNanos, compactionNanos, slowestCompactionNanos
		);
	}

	private List<ActionKey> admissionRemovals(boolean useStaged) {
		int retainedSize = entries.size() + (useStaged ? stagedSizeDelta : 0);
		if (retainedSize < maximumEntries) return List.of();
		List<ActionKey> removed = new ArrayList<>(1);
		for (ActionKey key : acknowledgedKeys) {
			if (retainedSize < maximumEntries) break;
			if (useStaged) {
				Entry current = lookupTickEntry(key);
				if (current == null || current.phase() != Phase.ACKNOWLEDGED) continue;
			}
			removed.add(key);
			retainedSize--;
		}
		if (retainedSize >= maximumEntries && useStaged && stagedOverrides != null) {
			for (Map.Entry<ActionKey, Object> e : stagedOverrides.entrySet()) {
				if (retainedSize < maximumEntries) break;
				if (e.getValue() instanceof Entry entry && entry.phase() == Phase.ACKNOWLEDGED
						&& !acknowledgedKeys.contains(e.getKey())) {
					removed.add(e.getKey());
					retainedSize--;
				}
			}
		}
		if (retainedSize >= maximumEntries) {
			throw new AgentDomainException("ACTION_JOURNAL_FULL", "Durable action journal is full of unacknowledged actions");
		}
		return List.copyOf(removed);
	}

	private Entry lookupTickEntry(ActionKey key) {
		if (stagedOverrides != null) {
			Object ov = stagedOverrides.get(key);
			if (ov != null) return ov == TOMBSTONE ? null : (Entry) ov;
		}
		return entries.get(key);
	}

	private void stageTickMutation(Mutation mutation) {
		applyStagedMutation(mutation);
		pendingTickMutations.add(mutation);
	}

	private void applyStagedMutation(Mutation mutation) {
		if (stagedOverrides == null) stagedOverrides = new LinkedHashMap<>(8);
		for (ActionKey key : mutation.removed()) {
			Entry prev = lookupTickEntry(key);
			if (prev != null) {
				stagedSizeDelta--;
				markStagedProvenanceRemoved(ProvenanceKey.from(prev));
				stagedOverrides.put(key, TOMBSTONE);
			}
		}
		for (Entry entry : mutation.put()) {
			ActionKey key = ActionKey.from(entry.request());
			Entry prev = lookupTickEntry(key);
			if (prev == null) stagedSizeDelta++;
			else markStagedProvenanceRemoved(ProvenanceKey.from(prev));
			markStagedProvenanceAdded(ProvenanceKey.from(entry), key);
			stagedOverrides.put(key, entry);
		}
		for (ServerActionResult result : mutation.terminal()) {
			ActionKey key = ActionKey.from(result);
			Entry prior = lookupTickEntry(key);
			stagedOverrides.put(key, new Entry(prior.request(), prior.logicalGoalId(), Phase.TERMINAL, result));
		}
		for (ActionKey key : mutation.acknowledged()) {
			Entry prior = lookupTickEntry(key);
			stagedOverrides.put(key, new Entry(prior.request(), prior.logicalGoalId(), Phase.ACKNOWLEDGED, prior.result()));
		}
	}

	private void markStagedProvenanceRemoved(ProvenanceKey pKey) {
		if (stagedProvenanceAdded != null) stagedProvenanceAdded.remove(pKey);
		if (provenanceIndex.containsKey(pKey)) {
			if (stagedProvenanceRemoved == null) stagedProvenanceRemoved = new HashSet<>(4);
			stagedProvenanceRemoved.add(pKey);
		}
	}

	private void markStagedProvenanceAdded(ProvenanceKey pKey, ActionKey key) {
		if (stagedProvenanceRemoved != null) stagedProvenanceRemoved.remove(pKey);
		if (stagedProvenanceAdded == null) stagedProvenanceAdded = new HashMap<>(4);
		stagedProvenanceAdded.put(pKey, key);
	}

	private void rebuildStagedEntries() {
		clearStaged();
		if (pendingTickMutations.isEmpty()) return;
		for (Mutation mutation : pendingTickMutations) applyStagedMutation(mutation);
	}

	private Mutation tickGroupMutation(List<ActionKey> queuedAcknowledgements) {
		List<ActionKey> removed = null;
		List<Entry> put = null;
		List<ServerActionResult> terminal = null;
		LinkedHashSet<ActionKey> acknowledged = queuedAcknowledgements.isEmpty() ? null : new LinkedHashSet<>(queuedAcknowledgements);
		if (stagedOverrides != null) {
			for (Map.Entry<ActionKey, Object> ov : stagedOverrides.entrySet()) {
				ActionKey key = ov.getKey();
				Object val = ov.getValue();
				Entry durable = entries.get(key);
				if (val == TOMBSTONE) {
					if (durable != null) {
						if (removed == null) removed = new ArrayList<>();
						removed.add(key);
					}
					continue;
				}
				Entry current = (Entry) val;
				if (durable != null) {
					if (durable.phase() == current.phase() && Objects.equals(durable.result(), current.result())) continue;
					if (durable.phase() == Phase.ACCEPTED && current.phase() != Phase.ACCEPTED) {
						if (terminal == null) terminal = new ArrayList<>();
						terminal.add(current.result());
						if (current.phase() == Phase.ACKNOWLEDGED) {
							if (acknowledged == null) acknowledged = new LinkedHashSet<>();
							acknowledged.add(key);
						}
					} else if (durable.phase() == Phase.TERMINAL && current.phase() == Phase.ACKNOWLEDGED) {
						if (acknowledged == null) acknowledged = new LinkedHashSet<>();
						acknowledged.add(key);
					} else {
						if (put == null) put = new ArrayList<>();
						put.add(current);
					}
				} else {
					Entry stagedAcceptance = stagedAcceptance(key);
					if (stagedAcceptance != null && current.phase() != Phase.ACCEPTED) {
						if (put == null) put = new ArrayList<>();
						if (terminal == null) terminal = new ArrayList<>();
						put.add(stagedAcceptance);
						terminal.add(current.result());
						if (current.phase() == Phase.ACKNOWLEDGED) {
							if (acknowledged == null) acknowledged = new LinkedHashSet<>();
							acknowledged.add(key);
						}
					} else {
						if (put == null) put = new ArrayList<>();
						put.add(current);
					}
				}
			}
		}
		return new Mutation(
				removed == null ? List.of() : List.copyOf(removed),
				put == null ? List.of() : List.copyOf(put),
				terminal == null ? List.of() : List.copyOf(terminal),
				acknowledged == null ? List.of() : List.copyOf(acknowledged)
		);
	}

	private Entry stagedAcceptance(ActionKey key) {
		for (Mutation mutation : pendingTickMutations) {
			for (Entry entry : mutation.put()) {
				if (ActionKey.from(entry.request()).equals(key) && entry.phase() == Phase.ACCEPTED) return entry;
			}
		}
		return null;
	}

	private void persistTickGroup(Mutation mutation) {
		if (closed) throw new AgentDomainException("ACTION_JOURNAL_CLOSED", "Durable action journal is closed");
		if (path == null || persistedEventCount < compactionEventLimit) {
			persist(mutation);
			return;
		}
		long started = System.nanoTime();
		LinkedHashMap<ActionKey, Entry> compacted = new LinkedHashMap<>(entries);
		applyMutation(compacted, mutation);
		closePersistentChannel();
		diskSync.replacing(() -> {
			committedPrefix = writeSnapshot(path, compacted);
			return fileSize(path);
		});
		entries = compacted;
		rebuildIndices();
		persistedEventCount = entries.size();
		persistedBytes = fileSize(path);
		openPersistentChannel();
		long elapsed = Math.max(0L, System.nanoTime() - started);
		compactionCount++;
		compactionNanos += elapsed;
		slowestCompactionNanos = Math.max(slowestCompactionNanos, elapsed);
	}

	private void persist(Mutation mutation) {
		if (closed) throw new AgentDomainException("ACTION_JOURNAL_CLOSED", "Durable action journal is closed");
		if (path != null) {
			long started = System.nanoTime();
			if (failedAppendFrame != null) openPersistentChannel();
			if (persistedEventCount >= compactionEventLimit) compact();
			byte[] frame = encodeFrame(mutation, persistedBytes == 0L ? ALL_FORCED : diskSync.forcedBytes());
			appendFrame(frame);
			long elapsed = Math.max(0L, System.nanoTime() - started);
			appendCount++;
			appendNanos += elapsed;
			slowestAppendNanos = Math.max(slowestAppendNanos, elapsed);
			persistedEventCount++;
		}
		commitToEntriesAndIndices(mutation);
	}

	private void commitToEntriesAndIndices(Mutation mutation) {
		for (ActionKey key : mutation.removed()) {
			Entry prev = entries.remove(key);
			if (prev != null) {
				provenanceIndex.remove(ProvenanceKey.from(prev));
				acknowledgedKeys.remove(key);
				LinkedHashSet<ActionKey> agentSet = keysByAgent.get(key.agentId());
				if (agentSet != null) {
					agentSet.remove(key);
					if (agentSet.isEmpty()) keysByAgent.remove(key.agentId());
				}
			}
		}
		for (Entry entry : mutation.put()) {
			ActionKey key = ActionKey.from(entry.request());
			Entry prev = entries.put(key, entry);
			if (prev != null) {
				provenanceIndex.remove(ProvenanceKey.from(prev));
				acknowledgedKeys.remove(key);
			}
			provenanceIndex.put(ProvenanceKey.from(entry), key);
			if (entry.phase() == Phase.ACKNOWLEDGED) acknowledgedKeys.add(key);
			keysByAgent.computeIfAbsent(key.agentId(), k -> new LinkedHashSet<>()).add(key);
		}
		for (ServerActionResult result : mutation.terminal()) {
			ActionKey key = ActionKey.from(result);
			Entry prior = entries.get(key);
			entries.put(key, new Entry(prior.request(), prior.logicalGoalId(), Phase.TERMINAL, result));
			acknowledgedKeys.remove(key);
		}
		for (ActionKey key : mutation.acknowledged()) {
			Entry prior = entries.get(key);
			entries.put(key, new Entry(prior.request(), prior.logicalGoalId(), Phase.ACKNOWLEDGED, prior.result()));
			acknowledgedKeys.add(key);
		}
	}

	private void compact() {
		long started = System.nanoTime();
		closePersistentChannel();
		diskSync.replacing(() -> {
			committedPrefix = writeSnapshot(path, entries);
			return fileSize(path);
		});
		persistedEventCount = entries.size();
		persistedBytes = fileSize(path);
		openPersistentChannel();
		long elapsed = Math.max(0L, System.nanoTime() - started);
		compactionCount++;
		compactionNanos += elapsed;
		slowestCompactionNanos = Math.max(slowestCompactionNanos, elapsed);
	}

	private static Loaded read(Path path, int maximumEntries) {
		if (!Files.exists(path)) return new Loaded(new LinkedHashMap<>(), 0, 0L, 0L, false, newDigest());
		try {
			byte[] bytes = Files.readAllBytes(path);
			if (bytes.length == 0) return new Loaded(new LinkedHashMap<>(), 0, 0L, 0L, false, newDigest());
			if (bytes[0] == '{') {
				return new Loaded(readLegacy(new String(bytes, StandardCharsets.UTF_8), maximumEntries), 0, bytes.length, bytes.length, true, newDigest());
			}
			if (bytes.length < LOG_HEADER.length) throw corrupt("log header is incomplete");
			for (int index = 0; index < LOG_HEADER.length; index++) {
				if (bytes[index] != LOG_HEADER[index]) throw corrupt("unsupported log header");
			}
			LinkedHashMap<ActionKey, Entry> decoded = new LinkedHashMap<>();
			int offset = LOG_HEADER.length;
			int eventCount = 0;
			long forcedBytes = 0L;
			while (offset < bytes.length) {
				int frameStart = offset;
				if (bytes.length - offset < FRAME_HEADER_BYTES) break;
				ByteBuffer header = ByteBuffer.wrap(bytes, offset, FRAME_HEADER_BYTES);
				int payloadLength = header.getInt();
				int expectedChecksum = header.getInt();
				if (onlyZerosFrom(bytes, frameStart)) break;
				offset += FRAME_HEADER_BYTES;
				if (payloadLength <= 0 || payloadLength > MAX_FRAME_BYTES) {
					offset = cutAt(path, bytes, frameStart, "invalid event frame length");
					break;
				}
				if (bytes.length - offset < payloadLength) {
					offset = cutAt(path, bytes, frameStart, "event frame ends after the file");
					break;
				}
				CRC32C checksum = new CRC32C();
				checksum.update(bytes, offset, payloadLength);
				if ((int) checksum.getValue() != expectedChecksum) {
					if (onlyZerosFrom(bytes, offset + payloadLength)) {
						offset = frameStart;
						break;
					}
					offset = cutAt(path, bytes, frameStart, "event frame checksum mismatch");
					break;
				}
				JsonObject event = eventObject(bytes, offset, payloadLength);
				apply(decoded, decodeMutation(event), maximumEntries);
				offset += payloadLength;
				forcedBytes = Math.max(forcedBytes, forcedBefore(event, offset));
				eventCount++;
			}
			MessageDigest prefix = newDigest();
			prefix.update(bytes, 0, offset);
			return new Loaded(decoded, eventCount, offset, Math.min(forcedBytes, offset), false, prefix);
		} catch (AgentDomainException exception) {
			throw exception;
		} catch (RuntimeException | IOException exception) {
			throw corrupt("could not read durable action journal", exception);
		}
	}

	/**
	 * Damage where the disk never confirmed the bytes is what a power cut leaves: later pages may be there while an earlier
	 * one is not. The record ends before it then. Damage that a later frame says was confirmed is refused.
	 */
	private static int cutAt(Path path, byte[] bytes, int damagedFrame, String damage) {
		for (int start = damagedFrame + 1; start < bytes.length - FRAME_HEADER_BYTES; start++) {
			if (bytes[start + FRAME_HEADER_BYTES] != '{') continue;
			ByteBuffer header = ByteBuffer.wrap(bytes, start, FRAME_HEADER_BYTES);
			int length = header.getInt(), end = start + FRAME_HEADER_BYTES;
			if (length <= 0 || length > bytes.length - end) continue;
			CRC32C checksum = new CRC32C();
			checksum.update(bytes, end, length);
			if ((int) checksum.getValue() != header.getInt()) continue;
			if (forcedBefore(eventObject(bytes, end, length), end + length) > damagedFrame) throw corrupt(damage);
		}
		LOGGER.warn("The action journal {} lost its newest actions, probably in a power cut; it goes on without its last {} bytes ({})",
				path.getFileName(), bytes.length - damagedFrame, damage);
		return damagedFrame;
	}

	/** How much of the file was on the disk for certain when this frame was written. Without the field, the frame itself too. */
	private static long forcedBefore(JsonObject event, long frameEnd) {
		return event.has("forced") ? requiredLong(event, "forced") : frameEnd;
	}

	private static JsonObject eventObject(byte[] bytes, int offset, int length) {
		JsonElement parsed = JsonParser.parseString(new String(bytes, offset, length, StandardCharsets.UTF_8));
		if (!parsed.isJsonObject()) throw corrupt("event must be an object");
		return parsed.getAsJsonObject();
	}

	private static LinkedHashMap<ActionKey, Entry> readLegacy(String serialized, int maximumEntries) {
		try {
			JsonElement parsed = JsonParser.parseString(serialized);
			if (!parsed.isJsonObject()) throw corrupt("root must be an object");
			JsonObject root = parsed.getAsJsonObject();
			if (requiredInt(root, "schemaVersion") != SCHEMA_VERSION) throw corrupt("unsupported schema version");
			JsonArray serializedEntries = requiredArray(root, "entries");
			if (serializedEntries.size() > maximumEntries) throw corrupt("entry limit exceeded");
			LinkedHashMap<ActionKey, Entry> decoded = new LinkedHashMap<>();
			for (JsonElement element : serializedEntries) {
				if (!element.isJsonObject()) throw corrupt("entry must be an object");
				Entry entry = decodeEntry(element.getAsJsonObject());
				if (decoded.put(ActionKey.from(entry.request()), entry) != null) throw corrupt("duplicate action identity");
			}
			return decoded;
		} catch (AgentDomainException exception) {
			throw exception;
		} catch (RuntimeException exception) {
			throw corrupt("could not read legacy durable action journal", exception);
		}
	}

	private static MessageDigest writeSnapshot(Path path, Map<ActionKey, Entry> entries) {
		MessageDigest prefix = newDigest();
		prefix.update(LOG_HEADER);
		writeLog(path, channel -> {
			for (Entry entry : entries.values()) {
				byte[] frame = encodeFrame(new Mutation(List.of(), List.of(entry), List.of(), List.of()), ALL_FORCED);
				writeFully(channel, ByteBuffer.wrap(frame));
				prefix.update(frame);
			}
		});
		return prefix;
	}

	private void openPersistentChannel() {
		if (path == null || persistentChannel != null) return;
		try {
			FileChannel opened = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE);
			try {
				if (failedAppendFrame != null) {
					recoverFailedAppend(opened);
				} else if (opened.size() != persistedBytes) {
					throw new IOException("action journal changed after it was read");
				} else {
					verifyCommittedPrefix(opened);
				}
				opened.position(persistedBytes);
				persistentChannel = opened;
			} catch (IOException | RuntimeException | Error failure) {
				try {
					opened.close();
				} catch (IOException closeFailure) {
					failure.addSuppressed(closeFailure);
				}
				throw failure;
			}
		} catch (IOException exception) {
			throw ioFailure("Could not open action journal for durable appends", exception);
		}
	}

	private void closePersistentChannel() {
		FileChannel active = persistentChannel;
		persistentChannel = null;
		if (active == null) return;
		try {
			active.close();
		} catch (IOException exception) {
			throw ioFailure("Could not close action journal", exception);
		}
	}

	private static void writeLog(Path path, FrameWriter frames) {
		Path parent = path.getParent();
		if (parent == null) throw new AgentDomainException("ACTION_JOURNAL_IO", "Action journal path has no parent directory");
		Path temporary = parent.resolve(path.getFileName() + ".tmp-" + UUID.randomUUID());
		try {
			Files.createDirectories(parent);
			try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
				writeFully(channel, ByteBuffer.wrap(LOG_HEADER));
				frames.write(channel);
				forceIfDurable(channel);
			}
			Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		} catch (IOException exception) {
			try {
				Files.deleteIfExists(temporary);
			} catch (IOException suppressed) {
				exception.addSuppressed(suppressed);
			}
			throw new AgentDomainException("ACTION_JOURNAL_IO", "Could not durably write action journal: " + exception.getMessage());
		} catch (RuntimeException exception) {
			try {
				Files.deleteIfExists(temporary);
			} catch (IOException suppressed) {
				exception.addSuppressed(suppressed);
			}
			throw exception;
		}
	}

	private void appendFrame(byte[] frame) {
		if (persistentChannel == null) {
			if (persistedBytes == 0L) {
				if (Files.exists(path) && fileSize(path) != 0L) {
					throw ioFailure("Could not create action journal", new IOException("action journal changed after it was read"));
				}
				diskSync.replacing(() -> {
					writeLog(path, channel -> writeFully(channel, ByteBuffer.wrap(frame)));
					return fileSize(path);
				});
				committedPrefix.update(LOG_HEADER);
				committedPrefix.update(frame);
				persistedBytes = fileSize(path);
				openPersistentChannel();
				return;
			}
			openPersistentChannel();
		}
		long originalSize = persistedBytes;
		boolean appendStarted = false;
		try {
			if (persistentChannel.size() != originalSize) throw new IOException("action journal changed after it was read");
			persistentChannel.position(originalSize);
			appendStarted = true;
			writeFully(persistentChannel, ByteBuffer.wrap(frame));
			appendHook.written();
			appendHook.recorded();
			persistedBytes += frame.length;
			committedPrefix.update(frame);
			if (forced()) diskSync.request(persistedBytes);
		} catch (IOException exception) {
			if (appendStarted) {
				failedAppendFrame = frame;
				try {
					recoverFailedAppend(persistentChannel);
				} catch (IOException suppressed) {
					exception.addSuppressed(suppressed);
				}
			}
			FileChannel failed = persistentChannel;
			persistentChannel = null;
			try {
				failed.close();
			} catch (IOException suppressed) {
				exception.addSuppressed(suppressed);
			}
			throw ioFailure("Could not durably append action journal", exception);
		}
	}

	private void recoverFailedAppend(FileChannel channel) throws IOException {
		long tailBytes = channel.size() - persistedBytes;
		if (tailBytes < 0L || tailBytes > failedAppendFrame.length) {
			throw new IOException("action journal changed after the failed append");
		}
		verifyCommittedPrefix(channel);
		ByteBuffer tail = ByteBuffer.allocate((int) tailBytes);
		channel.position(persistedBytes);
		while (tail.hasRemaining()) {
			if (channel.read(tail) < 0) throw new IOException("incomplete failed append tail");
		}
		for (int index = 0; index < tailBytes; index++) {
			if (tail.array()[index] != failedAppendFrame[index]) {
				throw new IOException("action journal tail does not belong to the failed append");
			}
		}
		channel.truncate(persistedBytes);
		forceIfDurable(channel);
		failedAppendFrame = null;
	}

	private void verifyCommittedPrefix(FileChannel channel) throws IOException {
		MessageDigest actual = newDigest();
		ByteBuffer buffer = ByteBuffer.allocate(8192);
		channel.position(0L);
		long remaining = persistedBytes;
		while (remaining > 0L) {
			buffer.clear().limit((int) Math.min(buffer.capacity(), remaining));
			int count = channel.read(buffer);
			if (count < 0) throw new IOException("committed action journal prefix is incomplete");
			remaining -= count;
			buffer.flip();
			actual.update(buffer);
		}
		try {
			if (!MessageDigest.isEqual(actual.digest(), ((MessageDigest) committedPrefix.clone()).digest())) {
				throw new IOException("committed action journal prefix changed after it was read");
			}
		} catch (CloneNotSupportedException exception) {
			throw new IOException("could not verify committed action journal prefix", exception);
		}
	}

	private static MessageDigest newDigest() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException exception) {
			throw new AssertionError(exception);
		}
	}

	private static AgentDomainException ioFailure(String message, IOException cause) {
		AgentDomainException failure = new AgentDomainException("ACTION_JOURNAL_IO", message + ": " + cause.getMessage());
		failure.initCause(cause);
		return failure;
	}

	private static byte[] encodeFrame(Mutation mutation, long forcedBytes) {
		byte[] payload = encodeMutation(mutation, forcedBytes).getBytes(StandardCharsets.UTF_8);
		if (payload.length == 0 || payload.length > MAX_FRAME_BYTES) {
			throw new AgentDomainException("ACTION_JOURNAL_IO", "Action journal event exceeds the durable frame limit");
		}
		CRC32C checksum = new CRC32C();
		checksum.update(payload, 0, payload.length);
		ByteBuffer frame = ByteBuffer.allocate(FRAME_HEADER_BYTES + payload.length);
		frame.putInt(payload.length).putInt((int) checksum.getValue()).put(payload);
		return frame.array();
	}

	private static String encodeMutation(Mutation mutation, long forcedBytes) {
		JsonObject encoded = new JsonObject();
		if (forcedBytes != ALL_FORCED) encoded.addProperty("forced", forcedBytes);
		JsonArray removed = new JsonArray();
		for (ActionKey key : mutation.removed()) removed.add(encodeKey(key));
		encoded.add("remove", removed);
		JsonArray put = new JsonArray();
		for (Entry entry : mutation.put()) put.add(encodeEntry(entry));
		encoded.add("put", put);
		JsonArray terminal = new JsonArray();
		for (ServerActionResult result : mutation.terminal()) terminal.add(encodeResult(result));
		encoded.add("terminal", terminal);
		JsonArray acknowledged = new JsonArray();
		for (ActionKey key : mutation.acknowledged()) acknowledged.add(encodeKey(key));
		encoded.add("acknowledged", acknowledged);
		return encoded.toString();
	}

	private static Mutation decodeMutation(JsonObject encoded) {
		List<ActionKey> removed = new ArrayList<>();
		for (JsonElement element : requiredArray(encoded, "remove")) {
			if (!element.isJsonObject()) throw corrupt("removed identity must be an object");
			removed.add(decodeKey(element.getAsJsonObject()));
		}
		List<Entry> put = new ArrayList<>();
		for (JsonElement element : requiredArray(encoded, "put")) {
			if (!element.isJsonObject()) throw corrupt("put entry must be an object");
			put.add(decodeEntry(element.getAsJsonObject()));
		}
		List<ServerActionResult> terminal = new ArrayList<>();
		for (JsonElement element : requiredArray(encoded, "terminal")) {
			if (!element.isJsonObject()) throw corrupt("terminal result must be an object");
			terminal.add(decodeResult(element.getAsJsonObject()));
		}
		List<ActionKey> acknowledged = new ArrayList<>();
		for (JsonElement element : requiredArray(encoded, "acknowledged")) {
			if (!element.isJsonObject()) throw corrupt("acknowledged identity must be an object");
			acknowledged.add(decodeKey(element.getAsJsonObject()));
		}
		if (removed.isEmpty() && put.isEmpty() && terminal.isEmpty() && acknowledged.isEmpty()) {
			throw corrupt("event must change the journal");
		}
		return new Mutation(List.copyOf(removed), List.copyOf(put),
				List.copyOf(terminal), List.copyOf(acknowledged));
	}

	private static void apply(LinkedHashMap<ActionKey, Entry> entries, Mutation mutation, int maximumEntries) {
		for (ActionKey key : mutation.removed()) entries.remove(key);
		for (Entry entry : mutation.put()) entries.put(ActionKey.from(entry.request()), entry);
		for (ServerActionResult result : mutation.terminal()) {
			ActionKey key = ActionKey.from(result);
			Entry prior = entries.get(key);
			if (prior == null) throw corrupt("terminal result has no acceptance record");
			verifyResult(prior.request(), result);
			if (prior.phase() != Phase.ACCEPTED) {
				if (!prior.result().equals(result)) throw corrupt("terminal result conflicts with durable result");
				continue;
			}
			entries.put(key, new Entry(prior.request(), prior.logicalGoalId(), Phase.TERMINAL, result));
		}
		for (ActionKey key : mutation.acknowledged()) {
			Entry prior = entries.get(key);
			if (prior == null || prior.phase() == Phase.ACCEPTED) throw corrupt("acknowledgement has no terminal result");
			entries.put(key, new Entry(prior.request(), prior.logicalGoalId(), Phase.ACKNOWLEDGED, prior.result()));
		}
		if (entries.size() > maximumEntries) throw corrupt("entry limit exceeded");
	}

	private static void applyMutation(LinkedHashMap<ActionKey, Entry> entries, Mutation mutation) {
		for (ActionKey key : mutation.removed()) entries.remove(key);
		for (Entry entry : mutation.put()) entries.put(ActionKey.from(entry.request()), entry);
		for (ServerActionResult result : mutation.terminal()) {
			ActionKey key = ActionKey.from(result);
			Entry prior = entries.get(key);
			entries.put(key, new Entry(prior.request(), prior.logicalGoalId(), Phase.TERMINAL, result));
		}
		for (ActionKey key : mutation.acknowledged()) {
			Entry prior = entries.get(key);
			entries.put(key, new Entry(prior.request(), prior.logicalGoalId(), Phase.ACKNOWLEDGED, prior.result()));
		}
	}

	private static JsonObject encodeKey(ActionKey key) {
		JsonObject encoded = new JsonObject();
		encoded.addProperty("agentId", key.agentId().toString());
		encoded.addProperty("goalRevision", key.goalRevision());
		encoded.addProperty("actionId", key.actionId());
		return encoded;
	}

	private static ActionKey decodeKey(JsonObject encoded) {
		return new ActionKey(AgentId.parse(requiredString(encoded, "agentId")),
				requiredLong(encoded, "goalRevision"), requiredString(encoded, "actionId"));
	}

	private static void writeFully(FileChannel channel, ByteBuffer buffer) throws IOException {
		while (buffer.hasRemaining()) channel.write(buffer);
	}

	private static void forceIfDurable(FileChannel channel) throws IOException {
		if (forced()) channel.force(true);
	}

	/** Warm fixture worlds are discarded after each room, so nothing in them is forced to the disk. */
	private static boolean forced() {
		return !dev.agaminggod.mineagen.server.fixture.FixtureHostState.isActive();
	}

	/** A power cut can leave the end of the file as zeros where frames were written but not yet forced. */
	private static boolean onlyZerosFrom(byte[] bytes, int offset) {
		for (int index = offset; index < bytes.length; index++) if (bytes[index] != 0) return false;
		return true;
	}

	private static void truncateTail(Path path, long validBytes) {
		try {
			if (Files.size(path) == validBytes) return;
			try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
				channel.truncate(validBytes);
				forceIfDurable(channel);
			}
		} catch (IOException exception) {
			throw new AgentDomainException("ACTION_JOURNAL_IO", "Could not repair incomplete journal tail: " + exception.getMessage());
		}
	}

	private static long fileSize(Path path) {
		try {
			return Files.size(path);
		} catch (IOException exception) {
			throw new AgentDomainException("ACTION_JOURNAL_IO", "Could not inspect action journal: " + exception.getMessage());
		}
	}

	private static JsonObject encodeEntry(Entry entry) {
		JsonObject encoded = new JsonObject();
		if (entry.logicalGoalId() != null) encoded.addProperty("logicalGoalId", entry.logicalGoalId().toString());
		encoded.addProperty("phase", entry.phase().name());
		encoded.add("request", encodeRequest(entry.request()));
		if (entry.result() != null) encoded.add("result", encodeResult(entry.result()));
		return encoded;
	}

	private static Entry decodeEntry(JsonObject encoded) {
		UUID logicalGoalId = encoded.has("logicalGoalId") ? UUID.fromString(requiredString(encoded, "logicalGoalId")) : null;
		Phase phase = Phase.valueOf(requiredString(encoded, "phase"));
		ServerActionRequest request = decodeRequest(requiredObject(encoded, "request"));
		ServerActionResult result = encoded.has("result") ? decodeResult(requiredObject(encoded, "result")) : null;
		if ((phase == Phase.ACCEPTED) != (result == null)) throw corrupt("entry phase and result disagree");
		if (result != null) verifyResult(request, result);
		return new Entry(request, logicalGoalId, phase, result);
	}

	private static JsonObject encodeRequest(ServerActionRequest request) {
		JsonObject encoded = new JsonObject();
		encoded.addProperty("agentId", request.agentId().toString());
		encoded.addProperty("goalRevision", request.goalRevision());
		encoded.addProperty("actionId", request.actionId());
		encoded.addProperty("actionType", request.type().wireName());
		encoded.add("arguments", request.arguments());
		if (request.traceId() != null) encoded.addProperty("traceId", request.traceId());
		encoded.add("provenance", encodeProvenance(request.provenance()));
		return encoded;
	}

	private static ServerActionRequest decodeRequest(JsonObject encoded) {
		ActionType type = ActionType.fromWireName(requiredString(encoded, "actionType"))
				.orElseThrow(() -> corrupt("unknown action type"));
		JsonObject arguments = ProtocolCodec.validateActionArguments(type, requiredObject(encoded, "arguments"));
		ActionProvenance provenance = decodeProvenance(requiredObject(encoded, "provenance"));
		String traceId = encoded.has("traceId") ? requiredString(encoded, "traceId") : null;
		return new ServerActionRequest(
				AgentId.parse(requiredString(encoded, "agentId")), requiredLong(encoded, "goalRevision"),
				requiredString(encoded, "actionId"), type, arguments, provenance, traceId
		);
	}

	private static JsonObject encodeProvenance(ActionProvenance provenance) {
		JsonObject encoded = new JsonObject();
		encoded.addProperty("provider", provenance.provider());
		encoded.addProperty("model", provenance.model());
		encoded.addProperty("reasoningEffort", provenance.reasoningEffort());
		encoded.addProperty("serviceTier", provenance.serviceTier());
		encoded.addProperty("programId", provenance.programId());
		encoded.addProperty("programVersion", provenance.programVersion());
		encoded.addProperty("sourceStepId", provenance.sourceStepId());
		encoded.addProperty("eventSequence", provenance.eventSequence());
		if (provenance.traceId() != null) encoded.addProperty("traceId", provenance.traceId());
		if (provenance.watcherId() != null) encoded.addProperty("watcherId", provenance.watcherId());
		return encoded;
	}

	private static ActionProvenance decodeProvenance(JsonObject encoded) {
		return new ActionProvenance(
				requiredString(encoded, "provider"), requiredString(encoded, "model"),
				requiredString(encoded, "reasoningEffort"), requiredString(encoded, "serviceTier"),
				requiredString(encoded, "programId"), requiredLong(encoded, "programVersion"),
				requiredString(encoded, "sourceStepId"), requiredLong(encoded, "eventSequence"),
				encoded.has("traceId") ? requiredString(encoded, "traceId") : null,
				encoded.has("watcherId") ? requiredString(encoded, "watcherId") : null
		);
	}

	/** One canonical representation for durable replay and retired-result identity. */
	static JsonObject encodeResult(ServerActionResult result) {
		JsonObject encoded = new JsonObject();
		encoded.addProperty("agentId", result.agentId().toString());
		encoded.addProperty("goalRevision", result.goalRevision());
		encoded.addProperty("actionId", result.actionId());
		encoded.addProperty("actionType", result.actionType().wireName());
		if (result.traceId() != null) encoded.addProperty("traceId", result.traceId());
		encoded.addProperty("state", result.state().name());
		encoded.addProperty("reasonCode", result.reasonCode());
		if (result.cause() != null) encoded.addProperty("cause", result.cause());
		encoded.addProperty("message", result.message());
		encoded.addProperty("elapsedMs", result.elapsedMs());
		encoded.addProperty("observedAtEpochMs", result.observedAtEpochMs());
		encoded.addProperty("executionStarted", result.executionStarted());
		encoded.addProperty("physicalAttempted", result.physicalAttempted());
		if (result.actionObservation() != null) {
			encoded.add("actionObservation", OBSERVATION_CODEC.toJsonTree(result.actionObservation()));
		}
		if (result.breakOutcome() != null) encoded.add("breakOutcome", encodeBreakOutcome(result.breakOutcome()));
		if (result.pausedBy() != null) encoded.add("pausedBy", encodePausedBy(result.pausedBy()));
		return encoded;
	}

	public static JsonObject encodePausedBy(ServerActionResult.PausedBy pausedBy) {
		JsonObject encoded = new JsonObject();
		com.google.gson.JsonArray rules = new com.google.gson.JsonArray();
		for (ServerActionResult.PausedBy.Rule rule : pausedBy.rules()) {
			JsonObject row = new JsonObject();
			row.addProperty("id", rule.id());
			row.addProperty("times", rule.times());
			rules.add(row);
		}
		encoded.add("rules", rules);
		encoded.addProperty("ms", pausedBy.ms());
		encoded.addProperty("resumes", pausedBy.resumes());
		encoded.addProperty("endedPaused", pausedBy.endedPaused());
		return encoded;
	}

	private static ServerActionResult.PausedBy decodePausedBy(JsonObject encoded) {
		ServerActionResult.PausedBy pausedBy;
		try {
			java.util.List<ServerActionResult.PausedBy.Rule> rules = new java.util.ArrayList<>();
			JsonElement array = encoded.get("rules");
			if (array == null || !array.isJsonArray()) throw corrupt("pausedBy.rules must be an array");
			for (JsonElement element : array.getAsJsonArray()) {
				if (!element.isJsonObject()) throw corrupt("pausedBy rule must be an object");
				rules.add(new ServerActionResult.PausedBy.Rule(requiredString(element.getAsJsonObject(), "id"), requiredInt(element.getAsJsonObject(), "times")));
			}
			pausedBy = new ServerActionResult.PausedBy(rules, requiredLong(encoded, "ms"), requiredInt(encoded, "resumes"), requiredBoolean(encoded, "endedPaused"));
		} catch (IllegalArgumentException invalid) {
			throw corrupt("pausedBy is invalid", invalid);
		}
		if (!encodePausedBy(pausedBy).equals(encoded)) throw corrupt("pausedBy must contain only its typed fields");
		return pausedBy;
	}

	/** An empty hand has no held item. */
	public static JsonObject encodeBreakOutcome(dev.agaminggod.mineagen.server.runtime.BreakOutcomeEvidence.Summary outcome) {
		JsonObject encoded = new JsonObject();
		encoded.addProperty("blocks", outcome.blocks());
		if (outcome.heldItemId() != null) encoded.addProperty("held", outcome.heldItemId());
		encoded.addProperty("correctTool", outcome.correctTool());
		encoded.addProperty("noDropsSeen", outcome.noDropsSeen());
		if (outcome.handChanged() != null) encoded.addProperty("handChanged", outcome.handChanged());
		return encoded;
	}

	private static ServerActionResult decodeResult(JsonObject encoded) {
		ActionType type = ActionType.fromWireName(requiredString(encoded, "actionType"))
				.orElseThrow(() -> corrupt("unknown result action type"));
		return new ServerActionResult(
				AgentId.parse(requiredString(encoded, "agentId")), requiredLong(encoded, "goalRevision"),
				requiredString(encoded, "actionId"), type,
				encoded.has("traceId") ? requiredString(encoded, "traceId") : null,
				ServerActionState.valueOf(requiredString(encoded, "state")), requiredString(encoded, "reasonCode"),
				requiredString(encoded, "message"), requiredLong(encoded, "elapsedMs"),
				requiredLong(encoded, "observedAtEpochMs"), requiredBoolean(encoded, "executionStarted"),
				requiredBoolean(encoded, "physicalAttempted"),
				encoded.has("actionObservation") ? decodeObservation(requiredObject(encoded, "actionObservation")) : null,
				encoded.has("breakOutcome") ? decodeBreakOutcome(requiredObject(encoded, "breakOutcome")) : null,
				encoded.has("cause") ? requiredString(encoded, "cause") : null,
				// Records written before pausedBy existed decode as unpaused.
				encoded.has("pausedBy") ? decodePausedBy(requiredObject(encoded, "pausedBy")) : null
		);
	}

	private static dev.agaminggod.mineagen.server.runtime.BreakOutcomeEvidence.Summary decodeBreakOutcome(JsonObject encoded) {
		dev.agaminggod.mineagen.server.runtime.BreakOutcomeEvidence.Summary outcome;
		try {
			outcome = new dev.agaminggod.mineagen.server.runtime.BreakOutcomeEvidence.Summary(requiredInt(encoded, "blocks"),
					encoded.has("held") ? requiredString(encoded, "held") : null,
					requiredBoolean(encoded, "correctTool"), requiredBoolean(encoded, "noDropsSeen"),
					// Older records lack handChanged; they decode as unknown and re-encode unchanged.
					encoded.has("handChanged") ? requiredBoolean(encoded, "handChanged") : null);
		} catch (IllegalArgumentException invalid) {
			throw corrupt("breakOutcome is invalid", invalid);
		}
		if (!encodeBreakOutcome(outcome).equals(encoded)) throw corrupt("breakOutcome must contain only its typed fields");
		return outcome;
	}

	private static ServerActionObservation decodeObservation(JsonObject encoded) {
		ServerActionObservation observation = OBSERVATION_CODEC.fromJson(encoded, ServerActionObservation.class);
		// Re-encoding rejects missing fields, primitive defaults and type coercion in a damaged snapshot; optional facts
		// an older snapshot omits decode as absent.
		JsonObject expected = encoded.deepCopy();
		for (String added : new String[] { "onGround", "teleportTick", "revealedBlocks" }) if (!expected.has(added)) expected.add(added, JsonNull.INSTANCE);
		if (!OBSERVATION_CODEC.toJsonTree(observation).equals(expected)) {
			throw corrupt("actionObservation must contain a complete, correctly typed snapshot");
		}
		return observation;
	}

	private static void verifyResult(ServerActionRequest request, ServerActionResult result) {
		if (!request.agentId().equals(result.agentId()) || request.goalRevision() != result.goalRevision()
				|| !request.actionId().equals(result.actionId()) || request.type() != result.actionType()
				|| !Objects.equals(request.traceId(), result.traceId())) {
			throw new AgentDomainException("ACTION_RESULT_REPLAY_CONFLICT", "Terminal result does not match its durable request");
		}
	}

	private static JsonObject requiredObject(JsonObject object, String field) {
		JsonElement value = object.get(field);
		if (value == null || !value.isJsonObject()) throw corrupt(field + " must be an object");
		return value.getAsJsonObject();
	}

	private static JsonArray requiredArray(JsonObject object, String field) {
		JsonElement value = object.get(field);
		if (value == null || !value.isJsonArray()) throw corrupt(field + " must be an array");
		return value.getAsJsonArray();
	}

	private static String requiredString(JsonObject object, String field) {
		JsonElement value = object.get(field);
		if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw corrupt(field + " must be a string");
		return value.getAsString();
	}

	private static long requiredLong(JsonObject object, String field) {
		JsonElement value = object.get(field);
		if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) throw corrupt(field + " must be an integer");
		return value.getAsLong();
	}

	private static int requiredInt(JsonObject object, String field) {
		return Math.toIntExact(requiredLong(object, field));
	}

	private static boolean requiredBoolean(JsonObject object, String field) {
		JsonElement value = object.get(field);
		if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw corrupt(field + " must be a boolean");
		return value.getAsBoolean();
	}

	private static AgentDomainException corrupt(String message) {
		return new AgentDomainException("ACTION_JOURNAL_CORRUPT", "Durable action journal is corrupt: " + message
				+ ". To go on, stop the server, delete mineagen-action-journal.json in the world's data folder and start again: the world and the agents stay");
	}

	private static AgentDomainException corrupt(String message, Exception cause) {
		AgentDomainException exception = corrupt(message);
		exception.initCause(cause);
		return exception;
	}

	@Override
	public synchronized void close() {
		if (closed) return;
		closed = true;
		if (diskSync != null) diskSync.close();
		closePersistentChannel();
	}

	enum Phase { ACCEPTED, TERMINAL, ACKNOWLEDGED }

	record Entry(ServerActionRequest request, UUID logicalGoalId, Phase phase, ServerActionResult result) {
		Entry {
			Objects.requireNonNull(request, "request must not be null");
			Objects.requireNonNull(phase, "phase must not be null");
		}
	}

	private record Mutation(
			List<ActionKey> removed,
			List<Entry> put,
			List<ServerActionResult> terminal,
			List<ActionKey> acknowledged
	) { }

	private record Loaded(
			LinkedHashMap<ActionKey, Entry> entries,
			int eventCount,
			long persistedBytes,
			long forcedBytes,
			boolean legacy,
			MessageDigest committedPrefix
	) { }

	record PerformanceSnapshot(
			int persistedEventCount,
			long persistedBytes,
			long appendCount,
			long compactionCount,
			long appendNanos,
			long slowestAppendNanos,
			long compactionNanos,
			long slowestCompactionNanos
	) { }

	@FunctionalInterface
	private interface FrameWriter {
		void write(FileChannel channel) throws IOException;
	}

	/** Stops verification at the two ends of an append: the frame is in the file, then the disk has been asked for it. */
	interface AppendHook {
		AppendHook NONE = new AppendHook() {
			@Override public void written() { }
			@Override public void recorded() { }
		};

		void written();
		void recorded();
	}

	record ActionKey(AgentId agentId, long goalRevision, String actionId) {
		private static ActionKey from(ServerActionRequest request) {
			return new ActionKey(request.agentId(), request.goalRevision(), request.actionId());
		}

		private static ActionKey from(ServerActionResult result) {
			return new ActionKey(result.agentId(), result.goalRevision(), result.actionId());
		}
	}
}
