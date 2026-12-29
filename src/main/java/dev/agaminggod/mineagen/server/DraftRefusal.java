package dev.agaminggod.mineagen.server;

import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.server.goal.PendingGoalDraft;
import dev.agaminggod.mineagen.server.pov.AgentControlReservations;
import java.util.Set;
import java.util.UUID;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

/**
 * A task was read, but the agent cannot take it now: it is busy, dead or its list is full. Reading it again would not
 * help, so the task is dropped and the player who asked is told why. What the agent is doing goes on.
 */
public final class DraftRefusal {
	/** Refusals about the agent or the player, not about how the task was read. The coordinator has the same list. */
	private static final Set<String> FINAL = Set.of("INVALID_TRANSITION", "QUEUE_FULL", "NO_CURRENT_GOAL",
			"GOAL_DRAFT_FORBIDDEN", "STALE_GOAL_DRAFT", AgentControlReservations.RESERVED_CODE);

	private DraftRefusal() {
	}

	public static boolean end(AgentManager manager, AgentId agentId, UUID draftId, String code, String message) {
		if (!FINAL.contains(code)) return false;
		PendingGoalDraft draft = manager.goalDraft(draftId).orElse(null);
		if (draft == null || !draft.agentId().equals(agentId) || !draft.intent().acceptsCoordinatorProposal()) return false;
		if (!manager.removeGoalDraft(draftId)) return false;
		ServerPlayer asker = manager.server() == null ? null : manager.server().getPlayerList().getPlayer(draft.requestingPlayerId());
		if (asker != null) {
			var record = manager.registry().require(agentId);
			asker.sendSystemMessage(Component.literal(CommandVoice.refusal(code, message, CommandVoice.Who.of(manager.displayName(record), record))));
		}
		return true;
	}
}
