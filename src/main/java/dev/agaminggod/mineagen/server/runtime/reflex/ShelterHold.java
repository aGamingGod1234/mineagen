package dev.agaminggod.mineagen.server.runtime.reflex;

import dev.agaminggod.mineagen.protocol.ActionType;
import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.world.LoadedKinds;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;

/**
 * Keeps the body under a safety reflex against a model walk that would undo it, such as out of cover into fireballs or
 * back into lava. The model's plain walks wait while a safety firing runs and until the danger has been quiet for
 * {@link #QUIET_TICKS}; one hold never lasts past {@link #MAX_TICKS}, since by a spawner the danger never ends.
 */
final class ShelterHold {
	/** Quiet this long (no hit from a shooter, none after the body in sight) ends the danger. */
	static final int QUIET_TICKS = 60;
	/** The longest one hold keeps the body (20 s), so a hold by a spawner hands over instead of trapping the body. */
	static final int MAX_TICKS = 400;
	/** Blazes shoot from up to 48 blocks. */
	static final double SHOOTER_RANGE = 40.0D;
	/** The model's commands that only walk the body somewhere; anything else (a fight, escape, shelter build) is not held. */
	static final Set<ActionType> HELD_WALKS = Set.copyOf(EnumSet.of(ActionType.TRAVEL_TO, ActionType.NAVIGATE_TO, ActionType.MOVE_TO,
			ActionType.PICK_UP_ITEM));

	private long since = -1L;
	/** Set once a hold reached its cap; cleared when the danger ends, so the same fire does not hold the body again. */
	private boolean spent;

	/** One tick: whether the hold is on now. */
	boolean tick(boolean danger, boolean weak, long tick) {
		if (!danger) {
			since = -1L;
			spent = false;
			return false;
		}
		if (!weak || spent) return false;
		if (since < 0L) since = tick;
		if (tick - since >= MAX_TICKS) {
			spent = true;
			since = -1L;
			return false;
		}
		return true;
	}

	/** Shot at lately by a ranged mob, or a shooter after the body can see it. */
	static boolean danger(ServerPlayer player) {
		LivingEntity hitter = player.getLastHurtByMob();
		if (hitter instanceof Mob mob && hitter.isAlive() && ThreatPerception.isRanged(mob)
				&& player.tickCount - player.getLastHurtByMobTimestamp() <= QUIET_TICKS) return true;
		return shooterSees(player);
	}

	static boolean shooterSees(ServerPlayer player) {
		return hunted(player) && !shooters(player).isEmpty();
	}

	/** Whether any ranged mob in the level is after the body: one pass over the level a tick, instead of a search round every body. */
	private static boolean hunted(ServerPlayer player) {
		long tick = player.level().getGameTime();
		Hunted known = HUNTED.get(player.level());
		if (known == null || known.tick() != tick) {
			// Ids, so no departed body is kept; shooters checks the target itself.
			var bodies = new it.unimi.dsi.fastutil.ints.IntOpenHashSet();
			Iterable<net.minecraft.world.entity.Entity> mobs = LoadedKinds.all(player.level(), Mob.class);
			for (net.minecraft.world.entity.Entity entity : mobs == null ? player.level().getAllEntities() : mobs) {
				if (entity instanceof Mob mob && mob.getTarget() instanceof ServerPlayer target && ThreatPerception.isRanged(mob)) bodies.add(target.getId());
			}
			HUNTED.put(player.level(), known = new Hunted(tick, bodies));
		}
		return known.bodies().contains(player.getId());
	}

	private record Hunted(long tick, it.unimi.dsi.fastutil.ints.IntSet bodies) { }

	private static final java.util.Map<net.minecraft.server.level.ServerLevel, Hunted> HUNTED =
			WorldMemory.perWorld(new java.util.IdentityHashMap<>());

	/** The ranged hostiles within {@link #SHOOTER_RANGE} after the body with it in sight, nearest first. */
	static List<Mob> shooters(ServerPlayer player) {
		List<Mob> mobs = new ArrayList<>(player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(SHOOTER_RANGE),
				mob -> mob.isAlive() && ThreatPerception.isRanged(mob) && ThreatPerception.isHostileTo(mob, player)
						&& mob.getTarget() == player && player.distanceTo(mob) <= SHOOTER_RANGE && mob.hasLineOfSight(player)));
		mobs.sort(java.util.Comparator.comparingDouble(player::distanceTo));
		return mobs;
	}

	/** The hold's signal: a safety firing now, or one within the cap and the danger not yet quiet since it. */
	static boolean on(boolean safetyNow, long lastSafetyTick, long lastHazardTick, long tick) {
		if (safetyNow) return true;
		if (lastSafetyTick < 0L || tick - lastSafetyTick >= MAX_TICKS) return false;
		return tick - Math.max(lastSafetyTick, lastHazardTick) < QUIET_TICKS;
	}

	/** A safety firing: taking cover, leaving fire or lava, a retreat, or defend backing out, walling in or taking cover. */
	static boolean shelters(ReflexActions.Behaviour behaviour) {
		return behaviour instanceof ReflexActions.TakeCover || behaviour instanceof ReflexActions.LeaveFire
				|| behaviour instanceof ReflexActions.SprintAway || behaviour instanceof ReflexActions.Defend defend && defend.movingBody();
	}

	/** A run a model command waits for under reflex.holdRun: a safety firing, or defend whether it moves the body or hits back. */
	static boolean holdsRun(ReflexActions.Behaviour behaviour) {
		return shelters(behaviour) || behaviour instanceof ReflexActions.Defend;
	}

	static boolean heldWalk(ActionType type) {
		return type != null && HELD_WALKS.contains(type);
	}
}
