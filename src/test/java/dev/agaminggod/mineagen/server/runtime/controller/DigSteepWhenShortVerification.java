package dev.agaminggod.mineagen.server.runtime.controller;

/** When a dig down goes from stairs to steep steps: only where stairs no longer reach the level and steep steps do. */
public final class DigSteepWhenShortVerification {
	private DigSteepWhenShortVerification() {
	}

	private static int passed;

	private static void check(boolean ok, String what) {
		if (!ok) throw new AssertionError(what);
		passed++;
	}

	private static final long PLENTY = 600_000L, PACE = DigSteepWhenShort.MS_A_BLOCK;

	public static int verify() {
		passed = 0;
		check(!DigSteepWhenShort.steep(false, false, 30, 0, 90, PLENTY, PACE), "enough blocks for stairs: stairs");
		check(DigSteepWhenShort.steep(false, false, 53, 0, 125, PLENTY, PACE), "53 levels with 125 blocks: steep");
		check(!DigSteepWhenShort.steep(false, false, 53, 0, 60, PLENTY, PACE), "too few blocks for steep steps too: stairs one can walk back up");
		check(DigSteepWhenShort.steep(true, false, 53, 0, 60, PLENTY, PACE), "steep already and still short: no going back and forth");
		check(!DigSteepWhenShort.steep(true, false, 30, 0, 90, PLENTY, PACE), "steep until stairs are enough again");
		check(DigSteepWhenShort.steep(false, false, 40, 0, 1024, 110_000L, PACE), "40 levels in 110 s: steep");
		check(!DigSteepWhenShort.steep(false, false, 40, 0, 1024, 160_000L, PACE), "40 levels in 160 s: stairs");
		check(!DigSteepWhenShort.steep(false, false, 40, 21, 100, PLENTY, PACE), "a goal further aside than steep steps get: stairs");
		check(DigSteepWhenShort.steep(false, false, 40, 20, 100, PLENTY, PACE), "a goal steep steps still get to");
		check(!DigSteepWhenShort.steep(true, false, 1, 0, 1, PLENTY, PACE), "the last single level is a stair, never past the goal");
		check(!DigSteepWhenShort.steep(true, false, 0, 0, 0, 0L, PACE), "there already");
		check(!DigSteepWhenShort.steep(false, true, 53, 0, 125, PLENTY, PACE) && !DigSteepWhenShort.steep(true, true, 53, 0, 125, PLENTY, PACE),
				"on the way round water: stairs, which it can step back up");
		check(DigSteepWhenShort.waysOut(false, 53, 53) && !DigSteepWhenShort.waysOut(false, 53, 52), "a block in the bag for every steep level, or stairs");
		check(!DigSteepWhenShort.waysOut(true, 20, 640), "its bed or chest above: stairs, however many blocks");
		check(DigSteepWhenShort.msABlock(5, 90_000L) == PACE && DigSteepWhenShort.msABlock(20, 40_000L) == 2_000L, "its own pace once it has one");
		// Whatever the limit, a dig steered by this rule reaches the level whenever stairs and steep steps together can, and never goes past it.
		for (int levels = 1; levels <= 64; levels++) for (int blocks = 1; blocks <= 3 * levels; blocks++) {
			int left = levels, budget = blocks, stairs = 0;
			boolean steep = false;
			while (left > 0 && budget > 0) {
				steep = DigSteepWhenShort.steep(steep, false, left, 0, budget, PLENTY * 10, PACE);
				left -= steep ? 2 : 1;
				budget -= steep ? 4 : 3;
				if (!steep) stairs++;
			}
			// Two levels for four blocks, the last step begun with one block left; an odd level costs one stair, cheapest dug first.
			boolean reachable = (levels == 1 ? 1 : levels % 2 == 0 ? 2 * levels - 3 : 2 * levels - 2) <= blocks;
			if (left < 0 || (left == 0) != reachable) throw new AssertionError(levels + " levels, " + blocks + " blocks: " + left + " left");
			if (DigSteepWhenShort.stairBlocks(levels) <= blocks && stairs != levels) throw new AssertionError("stairs were enough: " + levels + ", " + blocks);
		}
		passed++;
		return passed;
	}
}
