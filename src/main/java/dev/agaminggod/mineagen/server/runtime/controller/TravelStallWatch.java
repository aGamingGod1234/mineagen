package dev.agaminggod.mineagen.server.runtime.controller;

/**
 * travel_to's stall watchdog: feet that move under a block in {@link #WINDOW_TICKS} with no block placed or mined end
 * the trip as STALLED_IN_PLACE; placing or mining restarts the window, since tunnelling and bridging move slowly.
 */
final class TravelStallWatch {
	/** Feet this far from where the window started (any direction: a pillar or a staircase moves up or down) are moving. */
	static final double MOVE_BLOCKS = 1.0D;
	/** About 10 s at 20 ticks a second. */
	static final int WINDOW_TICKS = 200;

	enum Verdict { MOVED, WORKED, STILL, STALLED }

	private boolean anchored;
	private double anchorX, anchorY, anchorZ;
	private long anchorTick;
	private long lastWork;
	private long workHolds;

	/** A stall turns the trip to building when allowed, not yet due, walking, and a block from the last such turn. */
	static boolean buildFirst(boolean build, boolean buildRefused, boolean buildingDue, boolean walking, double fromLastTurn) {
		return build && !buildRefused && !buildingDue && walking && fromLastTurn >= MOVE_BLOCKS;
	}

	/** Moves the window's start forward by {@code ticks} the leg held still for the knockback margin. */
	void excuse(long ticks) {
		if (anchored && ticks > 0L) anchorTick += ticks;
	}

	void reset() {
		anchored = false;
	}

	/** One trip tick; {@code work} is a count the trip raises whenever the body places a block or mines. */
	Verdict observe(long tick, double x, double y, double z, long work) {
		if (!anchored || moved(x, y, z) >= MOVE_BLOCKS) {
			anchored = true;
			anchorX = x;
			anchorY = y;
			anchorZ = z;
			anchorTick = tick;
			lastWork = work;
			return Verdict.MOVED;
		}
		if (work != lastWork) {
			lastWork = work;
			anchorTick = tick;
			workHolds++;
			return Verdict.WORKED;
		}
		return tick - anchorTick >= WINDOW_TICKS ? Verdict.STALLED : Verdict.STILL;
	}

	/** Blocks the feet are from where the window started. */
	double moved(double x, double y, double z) {
		double dx = x - anchorX, dy = y - anchorY, dz = z - anchorZ;
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}

	/** Ticks the window has run without movement or work. */
	long stillTicks(long tick) {
		return anchored ? tick - anchorTick : 0L;
	}

	/** Ticks on which digging or building kept the window open. */
	long workHolds() {
		return workHolds;
	}
}
