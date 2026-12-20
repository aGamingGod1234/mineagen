package dev.agaminggod.mineagen.server.runtime;

/**
 * The body's clock: game-time milliseconds, 50 per server tick, so action timeouts stretch with a lagging server and
 * shrink with {@code /tick rate}. Not a timestamp: epoch times sent to the coordinator read the wall clock.
 */
public final class GameClock {
	public static final long MS_PER_TICK = 50L;

	private static final Object LOCK = new Object();
	private static long anchorWallMs;
	private static long anchorTick;
	private static long lastTick;
	private static boolean running;
	/** The current tick's game time, read off-thread too (the bridge admits actions between ticks). */
	private static volatile long nowMs = Long.MIN_VALUE;

	private GameClock() { }

	public static void serverTick(long tickCount) {
		synchronized (LOCK) {
			// A new server (or a tick count that went back) re-anchors; the old body state went with the old server.
			if (!running || tickCount < lastTick) {
				running = true;
				anchorTick = tickCount;
				anchorWallMs = Math.max(nowMs, System.currentTimeMillis());
			}
			lastTick = tickCount;
			nowMs = anchorWallMs + (tickCount - anchorTick) * MS_PER_TICK;
		}
	}

	/** The server stopped: until the next one ticks, the clock reads the wall clock again. */
	public static void serverStopped() {
		synchronized (LOCK) {
			running = false;
			nowMs = Long.MIN_VALUE;
		}
	}

	/** Game time in milliseconds; the wall clock while no server ticks. */
	public static long nowMs() {
		long value = nowMs;
		return value == Long.MIN_VALUE ? System.currentTimeMillis() : value;
	}
}
