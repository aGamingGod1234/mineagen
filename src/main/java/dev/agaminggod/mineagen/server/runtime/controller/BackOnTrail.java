package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.WalkedRoute;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * travel.backOnTrail: what a walk back along its own footsteps does when it cannot walk to the next one. A player digs
 * down or up to it, then walks, bridges or tunnels the rest, and only then looks for another part of the trail. Before,
 * the first leg could only walk over seen ground, and a leg that paced took 60 s to end.
 */
final class BackOnTrail {
	/** The next way to the same footstep: a staircase to its height, or a trip that may build, tunnel and dig stairs. */
	enum Way { STAIRS, BUILD }

	/** Further ways one retrace takes in all, so a trail through changed ground cannot dig for ever. */
	static final int MAX_WAYS = 6;
	static final long WAY_MS = 90_000L;
	/** Height above or below the footstep from which a staircase comes before a trip. */
	static final double STAIRS_FROM = 2.0D;
	/** Ticks a leg may go without coming this much nearer to its footstep. */
	static final int PACE_TICKS = 500;
	/** A head turns right round in about a second. */
	static final int TURN_TICKS = 60;
	static final double NEARER = 0.5D;
	/** A body at the surface floats about this far under the footstep it is remembered at. */
	static final double AFLOAT = 0.5D;

	/** Leg stops that only mean this way to the footstep did not work; hits, mobs, health, food, breath and lava are not among them. */
	static final Set<String> NO_WAY = Set.of("NO_ROUTE", "STALLED_IN_PLACE", "PATH_BLOCKED", "NO_SEEN_ROUTE", "NO_STANDABLE_PATH", "REACHED_FRONTIER",
			"MISSED_LANDING", "NO_PROGRESS", "BUILD_FAILED");
	/** What ends a staircase or a trip here without ending the retrace: another remembered way may still lead home. */
	static final Set<String> WAY_GAVE_OUT = Set.of("OUT_OF_BLOCKS", "TUNNEL_FLOODED", "WATER_AHEAD", "CAVE_OPENING", "UNSEEN_BELOW", "NO_TOOL",
			"ORE_TOOL_REQUIRED", "TOOL_WORN", "UNBREAKABLE", "DIG_STUCK", "FALLING_BLOCKS", "NO_FLOOR", "INVENTORY_FULL",
			ServerDigController.OPEN_SKY_REACHED);
	static final Set<String> GOT_THERE = Set.of("ARRIVED", "DIG_GOAL_REACHED", "DIG_LIMIT_REACHED");
	/** The one other good end that is the order's own; any other, such as a staircase out under open sky, is not home yet. */
	static final String SEEN = "TARGET_SEEN";

	private final Map<WalkedRoute.Point, Integer> taken = new HashMap<>();
	private int ways;
	private WalkedRoute.Point watched;
	private double nearest;
	private int still;
	private int turned;

	static boolean enabled() { return dev.agaminggod.mineagen.server.Switches.get("travel.backOnTrail"); }

	/** The next way to a footstep a leg could not reach, {@code above} blocks over the body, or null when they are used up. */
	Way next(WalkedRoute.Point footstep, double above, String stop) {
		if (ways >= MAX_WAYS || !NO_WAY.contains(stop) && !WAY_GAVE_OUT.contains(stop)) return null;
		int before = taken.getOrDefault(footstep, 0);
		if (before == 0 && !NO_WAY.contains(stop) || before >= 2) return null;
		boolean stairs = before == 0 && Math.abs(above) >= STAIRS_FROM;
		taken.put(footstep, stairs ? 1 : 2);
		ways++;
		return stairs ? Way.STAIRS : Way.BUILD;
	}

	/** Whether another part of the trail may be tried after this stop. */
	boolean goesRound(String stop) { return NO_WAY.contains(stop) || WAY_GAVE_OUT.contains(stop); }

	/** A shaft down to the next footstep that got there is one leg of the walk, not its end. */
	static boolean shaftDone(String reason) { return reason.equals("DIG_GOAL_REACHED"); }

	/** Whether a body in the water is at a footstep of the surface above it: as near across as ever, at most one block under it. */
	static boolean sameWater(double across, double aboveFootstep, double arrival) {
		return across <= arrival && aboveFootstep <= 0.6D && aboveFootstep >= -1.1D;
	}

	/** One tick of a leg toward {@code footstep}; true once it has come no nearer for {@link #PACE_TICKS}. */
	boolean paces(WalkedRoute.Point footstep, double distance, boolean busy) {
		if (busy || !footstep.equals(watched) || distance <= nearest - NEARER) {
			watched = footstep;
			nearest = distance;
			still = 0;
			return false;
		}
		return ++still >= PACE_TICKS;
	}

	/** Whether a leg may still wait for the head to turn before it sets off; something else may keep turning it away. */
	boolean mayTurn() { return turned++ < TURN_TICKS; }

	/** A new leg begins: it gets the full time again. */
	void begins() {
		watched = null;
		turned = 0;
	}
}
