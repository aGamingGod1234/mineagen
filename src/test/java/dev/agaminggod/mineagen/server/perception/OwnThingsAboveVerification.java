package dev.agaminggod.mineagen.server.perception;

import net.minecraft.core.BlockPos;

/** What counts as the way back up being needed: a bed or chest higher than the dig's goal and not far aside. */
public final class OwnThingsAboveVerification {
	private OwnThingsAboveVerification() {
	}

	public static int verify() {
		BlockPos dig = new BlockPos(100, 60, 100);
		check(OwnThingsAbove.above(new BlockPos(110, 64, 90), dig, 12), "a chest at the top of the dig");
		check(OwnThingsAbove.above(new BlockPos(100, 30, 100), dig, 12), "a chest on the way down");
		check(!OwnThingsAbove.above(new BlockPos(100, 12, 100), dig, 12), "a chest at the level it digs to");
		check(OwnThingsAbove.above(new BlockPos(164, 64, 36), dig, 12), "64 aside is near");
		check(!OwnThingsAbove.above(new BlockPos(165, 64, 100), dig, 12) && !OwnThingsAbove.above(new BlockPos(100, 64, 35), dig, 12), "65 aside is a trip over land");
		return 5;
	}

	private static void check(boolean ok, String what) {
		if (!ok) throw new AssertionError(what);
	}
}
