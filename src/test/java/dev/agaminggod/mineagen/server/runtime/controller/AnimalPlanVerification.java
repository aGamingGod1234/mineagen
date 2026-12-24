package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.runtime.controller.AnimalPlan.Ground;
import dev.agaminggod.mineagen.server.runtime.controller.AnimalPlan.Job;
import java.util.List;
import java.util.function.Function;
import net.minecraft.core.BlockPos;

/** animal's choices: the words players use, and which animals stand in somebody's pen. */
public final class AnimalPlanVerification {
	private static int assertions;

	private AnimalPlanVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " animal plan assertions");
	}

	public static int verify() {
		assertions = 0;
		check(AnimalPlan.names("dogs").equals(List.of("minecraft:dogs", "minecraft:wolf")), "dogs are wolves");
		check(AnimalPlan.names("Trader Llama").getFirst().equals("minecraft:trader_llama"), "a name with a space and capitals");
		check(AnimalPlan.names("minecraft:horse").equals(List.of("minecraft:horse")), "an id stays an id");
		check(AnimalPlan.names("wolves").contains("minecraft:wolf"), "wolves");
		check(Job.parse("ride") == Job.RIDE && Job.parse("RIDE") == null && Job.parse("mount") == null, "job names are exact");
		check(AnimalPlan.knows(Job.TAME, "minecraft:cat") && !AnimalPlan.knows(Job.TAME, "minecraft:cow"), "a cow is not tamed");
		check(AnimalPlan.knows(Job.RIDE, "minecraft:camel") && !AnimalPlan.knows(Job.RIDE, "minecraft:llama"), "a llama is not steered");
		check(AnimalPlan.knows(Job.LEAD, "minecraft:cow"), "any animal may be led");
		pens();
		return assertions;
	}

	private static void pens() {
		BlockPos cow = new BlockPos(0, 64, 0);
		check(!AnimalPlan.penned(cow, field(at -> false, 40)), "an open field is no pen");
		check(AnimalPlan.penned(cow, field(at -> ring(at, 4), 40)), "a ring of fence is a pen");
		check(!AnimalPlan.penned(cow, field(at -> ring(at, 4) && at.getX() < 4, 40)), "a ring with one side open is none");
		check(!AnimalPlan.penned(cow, field(at -> at.getX() == 3, 40)), "a fence along one side is none");
		check(!AnimalPlan.penned(cow, field(at -> false, 3)), "unseen ground alone is no pen");
		check(AnimalPlan.penned(cow, field(at -> ring(at, 4) && at.getZ() <= 0, 4)), "half a ring with the rest out of sight: ask");
		check(!AnimalPlan.penned(cow, field(at -> ring(at, AnimalPlan.PEN_REACH + 2), 40)), "a fence round a whole meadow is no pen");
		// A pit no animal climbs out of is no fence.
		Function<BlockPos, Ground> pit = at -> at.getY() <= 63 || at.getY() <= 66 && Math.max(Math.abs(at.getX()), Math.abs(at.getZ())) >= 3 ? Ground.SOLID : Ground.OPEN;
		check(!AnimalPlan.penned(cow, pit), "a pit is no pen");
		// One step up beside the fence does not lead over it.
		Function<BlockPos, Ground> stepped = at -> at.equals(new BlockPos(3, 64, 0)) ? Ground.SOLID : field(b -> ring(b, 4), 40).apply(at);
		check(AnimalPlan.penned(cow, stepped), "a block beside the fence inside");
		check(AnimalPlan.penned(cow, box(Ground.BUILT, 2)), "a barn of planks, glass and a door is a pen");
		check(!AnimalPlan.penned(cow, box(Ground.SOLID, 2)), "a hollow in natural rock is none");
		check(!AnimalPlan.penned(cow, box(Ground.BUILT, 1)), "a floor of planks one step up shuts nothing in");
		check(!AnimalPlan.penned(cow, at -> at.getX() == 3 && at.getY() <= 66 ? Ground.BUILT : field(b -> false, 40).apply(at)), "the outside of a house wall is no pen");
		check(AnimalPlan.roofed(cow, at -> at.getY() == 68 ? Ground.BUILT : field(b -> false, 40).apply(at)), "an open stable has a roof");
		check(!AnimalPlan.roofed(cow, at -> at.getY() == 68 ? Ground.SOLID : field(b -> false, 40).apply(at)), "a rock overhang is no roof");
		check(!AnimalPlan.roofed(cow, field(at -> false, 40)), "open sky is no roof");
	}

	/** Walls of one kind four cells out, this high, on flat ground. */
	private static Function<BlockPos, Ground> box(Ground wall, int high) {
		return at -> ring(at, 4) && at.getY() > 63 && at.getY() <= 63 + high ? wall : field(b -> false, 40).apply(at);
	}

	private static boolean ring(BlockPos at, int out) {
		return Math.max(Math.abs(at.getX()), Math.abs(at.getZ())) == out;
	}

	private static Function<BlockPos, Ground> field(java.util.function.Predicate<BlockPos> fence, int seen) {
		return at -> {
			if (Math.max(Math.abs(at.getX()), Math.abs(at.getZ())) > seen) return Ground.UNKNOWN;
			if (at.getY() <= 63) return Ground.SOLID;
			return at.getY() == 64 && fence.test(at) ? Ground.FENCE : Ground.OPEN;
		};
	}

	private static void check(boolean condition, String what) {
		assertions++;
		if (!condition) throw new AssertionError(what);
	}
}
