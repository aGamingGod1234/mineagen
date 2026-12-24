package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.List;
import net.minecraft.world.phys.Vec3;

/** fight.huntHop's goal picker (HuntHop.pick): known ground only, sighting first, then sound, then walked new ground. */
public final class HuntHopVerification {
	private static int assertions;
	private static final Vec3 HERE = new Vec3(0.5D, 64.0D, 0.5D);

	private HuntHopVerification() {
	}

	public static void main(String[] args) {
		System.out.println("HuntHopVerification: " + verify() + " assertions passed");
	}

	public static int verify() {
		assertions = 0;
		check(!ServerFightUntilController.HUNT_HOP, "off by default: a roofed hunt hands back NO_TARGET_SEEN unless -Dmineagen.fight.huntHop=true");
		check(!ServerFightUntilController.HUNT_HOP_WIDE && !ServerFightUntilController.HUNT_HOP_SOUND && !ServerFightUntilController.HOP_SHELTER_RETURN,
				"fight.huntHopWide, fight.huntHopSound and fight.hopShelterReturn are off by default");
		verifySighting();
		verifySound();
		verifyWalked();
		verifyHeightKept();
		verifyNothingKnown();
		verifyOldGroundRetry();
		verifyLavaNear();
		verifyShelterReuse();
		return assertions;
	}

	private static void verifyLavaNear() {
		net.minecraft.core.BlockPos feet = new net.minecraft.core.BlockPos(0, 64, 0);
		net.minecraft.world.level.block.state.BlockState lava = net.minecraft.world.level.block.Blocks.LAVA.defaultBlockState();
		check(!HuntHop.lavaNear((x, y, z) -> null, feet), "nothing seen: no lava near");
		check(HuntHop.lavaNear((x, y, z) -> x == 2 && y == 62 && z == -1 ? lava : null, feet), "lava two blocks out and two down is near");
		check(!HuntHop.lavaNear((x, y, z) -> x == 3 && y == 64 && z == 0 ? lava : null, feet), "lava three blocks out is not");
		check(!HuntHop.lavaNear((x, y, z) -> x == 0 && y == 61 && z == 0 ? lava : null, feet), "lava three below is not");
	}

	private static void verifyShelterReuse() {
		check(HuntHop.reuse(true, 15.0D) && !HuntHop.reuse(false, 3.0D) && !HuntHop.reuse(true, 17.0D),
				"a standing shelter within 16 blocks is walked back into instead of building another");
	}

	private static void verifySighting() {
		Vec3 sighting = new Vec3(30.5D, 64.0D, 0.5D);
		List<Vec3> floors = List.of(new Vec3(10.5D, 64.0D, 0.5D), new Vec3(20.5D, 64.0D, 2.5D), new Vec3(-15.5D, 64.0D, 0.5D));
		HuntHop.Goal goal = HuntHop.pick(HERE, sighting, null, floors, List.of(), List.of(HERE), List.of());
		check(goal != null && goal.kind() == HuntHop.Kind.SIGHTING && goal.at().equals(floors.get(1)), "a sighting: the known cell nearest it, within 24 blocks");
		goal = HuntHop.pick(HERE, sighting, null, floors, List.of(), List.of(HERE), List.of(floors.get(1)));
		check(goal != null && goal.at().equals(floors.get(0)), "a failed goal is skipped for the next cell toward the sighting");
		goal = HuntHop.pick(HERE, sighting, null, List.of(new Vec3(25.5D, 64.0D, 0.5D)), List.of(), List.of(HERE), List.of());
		check(goal == null, "a cell 25 blocks off is past a hop's reach, and no other lead: no hop");
		goal = HuntHop.pick(HERE, sighting, null, List.of(new Vec3(10.5D, 70.0D, 0.5D)), List.of(), List.of(HERE), List.of());
		check(goal == null, "a cell 6 blocks up is no hop (ledge limit 4)");
		goal = HuntHop.pick(HERE, sighting, null, List.of(new Vec3(-10.5D, 64.0D, 0.5D)), List.of(), List.of(HERE), List.of());
		check(goal == null, "a known cell away from the sighting is not a sighting hop");
		goal = HuntHop.pick(HERE, new Vec3(2.5D, 64.0D, 0.5D), null, floors, List.of(), List.of(HERE), List.of());
		check(goal == null || goal.kind() != HuntHop.Kind.SIGHTING, "a sighting where the body already stands is spent");
	}

	private static void verifySound() {
		Vec3 heard = new Vec3(0.5D, 64.0D, 40.5D);
		List<Vec3> floors = List.of(new Vec3(0.5D, 64.0D, 12.5D), new Vec3(4.5D, 64.0D, 15.5D), new Vec3(12.5D, 64.0D, 6.5D), new Vec3(0.5D, 64.0D, 20.5D),
				new Vec3(0.5D, 64.0D, -12.5D));
		HuntHop.Goal goal = HuntHop.pick(HERE, null, heard, floors, List.of(), List.of(HERE), List.of());
		check(goal != null && goal.kind() == HuntHop.Kind.SOUND && goal.at().equals(floors.get(1)), "a sound: the known cell 8-16 blocks that way, farthest along it");
		goal = HuntHop.pick(HERE, null, heard, List.of(floors.get(2), floors.get(4)), List.of(), List.of(HERE), List.of());
		check(goal == null || goal.kind() != HuntHop.Kind.SOUND, "cells more than 45 degrees off the sound, or behind, are not sound hops");
		goal = HuntHop.pick(HERE, new Vec3(-30.5D, 64.0D, 0.5D), heard, floors, List.of(), List.of(HERE), List.of());
		check(goal != null && goal.kind() == HuntHop.Kind.SOUND, "a sighting with no known cell toward it gives way to the sound");
	}

	private static void verifyWalked() {
		Vec3 hunted = new Vec3(-16.5D, 64.0D, 0.5D);
		List<Vec3> walked = List.of(new Vec3(-14.5D, 64.0D, 0.5D), new Vec3(14.5D, 64.0D, 0.5D), new Vec3(0.5D, 64.0D, 20.5D), new Vec3(5.5D, 64.0D, 0.5D));
		HuntHop.Goal goal = HuntHop.pick(HERE, null, null, List.of(), walked, List.of(HERE, hunted), List.of());
		check(goal != null && goal.kind() == HuntHop.Kind.WALKED && goal.at().equals(walked.get(2)), "walked ground 12-24 blocks off, farthest from where it hunted");
		goal = HuntHop.pick(HERE, null, null, List.of(), walked, List.of(HERE, hunted), List.of(walked.get(2)));
		check(goal != null && goal.at().equals(walked.get(1)), "a failed walked goal gives way to the next");
		goal = HuntHop.pick(HERE, null, null, List.of(new Vec3(0.5D, 64.0D, 20.5D)), List.of(), List.of(HERE), List.of());
		check(goal != null && goal.kind() == HuntHop.Kind.SEEN, "no walked ground to go to: seen standable floor 12-24 blocks off");
		goal = HuntHop.pick(HERE, null, null, List.of(new Vec3(0.5D, 64.0D, 20.5D)), List.of(walked.get(1)), List.of(HERE), List.of());
		check(goal != null && goal.kind() == HuntHop.Kind.WALKED, "walked ground before seen floor");
		goal = HuntHop.pick(HERE, null, null, List.of(), List.of(walked.get(0)), List.of(HERE, hunted), List.of());
		check(goal == null, "walked ground near a spot already hunted from is not new ground");
	}

	private static void verifyHeightKept() {
		Vec3 start = new Vec3(0.5D, 68.0D, 0.5D);
		List<Vec3> walked = List.of(new Vec3(14.5D, 61.0D, 0.5D));
		check(HuntHop.pick(HERE, null, null, List.of(), walked, List.of(start, HERE), List.of()) == null,
				"a cell 3 below the body but 7 below the first spot hunted from is no hop: chained hops do not drift down");
		check(HuntHop.pick(HERE, null, null, List.of(), List.of(new Vec3(14.5D, 65.0D, 0.5D)), List.of(start, HERE), List.of()) != null,
				"within 4 of both the body and the first spot: a hop");
	}

	private static void verifyNothingKnown() {
		check(HuntHop.pick(HERE, new Vec3(30.5D, 64.0D, 0.5D), new Vec3(0.5D, 64.0D, 40.5D), List.of(), List.of(), List.of(HERE), List.of()) == null,
				"nothing known: no hop, never a heading into unseen ground");
	}

	/** fight.huntHopWide: with no new ground, old ground is fair again, at the first spot's height. */
	private static void verifyOldGroundRetry() {
		Vec3 first = new Vec3(0.5D, 68.0D, 0.5D), second = new Vec3(14.5D, 66.0D, 0.5D);
		Vec3 here = new Vec3(14.5D, 65.0D, 14.5D);
		List<Vec3> walked = List.of(new Vec3(0.5D, 66.0D, 4.5D), new Vec3(14.5D, 62.0D, 30.5D));
		List<Vec3> hunted = List.of(first, second, here);
		check(HuntHop.pick(here, null, null, List.of(), walked, hunted, List.of()) == null, "walked ground only near spots hunted from: no new ground");
		HuntHop.Goal goal = HuntHop.pick(here, null, null, List.of(), walked, List.of(here), List.of(), first.y);
		check(goal != null && goal.at().equals(walked.get(0)), "the retry hops back to old ground near the first spot");
		check(!walked.get(1).equals(goal.at()), "the retry keeps the first spot's height: a cell 6 below it is no hop");
		check(HuntHop.pick(here, null, null, List.of(), List.of(walked.get(1)), List.of(here), List.of(), first.y) == null,
				"a retry with only a cell 6 below the first spot finds nothing");
		check(HuntHop.pick(here, null, null, List.of(), List.of(walked.get(1)), List.of(here), List.of()) != null,
				"without the anchor the same cell would be a hop (the drift the anchor stops)");
		String why = HuntHop.emptyPool(here, List.of(), walked, hunted, List.of(), first.y);
		check(why.equals("walked 2, seen floor 0 at 12-24 blocks; 1 off in height, 1 near spots hunted from, 0 near failed goals"), "the empty-pool note: " + why);
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
		assertions++;
	}
}
