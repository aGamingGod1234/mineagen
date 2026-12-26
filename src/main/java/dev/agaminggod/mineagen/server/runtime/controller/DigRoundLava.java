package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/**
 * A dig that meets lava closes what it opened and digs round it, as a player does, with the memory of {@link DigRoundWater}.
 * Lava only heard ends no dig: the block is opened with a plug in hand, or left in place and passed on another side.
 */
final class DigRoundLava {
	/** How far over the feet the top of heard lava may be when a block near it is opened: lava level with the two cells ahead, not over the head. */
	static final double OVER_FEET = 2.25D;
	/** Health a body needs to open a block with lava heard near it: burning a few seconds must not kill it. */
	static final float OPEN_HEALTH = ServerDigController.DROP_HEALTH_LEFT;

	private DigRoundLava() {
	}

	/** Off unless -Dmineagen.dig.roundLava=true. */
	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("dig.roundLava");
	}

	/**
	 * Whether a block may be opened with lava heard at {@code heard}. Below the feet is fine, since each floor is looked at
	 * before the step; level with the cut it can be plugged, but not where lava runs fast (the Nether); higher it pours in.
	 */
	static boolean mayOpen(BlockPos feet, Iterable<Vec3> heard, float health, boolean lavaRunsFast) {
		boolean any = false;
		for (Vec3 point : heard) {
			any = true;
			if (top(point) > (lavaRunsFast ? feet.getY() : feet.getY() + OVER_FEET)) return false;
		}
		return any && health >= OPEN_HEALTH;
	}

	/** The top of the lava block a sound came from: a pop sounds there, over the middle; a rumble at the block's lowest corner. */
	private static double top(Vec3 heard) {
		return heard.x == Math.floor(heard.x) && heard.z == Math.floor(heard.z) ? heard.y + 1.0D : heard.y;
	}
}
