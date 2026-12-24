package dev.agaminggod.mineagen.client.gui;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.control.AgentControlActions;
import dev.agaminggod.mineagen.control.AgentControlAgent;
import dev.agaminggod.mineagen.control.AgentControlPresentation;
import net.minecraft.network.chat.Component;

/** One word for what a bot is doing, its sign, and a line that says what to do about it. Only this screen shows these. */
public record BoardState(ConsoleDraw.StateMark mark, String word, String detail) {
	/** {@code elapsedMs} is the time in this state, below 0 when not known. */
	static BoardState of(AgentControlAgent agent, JsonObject live, long elapsedMs) {
		AgentControlPresentation.StateCue cue = AgentControlPresentation.stateCue(agent.state());
		ConsoleDraw.StateMark mark = ConsoleDraw.stateMark(cue);
		// The server keeps the last answer until the next one, so it counts only while the bot is still deciding.
		if (agent.awaitingConfirmation() && (cue == AgentControlPresentation.StateCue.THINKING || cue == AgentControlPresentation.StateCue.STARTING)) {
			return new BoardState(ConsoleDraw.stateMark(AgentControlPresentation.StateCue.NEEDS_ATTENTION),
					tr("needs_you"), tr("finished.detail"));
		}
		return switch (cue) {
			case STARTING -> new BoardState(mark, tr("waking"), tr("waking.detail"));
			case THINKING -> new BoardState(mark, tr("thinking"), elapsedMs < 1_000L ? "" : soFar(elapsedMs));
			case WORKING -> new BoardState(mark, action(live), "");
			case PAUSED -> new BoardState(mark, tr("paused"), AgentControlActions.supports(agent, "resume") ? tr("paused.detail") : "");
			case DONE -> new BoardState(mark, tr("done"), "");
			case DEAD -> new BoardState(mark, tr("died"), tr("died.detail"));
			case READY -> new BoardState(mark, tr("ready"), tr("ready.detail"));
			case NEEDS_ATTENTION -> new BoardState(mark, tr("needs_you"), "");
			case DISCONNECTED, UNKNOWN -> new BoardState(mark, tr("away"), tr("away.detail"));
		};
	}

	private static String action(JsonObject live) {
		return BoardLiveView.events(live).stream().filter(event -> event.kind() == ActivityText.Kind.ACTION)
				.map(BoardLiveView.Event::message).findFirst().orElseGet(() -> tr("working"));
	}

	private static String soFar(long elapsedMs) {
		long seconds = elapsedMs / 1_000L, minutes = seconds / 60L;
		if (minutes == 0) return tr(seconds == 1 ? "second" : "seconds", seconds);
		return tr(minutes == 1 ? "minute" : "minutes", minutes);
	}

	private static String tr(String key, Object... args) {
		return Component.translatable("screen.mineagen.state." + key, args).getString();
	}
}
