package dev.agaminggod.mineagen.server.conversation;

import dev.agaminggod.mineagen.agent.AgentLifecycleState;
import java.util.Objects;

public final class ConversationWakePolicy {
	private ConversationWakePolicy() {
	}

	public static boolean mayInstallNewGoalFromSpeech(AgentLifecycleState state) {
		Objects.requireNonNull(state, "state must not be null");
		return state == AgentLifecycleState.IDLE || state == AgentLifecycleState.COMPLETED;
	}

	public static boolean shouldStartGoal(AgentLifecycleState state, ConversationKind kind) {
		Objects.requireNonNull(state, "state must not be null");
		Objects.requireNonNull(kind, "kind must not be null");
		if (state != AgentLifecycleState.IDLE
				&& state != AgentLifecycleState.COMPLETED
				&& state != AgentLifecycleState.PAUSED) {
			return false;
		}
		return switch (kind) {
			case PLAYER_MESSAGE, PROXIMITY_SPEECH -> true;
			case AGENT_MESSAGE, PLAYER_STEER -> false;
		};
	}

	/**
	 * Chat policy: a direct message from anyone wakes its recipient so it can answer; the operator's nearby speech
	 * wakes too. Public chat and anyone else's nearby speech are context for the next wake only.
	 */
	public static boolean wakesRecipient(ConversationKind kind, ConversationAudience audience, boolean operator) {
		Objects.requireNonNull(kind, "kind must not be null");
		Objects.requireNonNull(audience, "audience must not be null");
		return audience == ConversationAudience.DIRECT
				|| operator && kind == ConversationKind.PROXIMITY_SPEECH && audience == ConversationAudience.PROXIMITY;
	}

	/** The same rule for a delivered message, unless it was over its sender's limit ({@link WakeLimit}) or meant for the bot ({@link OrdinaryChat}). */
	public static boolean wakes(ConversationEvent event, boolean operator) {
		return switch (event.wake()) {
			case WAKE -> true;
			case CONTEXT -> false;
			case USUAL -> wakesRecipient(event.kind(), event.audience(), operator);
		};
	}

	/** Only the operator's direct message or own nearby speech may become a goal. */
	public static boolean givesGoal(ConversationKind kind, ConversationAudience audience, boolean operator) {
		return operator && isPlayerGoalChannel(kind, audience);
	}

	public static boolean isPlayerGoalChannel(ConversationKind kind, ConversationAudience audience) {
		return kind == ConversationKind.PLAYER_MESSAGE && audience == ConversationAudience.DIRECT
				|| kind == ConversationKind.PROXIMITY_SPEECH && audience == ConversationAudience.PROXIMITY;
	}

	/** An operator's typed or spoken instruction can change the task without a goal-panel visit. */
	public static boolean mayReplaceGoalFromSpeech(AgentLifecycleState state, ConversationKind kind,
			ConversationAudience audience, boolean operator) {
		return operator && isPlayerGoalChannel(kind, audience)
				&& (state.isActive() || state == AgentLifecycleState.PAUSED);
	}

	public static boolean isCompletionConfirmation(String text) {
		return switch (text.strip().toLowerCase(java.util.Locale.ROOT).replaceFirst("[.!]+$", "").strip()) {
			case "yes", "yep", "yeah", "confirmed", "i confirm", "yes, confirmed", "that's right", "thats right" -> true;
			default -> false;
		};
	}
}
