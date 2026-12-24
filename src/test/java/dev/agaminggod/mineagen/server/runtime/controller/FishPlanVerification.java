package dev.agaminggod.mineagen.server.runtime.controller;

/** The fishing job's choices: where a thrown bobber lands, what a bite looks like, when night falls, what a fish is. */
public final class FishPlanVerification {
	private static int assertions;

	private FishPlanVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " fish plan assertions");
	}

	public static int verify() {
		assertions = 0;
		for (double down = 1.7D; down <= 5.8D; down += 1.0D) for (double ahead = 3.0D; ahead <= 6.5D; ahead += 0.5D) {
			float pitch = FishPlan.pitch(ahead, down);
			check(Math.abs(FishPlan.lands(pitch, down) - ahead) < 0.6D, "a throw at " + ahead + " blocks, " + down + " down lands there");
		}
		check(Float.isNaN(FishPlan.pitch(30.0D, 1.7D)), "no throw reaches thirty blocks");
		check(FishPlan.pitch(3.0D, 1.7D) > FishPlan.pitch(6.0D, 1.7D), "nearer water is aimed at more steeply");
		check(FishPlan.bites(40, -0.24D) && FishPlan.bites(40, -0.37D), "a fish pulls the bobber under");
		check(!FishPlan.bites(40, -0.05D), "a bobbing float is no bite");
		check(!FishPlan.bites(1, -0.3D), "nor is its own splash");
		check(!FishPlan.night(0L) && !FishPlan.night(6_000L) && !FishPlan.night(12_000L), "day");
		check(FishPlan.night(13_000L) && FishPlan.night(24_000L * 7 + 18_000L) && !FishPlan.night(23_500L), "night, on any day");
		check(FishPlan.wanted(null) == null && FishPlan.wanted("fish") == null && FishPlan.wanted("some fish").isEmpty(), "any fish");
		check("minecraft:salmon".equals(FishPlan.wanted("salmon")) && "minecraft:tropical_fish".equals(FishPlan.wanted("tropical fish")), "one kind of fish");
		check(FishPlan.wanted("squid").isEmpty(), "a squid is not fished");
		return assertions;
	}

	private static void check(boolean passed, String what) {
		assertions++;
		if (!passed) throw new AssertionError(what);
	}
}
