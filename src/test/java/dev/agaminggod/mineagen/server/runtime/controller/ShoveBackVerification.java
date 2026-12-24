package dev.agaminggod.mineagen.server.runtime.controller;

/** body.shoveBack: when a hit can come, which survivable falls are turned back from, and when the way back is a sprint. */
public final class ShoveBackVerification {
	private static int assertions;

	private ShoveBackVerification() {
	}

	public static void main(String[] arguments) {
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

		// The usual push, 0.40 a tick, from the middle of a one-wide bridge: its floor ends 0.80 away.
		check(comesDown(0.3D, false) > 0.80D, "crouched when hit: over the edge");
		check(comesDown(1.0D, false) < 0.80D, "upright when hit: back on the bridge");
		check(comesDown(1.0D, true) < comesDown(1.0D, false), "the sprint brings it back further");
		return assertions;
	}

	/** Where a body thrown at 0.40 a tick lands when it steers straight back, by vanilla's movement: the sprint counts in the air only. */
	private static double comesDown(double firstTick, boolean sprint) {
		double x = 0.0D, y = 0.0D, vx = 0.4D, vy = 0.36D;
		for (int tick = 0; tick < 40; tick++) {
			vx -= 0.98D * (tick == 0 ? 0.1D * firstTick : sprint ? 0.026D : 0.02D);
			if (tick > 0 && y + vy <= 0.0D) return x;
			x += vx;
			y += vy;
			vx *= tick == 0 ? 0.546D : 0.91D;
			vy = (vy - 0.08D) * 0.98D;
		}
		throw new AssertionError("never came down");
	}

	private static void check(boolean condition, String what) {
		assertions++;
		if (!condition) throw new AssertionError(what);
	}
}
