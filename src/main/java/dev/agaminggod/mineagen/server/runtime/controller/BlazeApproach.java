package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.PathNode;
import dev.agaminggod.mineagen.client.navigation.TraversalType;

/**
 * A blaze that sees the player never comes nearer (BlazeAttackGoal), so a shielded body walks to a hit spot at most one
 * block up or down.
 */
final class BlazeApproach {
	/** Blocks up or down from the body's deck the approach route may stand. */
	static final int LEVEL_BAND = 1;

	private BlazeApproach() {
	}

	/** The route's level band: the spawner hold's defend keeps its cell's deck, every other blaze fight may step. */
	static int levelBand(boolean holdDeck) {
		return holdDeck ? 0 : LEVEL_BAND;
	}

	/** A planned one-block step up or down onto the next route cell. */
	static boolean levelChange(int feetY, PathNode waypoint) {
		if (waypoint == null) return false;
		int rise = waypoint.position().y() - feetY;
		return rise == 1 && waypoint.traversal() == TraversalType.JUMP_UP
				|| rise == -1 && waypoint.traversal() == TraversalType.DROP_DOWN;
	}

	/** On its own level only onto seen footing ahead; a one-block step only as the route planned it. */
	static boolean takesStep(int feetY, PathNode waypoint, boolean levelAhead) {
		if (waypoint == null) return false;
		if (waypoint.position().y() == feetY) return levelAhead;
		return levelChange(feetY, waypoint);
	}

	/** As above, and a step under way stays taken until landing: mid-jump the level check sees only air under the feet. */
	static boolean takesStep(int feetY, PathNode waypoint, boolean levelAhead, Integer stepTo, boolean onGround) {
		if (waypoint != null && stepTo != null && !onGround && waypoint.position().y() == stepTo) return true;
		return takesStep(feetY, waypoint, levelAhead);
	}

	/** The jump onto a one-block step the route climbs, taken with the shield up while the keys move the body. */
	static boolean stepJump(int feetY, PathNode waypoint, boolean moving, double horizontal, boolean onGround) {
		return moving && waypoint != null && waypoint.position().y() == feetY + 1 && waypoint.traversal() == TraversalType.JUMP_UP
				&& MeleeReach.jumpFor(TraversalType.JUMP_UP, horizontal, onGround);
	}

	/** A crouched body never leaves a lip: a planned step down is walked upright, then the crouch the call asked for resumes. */
	static boolean sneakFor(boolean sneak, boolean stepping) {
		return sneak && !stepping;
	}
}
