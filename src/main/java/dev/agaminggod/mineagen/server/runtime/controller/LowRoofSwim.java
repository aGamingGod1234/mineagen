package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import net.minecraft.util.Mth;

/**
 * Two moves of a swimmer the walk did not know: letting go of space to pass under a low roof, and backing out from under
 * a ledge before making for the bank. Without them space or the straight line to the bank held the body against rock
 * until the trip counted as standing still.
 */
final class LowRoofSwim {
	/** Two open cells are 2.0 high and a body 1.8: feet this far over the cell's floor still leave the head room. */
	static final double UNDER_ROOF = 0.1D;
	/** Backing out from under one ledge takes a second or two; longer and it is not the way out. */
	static final int MAX_BACK_OUT_TICKS = 60;
	private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

	private LowRoofSwim() {
	}

	/** Per call; off unless -Dmineagen.travel.lowRoofSwim=true. */
	static boolean enabled() {
		return Boolean.TRUE.equals(dev.agaminggod.mineagen.server.Switches.get("travel.lowRoofSwim"));
	}

	/**
	 * Whether a swimmer lets go of space: the next cell of the way fits a body only with its feet near the cell's floor, and
	 * space keeps them higher. Below that height space is held again, so the body never sinks away under the roof; standing
	 * on the bed there it wades, without a hop.
	 */
	static boolean sinksUnder(WalkabilityView world, GridPosition next, double feetY, boolean inWater, boolean onGround) {
		return inWater && feetY > next.y() + (onGround ? -UNDER_ROOF : UNDER_ROOF) && feetY < next.y() + 1.5D
				&& solid(world.cellAt(next.x(), next.y() + 2, next.z()));
	}

	/**
	 * The open water beside a body whose head is under a ledge, where it can rise: water at the eyes and water or air above.
	 * Null when nothing is overhead or no side is open.
	 */
	static GridPosition besideLedge(WalkabilityView world, double x, double eyeY, double z) {
		int cx = Mth.floor(x), cy = Mth.floor(eyeY), cz = Mth.floor(z);
		if (!solid(world.cellAt(cx, cy + 1, cz))) return null;
		GridPosition best = null;
		double nearest = Double.POSITIVE_INFINITY;
		for (int[] side : SIDES) {
			int nx = cx + side[0], nz = cz + side[1];
			WalkabilityView.Cell above = world.cellAt(nx, cy + 1, nz);
			if (world.cellAt(nx, cy, nz) != WalkabilityView.Cell.WATER || above != WalkabilityView.Cell.WATER && above != WalkabilityView.Cell.CLEAR) continue;
			double off = Math.hypot(nx + 0.5D - x, nz + 0.5D - z);
			if (off < nearest) { nearest = off; best = new GridPosition(nx, cy, nz); }
		}
		return best;
	}

	private static boolean solid(WalkabilityView.Cell cell) {
		return cell == WalkabilityView.Cell.SAFE_SUPPORT || cell == WalkabilityView.Cell.BLOCKED;
	}
}
