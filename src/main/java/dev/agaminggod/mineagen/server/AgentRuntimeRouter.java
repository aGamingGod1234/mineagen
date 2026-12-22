package dev.agaminggod.mineagen.server;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentLifecycleState;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.agent.AgentRegistry;
import dev.agaminggod.mineagen.agent.AgentTransition;
import java.util.Objects;

/** Revision-gated ingress for the multiplexed loopback bridge; networking, authentication and framing stay outside. */
public final class AgentRuntimeRouter {
	private final AgentRegistry registry;

	public AgentRuntimeRouter(AgentManager manager) {
		this.registry = Objects.requireNonNull(manager, "manager must not be null").registry();
	}

	public AgentTransition plannerStarted(AgentId agentId) {
		return registry.beginPlanning(agentId, System.currentTimeMillis());
	}

	public AgentTransition actionAccepted(AgentId agentId, long goalRevision) {
		return registry.beginAction(agentId, goalRevision, System.currentTimeMillis());
	}

	public AgentTransition actionFinished(AgentId agentId, long goalRevision) {
		return registry.actionFinished(agentId, goalRevision, System.currentTimeMillis());
	}

	public AgentTransition plannerFailed(AgentId agentId, long goalRevision, String error) {
		requireCurrentRevision(agentId, goalRevision);
		return registry.fail(agentId, error, System.currentTimeMillis());
	}

	public boolean isCurrentActiveRevision(AgentId agentId, long goalRevision) {
		return registry.isCurrentActiveRevision(agentId, goalRevision);
	}

	private void requireCurrentRevision(AgentId agentId, long goalRevision) {
		AgentRecord record = registry.require(agentId);
		if (!record.acceptsRevision(goalRevision)) {
			throw new AgentDomainException(
					"STALE_REVISION",
					"Rejected stale runtime message for " + agentId.shortValue()
			);
		}
		if (record.state() == AgentLifecycleState.PAUSED) {
			throw new AgentDomainException("AGENT_PAUSED", "Rejected runtime message for paused agent");
		}
	}
}
