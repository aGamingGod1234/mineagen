package dev.agaminggod.mineagen.server.runtime.controller;

/** pick_up_item's own walk budget, tighter than navigation's: a drop is a few blocks away and in view. */
final class PickupBudget {
	/** No progress toward the next route cell for this long is a stall (a door opens in 1.5 s, a step up in under 1). */
	static final long STALL_MS = 3_000L;
	/** Replans over the whole pickup, however often the drop moves and the walk is planned again. */
	static final int REPLANS = 1;
	/** Turning, planning, a falling drop's landing and vanilla's pickup delay, before any distance is walked. */
	static final long BASE_MS = 4_000L;
	/** About 2.5 times a walk's pace (4.3 blocks a second), for steps, jumps and detours around what lies between. */
	static final long PER_BLOCK_MS = 600L;

	private PickupBudget() {
	}

	/** The walk's limit for a drop this far away, never more than the call's own timeout. */
	static long walkLimitMs(double distance, long timeoutMs) {
		if (timeoutMs <= 0L) throw new IllegalArgumentException("timeout must be positive");
		double blocks = Double.isFinite(distance) ? Math.max(0.0D, distance) : 0.0D;
		return Math.min(timeoutMs, BASE_MS + Math.round(PER_BLOCK_MS * blocks));
	}

	/** The limit once a route is planned: from its length and walk time (cobwebs are slow), never below the old limit or past the timeout. */
	static long routeLimitMs(long limitMs, double routeBlocks, double travelSeconds, long timeoutMs) {
		long byLength = walkLimitMs(routeBlocks, timeoutMs);
		long byTime = Double.isFinite(travelSeconds) && travelSeconds > 0.0D ? Math.min(timeoutMs, BASE_MS + Math.round(travelSeconds * 1_000.0D)) : 0L;
		return Math.max(limitMs, Math.max(byLength, byTime));
	}

	/** Blocks along a planned route of standing cells, from the body's position through each cell's middle. */
	static double routeBlocks(double fromX, double fromY, double fromZ, java.util.List<dev.agaminggod.mineagen.client.navigation.GridPosition> route) {
		double blocks = 0.0D, x = fromX, y = fromY, z = fromZ;
		for (var cell : route) {
			double nextX = cell.x() + 0.5D, nextY = cell.y(), nextZ = cell.z() + 0.5D;
			blocks += Math.sqrt((nextX - x) * (nextX - x) + (nextY - y) * (nextY - y) + (nextZ - z) * (nextZ - z));
			x = nextX;
			y = nextY;
			z = nextZ;
		}
		return blocks;
	}

	/** Knockback-margin holds do not count against the walk limit, capped so the pickup still ends ITEM_PICKUP_TIMED_OUT, not ACTION_TIMEOUT. */
	static long heldCreditMs(long heldMs, long walkLimitMs, long timeoutMs) {
		return Math.max(0L, Math.min(heldMs, timeoutMs - walkLimitMs));
	}

	static int replansLeft(int spent) {
		return Math.max(0, REPLANS - Math.max(0, spent));
	}
}
