package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** body.shoveBack: when a hit can come, which survivable falls are turned back from, and when the way back is a sprint. */
public final class ShoveBackVerification {
	private static int assertions;

	private ShoveBackVerification() {
	}

	public static void main(String[] arguments) {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		System.out.println("PASS: " + verify() + " shove back assertions");
	}

	public static int verify() {
		assertions = 0;
		check(ShoveBack.inReach(50.0D, true), "a ghast 50 blocks off can hit");
		check(!ShoveBack.inReach(65.0D, true), "nothing shoots from 65");
		check(ShoveBack.inReach(5.0D, false) && !ShoveBack.inReach(7.0D, false), "a mob that hits by hand counts from 6");

		BrinkGuard.Fall fourteen = new BrinkGuard.Fall("drop", 14);
		check(ShoveBack.costly(fourteen, 0.0D, 16.0D) == fourteen, "14 down costs 11 of 16: turned back from");
		check(ShoveBack.costly(new BrinkGuard.Fall("drop", 5), 0.0D, 20.0D) == null, "5 down costs 2 of 20: let go");
		check(ShoveBack.costly(new BrinkGuard.Fall("drop", 5), 0.0D, 4.0D) != null, "5 down costs 2 of 4: turned back from");
		check(ShoveBack.costly(new BrinkGuard.Fall(BrinkGuard.UNKNOWN, 30), 0.0D, 20.0D) == null, "an unseen bottom is the deadly rule's to judge");
		check(ShoveBack.costly(null, 0.0D, 20.0D) == null, "no fall, nothing to turn back from");

		check(ShoveBack.sprints(1.0F, false, false), "upright with the forward key");
		check(!ShoveBack.sprints(0.0F, false, false) && !ShoveBack.sprints(-1.0F, false, false), "no sprint sideways or backwards");
		check(!ShoveBack.sprints(1.0F, true, false), "no sprint in the crouched pose");
		check(!ShoveBack.sprints(1.0F, false, true), "no sprint while an item slows the body");

		verifyLooking();
		verifyBridge();
		verifyBesideTheLastStep();
		verifyOrderLeadsOut();
		return assertions;
	}

	/** It looks on the first tick already, stays upright while the threat lasts and a while after, and starts anew after a death. */
	private static void verifyLooking() {
		ShoveBack.Memory memory = new ShoveBack.Memory();
		int[] looks = {0};
		check(memory.threatened(500, () -> ++looks[0] > 0), "a threat on the first look counts at once");
		check(memory.threatened(501, () -> ++looks[0] > 0) && looks[0] == 1, "no second look on the next tick");
		check(memory.threatened(500 + ShoveBack.LOOK_TICKS, () -> ++looks[0] < 0) && looks[0] == 2, "the threat gone, it stays upright a while");
		check(!memory.threatened(500 + ShoveBack.STAY_TICKS, () -> false), "then it crouches again");
		check(memory.begins(700) && !memory.begins(701) && memory.begins(800), "one line a stay");
		check(memory.threatened(3, () -> true), "a body back from a death looks again");
		check(!new ShoveBack.Memory().threatened(0, () -> false), "nothing there, nothing changes");
	}

	/** The usual push, 0.40 a tick, sideways off the middle of a one-wide bridge. The body looks at what hit it, so forward is the way back. */
	private static void verifyBridge() {
		LandHop.Scene bridge = scene((x, z) -> x == 0);
		Vec3 middle = new Vec3(0.5D, 64.0D, 0.5D);
		ShoveBack.Way crouched = ShoveBack.best(bridge, hop(middle, 0.4D, 0.0D, ShoveBack.CROUCHED, false), 90.0F, middle);
		check(!crouched.floor() && crouched.forward() == 1 && crouched.strafe() == 0, "crouched when hit: no keys land it, straight back comes nearest");
		ShoveBack.Way upright = ShoveBack.best(bridge, hop(middle, 0.4D, 0.0D, 1.0D, false), 90.0F, middle);
		check(upright.floor() && upright.forward() == 1 && upright.strafe() == 0, "upright when hit: straight back lands on the bridge");
		ShoveBack.Way sprint = ShoveBack.best(bridge, hop(middle, 0.38D, 0.0D, ShoveBack.CROUCHED, true), 90.0F, middle);
		check(sprint.floor() && sprint.forward() == 1, "crouched when hit a little softer, a sprint in the air still brings it back");
	}

	/** Its last footstep lies along the lip, not behind it: keys toward that step let the push win, keys against the push land. */
	private static void verifyBesideTheLastStep() {
		LandHop.Scene ledge = scene((x, z) -> z >= 0);
		Vec3 at = new Vec3(0.5D, 64.0D, 0.6D), step = new Vec3(1.3D, 64.0D, 0.7D);
		ShoveBack.Hop hop = hop(at, 0.0D, -0.4D, 1.0D, false);
		float[] old = BrinkGuard.keysToward(180.0F, step.x - at.x, step.z - at.z);
		check(ShoveBack.orderEnds(ledge, hop, BrinkGuard.worldHeading(180.0F, old[0], old[1]), LandHop.STEER_AIR) != null, "toward the last step it goes over");
		ShoveBack.Way keys = ShoveBack.best(ledge, hop, 180.0F, step);
		check(keys.floor() && BrinkGuard.worldHeading(180.0F, keys.forward(), keys.strafe())[1] > 0.5D, "away from the lip it lands");
	}

	/** A weak push that comes down on floor by itself, with an order that walks on out over the lip. */
	private static void verifyOrderLeadsOut() {
		LandHop.Scene ledge = scene((x, z) -> z >= 0);
		Vec3 at = new Vec3(0.5D, 64.0D, 0.8D);
		ShoveBack.Hop hop = hop(at, 0.0D, -0.2D, 1.0D, false);
		check(ShoveBack.orderEnds(ledge, hop, new double[] {0.0D, 0.0D}, 0.0D) == null, "without keys it lands");
		check(ShoveBack.orderEnds(ledge, hop, new double[] {0.0D, -1.0D}, LandHop.STEER_AIR) != null, "the order's keys carry it over");
		check(ShoveBack.orderEnds(ledge, hop, new double[] {0.0D, 1.0D}, LandHop.STEER_AIR) == null, "an order that walks inward keeps its keys");
	}

	private interface Floor {
		boolean at(int x, int z);
	}

	/** Floor with its top at 64 where {@code floor} says so, the lava sea at 40 everywhere else. */
	private static LandHop.Scene scene(Floor floor) {
		LavaStep.Read read = (x, y, z) -> y <= 40 ? Blocks.LAVA.defaultBlockState()
				: y <= 63 && floor.at(x, z) ? Blocks.NETHERRACK.defaultBlockState() : Blocks.AIR.defaultBlockState();
		return new LandHop.Scene(read, (box, fallen) -> new BrinkGuard.Fall("lava", 20), box -> false, 64.0D, 10.0D, true);
	}

	/** A body standing at {@code at} that a hit has just given this motion; {@code pose} is what its first step counts. */
	private static ShoveBack.Hop hop(Vec3 at, double vx, double vz, double pose, boolean canSprint) {
		AABB box = new AABB(at.x - 0.3D, at.y, at.z - 0.3D, at.x + 0.3D, at.y + 1.8D, at.z + 0.3D);
		return new ShoveBack.Hop(new LandHop.Flight(box, vx, 0.36D, vz, 0.0D, false), true, 0.1D * LandHop.INPUT * pose, LandHop.STEER_AIR, canSprint);
	}

	private static void check(boolean condition, String what) {
		assertions++;
		if (!condition) throw new AssertionError(what);
	}
}
