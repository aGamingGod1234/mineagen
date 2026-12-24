package dev.agaminggod.mineagen.client.gui;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.control.AgentNowCard;
import java.util.List;

/** What the first page takes from one live view, read when the view arrives and not again on every frame. */
record BoardNews(JsonObject source, List<BoardLiveView.Step> steps, List<BoardRoad.Stop> road, List<BoardLiveView.Event> events,
		BoardLiveView.Event call, AgentNowCard.Live now) {
	static final BoardNews NONE = read(null);

	static BoardNews read(JsonObject live) {
		List<BoardLiveView.Step> steps = List.copyOf(BoardLiveView.steps(live));
		List<BoardLiveView.Event> events = BoardLiveView.events(live);
		BoardLiveView.Event call = BoardLiveView.call(live);
		// Not every provider lists its calls; the current one then stands for them.
		if (call != null && events.stream().noneMatch(BoardLiveView.Event::did)) events.addFirst(call);
		return new BoardNews(live, steps, List.copyOf(BoardRoad.ofPlan(steps)), List.copyOf(events), call, AgentNowCard.Live.from(live));
	}

	/** This one while {@code live} is the view it was read from. */
	BoardNews next(JsonObject live) {
		return live == source ? this : read(live);
	}

	/** What the bot is at; null when it is not known. The call tells what its body does, so a look or a plan on the way does not hide the walk. */
	BoardLiveView.Event doing() {
		boolean busy = call != null && call.kind() == ActivityText.Kind.ACTION;
		for (BoardLiveView.Event event : events) if (busy ? event.kind() == ActivityText.Kind.ACTION : event.did()) return event;
		return call;
	}
}
