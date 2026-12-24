package dev.agaminggod.mineagen.server.runtime.controller;

/**
 * Stairs dig three blocks for every level, steep steps two. A dig down whose own blocks or time can no longer reach the
 * level by stairs, but can by steep steps, takes those for as long as that is so, as a player in a hurry does. Nobody walks
 * back up steep steps, so a dig that gets there by stairs keeps to stairs, and so does one that could not get out again
 * ({@link #waysOut}).
 */
final class DigSteepWhenShort {
	/** Milliseconds a dug block takes, steps included, until the dig has its own measure: the middle of 122 stair digs. */
	static final long MS_A_BLOCK = 1270L;
	/** Blocks mined before the dig's own pace counts. */
	static final int PACE_FROM = 12;

	private DigSteepWhenShort() {
	}

	/** Off unless -Dmineagen.dig.steepWhenShort=true. */
	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("dig.steepWhenShort");
	}

	/**
	 * Whether the next step down is a steep one.
	 *
	 * @param steep    whether the steps are steep now: they stay so until stairs are enough again
	 * @param round    whether the dig is on its way round water, lava or a cave: a steep step cannot be stepped back up, and
	 *                 stepping back is how it gets out when every side is wet
	 * @param levels   levels still to go
	 * @param across   blocks still to go sideways to the order's x and z: steep steps go half as far, so they must not miss it
	 * @param blocks   blocks the order still allows
	 * @param msLeft   time the order still allows
	 * @param msABlock what a block takes this dig
	 */
	static boolean steep(boolean steep, boolean round, int levels, int across, int blocks, long msLeft, long msABlock) {
		if (round || levels < 2 || across > levels / 2) return false;
		if (enough(stairBlocks(levels), blocks, msLeft, msABlock)) return false;
		return steep || enough(steepBlocks(levels), blocks, msLeft, msABlock);
	}

	/**
	 * Whether a dig may leave the stairs at all: not when its own bed, chest or portal is above, and only with a block in the bag for
	 * every level of steep steps, so that it can build itself up out of them.
	 *
	 * @param ownThingsAbove whether its bed, a chest it opened or its portal is above ({@code OwnThingsAbove})
	 * @param climb          levels from the first steep step down to the order's level
	 * @param bag            plain blocks in the bag now
	 */
	static boolean waysOut(boolean ownThingsAbove, int climb, int bag) {
		return !ownThingsAbove && bag >= climb;
	}

	/** A dig's limit is looked at before each step, so the last step needs only one block left to begin. */
	private static boolean enough(int needed, int blocks, long msLeft, long msABlock) {
		return needed <= blocks && needed * msABlock <= msLeft;
	}

	static int stairBlocks(int levels) {
		return 3 * (levels - 1) + 1;
	}

	/** Four blocks for two levels; a last single level is one stair. */
	static int steepBlocks(int levels) {
		return 4 * ((levels + 1) / 2 - 1) + 1;
	}

	static long msABlock(int mined, long elapsedMs) {
		return mined < PACE_FROM ? MS_A_BLOCK : Math.max(1L, elapsedMs / mined);
	}
}
