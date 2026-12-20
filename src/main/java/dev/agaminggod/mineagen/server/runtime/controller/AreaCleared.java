package dev.agaminggod.mineagen.server.runtime.controller;

/**
 * fight_until's cleared area: after a kill, a look around that finds no mob of the type left ends the call, as a player
 * moves on from a cleared herd, instead of waiting {@link ServerFightUntilController#NO_TARGET_MS}.
 */
final class AreaCleared {
	/** The look around takes at least this long. */
	static final long MIN_QUIET_MS = 3_000L;
	/** A look around whose turns are held up still ends here. */
	static final long MAX_QUIET_MS = 5_000L;
	/** Look-around turns that make a full circle (60 degrees each). */
	static final int SWEEP_TURNS = 6;
	/** A gap this long between looking-around ticks means the body was doing something else (a hunt walk, a perch). */
	static final long GAP_MS = 250L;

	private long busyMs = -1L;
	private long quietFrom = Long.MIN_VALUE;
	private long quietStartMs;
	private long lastObservedMs = Long.MIN_VALUE / 2;
	private int fromStep;

	/** Zero kills or {@code waitsForMore} (spawners, a roofed body, roaming hunts) keeps the long wait. */
	static boolean applies(int kills, boolean waitsForMore) {
		return kills > 0 && !waitsForMore;
	}

	/** The body walked or waited this tick instead of looking around. */
	void busy(long elapsedMs) {
		busyMs = elapsedMs;
	}

	/** One tick of looking around between targets: how long it looked once the area counts as cleared, else -1. */
	long observe(int kills, boolean waitsForMore, long elapsedMs, long lastTargetMs, boolean busyNow, int lookStep) {
		if (!applies(kills, waitsForMore)) return -1L;
		if (busyNow) busyMs = elapsedMs;
		long from = Math.max(lastTargetMs, busyMs);
		if (from != quietFrom || elapsedMs - lastObservedMs > GAP_MS) {
			quietFrom = from;
			quietStartMs = elapsedMs;
			fromStep = lookStep;
		}
		lastObservedMs = elapsedMs;
		long quietMs = elapsedMs - quietStartMs;
		return cleared(quietMs, lookStep - fromStep) ? quietMs : -1L;
	}

	static boolean cleared(long quietMs, int sweepTurns) {
		return quietMs >= MAX_QUIET_MS || quietMs >= MIN_QUIET_MS && sweepTurns >= SWEEP_TURNS;
	}
}
