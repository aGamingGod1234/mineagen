package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/**
 * A dig that looks for lava and hears it behind the next block opens that block with a plug in hand, as a player does, looks,
 * and closes the hole again when the lava would run out of it. The order asked to see lava: hearing it is no reason to stop.
 */
final class DigExposeLava {
	private DigExposeLava() {
	}

	/** Off unless -Dmineagen.dig.exposeLava=true. */
	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("dig.exposeLava");
	}

	/** Whether lava runs into an open cell: it is in it already, level with it or over it. From below it does not come up. */
	static boolean pours(BlockPos cell, Predicate<BlockPos> lava) {
		if (lava.test(cell)) return true;
		for (Direction side : Direction.values()) if (side != Direction.DOWN && lava.test(cell.relative(side))) return true;
		return false;
	}
}
