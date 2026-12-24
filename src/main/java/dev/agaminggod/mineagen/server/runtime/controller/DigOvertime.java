package dev.agaminggod.mineagen.server.runtime.controller;

/**
 * dig.longTime: whether a dig whose timeoutMs ran out goes on to its end, up to {@link #EXTRA_MS} past that limit. Only when
 * its pace over the last {@link #WINDOW_S} seconds of digging gets it there inside that time, and from then on until
 * {@link #STALLED_TICKS} of digging bring it no closer. Time spent getting out of water or walking back is not digging and
 * does not count against its pace. A dig that slowed or is too far off stops at its limit as before.
 */
final class DigOvertime {
	static final long EXTRA_MS = 90_000L;
	static final int WINDOW_S = 45, FEWEST_TICKS = 200, STALLED_TICKS = 400;
	private static final int TICKS_A_SECOND = 20;
	private static final long MS_A_TICK = 1_000L / TICKS_A_SECOND;

	/** What was left at each of the last seconds of digging. */
	private final int[] left = new int[WINDOW_S + 1];
	private int samples;
	private int ticks;
	private int fewest = Integer.MAX_VALUE;
	private int closerAt;
	private boolean on;
	private long end;

	/** Per dig order; off unless -Dmineagen.dig.longTime=true. */
	static boolean enabled() {
		return Boolean.TRUE.equals(dev.agaminggod.mineagen.server.Switches.get("dig.longTime"));
	}

	DigOvertime(long limitAt) {
		end = limitAt + EXTRA_MS;
	}

	/** The same order begun again after a stop: its pace holds, and it ends no later than the whole order would have. */
	void goesOnFrom(DigOvertime before) {
		System.arraycopy(before.left, 0, left, 0, left.length);
		samples = before.samples;
		ticks = before.ticks;
		fewest = before.fewest;
		closerAt = before.closerAt;
		end = before.end;
	}

	/** One tick of digging with this much left, in levels, blocks of way or blocks to mine. */
	void digs(int toGo) {
		if (toGo < fewest) {
			fewest = toGo;
			closerAt = ticks;
		}
		if (ticks++ % TICKS_A_SECOND == 0) left[samples++ % left.length] = toGo;
	}

	/** Asked at and past the limit. */
	boolean goesOn(long now, int toGo) {
		if (now >= end) return false;
		if (on) return ticks - closerAt <= STALLED_TICKS;
		int oldest = Math.max(0, samples - left.length);
		int dug = ticks - oldest * TICKS_A_SECOND;
		int gained = samples == 0 ? 0 : left[oldest % left.length] - toGo;
		on = dug >= FEWEST_TICKS && gained > 0 && (double) toGo / gained * dug * MS_A_TICK <= end - now;
		return on;
	}

	/** The time the dig has from here: to its limit, or past it to the end of the extra time. */
	long remaining(long now, long toLimit) {
		return on ? end - now : toLimit;
	}
}
