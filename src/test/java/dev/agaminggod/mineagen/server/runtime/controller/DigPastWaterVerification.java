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
		check(DigWaterExit.risesTo(20, 19.2D) && DigWaterExit.risesTo(19, 19.0D), "up to a bank over the feet, and afloat beside a level one");
		check(!DigWaterExit.risesTo(18, 19.0D), "never swims up past a dry floor under it");
		check(DigWaterExit.sinkTicksFor(20, 19.0D) == 0 && DigWaterExit.sinkTicksFor(17, 19.0D) == 90, "a push onto a lower floor has the time to sink to it");
		check(DigWaterExit.sides(Direction.NORTH, null).size() == 3, "every other way from the first step");

		check(DigWaterExit.ways(wet, dry, Direction.NORTH, null).equals(List.of(Direction.WEST, Direction.SOUTH, Direction.EAST)), "the other ways on from a wet shore, never back at the water");
		check(DigWaterExit.ways(wet, wet.above(4), Direction.NORTH, null).size() == 4, "straight up out of the water, any way may be dry");

		var columns = ShoreSwim.columns(90.0F);
		check(columns.stream().allMatch(at -> { double away = Math.hypot(at.dx(), at.dz()); return away >= ShoreSwim.LEAST && away <= ShoreSwim.REACH; }), "looks for land from just past the bank out to its reach");
		check(Math.abs(columns.getFirst().turn()) < 1.0F && columns.getFirst().dx() < 0, "what lies ahead first: yaw 90 is west");
		check(columns.stream().anyMatch(at -> at.dx() == 0 && at.dz() < 0 && Math.abs(at.turn() - 90.0F) < 0.01F), "north is a quarter turn on");
		for (int side = 0; side < 72; side++) {
			// A beach three blocks wide shows whichever way it lies, near the end of the reach too.
			double turn = Math.toRadians(side * 5.0D);
			int x = (int) Math.round(58.0D * Math.cos(turn)), z = (int) Math.round(58.0D * Math.sin(turn));
			check(columns.stream().anyMatch(at -> Math.abs(at.dx() - x) <= 1 && Math.abs(at.dz() - z) <= 1), "land three blocks wide is not missed at " + x + "," + z);
		}
		check(ShoreSwim.top(new BlockPos(0, 57, 0), at -> at.getY() <= 58) == 58 && ShoreSwim.top(new BlockPos(0, 63, 0), at -> at.getY() <= 62) == 62, "the top of the water from under it and from a bob over it");
		check(ShoreSwim.refused(List.of(wet), new BlockPos(5, 60, 5)) && !ShoreSwim.refused(List.of(wet), new BlockPos(12, 40, 0)), "land that let no body out, and the land beside it");
		check(ShoreSwim.inTime(16.0D, 15_100L) && !ShoreSwim.inTime(16.0D, 14_900L), "only to land it reaches in the time left, with some to climb out");
		check(ShoreSwim.faces(170.0F, -170.0F) && !ShoreSwim.faces(0.0F, 90.0F) && !ShoreSwim.faces(-20.0F, 160.0F), "turns to the land before it judges the water on the way");

		DigRoundWater round = new DigRoundWater();
		check(round.back(40) == null && round.arrivedBy() == null, "no steps dug, none to go back");
		round.levelOff(true);
		for (int step = 0; step < DigRoundWater.LEVEL_STEPS; step++) {
			check(round.level(), "level while under the water");
			round.stepped(new BlockPos(step, 40, 0), Direction.EAST);
		}
		check(!round.level(), "then up again");
		for (int step = 0; step < DigRoundWater.LEVEL_STEPS; step++)
			check(round.back(40).from().getX() == DigRoundWater.LEVEL_STEPS - 1 - step, "back along the steps, last first");
		check(round.back(40) == null, "not past the start of the dig");
		for (int step = 0; step < 9; step++) round.stepped(new BlockPos(step, 40, 0), Direction.EAST);
		int backs = 0;
		while (round.back(40) != null) backs++;
		check(backs == DigRoundWater.MAX_BACKS - DigRoundWater.LEVEL_STEPS, "a bounded number of steps back in one dig");

		round.tried(wet).add(Direction.NORTH);
		round.forget();
		check(round.tried(new BlockPos(0, 40, 0)).equals(java.util.Set.of(Direction.NORTH)), "a heading found wet stays tried for the whole dig");
		DigRoundWater steep = new DigRoundWater();
		steep.stepped(new BlockPos(0, 42, 0), Direction.EAST);
		check(steep.back(40) == null && steep.back(41) != null, "no way back up a two-block step");

		DigRoundWater under = new DigRoundWater();
		for (int run : new int[] {4, 8, 16, 16}) {
			check(under.levelOff(true) == run, "says how long it goes level");
			int went = 0;
			while (under.level()) { under.stepped(new BlockPos(went, 40, 0), Direction.EAST); went++; }
			check(went == run, "further level each time the climb meets the lake again");
		}

		DigRoundWater lake = new DigRoundWater();
		lake.plugged(wet);
		check(lake.holdsWater(new BlockPos(0, 40, 0)) && !lake.holdsWater(dry), "its own plugs stay in");
		for (int meet = 1; meet <= DigRoundWater.MAX_MEETS; meet++) {
			check(lake.another(20, meet), "a bounded number of turns for water");
			check(lake.detour(4) == (meet < 3 ? 4 : meet < 6 ? 8 : 16), "a longer way along the water each few times");
		}
		check(!lake.another(20, 20L), "then it stops");
		DigRoundWater deep = new DigRoundWater();
		for (int meet = 1; meet <= 3 * DigRoundWater.MAX_MEETS; meet++)
			check(deep.another(100 - meet, meet * 2_000L), "water met again and again does not stop a dig that comes nearer");
		check(under.levelOff(false) == DigRoundWater.LEVEL_STEPS, "an ore overhead takes a short run, however much water came before");
		check(DigRoundOre.sameOre("minecraft:deepslate_diamond_ore", "minecraft:diamond_ore") && !DigRoundOre.sameOre("minecraft:copper_ore", "minecraft:diamond_ore")
				&& !DigRoundOre.sameOre("minecraft:copper_ore", null), "the ore looked for in either rock is not passed");
		DigRoundWater endless = new DigRoundWater();
		check(endless.another(20, 5_000L) && endless.another(20, 5_000L + DigRoundWater.NO_GAIN_TICKS), "a detour has its time");
		check(!endless.another(21, 5_001L + DigRoundWater.NO_GAIN_TICKS), "a dig that came no nearer along the water stops");

		var air = Blocks.AIR.defaultBlockState();
		var stone = Blocks.STONE.defaultBlockState();
		check(DigLayFloor.lavaUnder(wet, at -> at.getY() > 30 ? air : Blocks.LAVA.defaultBlockState()), "lava under the gap refuses the floor");
		check(DigLayFloor.lavaUnder(wet, at -> at.getX() == 1 && at.getY() < 38 ? Blocks.LAVA.defaultBlockState() : at.getY() > 30 ? air : stone), "so does lava beside the way across");
		check(!DigLayFloor.lavaUnder(wet, at -> at.getY() > 30 ? air : at.getY() == 30 ? stone : Blocks.LAVA.defaultBlockState()), "a floor over the lava does not");
		check(!DigLayFloor.lavaUnder(wet, at -> at.getY() > 38 ? air : Blocks.WATER.defaultBlockState()), "water is laid over");
		check(!DigLayFloor.lavaUnder(wet, at -> null), "a gap whose bottom is out of sight is laid over crouched, as a cave crossing is");
		// A fight or a new pickaxe came between: the tunnel goes on the way it was ordered, not the way its detour led.
		ServerDigController first = tunnel(Direction.EAST), again = tunnel(Direction.NORTH), straight = tunnel(Direction.EAST);
		first.detour(Direction.EAST, Direction.NORTH, 3);
		again.goesOnFrom(first);
		check(again.course().equals("ordered east, heading north for 3 steps"), "a dig begun again on a detour keeps its order: " + again.course());
		straight.goesOnFrom(tunnel(Direction.EAST));
		DigRoundWater paused = new DigRoundWater(), dug = new DigRoundWater();
		check(paused.another(20, 0L) && dug.another(20, 0L), "met water once");
		paused.waited(1_500L);
		check(paused.another(20, 1_600L) && !dug.another(20, 1_600L), "a fight or a new pickaxe is not time spent digging without gain");
		dug.plugged(wet);
		dug.tried(wet).add(Direction.NORTH);
		dug.elsewhere();
		check(dug.holdsWater(wet) && dug.tried(wet).contains(Direction.NORTH) && dug.meets() == 0, "elsewhere the plugs still hold, the count begins again");
		check(straight.course().equals("ordered null, heading east for 0 steps"), "off no detour it begins as ordered: " + straight.course());
		return passed;
	}

	private static ServerDigController tunnel(Direction heading) {
		return new ServerDigController(ServerDigController.Pattern.TUNNEL, null, null, null, heading, 100, 30_000L, 0L, null);
	}
}
