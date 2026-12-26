package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** The choices a dig makes at lava it hears, at a floor that gives way or hurts, and with a full bag. */
public final class DigDangersVerification {
	private DigDangersVerification() {
	}

	private static int passed;

	private static void check(boolean ok, String what) {
		if (!ok) throw new AssertionError(what);
		passed++;
	}

	private static String[] bag(String id) {
		String[] ids = new String[36];
		Arrays.fill(ids, id);
		return ids;
	}

	private static int[] full() {
		int[] counts = new int[36];
		Arrays.fill(counts, 64);
		return counts;
	}

	public static int verify() {
		passed = 0;
		BlockPos feet = new BlockPos(0, 20, 0);
		Vec3 below = new Vec3(1.5D, 18.0D, 0.5D), beside = new Vec3(2.5D, 21.0D, 0.5D), over = new Vec3(1.5D, 23.0D, 0.5D);
		check(DigRoundLava.mayOpen(feet, List.of(below), 20.0F, false), "lava heard below: the floor is looked at before the step");
		check(DigRoundLava.mayOpen(feet, List.of(beside, below), 20.0F, false), "lava heard level with the cut: a plug is in hand");
		check(!DigRoundLava.mayOpen(feet, List.of(below, over), 20.0F, false), "one of them over the head pours in");
		check(!DigRoundLava.mayOpen(feet, List.of(beside), 20.0F, true), "in the Nether it runs in before the plug is placed");
		check(DigRoundLava.mayOpen(feet, List.of(below), 20.0F, true), "in the Nether it still does not come up");
		check(!DigRoundLava.mayOpen(feet, List.of(below), 10.0F, false), "a hurt body leaves the block in place");
		check(!DigRoundLava.mayOpen(feet, List.of(), 20.0F, false), "nothing heard: not this rule's to judge");
		Vec3 rumbleBeside = new Vec3(2.0D, 21.0D, 0.0D), rumbleOver = new Vec3(1.0D, 22.0D, 0.0D), rumbleLevel = new Vec3(2.0D, 20.0D, 0.0D);
		check(DigRoundLava.mayOpen(feet, List.of(rumbleBeside), 20.0F, false), "a rumble comes from the bottom of the lava: head high");
		check(!DigRoundLava.mayOpen(feet, List.of(rumbleOver), 20.0F, false), "and this one over the head");
		check(!DigRoundLava.mayOpen(feet, List.of(rumbleLevel), 20.0F, true), "in the Nether lava level with the feet runs in");

		DigRoundWater round = new DigRoundWater();
		round.plugged(feet);
		round.pluggedLava(feet.above());
		check(round.holdsWater(feet) && !round.holdsLava(feet) && round.holdsWater(feet.above()) && round.holdsLava(feet.above()), "a dig knows which of its plugs holds lava");

		check(DigSoundFloor.unsound(Blocks.POINTED_DRIPSTONE.defaultBlockState()) && DigSoundFloor.unsound(Blocks.MAGMA_BLOCK.defaultBlockState()), "a spike and magma are no floor");
		check(!DigSoundFloor.unsound(Blocks.DRIPSTONE_BLOCK.defaultBlockState()) && !DigSoundFloor.unsound(Blocks.STONE.defaultBlockState()), "dripstone blocks and stone are");

		check(DigSoundFloor.spike(Blocks.POINTED_DRIPSTONE.defaultBlockState()) && !DigSoundFloor.spike(Blocks.MAGMA_BLOCK.defaultBlockState()), "only a spike falls; magma can be crossed");
		check(DigSoundFloor.sunken(58.875D) && DigSoundFloor.sunken(-3.0625D) && !DigSoundFloor.sunken(58.0D) && !DigSoundFloor.sunken(58.5D), "mud and paths are a little lower than their block, slabs are half");

		String cobble = "minecraft:cobblestone";
		check(DigFullBag.slot("minecraft:lapis_lazuli", Set.of(), bag(cobble), full()) >= 0, "a spare stack goes for lapis");
		check(DigFullBag.slot("minecraft:andesite", Set.of(), bag(cobble), full()) == ServerDigController.LEAVE_DROP, "stone is not worth a stack of stone");
		check(DigFullBag.slot("minecraft:andesite", Set.of("minecraft:andesite"), bag(cobble), full()) >= 0, "unless the order collects it");
		String[] few = bag("minecraft:iron_ingot");
		few[4] = few[5] = cobble;
		check(DigFullBag.slot("minecraft:lapis_lazuli", Set.of(), few, full()) == ServerDigController.LEAVE_DROP, "two stacks stay for building, and the dig goes on without the lapis");
		check(DigFullBag.slot("minecraft:diamond", Set.of(), few, full()) == ServerDigController.STOP_FULL, "no dig walks away from a diamond");
		check(DigFullBag.slot("minecraft:shroomlight", Set.of("minecraft:shroomlight"), few, full()) == ServerDigController.STOP_FULL, "nor from what the order collects");
		check(DigFullBag.slot("minecraft:deepslate_coal_ore", Set.of(), few, full()) == ServerDigController.STOP_FULL, "nor from an ore block taken whole");
		few[6] = cobble;
		check(DigFullBag.slot("minecraft:diamond", Set.of(), few, full()) >= 0, "the third stack goes for it");
		check(DigFullBag.slot("minecraft:diamond", Set.of(cobble), few, full()) == ServerDigController.STOP_FULL, "never a stack the order keeps");
		closesBehind();
		roundsCave();
		looksThatFindNothing();
		BlockPos hole = new BlockPos(1, 20, 0);
		check(DigExposeLava.pours(hole, hole.east()::equals) && DigExposeLava.pours(hole, hole.above()::equals) && DigExposeLava.pours(hole, hole::equals), "lava beside, over or in the hole runs out of it");
		check(!DigExposeLava.pours(hole, hole.below()::equals) && !DigExposeLava.pours(hole, hole.east(2)::equals), "lava under it or behind another block does not");
		return passed;
	}

	/** Stairs dug east from (0,20,0): the cells of {@code steps} steps, with the body's own two cells at the top. */
	private static Set<BlockPos> stairs(BlockPos top, int steps) {
		Set<BlockPos> cut = new HashSet<>(List.of(top, top.above()));
		for (int step = 0; step < steps; step++) cut.addAll(ServerDigController.stepCells(ServerDigController.Pattern.STAIRS_DOWN, top.offset(step, -step, 0), Direction.EAST));
		return cut;
	}

	private static void closesBehind() {
		BlockPos top = new BlockPos(0, 20, 0), feet = new BlockPos(6, 14, 0);
		Set<BlockPos> cut = stairs(top, 6);
		DigCloseBehind behind = new DigCloseBehind();
		BlockPos lava = new BlockPos(2, 18, 0);
		Vec3 pop = new Vec3(2.5D, 19.0D, 0.5D), rumble = new Vec3(2.0D, 18.0D, 0.0D);
		check(lava.equals(DigCloseBehind.lavaBlock(pop)) && lava.equals(DigCloseBehind.lavaBlock(rumble)), "a pop sounds on top of its lava, a rumble at its lowest corner");
		check(lava.equals(behind.lavaBehind(feet, cut, List.of(pop), at -> false)), "lava heard on the stairs behind runs after the dig");
		check(behind.lavaBehind(feet, cut, List.of(new Vec3(2.5D, 19.0D, 3.5D)), at -> false) == null, "lava in the rock beside them does not");
		check(behind.lavaBehind(feet, cut, List.of(), lava::equals) != null, "seen is as good as heard");
		check(behind.lavaBehind(top, cut, List.of(pop), at -> false) == null, "lava below the feet does not come up");

		List<BlockPos> way = DigCloseBehind.wayBehind(feet, List.of(), cut, at -> true);
		check(way.equals(List.of(new BlockPos(6, 16, 0), new BlockPos(5, 15, 0))), "stairs are closed over the head, then at the last stair: " + way);
		Set<BlockPos> open = new HashSet<>(cut);
		open.removeAll(way);
		Set<BlockPos> reached = new HashSet<>(Set.of(lava));
		for (boolean more = true; more; ) {
			more = false;
			for (BlockPos at : open) if (!reached.contains(at) && Arrays.stream(Direction.values()).anyMatch(side -> reached.contains(at.relative(side)))) more |= reached.add(at);
		}
		check(!reached.contains(feet) && !reached.contains(feet.above()), "with both filled no open cell leads from the lava to the body");

		Set<BlockPos> shaft = new HashSet<>();
		for (int y = 14; y <= 22; y++) { shaft.add(new BlockPos(0, y, 0)); shaft.add(new BlockPos(1, y + 1, 0)); }
		BlockPos foot = new BlockPos(0, 14, 0);
		check(DigCloseBehind.wayBehind(foot, ServerDigController.stepCells(ServerDigController.Pattern.STAIRS_DOWN, foot, Direction.EAST), shaft, at -> true)
				.equals(List.of(new BlockPos(0, 16, 0), new BlockPos(1, 16, 0))), "stairs that turn back are closed over both columns, clear of the next step");

		check(DigCloseBehind.upTheCut(foot, shaft, Set.of()).getY() == 23, "a body at the foot of a shaft looks to its top");
		check(DigCloseBehind.upTheCut(foot, shaft, shaft) == null && DigCloseBehind.upTheCut(foot.above(9), shaft, Set.of()) == null, "not into a closed one, nor from the top");
		behind.start(way);
		while (behind.next() instanceof BlockPos at) behind.filled(at, true);
		check(way.equals(behind.done(feet, cut)) && !behind.running(), "both are named when they are filled");
		check(behind.lavaBehind(feet, cut, List.of(pop), at -> false) == null, "lava behind the wall is no reason to build another");
		cut.addAll(ServerDigController.stepCells(ServerDigController.Pattern.STAIRS_DOWN, feet, Direction.EAST));
		check(behind.lavaBehind(feet.offset(1, -1, 0), cut, List.of(), feet.above()::equals) != null, "lava this side of it is");

		DigCloseBehind stuck = new DigCloseBehind();
		for (int go = 1; go <= DigCloseBehind.MAX_FAILURES; go++) {
			check(stuck.lavaBehind(feet, cut, List.of(pop), at -> false) != null, "a wall that did not hold is tried again");
			stuck.start(way);
			stuck.filled(stuck.next(), false);
			check(stuck.done(feet, cut) == null, "and not reported as closed");
		}
		check(stuck.lavaBehind(feet, cut, List.of(pop), at -> false) == null, "but not for ever");

		DigCloseBehind next = new DigCloseBehind();
		Set<BlockPos> own = Set.of(feet, feet.above());
		check(next.lavaBehind(feet, next.whole(own), List.of(pop), at -> false) == null, "a new order knows only its own cut");
		next.takesOver(new DigCloseBehind(), cut);
		check(next.lavaBehind(feet, next.whole(own), List.of(pop), at -> false) != null, "and that of the order it goes on from");

		DigCloseBehind walled = new DigCloseBehind();
		walled.start(way);
		BlockPos wall = walled.next();
		walled.filled(wall, true);
		DigCloseBehind after = new DigCloseBehind();
		after.takesOver(walled, cut);
		check(after.walls().equals(Set.of(wall)), "the next order knows the block that holds the lava back");
	}

	static void looksThatFindNothing() {
		DigOverCave over = new DigOverCave();
		BlockPos feet = new BlockPos(0, 40, 0);
		for (int look = 0; look < DigOverCave.MAX_EMPTY; look++) {
			check(over.mayLook(feet.getY()), "a dig looks for a way round again from another cell");
			over.foundNothing(feet.offset(look, 0, 0));
		}
		check(!over.mayLook(feet.getY()), "but not from every cell of a wide cave");
		check(over.mayLook(feet.getY() - DigOverCave.GAIN), "lower down it does");
	}

	/** Rock with a cave from x=1 on, open from y=5 up to y=22: stairs going east have just come out over it, their last stair seen behind them. */
	private static DigOverCave.Cell besideCave(BlockPos at) {
		if (at.getZ() == 0 && at.getX() <= 0 && at.getY() == 19 - at.getX()) return DigOverCave.Cell.SOLID;
		return at.getX() >= 1 && at.getY() >= 5 && at.getY() <= 22 ? DigOverCave.Cell.OPEN : DigOverCave.Cell.UNKNOWN;
	}

	private static void roundsCave() {
		BlockPos feet = new BlockPos(0, 20, 0);
		DigOverCave.Way way = DigOverCave.find(feet, 1, 30, Set.of(Direction.EAST), null, true, DigDangersVerification::besideCave);
		check(way != null && way.level().size() <= 3 && !way.level().contains(Direction.EAST) && way.down() != Direction.EAST, "a few steps back into the rock, then down beside the cave: " + way);
		way = DigOverCave.find(feet, 1, 30, Set.of(Direction.EAST, Direction.NORTH, Direction.SOUTH, Direction.WEST), null, true, DigDangersVerification::besideCave);
		check(way != null && !way.level().isEmpty() && !way.level().contains(Direction.EAST), "every heading blocked here: level into the rock, not out over the cave: " + way);
		check(DigOverCave.find(feet, 1, 30, Set.of(), null, true, at -> DigOverCave.Cell.OPEN) == null, "open air all round: no way");
		check(DigOverCave.find(feet, 1, 30, Set.of(), null, true, at -> at.distManhattan(feet) <= 6 ? DigOverCave.Cell.OPEN : DigOverCave.Cell.UNKNOWN) == null, "nor where only the end of sight is");
		check(DigOverCave.find(feet, 1, 30, Set.of(Direction.EAST, Direction.NORTH, Direction.SOUTH, Direction.WEST), null, true,
				at -> at.getX() < 0 || at.getZ() != 0 ? DigOverCave.Cell.HARM : besideCave(at)) == null, "lava in the rock on every side: no way");
		Function<BlockPos, DigOverCave.Cell> ledge = at -> at.getX() >= -3 && at.getY() >= 5 ? DigOverCave.Cell.OPEN : DigOverCave.Cell.SOLID;
		way = DigOverCave.find(feet, 1, 30, Set.of(), null, true, ledge);
		check(way != null && way.level().size() >= 3 && way.level().stream().allMatch(step -> step == Direction.WEST), "out on a ledge it goes back over laid floor to the rock: " + way);
		check(DigOverCave.find(feet, 1, 30, Set.of(), null, false, ledge) == null, "but not without blocks to lay");
		way = DigOverCave.find(feet, 2, 1, Set.of(), null, true, at -> at.getY() <= 17 ? DigOverCave.Cell.SOLID : DigOverCave.Cell.OPEN);
		check(way != null && way.level().isEmpty(), "one step short of the goal only that step needs a floor");

		Function<BlockPos, DigOverCave.Cell> bridge = at -> at.getY() == 19 && at.getX() <= 0 && at.getZ() == 0 ? DigOverCave.Cell.SOLID
				: at.getY() < 19 && Math.abs(at.getZ()) <= 1 && at.getX() <= 0 ? DigOverCave.Cell.UNKNOWN : DigOverCave.Cell.OPEN;
		check(DigOverCave.find(feet, 1, 30, Set.of(), null, true, bridge) == null, "what a bridge hides under it is not taken for rock");
		check(!DigOverCave.pillar(feet, 7, bridge) && DigOverCave.pillar(feet, 7, at -> at.getX() == 0 && at.getZ() == 0 && at.getY() < 20 ? DigOverCave.Cell.SOLID : DigOverCave.Cell.OPEN),
				"and a bridge is no pillar to dig down");
		check(DigOverCave.downFrom(feet, 1, 30, Set.of(), DigDangersVerification::besideCave) == null || DigOverCave.downFrom(feet, 1, 30, Set.of(), DigDangersVerification::besideCave) != Direction.EAST, "never out over the cave");

		check(!DigOverCave.pillar(feet, 7, at -> at.getY() == 19 && at.getX() == 0 && at.getZ() == 0 || at.getY() <= 15 && at.getX() != 0 ? DigOverCave.Cell.SOLID
				: at.getX() == 0 && at.getZ() == 0 ? DigOverCave.Cell.UNKNOWN : at.getY() <= 15 ? DigOverCave.Cell.HARM : DigOverCave.Cell.OPEN), "no pillar out of sight with lava at its foot");
		Function<BlockPos, DigOverCave.Cell> lake = at -> at.getX() >= -3 && at.getY() <= 10 ? DigOverCave.Cell.HARM : ledge.apply(at);
		check(DigOverCave.find(feet, 1, 30, Set.of(), null, true, lake) == null, "no floor is laid over a lake of lava");
		way = DigOverCave.find(feet, 1, 30, Set.of(Direction.EAST), Direction.WEST, true, DigDangersVerification::besideCave);
		check(way != null && !(way.level().isEmpty() && way.down() == Direction.WEST) && (way.level().isEmpty() || way.level().getFirst() != Direction.WEST), "not back under its own stairs while another way serves: " + way);
		way = DigOverCave.find(feet, 1, 30, Set.of(Direction.EAST), Direction.WEST, true, at -> Math.abs(at.getZ()) >= 2 ? DigOverCave.Cell.HARM : at.getX() >= 1 ? DigOverCave.Cell.OPEN : DigOverCave.Cell.SOLID);
		check(way != null && way.level().isEmpty() && way.down() == Direction.WEST, "but there when nothing else does: " + way);
		check(DigOverCave.downFrom(feet, 1, 30, Set.of(Direction.values()), DigDangersVerification::besideCave) == null, "nor a heading already tried");

		DigOverCave over = new DigOverCave();
		check(over.mayLook(20), "a dig looks at its first cave");
		over.take(new DigOverCave.Way(List.of(Direction.WEST, Direction.NORTH), Direction.WEST), feet, 0, 0);
		check(over.next(feet) == Direction.WEST && over.next(feet) == Direction.WEST, "a step planned again is the same step");
		check(over.next(feet.west()) == Direction.NORTH && over.next(feet.west().north()) == null && over.running(), "then the next, to the end");
		over.laid();
		over.count(3, 4000);
		check(over.arrives() == Direction.WEST && !over.running(), "and down from there");
		over.laid();
		check(over.cost().equals("ways round a cave: 1, 2 level steps, 3 blocks dug, 1 laid, 4 s"), "it says what the way cost: " + over.cost());
		over.take(new DigOverCave.Way(List.of(Direction.WEST), Direction.WEST), feet, 0, 0);
		check(over.next(feet.east(5)) == null && !over.running(), "carried off its way it lets go of it");
		over.take(new DigOverCave.Way(List.of(), Direction.WEST), feet, 0, 0);
		over.take(new DigOverCave.Way(List.of(), Direction.WEST), feet, 0, 0);
		check(!over.mayLook(20) && over.mayLook(17), "four ways that lead no deeper are enough, unless the dig gets lower");
	}
}
