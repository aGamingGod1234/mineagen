package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;

import dev.agaminggod.mineagen.server.perception.WalkedRoute;

/** Which way a walk back takes when it cannot walk to its next footstep, and when it stops trying. */
public final class BackOnTrailVerification {
	private static WalkedRoute.Point at(int x) { return new WalkedRoute.Point("minecraft:overworld", x, 12, 0); }

	public static int verify() {
		int n = 0;
		BackOnTrail far = new BackOnTrail();
		check(far.next(at(0), -4.0D, "REACHED_FRONTIER") == BackOnTrail.Way.STAIRS, "a footstep four below is dug down to first");
		check(far.next(at(0), -0.5D, "NO_STANDABLE_PATH") == BackOnTrail.Way.BUILD, "then the rest is built or tunnelled");
		check(far.next(at(0), -0.5D, "NO_ROUTE") == null, "a third time it goes round");
		n += 3;
		BackOnTrail level = new BackOnTrail();
		check(level.next(at(0), 1.0D, "BUILD_FAILED") == BackOnTrail.Way.BUILD, "a footstep one above needs no staircase first");
		check(level.next(at(0), 1.0D, "BUILD_FAILED") == null, "and is not tried the same way twice");
		n += 2;
		BackOnTrail flooded = new BackOnTrail();
		check(flooded.next(at(0), -3.0D, "REACHED_FRONTIER") == BackOnTrail.Way.STAIRS, "stairs first");
		check(flooded.next(at(0), -3.0D, "WATER_AHEAD") == BackOnTrail.Way.BUILD, "stairs that met water leave the other way");
		check(flooded.next(at(1), 0.0D, "TUNNEL_FLOODED") == null, "an ordinary leg that met water is no reason to dig");
		n += 3;
		BackOnTrail opened = new BackOnTrail();
		check(opened.next(at(0), 3.0D, "NO_ROUTE") == BackOnTrail.Way.STAIRS, "stairs up first");
		check(!BackOnTrail.GOT_THERE.contains("OPEN_SKY_REACHED") && opened.next(at(0), 3.0D, "OPEN_SKY_REACHED") == BackOnTrail.Way.BUILD,
				"stairs that came out under open sky are not home: the rest is built");
		n += 2;
		for (String stop : new String[] { "HOSTILE_NEAR", "TRAVEL_DAMAGED", "DAMAGE_TAKEN", "LOW_HEALTH", "LOW_FOOD", "LAVA_AHEAD", "IN_LAVA", "TRAVEL_TIMEOUT", "TARGET_SEEN" }) {
			BackOnTrail stopped = new BackOnTrail();
			check(stopped.next(at(0), -4.0D, stop) == null && !stopped.goesRound(stop), stop + " still goes back to the model");
			n++;
		}
		BackOnTrail many = new BackOnTrail();
		int ways = 0;
		for (int x = 0; x < 20; x++) if (many.next(at(x), 0.0D, "NO_ROUTE") != null) ways++;
		check(ways == BackOnTrail.MAX_WAYS, "one walk back takes at most " + BackOnTrail.MAX_WAYS + " such ways");
		n++;

		check(BackOnTrail.shaftDone("DIG_GOAL_REACHED") && !BackOnTrail.shaftDone(BackOnTrail.SEEN), "a finished shaft is a leg; the block looked for ends the order");
		n++;
		check(BackOnTrail.sameWater(0.0D, -BackOnTrail.AFLOAT, 1.15D) && !ServerTravelController.digsUp(62.0D, 63.0D - BackOnTrail.AFLOAT, ServerTravelController.heightTolerance(true, 1.0D)),
				"a leg to a footstep over water ends in the water and does not dig up to it");
		n++;
		check(BackOnTrail.sameWater(1.0D, -1.0D, 1.15D), "standing on the bottom of the water it swam in is being there");
		check(!BackOnTrail.sameWater(1.0D, -2.0D, 1.15D) && !BackOnTrail.sameWater(2.0D, -1.0D, 1.15D), "deeper down or further off is not");
		n += 2;

		BackOnTrail pace = new BackOnTrail();
		boolean early = false;
		for (int tick = 0; tick < BackOnTrail.PACE_TICKS; tick++) early |= pace.paces(at(0), 4.0D + tick % 3, false);
		check(!early, "pacing is given its time");
		check(pace.paces(at(0), 4.0D, false), "a leg that came no nearer ends");
		n += 2;
		check(!pace.paces(at(0), 4.0D, true), "getting out of lava or fighting starts the time again");
		for (int tick = 0; tick < 400; tick++) pace.paces(at(0), 4.0D, false);
		check(!pace.paces(at(0), 3.4D, false), "coming nearer starts it again");
		boolean ended = false;
		for (int tick = 0; tick < 400; tick++) ended |= pace.paces(at(0), 3.4D, false);
		check(!ended && !pace.paces(at(1), 9.0D, false), "so does the next footstep");
		n += 3;
		for (int tick = 0; tick < BackOnTrail.TURN_TICKS; tick++) early |= !pace.mayTurn();
		check(!early && !pace.mayTurn(), "a head that something keeps turning away does not hold the walk for ever");
		pace.begins();
		check(pace.mayTurn(), "the next leg may turn again");
		n += 2;
		return n;
	}
}
