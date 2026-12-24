package dev.agaminggod.mineagen.server;

import dev.agaminggod.mineagen.control.LiveTaskViewPayload.Snapshot;
import dev.agaminggod.mineagen.server.LiveTaskViewSync.SentView;
import java.util.UUID;

/** Which replay an open bot window does not need, because its player was just sent the same view. */
public final class LiveTaskViewRepeatVerification {
	private static int assertions;

	private LiveTaskViewRepeatVerification() {
	}

	public static int verify() {
		assertions = 0;
		UUID bot = UUID.randomUUID();
		Snapshot view = new Snapshot(bot, true, "Connected", "{\"goalRevision\":1}");
		SentView sent = new SentView(view, 100);
		int last = 100 + LiveTaskViewSync.REPEAT_TICKS;
		check(!SentView.stillShown(null, view, 100), "A player who was sent nothing gets the view");
		check(SentView.stillShown(sent, new Snapshot(bot, true, "Connected", "{\"goalRevision\":1}"), 110), "The same view half a second later is not sent again");
		check(SentView.stillShown(sent, view, last - 1), "The same view is held back until the repeat is due");
		check(!SentView.stillShown(sent, view, last), "The same view is repeated when it is due");
		check(!SentView.stillShown(sent, view, 99), "A tick count that went back never holds a view");
		check(!SentView.stillShown(sent, new Snapshot(bot, true, "Connected", "{\"goalRevision\":2}"), 110), "Changed data is sent");
		check(!SentView.stillShown(sent, new Snapshot(bot, true, "Waiting for live task data", "{\"goalRevision\":1}"), 110), "A changed status is sent");
		check(!SentView.stillShown(sent, new Snapshot(bot, false, "Connected", "{\"goalRevision\":1}"), 110), "Going offline is sent");
		check(!SentView.stillShown(sent, new Snapshot(UUID.randomUUID(), true, "Connected", "{\"goalRevision\":1}"), 110), "Another bot's view is sent");
		return assertions;
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
		assertions++;
	}
}
