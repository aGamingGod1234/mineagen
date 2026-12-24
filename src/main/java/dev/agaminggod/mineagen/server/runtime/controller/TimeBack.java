package dev.agaminggod.mineagen.server.runtime.controller;

/**
 * body.timeBack: the time a carried-on order spends on a fight, a new pickaxe and the way back to its work does not count
 * as the order's own, up to {@link #MOST_MS} an order. The clock runs from the stop until the order goes on, whatever comes
 * up in between.
 */
final class TimeBack {
	static final long MOST_MS = 60_000L;
	private final long most;
	private long before;
	private long since = -1L;

	/** Per order; off unless -Dmineagen.body.timeBack=true. */
	static boolean enabled() {
		return Boolean.TRUE.equals(dev.agaminggod.mineagen.server.Switches.get("body.timeBack"));
	}

	TimeBack(boolean on) {
		most = on ? MOST_MS : 0L;
	}

	/** The order stopped for something; no change while it is stopped already. */
	void stops(long now) {
		if (since < 0L) since = now;
	}

	void goesOn(long now) {
		before = given(now);
		since = -1L;
	}

	/** How much later the order ends, as of now. */
	long given(long now) {
		return Math.min(most, before + (since < 0L ? 0L : Math.max(0L, now - since)));
	}

	/** The most the order can end later by. */
	long most() {
		return most;
	}
}
