package dev.agaminggod.mineagen.server.runtime;

import static dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.EMPTY;
import static dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.OTHER;
import static dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.TOOL;
import static dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.WATER_BUCKET;

public final class HotbarSwapTargetVerification {
	private HotbarSwapTargetVerification() {
	}

	public static int verify() {
		// The 6 Dec End game: tools and blocks on 0-7, the held water bucket on 8, end stone coming in from the pack.
		int[] endGame = {TOOL, TOOL, TOOL, TOOL, OTHER, OTHER, OTHER, OTHER, WATER_BUCKET};
		check(4, HotbarSwapTarget.slot(8, endGame), "a block swapped in while the bucket is held lands on a plain item, not the bucket");
		check(2, HotbarSwapTarget.slot(2, endGame), "with anything else held the swap stays on the selected slot");
		check(3, HotbarSwapTarget.slot(8, new int[] {TOOL, TOOL, TOOL, EMPTY, OTHER, OTHER, OTHER, OTHER, WATER_BUCKET}), "an empty slot comes first");
		check(0, HotbarSwapTarget.slot(8, new int[] {TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, WATER_BUCKET}), "a tool goes to the pack before the bucket");
		check(8, HotbarSwapTarget.slot(8, new int[] {WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET}), "only buckets: the selected one");
		check(4, HotbarSwapTarget.spare(0, endGame), "placement picks a plain item");
		check(0, HotbarSwapTarget.spare(0, new int[] {TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, WATER_BUCKET, TOOL}), "placement with only tools and the bucket: the selected tool, never the bucket");
		check(0, HotbarSwapTarget.spare(7, new int[] {TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, WATER_BUCKET, TOOL}), "placement with the bucket selected takes a tool slot");
		return 8;
	}

	private static void check(int expected, int actual, String label) {
		if (expected != actual) throw new AssertionError(label + ": expected slot " + expected + " but was " + actual);
	}
}
