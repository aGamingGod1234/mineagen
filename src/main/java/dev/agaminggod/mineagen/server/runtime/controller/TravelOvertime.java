package dev.agaminggod.mineagen.server.runtime.controller;

/**
 * Whether a trip whose timeoutMs ran out goes on to its end: only while its pace of the last {@link #WINDOW_MS} gets it
 * there inside {@link #extraMs}, or while it is within {@link #LAST_BLOCKS} blocks and came any closer in that window: the last
 * cells of a tunnel take seconds each. A trip that slowed, turned away or is too far off stops at its limit as before.
 */
final class TravelOvertime {
	static final long WINDOW_MS = 15_000L, SAMPLE_MS = 1_000L, MIN_EXTRA_MS = 20_000L, MAX_EXTRA_MS = 40_000L;
	/** Slower than this is standing about, not travelling (blocks a second). */
	static final double MIN_PACE = 0.1D;
	static final double LAST_BLOCKS = 6.0D;
	private static final int SLOTS = (int) (WINDOW_MS / SAMPLE_MS) + 1;

	private final long startedAt, timeoutMs, extraMs;
	private final long[] at = new long[SLOTS];
	private final double[] left = new double[SLOTS];
	private int samples;

	TravelOvertime(long startedAt, long timeoutMs) {
		this(startedAt, timeoutMs, extraMs(timeoutMs));
	}

	/** {@code extraMs}: the most that may be added, which for what is left of an order is the whole order's. */
	TravelOvertime(long startedAt, long timeoutMs, long extraMs) {
		this.extraMs = extraMs;
		this.startedAt = startedAt;
		this.timeoutMs = timeoutMs;
	}

	/** The coordinator's own wait for an action of this limit ({@code coordinator/src/work-lease-supervisor.mjs}). */
	static long coordinatorWaitMs(long timeoutMs) {
		return Math.max(125_000L, timeoutMs + Math.max(30_000L, timeoutMs / 2L));
	}

	/** The time again, at least 20 s and at most 40 s, and never past nine tenths of the coordinator's wait: a slow server's clock runs behind its. */
	static long extraMs(long timeoutMs) {
		long wanted = Math.max(MIN_EXTRA_MS, Math.min(MAX_EXTRA_MS, timeoutMs));
		return Math.max(0L, Math.min(wanted, coordinatorWaitMs(timeoutMs) * 9L / 10L - timeoutMs));
	}

	/** One trip tick with {@code blocksLeft} to the target. */
	void observe(long now, double blocksLeft) {
		if (samples > 0 && now - at[(samples - 1) % SLOTS] < SAMPLE_MS) return;
		at[samples % SLOTS] = now;
		left[samples++ % SLOTS] = blocksLeft;
	}

	/** {@code toGo}: blocks still to go before the trip counts as arrived. */
	boolean goesOn(long now, double blocksLeft, double toGo) {
		long remaining = startedAt + timeoutMs + extraMs - now;
		if (remaining <= 0L || samples == 0) return false;
		int oldest = samples <= SLOTS ? 0 : samples % SLOTS;
		long over = now - at[oldest];
		if (over < SAMPLE_MS) return false;
		if (toGo <= LAST_BLOCKS && left[oldest] - blocksLeft >= 0.5D) return true;
		double pace = (left[oldest] - blocksLeft) * 1_000.0D / over;
		return pace >= MIN_PACE && toGo / pace * 1_000.0D <= remaining;
	}
}
