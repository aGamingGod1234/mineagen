package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

public final class DigPlanVerification {
	private DigPlanVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " dig plan assertions");
	}

	public static int verify() {
		int assertions = 0;
		BlockPos feet = new BlockPos(10, 64, -3);
		for (Direction heading : List.of(Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST)) {
			for (ServerDigController.Pattern pattern : ServerDigController.Pattern.values()) {
				if (pattern == ServerDigController.Pattern.SHAFT) continue;
				for (BlockPos cell : ServerDigController.stepCells(pattern, feet, heading)) {
					check(!(cell.getX() == feet.getX() && cell.getZ() == feet.getZ() && cell.getY() < feet.getY()),
							pattern + " never opens the block the body stands on or anything below it");
					assertions++;
				}
			}
		}
		check(ServerDigController.stepCells(ServerDigController.Pattern.STAIRS_DOWN, feet, Direction.EAST)
				.equals(List.of(new BlockPos(11, 65, -3), new BlockPos(11, 64, -3), new BlockPos(11, 63, -3))),
				"a step down opens head, feet and the cell below, ahead, top first");
		assertions++;
		check(ServerDigController.stepTarget(ServerDigController.Pattern.STAIRS_DOWN, feet, Direction.EAST).equals(new BlockPos(11, 63, -3)),
				"a step down lands one block ahead and one lower");
		assertions++;
		check(ServerDigController.stepCells(ServerDigController.Pattern.STEEP_DOWN, feet, Direction.SOUTH)
				.equals(List.of(new BlockPos(10, 65, -2), new BlockPos(10, 64, -2), new BlockPos(10, 63, -2), new BlockPos(10, 62, -2))),
				"a steep step opens four cells ahead, top first");
		assertions++;
		check(ServerDigController.stepTarget(ServerDigController.Pattern.STEEP_DOWN, feet, Direction.SOUTH).equals(new BlockPos(10, 62, -2)),
				"a steep step drops two blocks: no fall damage");
		assertions++;
		check(ServerDigController.stepCells(ServerDigController.Pattern.STAIRS_UP, feet, Direction.NORTH)
				.equals(List.of(new BlockPos(10, 65, -4), new BlockPos(10, 66, -4), new BlockPos(10, 66, -3))),
				"a step up opens the next step's feet at eye level, then its head, then the jump headroom over the body");
		assertions++;
		for (Direction heading : List.of(Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST)) {
			var up = ServerDigController.Pattern.STAIRS_UP;
			var stair = ServerDigController.stepCells(up, feet, heading);
			BlockPos opening = feet.relative(heading).above();
			check(opening.equals(ServerDigController.stairPlug(up, stair, opening))
					&& opening.equals(ServerDigController.stairPlug(up, stair, opening.above())),
					"water refilling either stair cell calls for the same plug at eye level toward " + heading);
			check(ServerDigController.stairPlug(up, stair, feet.above(2)) == null,
					"water coming down directly over the body cannot be stopped by plugging the stair");
			var tunnel = ServerDigController.Pattern.TUNNEL;
			check(ServerDigController.stairPlug(tunnel, ServerDigController.stepCells(tunnel, feet, heading), opening) == null,
					"level tunnels keep their normal water checks");
			assertions += 3;
		}
		check(ServerDigController.stepTarget(ServerDigController.Pattern.STAIRS_UP, feet, Direction.NORTH).equals(new BlockPos(10, 65, -4)),
				"a step up stands on the block ahead");
		assertions++;
		check(ServerDigController.stepCells(ServerDigController.Pattern.TUNNEL, feet, Direction.WEST)
				.equals(List.of(new BlockPos(9, 65, -3), new BlockPos(9, 64, -3))), "a tunnel opens two cells ahead");
		assertions++;
		check(ServerDigController.stepCells(ServerDigController.Pattern.SHAFT, feet, Direction.WEST).equals(List.of(new BlockPos(10, 63, -3)))
				&& ServerDigController.stepTarget(ServerDigController.Pattern.SHAFT, feet, Direction.WEST).equals(new BlockPos(10, 63, -3)),
				"a shaft step breaks only the block underfoot and drops one block into it, whatever the heading");
		assertions++;
		check(ServerDigController.Pattern.parse("shaft").down() && !ServerDigController.Pattern.STAIRS_UP.down(), "the shaft digs down");
		assertions++;
		check(ServerDigController.DEFAULT_MAX_SHAFT_Y == -20, "a shaft goes on as steep_down from y-20 down by default");
		// An iron and a stone pickaxe (about 380 uses) at y71 heading for y-54: the shaft, not stairs.
		check(!ServerDigController.stairsAffordable(380, 125), "a lava search short of pickaxe uses keeps the one-wide shaft");
		check(ServerDigController.stairsAffordable(380, 70), "a lava search whose pickaxes cover stairs and the reserve checks each floor");
		check(ServerDigController.stairsAffordable(Long.MAX_VALUE / 2, 300), "an unbreakable pickaxe always affords the stairs");
		// The check is priced at what it cuts: 2 per level, so 380 uses pay for 110 levels and the 160 reserve, not 111.
		check(ServerDigController.stairsAffordable(380, 110) && !ServerDigController.stairsAffordable(380, 111),
				"380 uses afford the floor check for the last 110 levels down and keep the reserve");
		// Two-column stairs turn back every step: count the cells they open over 20 levels below a 2-high start.
		java.util.Set<BlockPos> opened = new java.util.HashSet<>(List.of(new BlockPos(0, 70, 0), new BlockPos(0, 71, 0)));
		BlockPos stepFeet = new BlockPos(0, 70, 0);
		Direction turn = Direction.EAST;
		int cutCells = 0;
		for (int level = 0; level < 20; level++) {
			for (BlockPos cell : ServerDigController.stepCells(ServerDigController.Pattern.STAIRS_DOWN, stepFeet, turn)) if (opened.add(cell)) cutCells++;
			stepFeet = ServerDigController.stepTarget(ServerDigController.Pattern.STAIRS_DOWN, stepFeet, turn);
			turn = turn.getOpposite();
		}
		// The first step also opens its own head cell; every later one reuses the column the body left.
		check(stepFeet.getY() == 50 && cutCells == 1 + 20 * ServerDigController.STAIR_USES_PER_DEPTH,
				"two-column stairs cut " + ServerDigController.STAIR_USES_PER_DEPTH + " blocks per level, the price the floor check pays (cut " + cutCells + " over 20)");
		assertions++;
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		check(net.minecraft.world.level.block.Blocks.SNOW_BLOCK.defaultDestroyTime() <= ServerDigController.HAND_BREAKS
				&& net.minecraft.world.level.block.Blocks.SNOW.defaultDestroyTime() <= ServerDigController.HAND_BREAKS
				&& net.minecraft.world.level.block.Blocks.STONE.defaultDestroyTime() > ServerDigController.HAND_BREAKS,
				"snow is dug by hand without a shovel; stone still needs its pickaxe");
		assertions++;
		check(TravelCheckpoints.left(0.5D, 60.0D, 0.5D, 0.5D, 40.0D, 0.5D, 3.0D) == 17.0D
				&& TravelCheckpoints.left(0.5D, 60.0D, 0.5D, 10.5D, Double.NaN, 0.5D, 3.0D) == 10.0D,
				"travel_to counts the height past its arrival band toward a target y as distance left (a cave floor below)");
		assertions++;
		// search.heardLava: the nearest heard lava at or below the feet and 3+ blocks off; a source given up stays given up.
		BlockPos ear = new BlockPos(0, 10, 0);
		java.util.List<net.minecraft.world.phys.Vec3> heard = java.util.List.of(new net.minecraft.world.phys.Vec3(1.5, 9.5, 1.5),
				new net.minecraft.world.phys.Vec3(6.5, 14.5, 0.5), new net.minecraft.world.phys.Vec3(-8.5, 10.5, 2.5), new net.minecraft.world.phys.Vec3(0.5, 3.5, 12.5));
		check(new BlockPos(-9, 10, 2).equals(ServerDigController.pickHeard(heard, ear, java.util.List.of())),
				"heard lava: too close and above the feet are passed over for the nearest level source");
		check(new BlockPos(0, 3, 12).equals(ServerDigController.pickHeard(heard, ear, java.util.List.of(new BlockPos(-8, 10, 4)))),
				"heard lava: a source given up is not taken again");
		check(ServerDigController.pickHeard(java.util.List.of(), ear, java.util.List.of()) == null, "heard lava: nothing heard, no turn");
		check(ServerDigController.heardLeft(new BlockPos(1, 0, 1), ear) == 10,
				"heard lava ten below the stairs is not reached when the stairs stand over it");
		check(ServerDigController.heardLeft(new BlockPos(2, 9, 0), ear) == 2, "heard lava one below the feet, two across, is reached");
		check(ServerDigController.heardShape(new BlockPos(0, 9, 8), ear, ServerDigController.Pattern.STAIRS_DOWN) == ServerDigController.Pattern.TUNNEL,
				"heard lava one below the feet (its surface at the feet) is tunnelled to, even on stairs down");
		check(ServerDigController.heardShape(new BlockPos(0, 6, 8), ear, ServerDigController.Pattern.TUNNEL) == ServerDigController.Pattern.STAIRS_DOWN,
				"heard lava 2+ below is reached by stairs, even from a tunnel");
		check(ServerDigController.heardShape(new BlockPos(0, 6, 8), ear, ServerDigController.Pattern.SHAFT) == null,
				"a shaft keeps its own way down");
		check(ServerDigController.digsOnAfterPlug(true, null, ServerDigController.Pattern.TUNNEL),
				"dig.heardLavaOpen on: a level tunnel plugs the lava it meets and digs on");
		check(!ServerDigController.digsOnAfterPlug(true, null, ServerDigController.Pattern.STAIRS_DOWN)
				&& !ServerDigController.digsOnAfterPlug(true, null, ServerDigController.Pattern.STEEP_DOWN),
				"dig.heardLavaOpen on: stairs down plug the lava they meet and stop");
		check(!ServerDigController.digsOnAfterPlug(true, null, ServerDigController.Pattern.SHAFT),
				"dig.heardLavaOpen on: a shaft plugs the lava it meets and stops");
		check(!ServerDigController.digsOnAfterPlug(true, "minecraft:lava", ServerDigController.Pattern.TUNNEL),
				"a lava search's tunnel still ends where lava shows");
		check(!ServerDigController.digsOnAfterPlug(false, null, ServerDigController.Pattern.TUNNEL),
				"dig.heardLavaOpen off: every dig plugs and stops");
		check(ServerDigController.towardTarget(20, -1, feet) == Direction.EAST, "the larger remaining axis is dug first");
		assertions++;
		check(ServerDigController.towardTarget(11, -30, feet) == Direction.NORTH, "north is -z");
		assertions++;
		check(ServerDigController.towardTarget(null, null, feet) == null && ServerDigController.towardTarget(10, -3, feet) == null,
				"no x/z left keeps the given heading");
		assertions++;
		check(ServerDigController.dropDamage(3) == 0.0F && ServerDigController.dropDamage(ServerDigController.MAX_DROP) == 4.0F,
				"a drop of 3 does no fall damage; the deepest chosen drop costs 4");
		assertions++;
		check(ServerDigController.DROP_HEALTH_LEFT - ServerDigController.dropDamage(ServerDigController.MAX_DROP) > ServerDigController.LOW_HEALTH,
				"a chosen drop never brings health to LOW_HEALTH");
		assertions++;
		check(ServerDigController.Pattern.parse(null) == ServerDigController.Pattern.STAIRS_DOWN, "stairs_down is the default pattern");
		assertions++;
		check(ServerDigController.Pattern.parse(null, 56, -24) == ServerDigController.Pattern.STAIRS_UP
				&& ServerDigController.Pattern.parse(null, -40, -24) == ServerDigController.Pattern.STAIRS_DOWN
				&& ServerDigController.Pattern.parse(null, -24, -24) == ServerDigController.Pattern.STAIRS_DOWN
				&& ServerDigController.Pattern.parse("stairs_down", 56, -24) == ServerDigController.Pattern.STAIRS_DOWN,
				"with no pattern, a target y above the feet climbs stairs_up; a named pattern stays as named");
		assertions++;
		boolean rejected = false;
		try {
			new ServerDigController(ServerDigController.Pattern.STAIRS_DOWN, null, null, null, null, 10, 1000L, 0L, null);
		} catch (IllegalArgumentException expected) {
			rejected = true;
		}
		check(rejected, "a staircase without a target y is refused");
		assertions++;
		check(!ServerDigController.stopsDig(11.6D, 12.0D, 12.0D, true, false, false), "a hostile after the body behind rock does not stop the dig");
		check(!ServerDigController.stopsDig(8.8D, 9.5D, 9.5D, false, true, false), "a hostile in sight that is not after the body does not stop the dig");
		check(ServerDigController.stopsDig(10.0D, 10.6D, 10.6D, true, true, false), "a hostile after the body in sight and closing in stops it");
		check(ServerDigController.stopsDig(3.5D, 3.5D, 3.5D, false, false, false), "any hostile within 4 blocks stops it");
		check(!ServerDigController.stopsDig(11.0D, null, null, true, true, false), "a creeper first sensed in sight is judged at the next check");
		check(!ServerDigController.stopsClimb(7.1D, 8.0D, 9.0D, true, true, false) && !ServerDigController.stopsClimb(10.0D, 12.0D, 12.0D, true, true, true),
				"climbing a stair out, a hunting mob closing from 7 blocks (or an archer in sight) does not stop the climb");
		check(ServerDigController.stopsClimb(3.5D, 4.0D, 6.0D, true, true, false), "climbing out, a mob within 4 blocks still stops it");
		check(!ServerDigController.stopsDig(11.0D, 11.0D, 11.0D, true, true, false), "a creeper in sight that stays where it is does not stop the dig");
		check(!ServerDigController.stopsDig(9.6D, 9.7D, 9.7D, true, true, false), "drifting a tenth of a block nearer is not closing in");
		check(ServerDigController.stopsDig(9.0D, 9.6D, 9.6D, true, true, false), "a creeper coming at the body stops it");
		check(ServerDigController.stopsDig(14.0D, null, null, true, true, true), "a ranged mob after the body in sight stops it at once: it shoots from where it stands");
		check(!ServerDigController.stopsDig(14.0D, null, null, true, false, true), "a ranged mob without sight of the body does not");
		double[] angle = {11.0D, 10.82D, 10.64D, 10.46D, 10.28D, 10.10D, 9.92D};
		boolean stopped = false;
		int at = -1;
		for (int k = 1; k < angle.length && !stopped; k++) {
			stopped = ServerDigController.stopsDig(angle[k], angle[k - 1], angle[0], true, true, false);
			at = k;
		}
		check(stopped && at == 6, "a creeper closing 0.18 a check at an angle stops the dig once a block nearer than first sensed");
		// Vein mining: a melee mob after the body closing in stops it out of sight too; a still one does not.
		check(ServerDigController.stopsVein(9.0D, 9.6D, 9.6D, true, false, false), "vein mining stops for a mob after the body closing in through a cave, out of sight");
		check(!ServerDigController.stopsDig(9.0D, 9.6D, 9.6D, true, false, false), "the dig does not: rock is between them");
		check(!ServerDigController.stopsVein(9.7D, 9.7D, 9.7D, true, true, false), "vein mining passes a creeper after the body that stays put (b13-laptop seed 6)");
		check(ServerDigController.stopsVein(3.9D, 3.9D, 3.9D, false, false, false), "anything within 4 blocks stops vein mining");
		check(ServerDigController.stopsVein(9.0D, 9.6D, 9.6D, false, true, false), "vein mining warns for a visible closing mob before it targets the body");
		check(!ServerDigController.stopsVein(9.7D, 9.7D, 9.7D, false, true, false), "vein mining still passes a visible stationary melee mob without a target");
		check(ServerDigController.stopsVein(9.0D, null, null, false, true, true), "vein mining warns for a visible ranged mob before it targets the body");
		check(ServerDigController.stopsVein(9.0D, 9.6D, 9.6D, true, false, true), "vein mining warns for a hunting ranged mob closing in out of sight");
		assertions += 19;
		assertions += solidColumnAssertions();
		assertions += spiralAssertions();
		return assertions;
	}

	/** Stairs 19 down toward a column 6 east: no step cuts the floor an earlier step stood on, for all three stair shapes. */
	private static int spiralAssertions() {
		check(ServerDigController.stairHeading(Direction.EAST, Direction.EAST, Direction.EAST) == Direction.EAST, "short of the column the stairs head for it");
		check(ServerDigController.stairHeading(null, Direction.EAST, Direction.EAST) == Direction.SOUTH, "at the column the stairs turn a corner, not on past it");
		check(ServerDigController.stairHeading(Direction.WEST, Direction.WEST, Direction.EAST) == Direction.SOUTH, "past the column the stairs turn a corner, not straight back");
		check(ServerDigController.stairHeading(Direction.WEST, Direction.NORTH, null) == Direction.WEST, "the first step heads for the column whichever way the body faced");
		for (ServerDigController.Pattern pattern : List.of(ServerDigController.Pattern.STAIRS_DOWN, ServerDigController.Pattern.STEEP_DOWN, ServerDigController.Pattern.STAIRS_UP)) {
			BlockPos feet = new BlockPos(0, 40, 0);
			Direction last = null;
			java.util.Set<BlockPos> floors = new java.util.HashSet<>();
			boolean kept = true;
			int nearColumn = 0;
			for (int step = 0; step < 24; step++) {
				floors.add(feet.below());
				Direction heading = ServerDigController.stairHeading(ServerDigController.towardTarget(6, 0, feet), Direction.EAST, last);
				for (BlockPos cut : ServerDigController.stepCells(pattern, feet, heading)) if (floors.contains(cut)) kept = false;
				feet = ServerDigController.stepTarget(pattern, feet, heading);
				last = heading;
				if (step >= 8 && Math.abs(feet.getX() - 6) <= 1 && Math.abs(feet.getZ()) <= 1) nearColumn++;
			}
			check(kept, pattern.wireName() + " toward a column never cuts the floor of a step it stood on");
			check(nearColumn == 16, pattern.wireName() + " spirals within a block of the column once there");
		}
		return 10;
	}

	/**
	 * A pillar at z-33 up to y111, then a bridge ten blocks south: a shaft from the bridge's end over open air walks back
	 * along the bridge and digs down the pillar.
	 */
	private static int solidColumnAssertions() {
		java.util.Map<BlockPos, ServerDigController.Ground> seen = new java.util.HashMap<>();
		java.util.Set<BlockPos> stood = new java.util.HashSet<>();
		for (int y = 64; y <= 112; y++) stood.add(new BlockPos(0, y, -33));
		for (int z = -33; z <= -23; z++) {
			seen.put(new BlockPos(0, 111, z), ServerDigController.Ground.SOLID);
			seen.put(new BlockPos(0, 112, z), ServerDigController.Ground.OPEN);
			seen.put(new BlockPos(0, 113, z), ServerDigController.Ground.OPEN);
			stood.add(new BlockPos(0, 112, z));
			// Open air under the bridge, seen looking down off it.
			if (z > -33) for (int y = 86; y <= 110; y++) seen.put(new BlockPos(0, y, z), ServerDigController.Ground.OPEN);
		}
		java.util.function.Function<BlockPos, ServerDigController.Ground> ground = at -> seen.getOrDefault(at, ServerDigController.Ground.UNKNOWN);
		BlockPos end = new BlockPos(0, 112, -23);
		check(new BlockPos(0, 112, -33).equals(ServerDigController.solidColumnAlong(end, ServerDigController.SHAFT_MOVE_REACH, ground, stood::contains)),
				"from the bridge's end the shaft finds the pillar it climbed, ten blocks back, by its own footsteps up it");
		check(ServerDigController.solidColumnAlong(end, 9, ground, stood::contains) == null, "past the reach it is not found");
		java.util.Set<BlockPos> noClimb = new java.util.HashSet<>(stood);
		noClimb.removeIf(at -> at.getY() < 112);
		check(ServerDigController.solidColumnAlong(end, ServerDigController.SHAFT_MOVE_REACH, ground, noClimb::contains) == null,
				"a bridge with nothing known under it anywhere offers no column");
		java.util.Map<BlockPos, ServerDigController.Ground> gap = new java.util.HashMap<>(seen);
		gap.put(new BlockPos(0, 111, -28), ServerDigController.Ground.OPEN);
		check(ServerDigController.solidColumnAlong(end, ServerDigController.SHAFT_MOVE_REACH, at -> gap.getOrDefault(at, ServerDigController.Ground.UNKNOWN), stood::contains) == null,
				"a gap seen in the bridge stops the walk back");
		java.util.Map<BlockPos, ServerDigController.Ground> mined = new java.util.HashMap<>(seen);
		mined.put(new BlockPos(0, 110, -33), ServerDigController.Ground.OPEN);
		check(ServerDigController.solidColumnAlong(end, ServerDigController.SHAFT_MOVE_REACH, at -> mined.getOrDefault(at, ServerDigController.Ground.UNKNOWN), stood::contains) == null,
				"a block seen gone from the pillar outweighs the old footstep on it");
		return 5;
	}

}
