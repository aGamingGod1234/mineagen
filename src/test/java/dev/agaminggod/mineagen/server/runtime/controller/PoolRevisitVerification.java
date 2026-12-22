package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

public final class PoolRevisitVerification {
	private static final BlockPos FEET = new BlockPos(0, 0, 0), WALL = new BlockPos(2, 0, 0);

	private PoolRevisitVerification() {
	}

	public static void main(String[] arguments) {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		System.out.println("PASS: " + verify() + " pool revisit assertions");
	}

	public static int verify() {
		BlockState stone = Blocks.STONE.defaultBlockState(), lava = Blocks.LAVA.defaultBlockState();
		Map<BlockPos, BlockState> known = new HashMap<>(Map.of(WALL, stone));
		check(refusal(WALL, known, Set.of()) == null, "a plain wall in the line of sight may be opened");
		check(refusal(WALL, known, Set.of(WALL.below())) == null, "lava under the block stays put");
		check(refusal(WALL, known, Set.of(WALL.east())) != null, "remembered lava beside the block would run in");
		check(refusal(WALL, known, Set.of(WALL.above())) != null, "remembered lava over the block would run in");
		check(refusal(FEET.below(), known, Set.of()) != null && refusal(FEET, known, Set.of()) != null && refusal(FEET.above(), known, Set.of()) != null, "never the floor or the body's own cells");
		check(PoolRevisit.refusal(WALL, FEET, known::get, Set.of(), WALL::equals) != null, "a kept frame cell stays shut");

		known.put(WALL.east(), Blocks.COBBLESTONE.defaultBlockState());
		check(refusal(WALL, known, Set.of(WALL.east())) == null, "seen as rock now: no lava there any more");
		known.put(WALL.east(), Blocks.WATER.defaultBlockState());
		check(refusal(WALL, known, Set.of()) != null, "water seen beside the block");
		known.remove(WALL.east());
		known.put(WALL.above(), Blocks.GRAVEL.defaultBlockState());
		check(refusal(WALL, known, Set.of()) != null, "gravel would fall into the hole");
		check(refusal(WALL, Map.of(WALL, lava), Set.of()) != null, "lava itself is no block to break");
		return 10;
	}

	private static String refusal(BlockPos cell, Map<BlockPos, BlockState> known, Set<BlockPos> lava) {
		return PoolRevisit.refusal(cell, FEET, known::get, lava, at -> false);
	}
}
