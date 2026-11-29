package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.InputLease;
import dev.agaminggod.mineagen.server.runtime.input.InputOwner;
import dev.agaminggod.mineagen.server.runtime.input.LeasedServerInputController;
import net.minecraft.server.level.ServerPlayer;

/**
 * The input lease shared by fight_target and flee_from. COMBAT sits above navigation (100) and below
 * interaction (300); an operator takeover (1000) always wins arbitration without cancelling the action.
 */
final class CombatInputLease {
	static final int PRIORITY = 200;

	private final int priority;
	private LeasedServerInputController controller;
	private InputLease lease;

	CombatInputLease() {
		this(PRIORITY);
	}

	/** A lower priority lets every other part's keys win while this lease only fills the ticks nothing else drives. */
	CombatInputLease(int priority) {
		this.priority = priority;
	}

	void apply(ServerPlayer player, AgentInputState state) {
		if (lease == null) apply(AgentInputRuntime.controller(player), AgentInputRuntime.requireAgentId(player), state);
		else apply(controller, lease.agentId(), state);
	}

	void apply(LeasedServerInputController input, AgentId agentId, AgentInputState state) {
		controller = input;
		lease = controller.acquireOrReuse(agentId, InputOwner.COMBAT, priority, lease);
		controller.apply(lease, state);
	}

	void release() {
		if (lease == null) return;
		try {
			controller.release(lease);
		} catch (LeasedServerInputController.StaleInputLeaseException ignored) {
			// A lifecycle clear may already have invalidated every lease.
		}
		lease = null;
	}
}
