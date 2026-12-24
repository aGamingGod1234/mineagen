package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.PathNode;
import dev.agaminggod.mineagen.client.navigation.TraversalType;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import java.util.Map;

/** A swimmer under low rock: when space is let go. */
public final class LowRoofSwimVerification {
	private static final GridPosition NEXT = new GridPosition(0, 62, -1);
	private static int assertions;

	private LowRoofSwimVerification() {
	}

	public static int verify() {
		assertions = 0;
		// Water one deep at y 62 with rock at y 64 over the next cell; feet float at 62.5.
		GridPosition next = NEXT;
		WalkabilityView roof = ground(Map.of(next, WalkabilityView.Cell.WATER, new GridPosition(0, 64, -1), WalkabilityView.Cell.SAFE_SUPPORT));
		WalkabilityView open = ground(Map.of(next, WalkabilityView.Cell.WATER));
		check(sinks(roof, TraversalType.SWIM, false, 62.5D, true, false), "space is let go to pass under a low roof");
		check(!sinks(roof, TraversalType.SWIM, false, 62.05D, true, false), "and held again once the head fits, so the body never sinks away");
		check(sinks(roof, TraversalType.SWIM, false, 62.0D, true, true), "standing on the bed it wades without a hop");
		check(!sinks(roof, TraversalType.SWIM, false, 61.0D, true, true), "a step up out of a lower bed keeps its hop");
		check(!sinks(open, TraversalType.SWIM, false, 62.5D, true, false), "under open air a swimmer floats as before");
		check(!sinks(roof, TraversalType.SWIM, false, 62.5D, false, false), "and a walker on land is left alone");
		check(!sinks(roof, TraversalType.SWIM, false, 64.0D, true, false), "a dive to a way far below is not this move");
		check(!sinks(roof, TraversalType.SWIM, true, 62.5D, true, false), "lying flat with the head under it holds space up to the air");
		check(!sinks(roof, TraversalType.JUMP_GAP, false, 62.0D, true, true), "a jump over a gap is still jumped");
		double swimTarget = new ServerNavigationController(new net.minecraft.world.phys.Vec3(0.5D, 62.0D, -20.5D), 1.0D, false, 0L, 60_000L, true)
				.targetFor(new PathNode(NEXT, TraversalType.SWIM), false).y;
		check(Math.abs(NEXT.y() + LowRoofSwim.UNDER_ROOF - swimTarget) <= ServerNavigationController.SWIM_REACH && LowRoofSwim.UNDER_ROOF <= 0.2D, "afloat under the roof it fits and has arrived");
		check(!sinks(roof, TraversalType.SWIM, false, 62.16D, true, false), "it does not sink below the height that counts as there");
		return assertions;
	}

	private static boolean sinks(WalkabilityView world, TraversalType traversal, boolean airOver, double feetY, boolean inWater, boolean onGround) {
		return LowRoofSwim.sinksUnder(world, new PathNode(NEXT, traversal), feetY, inWater, onGround, airOver);
	}

	private static WalkabilityView ground(Map<GridPosition, WalkabilityView.Cell> cells) {
		return position -> cells.getOrDefault(position, WalkabilityView.Cell.CLEAR);
	}

	private static void check(boolean condition, String message) {
		assertions++;
		if (!condition) throw new AssertionError(message);
	}
}
