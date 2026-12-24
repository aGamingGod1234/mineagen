package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import java.util.Map;

/** A swimmer under low rock: when space is let go. */
public final class LowRoofSwimVerification {
	private static int assertions;

	private LowRoofSwimVerification() {
	}

	public static int verify() {
		assertions = 0;
		// Water one deep at y 62 with rock at y 64 over the next cell; feet float at 62.5.
		GridPosition next = new GridPosition(0, 62, -1);
		WalkabilityView roof = ground(Map.of(next, WalkabilityView.Cell.WATER, new GridPosition(0, 64, -1), WalkabilityView.Cell.SAFE_SUPPORT));
		WalkabilityView open = ground(Map.of(next, WalkabilityView.Cell.WATER));
		check(LowRoofSwim.sinksUnder(roof, next, 62.5D, true, false), "space is let go to pass under a low roof");
		check(!LowRoofSwim.sinksUnder(roof, next, 62.05D, true, false), "and held again once the head fits, so the body never sinks away");
		check(LowRoofSwim.sinksUnder(roof, next, 62.0D, true, true), "standing on the bed it wades without a hop");
		check(!LowRoofSwim.sinksUnder(roof, next, 61.0D, true, true), "a step up out of a lower bed keeps its hop");
		check(!LowRoofSwim.sinksUnder(open, next, 62.5D, true, false), "under open air a swimmer floats as before");
		check(!LowRoofSwim.sinksUnder(roof, next, 62.5D, false, false), "and a walker on land is left alone");
		check(!LowRoofSwim.sinksUnder(roof, next, 64.0D, true, false), "a dive to a way far below is not this move");
		// A swim waypoint is reached within 0.25 of 0.4 over its floor: the height the body floats at must count.
		check(LowRoofSwim.UNDER_ROOF > 0.4D - 0.25D && LowRoofSwim.UNDER_ROOF <= 0.2D, "afloat under the roof it fits and has arrived");
		check(!LowRoofSwim.sinksUnder(roof, next, 62.16D, true, false), "it does not sink below the height that counts as there");
		return assertions;
	}

	private static WalkabilityView ground(Map<GridPosition, WalkabilityView.Cell> cells) {
		return position -> cells.getOrDefault(position, WalkabilityView.Cell.CLEAR);
	}

	private static void check(boolean condition, String message) {
		assertions++;
		if (!condition) throw new AssertionError(message);
	}
}
