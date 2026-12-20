package dev.agaminggod.mineagen.server.runtime;

import static dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.EMPTY;
import static dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.KEPT;
import static dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.OTHER;
import static dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.TOOL;
import static dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.WATER_BUCKET;

public final class HotbarSwapTargetVerification {
	private HotbarSwapTargetVerification() {
	}

	public static int verify() {
		// An End-game hotbar: tools and blocks on 0-7, the held water bucket on 8, end stone coming in from the pack.
		int[] endGame = {TOOL, TOOL, TOOL, TOOL, OTHER, OTHER, OTHER, OTHER, WATER_BUCKET};
		check(4, HotbarSwapTarget.slot(8, endGame), "a block swapped in while the bucket is held lands on a plain item, not the bucket");
		check(2, HotbarSwapTarget.slot(2, endGame), "with anything else held the swap stays on the selected slot");
		check(3, HotbarSwapTarget.slot(8, new int[] {TOOL, TOOL, TOOL, EMPTY, OTHER, OTHER, OTHER, OTHER, WATER_BUCKET}), "an empty slot comes first");
		check(0, HotbarSwapTarget.slot(8, new int[] {TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, WATER_BUCKET}), "a tool goes to the pack before the bucket");
		check(8, HotbarSwapTarget.slot(8, new int[] {WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET}), "only buckets: the selected one");
		check(4, HotbarSwapTarget.spare(0, endGame), "placement picks a plain item");
		check(0, HotbarSwapTarget.spare(0, new int[] {TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, WATER_BUCKET, TOOL}), "placement with only tools and the bucket: the selected tool, never the bucket");
		check(0, HotbarSwapTarget.spare(7, new int[] {TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, WATER_BUCKET, TOOL}), "placement with the bucket selected takes a tool slot");
		// Travel's build blocks: a spare slot, and food, buckets and the held item pushed out only when nothing else is left.
		check(8, HotbarSwapTarget.blocks(0, new int[] {TOOL, KEPT, KEPT, TOOL, TOOL, TOOL, TOOL, TOOL, OTHER}), "build blocks skip food and the bucket for the torch");
		check(7, HotbarSwapTarget.blocks(0, new int[] {TOOL, KEPT, KEPT, TOOL, TOOL, TOOL, OTHER, EMPTY, EMPTY}), "build blocks take an empty slot first");
		check(8, HotbarSwapTarget.blocks(0, new int[] {OTHER, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, OTHER}), "build blocks skip the held plain item");
		check(0, HotbarSwapTarget.blocks(0, new int[] {OTHER, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL}), "only the held plain item is left: it is covered");
		check(0, HotbarSwapTarget.blocks(0, new int[] {KEPT, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL}), "held food among gear is covered before a tool");
		check(1, HotbarSwapTarget.blocks(8, new int[] {KEPT, TOOL, KEPT, KEPT, KEPT, KEPT, KEPT, KEPT, WATER_BUCKET}), "with the water bucket held a tool goes before food");
		check(0, HotbarSwapTarget.blocks(8, new int[] {KEPT, KEPT, KEPT, KEPT, KEPT, KEPT, KEPT, KEPT, WATER_BUCKET}), "food goes before the held water bucket");
		check(8, HotbarSwapTarget.blocks(8, new int[] {WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET, WATER_BUCKET}), "only water buckets: the held one");
		flag(false, HotbarSwapTarget.givesBack(OTHER, 8, 0), "an unneeded plain item stays in the main inventory");
		flag(true, HotbarSwapTarget.givesBack(OTHER, 0, 0), "the held plain item comes back");
		flag(true, HotbarSwapTarget.givesBack(KEPT, 2, 0), "food or a bucket comes back");
		flag(true, HotbarSwapTarget.givesBack(TOOL, 3, 0), "gear comes back");
		flag(false, HotbarSwapTarget.givesBack(EMPTY, 0, 0), "nothing pushed out, nothing to give back");
		return 21;
	}

	private static void flag(boolean expected, boolean actual, String label) {
		if (expected != actual) throw new AssertionError(label + ": expected " + expected);
	}

	private static void check(int expected, int actual, String label) {
		if (expected != actual) throw new AssertionError(label + ": expected slot " + expected + " but was " + actual);
	}
}
