package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import java.util.Map;

/** A swimmer under low rock: when space is let go, and where it backs out from under a ledge. */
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

		// Eyes at y 60 under dirt at y 61, dirt on three sides, a water column east.
		WalkabilityView ledge = ground(Map.of(new GridPosition(0, 60, 0), WalkabilityView.Cell.WATER, new GridPosition(0, 61, 0), WalkabilityView.Cell.SAFE_SUPPORT,
				new GridPosition(-1, 60, 0), WalkabilityView.Cell.SAFE_SUPPORT, new GridPosition(0, 60, 1), WalkabilityView.Cell.SAFE_SUPPORT, new GridPosition(0, 60, -1), WalkabilityView.Cell.SAFE_SUPPORT,
				new GridPosition(1, 60, 0), WalkabilityView.Cell.WATER, new GridPosition(1, 61, 0), WalkabilityView.Cell.WATER));
		check(new GridPosition(1, 60, 0).equals(LowRoofSwim.besideLedge(ledge, 0.3D, 60.8D, 0.3D)), "out from under a ledge by the open side");
		check(LowRoofSwim.besideLedge(ledge, 1.5D, 60.8D, 0.5D) == null, "nothing overhead: no backing out");
		WalkabilityView shut = ground(Map.of(new GridPosition(0, 61, 0), WalkabilityView.Cell.SAFE_SUPPORT, new GridPosition(1, 60, 0), WalkabilityView.Cell.WATER,
				new GridPosition(1, 61, 0), WalkabilityView.Cell.SAFE_SUPPORT));
		check(LowRoofSwim.besideLedge(shut, 0.3D, 60.8D, 0.3D) == null, "roofed on every side: left to the other moves");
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
