package dev.agaminggod.mineagen.server.goal;

import dev.agaminggod.mineagen.agent.AgentId;
import java.util.List;

public final class PlanProgressFacts {
	private PlanProgressFacts() { }

	public static boolean advancementCompleted(boolean displayed, boolean wasDone, boolean isDone) {
		return displayed && !wasDone && isDone;
	}

	public static List<String> verifiedKills(AgentKillLedger.Snapshot ledger, AgentId agentId, long goalStartedAtEpochMs) {
		return ledger.events().stream()
				.filter(event -> event.agentId().equals(agentId) && event.occurredAtEpochMs() >= goalStartedAtEpochMs)
				.map(AgentKillLedger.KillEvent::entityType).distinct().toList();
	}

	/** Kills after the goal's activation fence; before its first synchronization, the timestamp is the best boundary. */
	public static List<String> verifiedKills(AgentKillLedger.Snapshot ledger, AgentId agentId, java.util.UUID goalId, long goalStartedAtEpochMs) {
		java.util.Optional<AgentKillLedger.ActivationFence> fence = ledger.activationFence(goalId, agentId);
		if (fence.isEmpty()) return verifiedKills(ledger, agentId, goalStartedAtEpochMs);
		long after = fence.get().afterSequenceExclusive();
		return java.util.stream.Stream.concat(fence.get().creditedTypes().stream(), ledger.events().stream()
						.filter(event -> event.agentId().equals(agentId) && event.sequence() > after)
						.map(AgentKillLedger.KillEvent::entityType))
				.distinct().toList();
	}
}
