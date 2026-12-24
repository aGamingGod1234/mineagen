package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;

import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Which cuts a walk's tunnel goes into without a wait. */
public final class TunnelPaceVerification {
	private static final BlockPos FEET = new BlockPos(0, 40, 0);

	private TunnelPaceVerification() { }

	public static int verify() {
		check(closed(Map.of(), Set.of()), "stone on every side");
		check(!closed(Map.of(FEET.east(2).north(), Blocks.WATER.defaultBlockState()), Set.of()), "water beside the cut");
		check(!closed(Map.of(FEET.east(5).above(), Blocks.LAVA.defaultBlockState()), Set.of()), "lava behind the last cell");
		check(!closed(Map.of(FEET.east(3).above(2), Blocks.GRAVEL.defaultBlockState()), Set.of()), "gravel over it");
		check(!closed(Map.of(FEET.east(3).below(), Blocks.GRAVEL.defaultBlockState()), Set.of()), "a gravel floor may hang over a cave");
		check(!closed(Map.of(FEET.east(3).below(), Blocks.SUSPICIOUS_SAND.defaultBlockState()), Set.of()), "and so may suspicious sand");
		check(!closed(Map.of(FEET.east(4).below(), Blocks.AIR.defaultBlockState()), Set.of()), "a hole in the floor");
		check(!closed(Map.of(), Set.of(FEET.east(4).south().above())), "a wall out of view");
		check(closed(Map.of(FEET.north(), Blocks.WATER.defaultBlockState()), Set.of()), "the cell the body stands in is not the cut's");
		check(!TunnelPace.closedIn(FEET, Direction.EAST, 0, at -> Blocks.STONE.defaultBlockState(), at -> true), "no cut, no answer");
		return 10;
	}

	private static boolean closed(Map<BlockPos, BlockState> other, Set<BlockPos> unseen) {
		return TunnelPace.closedIn(FEET, Direction.EAST, 4, at -> unseen.contains(at) ? null : other.getOrDefault(at, Blocks.STONE.defaultBlockState()),
				at -> !other.getOrDefault(at, Blocks.STONE.defaultBlockState()).isAir());
	}
}
