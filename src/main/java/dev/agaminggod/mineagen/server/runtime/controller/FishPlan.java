package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.Set;

/** Fishing's pure choices: how to throw the bobber onto a cell of water, when a fish has it, and what counts as a fish. */
public final class FishPlan {
	/** Water nearer than this is under the rod; farther out a throw falls short of it. */
	static final double NEAREST = 2.5D, FARTHEST = 7.5D;
	static final Set<String> FISH = Set.of("minecraft:cod", "minecraft:salmon", "minecraft:tropical_fish", "minecraft:pufferfish");
	/** A bobber at rest moves by hundredths; a fish pulls it down by more than a fifth of a block in one tick. */
	private static final double PULLED = -0.18D;
	private static final double GRAVITY = 0.03D, DRAG = 0.92D, FROM_BODY = 0.3D, HIT = 0.6D;
	private static final int FLIGHT_TICKS = 100;

	private FishPlan() {
	}

	/**
	 * The pitch (down is positive) that drops the bobber on water {@code ahead} blocks away and {@code down} blocks under the
	 * eye, the flattest flight first; NaN when no throw comes within half a block of it.
	 */
	public static float pitch(double ahead, double down) {
		float best = Float.NaN;
		double off = HIT;
		for (int pitch = 80; pitch >= -45; pitch--) {
			double miss = Math.abs(lands(pitch, down) - ahead);
			// Written so that a throw that never comes down is no hit.
			if (miss < off) {
				off = miss;
				best = pitch;
			}
		}
		return best;
	}

	/** How far ahead of the eye a bobber thrown at this pitch crosses the water's height; NaN when it does not in its flight. */
	static double lands(double pitch, double down) {
		double angle = Math.toRadians(pitch), speed = 0.6D * Math.cos(angle) + 0.5D;
		double out = speed, up = -Math.max(-5.0D, Math.min(5.0D, Math.tan(angle))) * speed, x = FROM_BODY, y = 0.0D;
		for (int tick = 0; tick < FLIGHT_TICKS; tick++) {
			up -= GRAVITY;
			if (y + up <= -down && up < 0.0D) return x + out * ((-down - y) / up);
			x += out;
			y += up;
			out *= DRAG;
			up *= DRAG;
		}
		return Double.NaN;
	}

	/** Whether a bobber that has floated for this many ticks was just pulled under. */
	public static boolean bites(int floated, double upward) {
		return floated >= 5 && upward <= PULLED;
	}

	/** Night as a player tells it, from sundown, before monsters come out, to first light. */
	public static boolean night(long clock) {
		long time = Math.floorMod(clock, 24_000L);
		return time >= 12_600L && time < 23_400L;
	}

	/** The item to count for what was asked: null for any fish, empty when it is no fish. */
	public static String wanted(String what) {
		if (what == null) return null;
		for (String name : AnimalPlan.names(what)) {
			if (name.equals("minecraft:fish")) return null;
			if (FISH.contains(name)) return name;
		}
		return "";
	}
}
