package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.PathNode;
import dev.agaminggod.mineagen.client.navigation.TraversalType;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;

/**
 * A swimmer in a walk lets go of space to pass under a low roof. Without it space held the head against the rock until
 * the trip counted as standing still.
 */
final class LowRoofSwim {
	/**
	 * Two open cells are 2.0 high and a body 1.8, so feet up to 0.2 over the cell's floor leave the head room. A swim
	 * waypoint counts as reached at that height ({@code SWIM_REACH}), and one judged as a floor from 0.15 up.
	 */
	static final double UNDER_ROOF = 0.17D;
	/** On the bed itself: a step up out of a lower bed keeps its hop. */
	private static final double ON_BED = 0.1D;

	private LowRoofSwim() {
	}

	/** Per call; off unless -Dmineagen.travel.lowRoofSwim=true. */
	static boolean enabled() {
		return Boolean.TRUE.equals(dev.agaminggod.mineagen.server.Switches.get("travel.lowRoofSwim"));
	}

	/**
	 * Whether a swimmer lets go of space: the next cell of the way fits a body only with its feet near the cell's floor, and
	 * space keeps them higher. Below that height space is held again, so the body never sinks away under the roof; standing
	 * on the bed there it wades, without a hop. Not over a gap, and not while the head is under where there is air to have
	 * ({@code airOver}): lying flat out of a dive only space lifts it.
	 */
	static boolean sinksUnder(WalkabilityView world, PathNode waypoint, double feetY, boolean inWater, boolean onGround, boolean airOver) {
		GridPosition next = waypoint.position();
		return inWater && !airOver && waypoint.traversal() != TraversalType.JUMP_GAP && feetY > next.y() + (onGround ? -ON_BED : UNDER_ROOF) && feetY < next.y() + 1.5D
				&& solid(world.cellAt(next.x(), next.y() + 2, next.z()));
	}

	private static boolean solid(WalkabilityView.Cell cell) {
		return cell == WalkabilityView.Cell.SAFE_SUPPORT || cell == WalkabilityView.Cell.BLOCKED;
	}
}
