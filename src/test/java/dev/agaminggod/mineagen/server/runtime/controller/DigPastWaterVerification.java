package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;

/** The choices a dig makes past water and gaps: which way on, how far back, and never over lava. */
public final class DigPastWaterVerification {
	private DigPastWaterVerification() {
	}

	private static int passed;

	private static void check(boolean ok, String what) {
		if (!ok) throw new AssertionError(what);
		passed++;
	}

	public static int verify() {
		passed = 0;
		BlockPos wet = new BlockPos(0, 40, 0), dry = new BlockPos(0, 43, 3);
		check(DigWaterExit.onward(wet, dry, Direction.NORTH, null) == Direction.WEST, "out to the south: on to one side, not back at the water");
		check(DigWaterExit.onward(wet, dry, Direction.NORTH, Direction.EAST) == Direction.EAST, "the side nearer the target");
		check(DigWaterExit.onward(wet, dry, Direction.NORTH, Direction.SOUTH) == Direction.SOUTH, "a target straight away from the water");
		check(DigWaterExit.onward(wet, dry, Direction.NORTH, Direction.NORTH) == Direction.WEST, "a target behind the water is reached round it");
		check(DigWaterExit.onward(wet, wet.above(4), Direction.NORTH, null) == Direction.NORTH, "straight up keeps the heading");
		check(DigWaterExit.sides(Direction.NORTH, Direction.EAST).equals(List.of(Direction.WEST, Direction.SOUTH)), "never back up the cut");
		check(DigWaterExit.sides(Direction.NORTH, null).size() == 3, "every other way from the first step");

		DigRoundWater round = new DigRoundWater();
		check(round.back() == null && round.arrivedBy() == null, "no steps dug, none to go back");
		round.levelOff();
		for (int step = 0; step < DigRoundWater.LEVEL_STEPS; step++) {
			check(round.level(), "level while under the water");
			round.stepped(new BlockPos(step, 40, 0), Direction.EAST);
		}
		check(!round.level(), "then up again");
		for (int step = 0; step < DigRoundWater.LEVEL_STEPS; step++)
			check(round.back().from().getX() == DigRoundWater.LEVEL_STEPS - 1 - step, "back along the steps, last first");
		check(round.back() == null, "not past the start of the dig");
		for (int step = 0; step < 9; step++) round.stepped(new BlockPos(step, 40, 0), Direction.EAST);
		int backs = 0;
		while (round.back() != null) backs++;
		check(backs == DigRoundWater.MAX_BACKS - DigRoundWater.LEVEL_STEPS, "a bounded number of steps back in one dig");

		var air = Blocks.AIR.defaultBlockState();
		var stone = Blocks.STONE.defaultBlockState();
		check(DigLayFloor.lavaUnder(wet, at -> at.getY() > 30 ? air : Blocks.LAVA.defaultBlockState()), "lava under the gap refuses the floor");
		check(DigLayFloor.lavaUnder(wet, at -> at.getX() == 1 && at.getY() < 38 ? Blocks.LAVA.defaultBlockState() : at.getY() > 30 ? air : stone), "so does lava beside the way across");
		check(!DigLayFloor.lavaUnder(wet, at -> at.getY() > 30 ? air : at.getY() == 30 ? stone : Blocks.LAVA.defaultBlockState()), "a floor over the lava does not");
		check(!DigLayFloor.lavaUnder(wet, at -> at.getY() > 38 ? air : Blocks.WATER.defaultBlockState()), "water is laid over");
		check(!DigLayFloor.lavaUnder(wet, at -> null), "a gap whose bottom is out of sight is laid over crouched, as a cave crossing is");
		return passed;
	}
}
