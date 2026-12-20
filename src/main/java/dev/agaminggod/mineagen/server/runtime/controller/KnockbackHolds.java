package dev.agaminggod.mineagen.server.runtime.controller;

/** Bounds knockback-margin holds per approach and per action, so a mob hovering at the edge cannot chain holds into a stall. */
public final class KnockbackHolds {
	/** Longest hold for one approach: a mob within knockback range, until none is. */
	static final int APPROACH_TICKS = 40;
	/** Longest total hold for one action: half of travel's 10 s stall window. */
	static final int WALK_TICKS = 100;
	private int approachTicks;
	private int walkTicks;
	private int holds;
	private CombatPlanning.Refusal lastRefusal;

	boolean mayHold() {
		return approachTicks < APPROACH_TICKS && walkTicks < WALK_TICKS;
	}

	/** One tick; returns whether the walk holds. {@code refused}: the margin refuses the next step. */
	boolean observe(boolean mobNear, boolean refused) {
		if (!mobNear) {
			approachTicks = 0;
			return false;
		}
		if (!refused || !mayHold()) return false;
		if (approachTicks == 0) holds++;
		approachTicks++;
		walkTicks++;
		return true;
	}

	/** As {@link #observe(boolean, boolean)}, keeping the refused cell for the result text. */
	boolean observe(boolean mobNear, CombatPlanning.Refusal refusal) {
		if (!observe(mobNear, refusal != null)) return false;
		lastRefusal = refusal;
		return true;
	}

	/** A tick braking in the air after a hit counts toward the total, so airborne time cannot stretch the bound. */
	void heldAirborne() {
		walkTicks++;
	}

	int holds() {
		return holds;
	}

	int heldTicks() {
		return walkTicks;
	}

	long heldMs() {
		return walkTicks * 50L;
	}

	/** The cell the last hold was short of, or null before any hold. */
	CombatPlanning.Refusal lastRefusal() {
		return lastRefusal;
	}
}
