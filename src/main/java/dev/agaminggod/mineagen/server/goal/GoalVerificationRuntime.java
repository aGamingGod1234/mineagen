package dev.agaminggod.mineagen.server.goal;

import dev.agaminggod.mineagen.agent.AgentConstants;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentGoal;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentLifecycleState;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.agent.AgentRegistry;
import dev.agaminggod.mineagen.agent.AgentTransition;
import dev.agaminggod.mineagen.agent.AgentValidators;
import dev.agaminggod.mineagen.agent.goal.GoalPredicate;
import dev.agaminggod.mineagen.agent.goal.GoalSpec;
import dev.agaminggod.mineagen.agent.goal.GoalStatus;
import dev.agaminggod.mineagen.server.runtime.GoalCompletionVerifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/** Main-thread service that proactively completes goals only from server-observed facts. */
public final class GoalVerificationRuntime {
	public static final long MAX_RETRY_DELAY_TICKS = 20L;
	private final AgentRegistry registry;
	private final Function<AgentId, Optional<GoalCompletionVerifier.FactSource>> facts;
	private final LongSupplier serverTick;
	private final LongSupplier epochMillis;
	private final GoalCompletionVerifier verifier;
	private final AgentKillLedger killLedger;
	private final SurvivalProgressLedger survivalProgress;
	private final OperatorConfirmationLedger operatorConfirmations;
	private final Consumer<GoalSpec> queuedGoalValidator;
	private final Map<AgentId, VerificationFault> faults = new LinkedHashMap<>();
	private final Map<AgentId, UUID> confirmationRequests = new HashMap<>();
	// Cached snapshot of the last synchronized goal state so steady-state ticks skip rebuilding progress ledgers.
	private AgentId[] syncedAgentIds;
	private UUID[] syncedGoalIds;
	private GoalStatus[] syncedGoalStatuses;
	private long[] syncedGoalRevisions;
	private int syncedCount = -1;

	public GoalVerificationRuntime(
			AgentRegistry registry,
			Function<AgentId, Optional<GoalCompletionVerifier.FactSource>> facts,
			LongSupplier serverTick,
			LongSupplier epochMillis
	) {
		this(registry, facts, serverTick, epochMillis, new AgentKillLedger(), new SurvivalProgressLedger());
	}

	public GoalVerificationRuntime(
			AgentRegistry registry,
			Function<AgentId, Optional<GoalCompletionVerifier.FactSource>> facts,
			LongSupplier serverTick,
			LongSupplier epochMillis,
			Consumer<GoalSpec> queuedGoalValidator
	) {
		this(registry, facts, serverTick, epochMillis, new AgentKillLedger(), new SurvivalProgressLedger(),
				new OperatorConfirmationLedger(), queuedGoalValidator);
	}

	public GoalVerificationRuntime(
			AgentRegistry registry,
			Function<AgentId, Optional<GoalCompletionVerifier.FactSource>> facts,
			LongSupplier serverTick,
			LongSupplier epochMillis,
			AgentKillLedger killLedger
	) {
		this(registry, facts, serverTick, epochMillis, killLedger, new SurvivalProgressLedger());
	}

	public GoalVerificationRuntime(
			AgentRegistry registry,
			Function<AgentId, Optional<GoalCompletionVerifier.FactSource>> facts,
			LongSupplier serverTick,
			LongSupplier epochMillis,
			AgentKillLedger killLedger,
			SurvivalProgressLedger survivalProgress
	) {
		this(registry, facts, serverTick, epochMillis, killLedger, survivalProgress,
				new OperatorConfirmationLedger(), ignored -> { });
	}

	public GoalVerificationRuntime(
			AgentRegistry registry,
			Function<AgentId, Optional<GoalCompletionVerifier.FactSource>> facts,
			LongSupplier serverTick,
			LongSupplier epochMillis,
			AgentKillLedger killLedger,
			SurvivalProgressLedger survivalProgress,
			OperatorConfirmationLedger operatorConfirmations
	) {
		this(registry, facts, serverTick, epochMillis, killLedger, survivalProgress, operatorConfirmations,
				ignored -> { });
	}

	public GoalVerificationRuntime(
			AgentRegistry registry,
			Function<AgentId, Optional<GoalCompletionVerifier.FactSource>> facts,
			LongSupplier serverTick,
			LongSupplier epochMillis,
			AgentKillLedger killLedger,
			SurvivalProgressLedger survivalProgress,
			OperatorConfirmationLedger operatorConfirmations,
			Consumer<GoalSpec> queuedGoalValidator
	) {
		this.registry = Objects.requireNonNull(registry, "registry must not be null");
		this.facts = Objects.requireNonNull(facts, "facts must not be null");
		this.serverTick = Objects.requireNonNull(serverTick, "serverTick must not be null");
		this.epochMillis = Objects.requireNonNull(epochMillis, "epochMillis must not be null");
		this.killLedger = Objects.requireNonNull(killLedger, "killLedger must not be null");
		this.survivalProgress = Objects.requireNonNull(survivalProgress, "survivalProgress must not be null");
		this.operatorConfirmations = Objects.requireNonNull(
				operatorConfirmations, "operatorConfirmations must not be null");
		this.queuedGoalValidator = Objects.requireNonNull(
				queuedGoalValidator, "queuedGoalValidator must not be null");
		this.verifier = new GoalCompletionVerifier(this.survivalProgress);
		synchronizeProgress();
	}

	public List<AgentTransition> tick() {
		List<AgentRecord> snapshots = registry.records();
		boolean progressSynced = synchronizeProgressIfChanged(snapshots);
		long tick = serverTick.getAsLong();
		long now = epochMillis.getAsLong();
		if (tick < 0L) throw new IllegalStateException("Server tick must be nonnegative");
		ArrayList<AgentTransition> transitions = null;
		for (int i = 0, n = snapshots.size(); i < n; i++) {
			AgentRecord snapshot = snapshots.get(i);
			AgentRecord record = transitions == null ? snapshot : registry.require(snapshot.agentId());
			if (readyToPromote(record)) {
				if (transitions == null) transitions = new ArrayList<>(2);
				promoteFirstValidQueuedGoal(record, now, transitions);
				continue;
			}
			if (!record.state().isActive() || record.currentGoal().isEmpty()) continue;
			GoalStatus status = record.currentGoal().orElseThrow().status();
			if (status != GoalStatus.ACTIVE && status != GoalStatus.RECOVERING) continue;
			GoalCompletionVerifier.VerificationResult result = verifySafely(record, tick);
			// Observe temporal predicates on every active tick, but let the action publish
			// its authoritative result before a terminal goal transition can cancel it.
			if (record.state() == AgentLifecycleState.ACTING) continue;
			if (!result.verified()) continue;
			if (transitions == null) transitions = new ArrayList<>(2);
			transitions.add(registry.satisfyGoal(record.agentId(), record.goalRevision(), result.evidence(tick), now));
		}
		if (transitions != null || progressSynced) {
			List<AgentRecord> currentRecords = transitions != null ? registry.records() : snapshots;
			if (transitions != null) synchronizeProgress(currentRecords);
			Set<UUID> currentGoals = new java.util.HashSet<>(Math.max(4, currentRecords.size() * 2));
			for (int i = 0, n = currentRecords.size(); i < n; i++) {
				AgentGoal g = currentRecords.get(i).currentGoal().orElse(null);
				if (g != null) currentGoals.add(g.goalId());
			}
			verifier.retainGoals(currentGoals);
			if (!faults.isEmpty()) {
				Map<AgentId, Long> currentGoalRevisions = new HashMap<>(currentRecords.size() * 2);
				for (int i = 0, n = currentRecords.size(); i < n; i++) {
					AgentRecord r = currentRecords.get(i);
					if (r.currentGoal().isPresent()) currentGoalRevisions.put(r.agentId(), r.goalRevision());
				}
				faults.entrySet().removeIf(entry -> !Objects.equals(
						currentGoalRevisions.get(entry.getKey()), entry.getValue().goalRevision()));
			}
			if (!confirmationRequests.isEmpty()) {
				confirmationRequests.entrySet().removeIf(entry -> !currentGoals.contains(entry.getValue()));
			}
		}
		return transitions == null ? List.of() : List.copyOf(transitions);
	}

	private void promoteFirstValidQueuedGoal(
			AgentRecord record,
			long now,
			List<AgentTransition> transitions
	) {
		while (readyToPromote(record)) {
			AgentGoal queued = record.queuedGoals().getFirst();
			try {
				queuedGoalValidator.accept(queued.spec());
			} catch (AgentDomainException exception) {
				AgentTransition rejected = registry.rejectQueuedGoal(
						record.agentId(), queued.goalId(), rejectionReason(record.lastError(), queued, exception), now);
				transitions.add(rejected);
				record = rejected.after();
				continue;
			}
			transitions.add(registry.promoteSatisfied(record.agentId(), now));
			return;
		}
	}

	private static String rejectionReason(
			String previous,
			AgentGoal queued,
			AgentDomainException exception
	) {
		String detail = exception.getMessage();
		if (detail == null || detail.isBlank()) detail = exception.code();
		String notice = "Skipped queued goal '" + queued.prompt() + "' [" + exception.code() + "]: " + detail;
		String combined = previous.isBlank() ? notice : previous + " | " + notice;
		return AgentValidators.boundedText(combined, "error", AgentConstants.MAX_ERROR_LENGTH);
	}

	public GoalCompletionVerifier.VerificationResult evaluate(AgentId agentId) {
		synchronizeProgress();
		AgentRecord record = registry.require(agentId);
		long tick = serverTick.getAsLong();
		return verifySafely(record, tick);
	}

	public GoalCompletionVerifier.VerificationResult evaluateRequest(
			AgentId agentId, long requestedRevision, String goalFingerprint
	) {
		AgentRecord record = registry.require(agentId);
		AgentGoal goal = record.currentGoal().orElseThrow(
				() -> new AgentDomainException("NO_CURRENT_GOAL", "Agent has no current goal to verify"));
		if (!goal.spec().fingerprint().equals(Objects.requireNonNull(goalFingerprint, "goalFingerprint must not be null"))) {
			throw new AgentDomainException("STALE_GOAL_FINGERPRINT", "Completion request does not match the immutable current goal");
		}
		if (record.goalRevision() == requestedRevision) {
			var result = evaluate(agentId);
			if (result.awaitingOperatorConfirmation()) confirmationRequests.put(agentId, goal.goalId());
			else confirmationRequests.remove(agentId);
			return result;
		}
		if (record.goalRevision() > 0L && record.goalRevision() - 1L == requestedRevision && goal.status() == GoalStatus.SATISFIED) {
			var evidence = goal.evidence().orElseThrow();
			return new GoalCompletionVerifier.VerificationResult(
					true, requestedRevision, evidence.reasonCode(), evidence.facts());
		}
		throw new AgentDomainException("STALE_REVISION", "Completion request revision is stale");
	}

	public Optional<AgentTransition> acceptVerified(
			AgentId agentId,
			long requestedRevision,
			String goalFingerprint,
			GoalCompletionVerifier.VerificationResult result
	) {
		Objects.requireNonNull(result, "result must not be null");
		if (!result.verified()) throw new IllegalArgumentException("Only verified evidence may be accepted");
		AgentRecord record = registry.require(agentId);
		AgentGoal goal = record.currentGoal().orElseThrow(
				() -> new AgentDomainException("NO_CURRENT_GOAL", "Agent has no current goal to satisfy"));
		if (!goal.spec().fingerprint().equals(goalFingerprint)) {
			throw new AgentDomainException("STALE_GOAL_FINGERPRINT", "Verified evidence targets a stale goal");
		}
		if (record.goalRevision() > 0L && record.goalRevision() - 1L == requestedRevision && goal.status() == GoalStatus.SATISFIED) {
			return Optional.empty();
		}
		if (record.goalRevision() != requestedRevision) {
			throw new AgentDomainException("STALE_REVISION", "Verified evidence targets a stale goal revision");
		}
		return Optional.of(registry.satisfyGoal(
				agentId, requestedRevision, result.evidence(serverTick.getAsLong()), epochMillis.getAsLong()));
	}

	public void recordKill(AgentId agentId, String entityType) {
		synchronizeProgress();
		killLedger.record(agentId, entityType, epochMillis.getAsLong());
	}

	public void confirm(AgentId agentId, UUID goalId) {
		AgentRecord record = registry.require(agentId);
		UUID currentGoalId = record.currentGoal().map(AgentGoal::goalId)
				.orElseThrow(() -> new AgentDomainException("NO_CURRENT_GOAL", "Agent has no current goal to confirm"));
		if (!currentGoalId.equals(Objects.requireNonNull(goalId, "goalId must not be null"))) {
			throw new AgentDomainException("STALE_GOAL_CONFIRMATION", "Operator confirmation targets a stale goal");
		}
		operatorConfirmations.confirm(goalId);
	}

	/** Short replies confirm only an already requested check for this exact goal, with fresh facts. */
	public boolean confirmFromSpeech(AgentId agentId) {
		AgentRecord record = registry.require(agentId);
		UUID requestedGoal = confirmationRequests.get(agentId);
		if (requestedGoal == null || !record.currentGoal().map(goal -> goal.goalId().equals(requestedGoal)).orElse(false)) return false;
		if (!evaluate(agentId).awaitingOperatorConfirmation()) return false;
		confirm(agentId, requestedGoal);
		confirmationRequests.remove(agentId);
		return true;
	}

	public AgentKillLedger killLedger() {
		return killLedger;
	}

	public SurvivalProgressLedger survivalProgress() {
		return survivalProgress;
	}

	public OperatorConfirmationLedger operatorConfirmations() {
		return operatorConfirmations;
	}

	public List<VerificationFault> faults() {
		return List.copyOf(faults.values());
	}

	private List<AgentRecord> synchronizeProgress() {
		List<AgentRecord> records = registry.records();
		synchronizeProgress(records);
		return records;
	}

	private boolean synchronizeProgressIfChanged(List<AgentRecord> records) {
		int n = records.size();
		if (syncedCount == n) {
			boolean same = true;
			for (int i = 0; i < n; i++) {
				AgentRecord r = records.get(i);
				AgentGoal g = r.currentGoal().orElse(null);
				UUID gId = g == null ? null : g.goalId();
				GoalStatus gStatus = g == null ? null : g.status();
				if (!syncedAgentIds[i].equals(r.agentId())
						|| !Objects.equals(syncedGoalIds[i], gId)
						|| syncedGoalStatuses[i] != gStatus
						|| syncedGoalRevisions[i] != r.goalRevision()) {
					same = false;
					break;
				}
			}
			if (same) return false;
		}
		synchronizeProgress(records);
		return true;
	}

	private void synchronizeProgress(List<AgentRecord> records) {
		int n = records.size();
		if (syncedAgentIds == null || syncedAgentIds.length < n) {
			syncedAgentIds = new AgentId[Math.max(4, n)];
			syncedGoalIds = new UUID[syncedAgentIds.length];
			syncedGoalStatuses = new GoalStatus[syncedAgentIds.length];
			syncedGoalRevisions = new long[syncedAgentIds.length];
		}
		syncedCount = n;
		ArrayList<AgentKillLedger.KillProgressRequirement> requirements = new ArrayList<>();
		ArrayList<SurvivalProgressLedger.Requirement> survivalRequirements = new ArrayList<>();
		Set<UUID> activeGoalIds = new java.util.HashSet<>();
		ArrayList<AgentKillLedger.GoalActivation> activations = new ArrayList<>();
		for (int i = 0; i < n; i++) {
			AgentRecord record = records.get(i);
			AgentGoal goal = record.currentGoal().orElse(null);
			syncedAgentIds[i] = record.agentId();
			syncedGoalIds[i] = goal == null ? null : goal.goalId();
			syncedGoalStatuses[i] = goal == null ? null : goal.status();
			syncedGoalRevisions[i] = record.goalRevision();
			if (goal == null || goal.status() != GoalStatus.ACTIVE && goal.status() != GoalStatus.RECOVERING) continue;
			activeGoalIds.add(goal.goalId());
			activations.add(new AgentKillLedger.GoalActivation(goal.goalId(), record.agentId(), goal.createdAtEpochMs()));
			Map<KillRequirementKey, Integer> requiredByEntity = new HashMap<>();
			collectKillRequirements(goal.spec().completion(), requiredByEntity);
			if (!requiredByEntity.isEmpty()) {
				// All-time leaves share the ledger with post-start leaves of the same type, so all-time progress must
				// retain enough evidence for both together (the verifier allocates distinct kills across them).
				for (Map.Entry<KillRequirementKey, Integer> entry : Map.copyOf(requiredByEntity).entrySet()) {
					if (entry.getKey().afterGoalStart()) {
						requiredByEntity.computeIfPresent(new KillRequirementKey(entry.getKey().entityType(), false),
								(key, total) -> Math.addExact(total, entry.getValue()));
					}
				}
				for (Map.Entry<KillRequirementKey, Integer> entry : requiredByEntity.entrySet()) {
					requirements.add(new AgentKillLedger.KillProgressRequirement(
							goal.goalId(), record.agentId(), entry.getKey().entityType(),
							entry.getKey().afterGoalStart(), goal.createdAtEpochMs(), entry.getValue()));
				}
			}
			collectSurvivalRequirements(
					goal.goalId(), record.agentId(), goal.spec().completion(), "root", survivalRequirements);
		}
		killLedger.synchronizeProgress(requirements, activations);
		survivalProgress.synchronizeProgress(survivalRequirements);
		operatorConfirmations.retainGoals(activeGoalIds);
	}

	private static void collectSurvivalRequirements(
			UUID goalId,
			AgentId agentId,
			GoalPredicate predicate,
			String path,
			List<SurvivalProgressLedger.Requirement> requirements
	) {
		if (predicate instanceof GoalPredicate.SurviveDuration survive) {
			requirements.add(new SurvivalProgressLedger.Requirement(goalId, agentId, path, survive.ticks()));
			return;
		}
		List<GoalPredicate> children;
		if (predicate instanceof GoalPredicate.AllOf all) children = all.predicates();
		else if (predicate instanceof GoalPredicate.AnyOf any) children = any.predicates();
		else return;
		for (int index = 0; index < children.size(); index++) {
			collectSurvivalRequirements(goalId, agentId, children.get(index), path + "." + index, requirements);
		}
	}

	private static void collectKillRequirements(
			GoalPredicate predicate, Map<KillRequirementKey, Integer> requiredByEntity
	) {
		if (predicate instanceof GoalPredicate.EntityKilledByAgent killed) {
			requiredByEntity.merge(
					new KillRequirementKey(killed.entityType(), killed.afterGoalStart()), 1, Math::addExact);
			return;
		}
		if (predicate instanceof GoalPredicate.AllOf all) {
			for (GoalPredicate child : all.predicates()) {
				collectKillRequirements(child, requiredByEntity);
			}
			return;
		}
		if (predicate instanceof GoalPredicate.AnyOf any) {
			for (GoalPredicate child : any.predicates()) {
				collectKillRequirements(child, requiredByEntity);
			}
		}
	}

	private record KillRequirementKey(String entityType, boolean afterGoalStart) { }

	private GoalCompletionVerifier.VerificationResult verifySafely(AgentRecord record, long tick) {
		VerificationFault existing = faults.get(record.agentId());
		if (existing != null && existing.goalRevision() == record.goalRevision() && tick < existing.retryAtTick()) {
			return failed(record.goalRevision(), "VERIFIER_RETRY_PENDING");
		}
		try {
			GoalCompletionVerifier.VerificationResult result = verifier.verify(
					record,
					facts.apply(record.agentId()).orElse(null),
					killLedger,
					tick,
					record.currentGoal().map(AgentGoal::goalId).filter(operatorConfirmations::isConfirmed).isPresent()
			);
			faults.remove(record.agentId());
			return result;
		} catch (RuntimeException exception) {
			int failures = existing != null && existing.goalRevision() == record.goalRevision()
					? existing.consecutiveFailures() + 1 : 1;
			long delay = Math.min(MAX_RETRY_DELAY_TICKS, 1L << Math.min(failures - 1, 30));
			String exceptionType = exception.getClass().getSimpleName();
			if (exceptionType.isBlank()) exceptionType = exception.getClass().getName();
			faults.put(record.agentId(), new VerificationFault(
					record.agentId(), record.goalRevision(), exceptionType, failures, tick + delay));
			return failed(record.goalRevision(), "VERIFIER_ERROR");
		}
	}

	private static GoalCompletionVerifier.VerificationResult failed(long revision, String reasonCode) {
		return new GoalCompletionVerifier.VerificationResult(false, revision, reasonCode, List.of());
	}

	public record VerificationFault(
			AgentId agentId,
			long goalRevision,
			String exceptionType,
			int consecutiveFailures,
			long retryAtTick
	) {
		public VerificationFault {
			Objects.requireNonNull(agentId, "agentId must not be null");
			Objects.requireNonNull(exceptionType, "exceptionType must not be null");
			if (goalRevision < 0L || consecutiveFailures <= 0 || retryAtTick < 0L) {
				throw new IllegalArgumentException("Verification fault fields are invalid");
			}
		}
	}

	private static boolean readyToPromote(AgentRecord record) {
		return record.state() == AgentLifecycleState.COMPLETED
				&& record.currentGoal().map(goal -> goal.status() == GoalStatus.SATISFIED).orElse(false)
				&& !record.queuedGoals().isEmpty();
	}
}
