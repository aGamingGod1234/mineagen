package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.core.Direction;

/**
 * The spawner hold's decisions for fight_until blaze, server-free so each hand-back rule is pinned by a test
 * ({@code SpawnerHoldVerification}). The controller ({@link ServerSpawnerHoldController}) only senses and acts.
 *
 * <p>Why a roofed cell with a two-high doorway: a 2.4-tall wither skeleton cannot enter a doorway with a block over it,
 * while a 1.8-tall blaze can; on open decks wither skeletons are a common death.
 */
public final class SpawnerHold {
	/** On by default; -Dmineagen.fight.spawnerHold=false turns it off. */
	public static final boolean ENABLED = dev.agaminggod.mineagen.server.Switches.get("fight.spawnerHold");
	/**
	 * On by default (-Dmineagen.fight.spawnerHoldOpen=false fights from the cell): fight the model's own fight (pursue,
	 * its drops) while healthy and go back into the cell to wall in and heal below TURTLE_HEALTH.
	 */
	public static final boolean OPEN_FIGHT = dev.agaminggod.mineagen.server.Switches.get("fight.spawnerHoldOpen");
	public static final boolean KILL_BOX = dev.agaminggod.mineagen.server.Switches.get("fight.spawnerKillBox");
	static final int BOX_MIN = 3, BOX_MAX = 10, BOX_BELOW = 1, BOX_ABOVE = 3;
	static final float BOX_RETREAT_HEALTH = 14.0F, BOX_BURN_RETREAT_HEALTH = 15.5F;
	static final int MAX_APPROACH_TRIES = 3;
	static final long FLOOR_ROD_SETTLE_TICKS = 60L;
	static final long BOX_SKIPPED_ROD_TICKS = 200L;
	/** A seen fortress spawner within this many blocks of the body starts a hold. */
	public static final double SCAN = 24.0D;
	/** The cell stands this far (horizontal) from the spawner: a vanilla spawner runs only with a player within 16. */
	static final double SITE_MIN = 6.0D, SITE_MAX = 12.0D, SITE_IDEAL = 8.0D;
	/** Feet from this far below the spawner's block to this far above it (blazes spawn at the spawner's height +-1). */
	static final int SITE_BELOW = 3, SITE_ABOVE = 1;
	static final int MAX_SITES = 3;
	/** Rods within this range of the cell are walked to, under {@link #mayCollect}. */
	static final double COLLECT_RANGE = 16.0D;
	static final float COLLECT_HEALTH = 12.0F;
	static final double WITHER_CLEAR = 10.0D;
	static final double BLAZE_CLEAR = 10.0D;
	/** 3.5 minutes: a rod despawns at 5 (6000 ticks). */
	static final long LATE_ROD_TICKS = 4_200L;
	static final float LATE_ROD_HEALTH = 16.0F;
	/** Health regrows only at hunger 18+; below 14 health a bite is worth the shield going down. */
	static final int EAT_HUNGER = 18;
	static final float EAT_HEALTH = 14.0F;
	/** Eating waits only for a blaze in melee reach: at 6-12 blocks from a live spawner one is nearly always within 6. */
	static final double EAT_BLAZE_CLEAR = 3.0D;
	/**
	 * Below TURTLE_HEALTH in the cell the body stops shooting, raises the shield toward the nearest blaze (or out of the
	 * doorway) and eats, until TURTLE_DONE or TURTLE_MS: fireballs landing while the bow is drawn are what drain the cell.
	 */
	static final float TURTLE_HEALTH = 12.0F, TURTLE_DONE = 18.0F;
	static final long TURTLE_MS = 45_000L;
	/** No blaze seen for this long with the body in the cell: the spawner is not making more (light, range, or broken). */
	static final long QUIET_MS = 90_000L;
	/** Wither skeleton hits taken inside the finished cell within this window that mean the cell does not hold. */
	static final int BREACH_HITS = 2;
	static final long BREACH_WINDOW_TICKS = 200L;
	/** Outside the cell, a mob targeting the body this close is fought (sword and shield) for up to DEFEND_MS. */
	static final double DEFEND_RANGE = 3.5D;

	/** Blazes are not defended against outside the cell: they hover out of sword reach and the cell is where they are fought. */
	public static boolean defendAgainst(boolean blaze) {
		return !blaze;
	}
	static final long DEFEND_MS = 20_000L;
	/**
	 * Open fight: a blaze targeting the body within this distance (feet to feet) with a clear line can hit it in melee
	 * (vanilla's blaze hits under 2 blocks). No wall-in starts then: the body would stop swinging while it keeps hitting,
	 * so the open fight swings at it instead.
	 */
	static final double MELEE_BLAZE = 2.5D;

	private SpawnerHold() {
	}

	/** Whether fight_until starts a spawner hold instead of the open-ground fight. roof:false keeps the open fight. */
	public static boolean applies(boolean nether, boolean blaze, Boolean roofArgument, boolean spawnerNear) {
		return nether && blaze && spawnerNear && !Boolean.FALSE.equals(roofArgument);
	}

	/** True when a mob of this height cannot pass a gap of that many blocks (a block over a two-high doorway). */
	public static boolean keptOut(float mobHeight, int gapBlocks) {
		return mobHeight > gapBlocks;
	}

	/** A candidate cell's place: horizontal distance from the spawner and feet height relative to the spawner block. */
	static boolean siteInRange(double horizontal, int feetDy) {
		return horizontal >= SITE_MIN && horizontal <= SITE_MAX && feetDy >= -SITE_BELOW && feetDy <= SITE_ABOVE;
	}

	static boolean boxInRange(double horizontal, int feetDy) {
		// On the five-wide platform a corner's centre is sqrt(8) away; stay on or one step below the deck (not down in a -3 hallway),
		// or up to three blocks above on an overlooking fortress walkway when the deck itself is not reachable.
		return horizontal >= Math.sqrt(8.0D) && horizontal <= BOX_MAX && feetDy >= -BOX_BELOW && feetDy <= BOX_ABOVE;
	}

	/** An elevated overlooking walkway above the deck level, used only when no deck-level kill-box site is reachable. */
	static boolean boxElevated(int feetDy) {
		return feetDy > SITE_ABOVE;
	}

	static boolean needsBoxRecovery(float health, boolean burning, boolean canReplaceShield) {
		return health < BOX_RETREAT_HEALTH || burning && health < BOX_BURN_RETREAT_HEALTH || canReplaceShield;
	}

	/** Do not walk out to peek into an imminent volley, or while unshielded with any blaze already charging in sight. */
	static boolean boxPeekAllowed(boolean shotInbound, boolean chargeClosing, boolean hasShield, boolean anyCharged) {
		return !shotInbound && !chargeClosing && (hasShield || !anyCharged);
	}

	/**
	 * Floor/stair rod pickup in kill-box mode: leave flat close rods to SpawnerKillBox until LATE_ROD_TICKS,
	 * but let KillDropCollector fetch settled off-level or farther rods in a lull when healthy (shielded, or clear of blazes).
	 */
	static boolean boxFloorCollectAllowed(boolean hasShield, boolean outOfBoxPickup, long ageTicks, int oldestCharge, float health, double blazeNear) {
		if (oldestCharge >= 0) return false;
		if (ageTicks >= LATE_ROD_TICKS) return true;
		if (!hasShield) return blazeNear > BLAZE_CLEAR && ageTicks >= FLOOR_ROD_SETTLE_TICKS && health >= BOLD_HEALTH;
		long wait = outOfBoxPickup ? FLOOR_ROD_SETTLE_TICKS : BOX_SKIPPED_ROD_TICKS;
		return ageTicks >= wait && health >= BOLD_HEALTH;
	}

	/** Ledge rod pickup in kill-box mode: shielded in a lull, clear of blazes when unshielded, or near despawn. */
	static boolean boxLedgeCollectAllowed(boolean hasShield, long ageTicks, int oldestCharge, int blazesNearRod) {
		if (oldestCharge >= 0) return false;
		return hasShield || blazesNearRod == 0 || ageTicks >= LATE_ROD_TICKS;
	}

	/** Whether to walk closer or onto the spawner level before giving up on finding a kill-box site with line of sight. */
	static boolean canApproachSpawner(int sitesFailed, int approachTries, double distanceToSpawner, int dy, boolean closerDeckAvailable) {
		return sitesFailed == 0 && approachTries < MAX_APPROACH_TRIES
				&& (closerDeckAvailable || distanceToSpawner > 4.5D || Math.abs(dy) > 1);
	}

	/** Lower is better: near the ideal distance, near the body, few blocks to place (a standing shelter is reused). */
	static double siteScore(double horizontal, double fromBody, int blocksToPlace) {
		return Math.abs(horizontal - SITE_IDEAL) + 0.15D * fromBody + 0.5D * blocksToPlace;
	}

	/**
	 * The doorway of a cell walled up right beside the spawner: facing the spawner would make the spawner block itself the
	 * doorway, which no pickaxe opens and seals the body in, so the doorway turns to the side along the other axis.
	 */
	static Direction doorway(int cellX, int cellZ, int spawnerX, int spawnerZ, boolean inDoorway,
			java.util.function.Predicate<Direction> wayOut) {
		int dx = spawnerX - cellX, dz = spawnerZ - cellZ;
		Direction toward = facing(dx, dz);
		if (!inDoorway || Math.abs(dx) + Math.abs(dz) != 1) return toward;
		// The two sides along the other axis, then the side away from the spawner: the first with a seen way out past it.
		Direction[] sides = toward.getAxis() == Direction.Axis.X
				? new Direction[] {Direction.SOUTH, Direction.NORTH, toward.getOpposite()}
				: new Direction[] {Direction.EAST, Direction.WEST, toward.getOpposite()};
		for (Direction side : sides) if (wayOut.test(side)) return side;
		return sides[0];
	}

	/** The spawner sits in the feet or head block of a cell's doorway on that side (cell at its level or a block below). */
	static boolean spawnerInDoorway(int cellY, int spawnerY) {
		return spawnerY == cellY || spawnerY == cellY + 1;
	}

	/** The doorway faces the spawner along the larger horizontal axis. */
	static Direction facing(double dx, double dz) {
		if (Math.abs(dx) >= Math.abs(dz)) return dx >= 0.0D ? Direction.EAST : Direction.WEST;
		return dz >= 0.0D ? Direction.SOUTH : Direction.NORTH;
	}

	/**
	 * A walk out to a rod: health enough, no wither skeleton near the body or the rod, and no blaze within
	 * {@link #BLAZE_CLEAR} (a live spawner sends waves with lulls). A rod near its 5-minute despawn is fetched at
	 * {@link #LATE_ROD_HEALTH}+ even with blazes about. Distances are infinite when none is seen.
	 */
	static boolean mayCollect(float health, double witherToBody, double witherToRod, double blazeNear, long rodAgeTicks) {
		if (witherToBody <= WITHER_CLEAR || witherToRod <= WITHER_CLEAR) return false;
		if (rodAgeTicks >= LATE_ROD_TICKS) return health >= LATE_ROD_HEALTH;
		return health >= COLLECT_HEALTH && blazeNear > BLAZE_CLEAR;
	}

	/** A ledge rod trip (the platform round the spawner) may go with this many blazes within LEDGE_BLAZE_RANGE of the rod. */
	static final int LEDGE_BLAZES = 1;
	static final double LEDGE_BLAZE_RANGE = 8.0D;
	static final float LEDGE_HEALTH = 16.0F;

	/**
	 * A trip to rods on the spawner's platform: no wither skeleton near, LEDGE_HEALTH, and at most LEDGE_BLAZES near the
	 * rod (a live spawner always has one within 10, which the floor-trip rule never allows). One trip sweeps every rod.
	 */
	static boolean mayFetchLedge(float health, double witherToBody, double witherToRod, int blazesNearRod) {
		if (witherToBody <= WITHER_CLEAR || witherToRod <= WITHER_CLEAR) return false;
		return health >= LEDGE_HEALTH && blazesNearRod <= LEDGE_BLAZES;
	}

	/** A rod this close to the cell is a step out, not a trip. */
	static final double STEP_OUT = 5.0D;

	/**
	 * A step out of the cell for a rod lying by it: health above the trip turn-back, no wither skeleton near, and at most
	 * LEDGE_BLAZES blazes near the rod (at a busy spawner a blaze is always within 10 blocks).
	 */
	static boolean mayStepOut(float health, double witherToBody, double witherToRod, double fromCell, int blazesNearRod) {
		if (witherToBody <= WITHER_CLEAR || witherToRod <= WITHER_CLEAR) return false;
		return fromCell <= STEP_OUT && health >= COLLECT_HEALTH && blazesNearRod <= LEDGE_BLAZES;
	}

	/** A bold trip: this healthy, no blaze this near the rod, and the rod no farther from the cell. */
	static final float BOLD_HEALTH = 16.0F;
	static final double BOLD_BLAZE_CLEAR = 4.0D, BOLD_RANGE = 12.0D;

	/**
	 * A trip for a rod at a busy spawner: BOLD_HEALTH, no wither skeleton near, no blaze within BOLD_BLAZE_CLEAR of the
	 * rod, the rod within BOLD_RANGE of the cell. It turns back below TURTLE_HEALTH to heal walled in.
	 */
	static boolean mayFetchBold(float health, double witherToBody, double witherToRod, double blazeToRod, double fromCell) {
		if (witherToBody <= WITHER_CLEAR || witherToRod <= WITHER_CLEAR) return false;
		return health >= BOLD_HEALTH && blazeToRod > BOLD_BLAZE_CLEAR && fromCell <= BOLD_RANGE;
	}

	/** Eat inside the cell: hungry enough to stop regrowing, or hurt with room to eat, and a bite that ends before a volley. */
	static boolean shouldEat(int hunger, float health, boolean biteSafe, boolean blazeInReach, boolean hasFood) {
		if (!hasFood || !biteSafe || blazeInReach) return false;
		return hunger < EAT_HUNGER || health < EAT_HEALTH && hunger < 20;
	}

	/**
	 * Vanilla BlazeAttackGoal: a blaze glows charged for 60 ticks before its three fireballs. A bite takes 32 ticks (bread)
	 * and a shield blocks only after it has been up for 5 ticks; SHIELD_READY_TICKS leaves twice that.
	 */
	static final int CHARGE_TICKS = 60, BITE_TICKS = 32, SHIELD_READY_TICKS = 10;

	/**
	 * Whether a bite started now ends with the shield back up before any volley lands: no blockable shot inbound, and no
	 * blaze with a line to the body charged longer than the bite leaves room for. oldestCharge is the longest such charge
	 * in ticks, or -1 when none.
	 */
	static boolean biteSafe(int oldestCharge, boolean shotInbound) {
		return !shotInbound && (oldestCharge < 0 || oldestCharge + BITE_TICKS < CHARGE_TICKS - SHIELD_READY_TICKS);
	}

	/** A bite under way stops for a shot inbound or a volley due before the shield would be ready. */
	static boolean stopBite(int oldestCharge, boolean shotInbound) {
		return shotInbound || oldestCharge >= CHARGE_TICKS - SHIELD_READY_TICKS;
	}

	/** In the shield heal the shield stays up; it comes down only for a bite that is safe (any hunger below full). */
	static boolean healBite(int hunger, boolean biteSafe, boolean hasFood) {
		return hasFood && hunger < 20 && biteSafe;
	}

	/**
	 * Whether the body takes cover behind its shield now, or (when turtling since sinceMs) keeps doing so. Below
	 * TURTLE_HEALTH it never stops for time: the cell is where it heals, with no hand-back at the health floor.
	 */
	static boolean turtle(boolean inCell, float health, long sinceMs, long elapsedMs) {
		return turtle(inCell, health, false, sinceMs, elapsedMs);
	}

	/** As {@link #turtle(boolean, float, long, long)}; coverWanted starts the heal above TURTLE_HEALTH (the margin ran out: {@link #backToCell(float, double, float, int)}). */
	static boolean turtle(boolean inCell, float health, boolean coverWanted, long sinceMs, long elapsedMs) {
		if (!inCell) return false;
		if (sinceMs < 0L) return health < TURTLE_HEALTH || coverWanted && health < TURTLE_DONE;
		return health < TURTLE_HEALTH || health < TURTLE_DONE && elapsedMs - sinceMs < TURTLE_MS;
	}

	/** Walled in, the body heals to TURTLE_DONE before it opens the doorway again, for at most SEALED_MS. */
	static final long SEALED_MS = 120_000L;

	static boolean sealedHeal(float health, long sinceMs, long elapsedMs) {
		return sinceMs >= 0L && health < TURTLE_DONE && elapsedMs - sinceMs < SEALED_MS;
	}

	/** A rod trip (or any step out of the cell) turns back to the cell below this health: the cell is where it heals. */
	static boolean backToCell(float health) {
		return health < TURTLE_HEALTH;
	}

	/** Walking pace back to the cell (blocks a second, a walk, not a sprint), and the seconds to wall the doorway up once there. */
	static final double WALK_BACK_SPEED = 4.0D, COVER_SECONDS = 2.0D;
	/** Hits (not burning) taken over this many ticks set the rate the walk back is expected to cost. */
	static final long HIT_RATE_TICKS = 100L;

	/**
	 * The health the body is expected to have once it stands walled in its cell: health now, less the recent hit rate
	 * over the walk back and the wall-in, less the burning still to come (1 health a second). Blazes hit in volleys and
	 * set the body alight, so health alone turns back too late.
	 */
	static float healthAtCover(float health, double toCell, float hitLossRecent, int fireTicksLeft) {
		double seconds = toCell / WALK_BACK_SPEED + COVER_SECONDS;
		double hitsPerSecond = hitLossRecent / (HIT_RATE_TICKS / 20.0D);
		return (float) (health - hitsPerSecond * seconds - Math.max(0, fireTicksLeft) / 20.0D);
	}

	/**
	 * Go back for the cell (or, in it, start the heal) while the margin holds: as a player does, sooner the farther the cell
	 * and the faster the hits come, so the body arrives with about {@link #TURTLE_HEALTH} rather than leaving at it.
	 */
	static boolean backToCell(float health, double toCell, float hitLossRecent, int fireTicksLeft) {
		return health < TURTLE_HEALTH || healthAtCover(health, toCell, hitLossRecent, fireTicksLeft) < TURTLE_HEALTH;
	}

	/** Two wither skeleton hits inside the cell within the window: the doorway does not keep them out here. */
	static boolean breached(long[] witherHitTicks, long now) {
		int recent = 0;
		for (long tick : witherHitTicks) if (tick != Long.MIN_VALUE && now - tick <= BREACH_WINDOW_TICKS) recent++;
		return recent >= BREACH_HITS;
	}

	/** What the hold senses each tick, for {@link #handBack}. */
	record Sense(int held, int untilCount, float health, float fleeAtHealth, int hunger, boolean hasFood, long elapsedMs,
			long timeoutMs, boolean spawnerGone, long quietMs, boolean inCell, int sitesFailed, boolean noSiteLeft, boolean breached) {
	}

	/**
	 * The hand-back code, or null to hold on: success first, then safety, then the spawner, then time. The health floor
	 * hands back only before the cell stands; in it the body heals behind its shield, since after a hand-back the
	 * back-off reflexes would walk it out.
	 */
	static String handBack(Sense s) {
		if (s.held() >= s.untilCount()) return "UNTIL_COUNT_REACHED";
		if (!s.inCell() && s.health() <= s.fleeAtHealth()) return "LOW_HEALTH_BAILOUT";
		if (s.breached()) return "HOLD_BREACHED";
		if (!s.hasFood() && s.hunger() < EAT_HUNGER && s.health() < EAT_HEALTH) return "OUT_OF_FOOD";
		if (s.spawnerGone()) return "SPAWNER_GONE";
		if (s.noSiteLeft() || s.sitesFailed() >= MAX_SITES) return "SPAWNER_UNREACHABLE";
		if (s.elapsedMs() >= s.timeoutMs()) return "FIGHT_UNTIL_TIMED_OUT";
		if (s.inCell() && s.quietMs() >= QUIET_MS) return "SPAWNER_QUIET";
		return null;
	}

	/**
	 * An engine hand-back inside the cell: its danger stops pass on as the hold's stop; no-target, out-of-reach, failure
	 * and low-health stops return null to restart the engine in the cell (the hold heals there).
	 */
	static String engineEnd(String code) {
		return ENGINE_STOPS.contains(code) ? code : null;
	}

	/** The engine's own stops the hold passes on unchanged (each is produced and catalogued at the engine). */
	private static final java.util.Set<String> ENGINE_STOPS = java.util.Set.of("UNTIL_COUNT_REACHED", "AGENT_DEAD", "IN_LAVA",
			"FIGHT_UNTIL_TIMED_OUT");
}
