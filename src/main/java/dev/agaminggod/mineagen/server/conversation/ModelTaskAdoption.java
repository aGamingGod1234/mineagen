package dev.agaminggod.mineagen.server.conversation;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentLifecycleState;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Server rules for a model's takeTask call. Only an operator gives tasks; active work is never replaced here (the
 * panel and speech paths do that), and a taken-over agent accepts no new task.
 */
public final class ModelTaskAdoption {
	public enum Operation { START, RESUME, REPLACE, QUEUE, CORRECT, STOP }

	/** chat.sideJobs: what the operator wants done with the task the bot is on. NONE: nothing was said about it. */
	public enum Change { NONE, REPLACE, AFTER, CORRECT, STOP }

	private ModelTaskAdoption() {
	}

	public static Operation operation(AgentLifecycleState state, boolean resumeRequested, boolean operator, boolean reserved) {
		Objects.requireNonNull(state, "state must not be null");
		if (reserved) {
			throw new AgentDomainException("AGENT_TAKEN_OVER", "A player is controlling this agent right now.");
		}
		if (!operator) {
			throw new AgentDomainException("NOT_OPERATOR", "Only an operator can give me a task.");
		}
		if (resumeRequested) {
			if (state != AgentLifecycleState.PAUSED) {
				throw new AgentDomainException("NOTHING_TO_RESUME", "There is no paused task to resume.");
			}
			return Operation.RESUME;
		}
		if (state == AgentLifecycleState.IDLE || state == AgentLifecycleState.COMPLETED) return Operation.START;
		if (state == AgentLifecycleState.PAUSED) return Operation.START;
		if (state.isActive()) {
			throw new AgentDomainException("AGENT_BUSY", "I already have a task.");
		}
		throw new AgentDomainException("AGENT_UNAVAILABLE",
				"I cannot take a task while " + state.name().toLowerCase(java.util.Locale.ROOT) + ".");
	}

	/**
	 * As above, and with chat.sideJobs an operator may also end the running task for this one, put this one after it,
	 * add these words to it, or stop it (it stays paused, to be resumed). A paused task is still the task: it can be
	 * corrected, which takes it up again, and another can wait behind it.
	 */
	public static Operation operation(AgentLifecycleState state, boolean resumeRequested, Change change, boolean operator, boolean reserved) {
		if (change == Change.NONE || resumeRequested || reserved || !operator) return operation(state, resumeRequested, operator, reserved);
		boolean paused = state == AgentLifecycleState.PAUSED && (change == Change.CORRECT || change == Change.AFTER);
		if (!state.isActive() && !paused) {
			if (change == Change.STOP || change == Change.CORRECT) throw new AgentDomainException("NOTHING_TO_STOP", "I have no running task.");
			return operation(state, false, true, false);
		}
		return switch (change) {
			case REPLACE -> Operation.REPLACE;
			case AFTER -> Operation.QUEUE;
			case CORRECT -> Operation.CORRECT;
			case STOP -> Operation.STOP;
			case NONE -> throw new AssertionError("handled above");
		};
	}

	/** The requester must have sent a message Minecraft delivered this goal revision, so the model cannot credit anyone else. */
	public static void requireSpokenBy(Optional<SpokenRequest> spoken, UUID requesterId, long goalRevision, String text) {
		Objects.requireNonNull(requesterId, "requesterId must not be null");
		SpokenRequest request = spoken.orElseThrow(() -> new AgentDomainException("UNKNOWN_REQUEST",
				"I cannot find the message that asked for this."));
		if (!request.sourceId().equals(requesterId)) {
			throw new AgentDomainException("REQUESTER_MISMATCH", "That message was sent by someone else.");
		}
		if (!request.text().equals(text)) {
			throw new AgentDomainException("REQUEST_MISMATCH", "Use the exact delivered operator message as the task.");
		}
		if (request.goalRevision() != goalRevision) {
			throw new AgentDomainException("STALE_REQUEST", "That message was for an earlier task.");
		}
	}

	public static void requireRequestedOperation(String text, boolean resume) {
		if (resume && !dev.agaminggod.mineagen.server.goal.GoalCompiler.isResumeRequest(text)) {
			throw new AgentDomainException("REQUEST_MISMATCH", "That operator message did not request resuming the task.");
		}
	}

	public record TaskRequest(String requestId, long goalRevision, UUID requesterId, long conversationSequence,
			String request, boolean resume, Change change) {
		public TaskRequest(String requestId, long goalRevision, UUID requesterId, long conversationSequence, String request, boolean resume) {
			this(requestId, goalRevision, requesterId, conversationSequence, request, resume, Change.NONE);
		}

		public TaskRequest {
			Objects.requireNonNull(change, "change must not be null");
			Objects.requireNonNull(requestId, "requestId must not be null");
			Objects.requireNonNull(requesterId, "requesterId must not be null");
			Objects.requireNonNull(request, "request must not be null");
		}
	}

	/** accepted: the goal started or resumed; pending: it starts once its translation validates; rejected: why not. */
	public record Outcome(String status, String reasonCode, String message, long goalRevision) {
		public static Outcome accepted(String reasonCode, String message, long goalRevision) {
			return new Outcome("accepted", reasonCode, message, goalRevision);
		}

		public static Outcome pending(String reasonCode, String message, long goalRevision) {
			return new Outcome("pending", reasonCode, message, goalRevision);
		}

		public static Outcome rejected(String reasonCode, String message, long goalRevision) {
			return new Outcome("rejected", reasonCode, message, goalRevision);
		}
	}

	public record SpokenRequest(long sequence, UUID sourceId, long goalRevision, String text) {
		public SpokenRequest {
			Objects.requireNonNull(sourceId, "sourceId must not be null");
		}
	}

	/** Player messages delivered to each agent, bounded and single-use for task adoption. */
	public static final class SpokenRequests {
		static final int PER_AGENT = 32;
		private final Map<AgentId, ArrayDeque<SpokenRequest>> byAgent = new HashMap<>();
		// Operators' requests, apart from everyone else's so that a flood cannot push them out.
		private final Map<AgentId, ArrayDeque<SpokenRequest>> byOperators = new HashMap<>();

		public synchronized void record(ConversationEvent event) {
			Objects.requireNonNull(event, "event must not be null");
			// chat.hearsName: an operator's line in ordinary chat that was meant for this bot counts too.
			boolean heard = event.wake() == ConversationEvent.Wake.WAKE && event.operator();
			if (!heard && !ConversationWakePolicy.isPlayerGoalChannel(event.kind(), event.audience())) return;
			UUID sourceId;
			try {
				sourceId = UUID.fromString(event.sourceId());
			} catch (IllegalArgumentException exception) {
				return;
			}
			ArrayDeque<SpokenRequest> recent = (event.operator() ? byOperators : byAgent).computeIfAbsent(event.agentId(), ignored -> new ArrayDeque<>());
			recent.addLast(new SpokenRequest(event.sequence(), sourceId, event.goalRevision(), event.text()));
			while (recent.size() > PER_AGENT) recent.removeFirst();
		}

		public synchronized Optional<SpokenRequest> find(AgentId agentId, long sequence) {
			return Stream.of(byOperators, byAgent).map(kept -> kept.get(agentId)).filter(Objects::nonNull)
					.flatMap(ArrayDeque::stream).filter(entry -> entry.sequence() == sequence).findFirst();
		}

		/** The task changed, but what operators said before it did was said about this same work: it may still be acted on. */
		public synchronized void carry(AgentId agentId, long fromRevision, long toRevision) {
			ArrayDeque<SpokenRequest> recent = byOperators.get(agentId);
			if (recent == null) return;
			List<SpokenRequest> kept = recent.stream().map(entry -> entry.goalRevision() != fromRevision ? entry
					: new SpokenRequest(entry.sequence(), entry.sourceId(), toRevision, entry.text())).toList();
			recent.clear();
			recent.addAll(kept);
		}

		/** One message adopts at most one task. */
		public synchronized void consume(AgentId agentId, long sequence) {
			for (Map<AgentId, ArrayDeque<SpokenRequest>> kept : List.of(byOperators, byAgent)) {
				ArrayDeque<SpokenRequest> recent = kept.get(agentId);
				if (recent != null) recent.removeIf(entry -> entry.sequence() == sequence);
			}
		}
	}

	/** Who asked for a model-adopted task, so that player may confirm an open task is done. */
	public static final class Requesters {
		private record Entry(UUID requesterId, Optional<UUID> goalId, Optional<UUID> draftId) { }

		private final Map<AgentId, Entry> byAgent = new HashMap<>();

		public synchronized void startedGoal(AgentId agentId, UUID goalId, UUID requesterId) {
			byAgent.put(agentId, new Entry(requesterId, Optional.of(goalId), Optional.empty()));
		}

		public synchronized void pendingDraft(AgentId agentId, UUID draftId, UUID requesterId) {
			byAgent.put(agentId, new Entry(requesterId, Optional.empty(), Optional.of(draftId)));
		}

		public synchronized void draftActivated(AgentId agentId, UUID draftId, UUID goalId) {
			Entry entry = byAgent.get(agentId);
			if (entry != null && entry.draftId().equals(Optional.of(draftId))) {
				byAgent.put(agentId, new Entry(entry.requesterId(), Optional.of(goalId), Optional.empty()));
			}
		}

		public synchronized boolean mayConfirm(AgentId agentId, Optional<UUID> currentGoalId, UUID playerId, boolean operator) {
			Entry entry = byAgent.get(agentId);
			return operator && entry != null && playerId != null && entry.requesterId().equals(playerId)
					&& entry.goalId().isPresent() && entry.goalId().equals(currentGoalId);
		}
	}
}
