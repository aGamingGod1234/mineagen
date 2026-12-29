package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.compat.McCompat;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;

/**
 * A level tunnel that comes out over a gap lays floor across it at its own height, as a player does, whatever throughCaves
 * says: it goes over the cave, not down into it. Never over lava the eye has seen below.
 */
final class DigLayFloor {
	private static final int LOOK_DOWN = 24;

	private DigLayFloor() {
	}

	/** Off unless -Dmineagen.dig.layFloor=true. */
	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("dig.layFloor");
	}

	/** Whether lava is the first thing known under {@code floor} or under the open cells beside it. */
	static boolean lavaUnder(BlockPos floor, Function<BlockPos, BlockState> known) {
		for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
			for (int depth = 0; depth < LOOK_DOWN; depth++) {
				BlockState state = known.apply(floor.offset(dx, -depth, dz));
				if (state == null) break;
				if (McCompat.sameFluid(state.getFluidState().getType(), Fluids.LAVA)) return true;
				if (!state.isAir() && state.getFluidState().isEmpty()) break;
			}
		}
		return false;
	}
}
