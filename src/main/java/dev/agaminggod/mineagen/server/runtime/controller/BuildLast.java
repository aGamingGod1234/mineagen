package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.Switches;
import java.util.Set;

/**
 * travel.buildLast: a walk our own search sends without leave to build ({@code buildLast} in the order) walks exactly as before.
 * Only when it would stop because there is no way on foot does it get that leave, once and for so many blocks, and goes on from there. The AI's own
 * build:false is never lifted: the search alone writes the field.
 */
final class BuildLast {
	/** A target farther up or down is a look-out or a dig of its own, not worth it for a walk (blocks). */
	static final double MAX_HEIGHT = 12.0D;
	/** Blocks a dug staircase counts as. */
	static final int STAIRCASE = 16;

	private static final Set<String> NO_WAY = Set.of("NO_ROUTE", "STALLED_IN_PLACE");

	private BuildLast() {
	}

	/** Off by default. */
	static boolean enabled() {
		return Boolean.TRUE.equals(Switches.get("travel.buildLast"));
	}

	/** {@code above}: how far the target is over the feet, NaN when the order names no height. {@code afloat}: a swimming body swims out first either way. */
	static boolean goesOn(String code, double above, boolean afloat, boolean recovering) {
		return NO_WAY.contains(code) && !(Math.abs(above) > MAX_HEIGHT) && !afloat && !recovering;
	}

	/** {@code most}: blocks the order lets the walk bridge, pillar and tunnel before it is on foot again for good. */
	static boolean spent(int blocks, int staircases, int most) {
		return blocks + staircases * STAIRCASE >= most;
	}
}
