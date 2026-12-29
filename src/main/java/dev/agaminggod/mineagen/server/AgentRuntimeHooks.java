package dev.agaminggod.mineagen.server;

import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentProfile;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.agent.AgentTransition;
import java.util.Objects;
import java.util.function.Supplier;

public interface AgentRuntimeHooks {
	AgentRuntimeHooks NO_OP = new AgentRuntimeHooks() {
	};

	default void validateProfile(AgentProfile profile) {
	}

	/** Unattended respawns wait until the coordinator can steer this bot. */
	default boolean canAutomaticallyRespawn(AgentRecord record) {
		return false;
	}

	/** Returns true only when the agent is now safe to reference through the coordinator protocol. */
	default boolean onCreated(AgentRecord record) {
		return true;
	}

	default void onTransition(AgentTransition transition) {
	}

	default void onRemoved(AgentId agentId, long terminalRevision) {
	}

	/** Cancels a detached action (no task: idle or completed). Returns true when one was running. */
	default boolean cancelDetachedAction(AgentId agentId, String reason) {
		return false;
	}

	default void onServerStopping() {
	}

	/** Serializes a local registry publication with a coordinator registry snapshot. */
	default <T> T withinPublicationBoundary(Supplier<T> publication) {
		return Objects.requireNonNull(publication, "publication must not be null").get();
	}
}
