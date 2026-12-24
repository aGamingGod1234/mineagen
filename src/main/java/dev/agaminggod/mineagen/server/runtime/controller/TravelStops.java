package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import java.util.Set;
import net.minecraft.world.entity.Mob;

/**
 * Which hostiles and which damage end a travel_to trip and hand it back to the model. Like a player, the trip passes a mob
 * not after it and shrugs off a bush, cactus or short-drop knock, but stops for anything up close, a targeting mob closing
 * in, a targeting ranged mob, and every hit from a mob, burning or drowning.
 */
public final class TravelStops {
	private TravelStops() {
	}

	public static final double CLOSE = ThreatPerception.TRAVEL_STOP_CLOSE;
	/** How much nearer a targeting mob must get between two samples (a quarter second apart) to count as closing in. */
	public static final double CLOSING_STEP = 0.25D;
	/** Most environmental damage one hit may do and still be shrugged off. */
	public static final float MINOR_HIT = 2.0F;
	/** Most environmental damage shrugged off over one trip. */
	public static final float MINOR_TOTAL = 4.0F;
	static final Set<String> MINOR_SOURCES = Set.of("sweetBerryBush", "cactus", "fall");
	/** Mobs that hurt from range: once targeting, they are a reason to stop wherever they are. */
	static final Set<String> RANGED = Set.of("minecraft:skeleton", "minecraft:stray", "minecraft:bogged", "minecraft:pillager",
			"minecraft:blaze", "minecraft:ghast", "minecraft:witch", "minecraft:shulker", "minecraft:breeze", "minecraft:evoker",
			"minecraft:illusioner", "minecraft:drowned", "minecraft:piglin");

	/** Bow mobs: they shoot only along a clear line from their eye to the target's (RangedBowAttackGoal). */
	static final Set<String> ARCHERS = Set.of("minecraft:skeleton", "minecraft:stray", "minecraft:bogged");

	/** Ticks a {@link #cannotReach} answer is kept while neither the mob nor the body changes block. */
	static final int REACH_RECHECK_TICKS = 20;
	private static final java.util.Map<net.minecraft.world.entity.Mob, long[]> REACH = WorldMemory.perWorld(new java.util.WeakHashMap<>());
	static final int LINE_MEMORY_TICKS = 200;
	private static final java.util.Map<net.minecraft.world.entity.Mob, java.util.Map<java.util.UUID, Long>> LINE = WorldMemory.perWorld(new java.util.WeakHashMap<>());

	/**
	 * A melee mob at least 2 blocks above or below whose own pathfinder ends short of the body, such as a zombie under a
	 * ledge: a player walks on past it. Only a found path that falls short counts. Creepers (a blast reaches through),
	 * ranged mobs, wall climbers and swimmers still stop the trip; an archer is passed only with no eye line to the body.
	 * The path is worked out on a navigation of its own, so the mob's own path and target are left alone.
	 */
	public static boolean cannotReach(net.minecraft.server.level.ServerPlayer player, net.minecraft.world.entity.Mob mob) {
		String type = net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString();
		// An archer shoots only along its eye line. One that had a line on the body or targeted it in the last 10 s still
		// stops the trip: the arrow dodge ducks behind the edge for about 5 s, and passing then walks back into the line.
		if (ARCHERS.contains(type) && mob.isHolding(stack -> stack.getItem() instanceof net.minecraft.world.item.ProjectileWeaponItem)) {
			long now = player.level().getGameTime();
			if (mob.getSensing().hasLineOfSight(player) || mob.getTarget() == player) { LINE.computeIfAbsent(mob, key -> new java.util.HashMap<>()).put(player.getUUID(), now); return false; }
			Long had = LINE.getOrDefault(mob, java.util.Map.of()).get(player.getUUID());
			if (had != null && now - had < LINE_MEMORY_TICKS) return false;
			// A hit is kept by the game even while a reflex pauses the trip, when no stop check runs to record the line.
			if (player.getLastHurtByMob() == mob && player.tickCount - player.getLastHurtByMobTimestamp() < LINE_MEMORY_TICKS) return false;
			return Math.abs(mob.getY() - player.getY()) >= 2.0D && mob.distanceTo(player) > 2.0D;
		}
		if (RANGED.contains(type) || type.equals("minecraft:creeper") || type.endsWith("guardian")
				|| dev.agaminggod.mineagen.server.perception.ThreatPerception.isRanged(mob)) return false;
		net.minecraft.world.entity.ai.navigation.PathNavigation own = mob.getNavigation();
		if (!(own instanceof net.minecraft.world.entity.ai.navigation.GroundPathNavigation)
				|| own instanceof net.minecraft.world.entity.ai.navigation.WallClimberNavigation) return false;
		if (Math.abs(mob.getY() - player.getY()) < 2.0D || mob.distanceTo(player) <= 2.0D) return false;
		return pathFallsShort(player, mob);
	}

	/** Whether the game's own path search ends short of the body for this ground mob, asked at most once a second while both stand still. */
	private static boolean pathFallsShort(net.minecraft.server.level.ServerPlayer player, net.minecraft.world.entity.Mob mob) {
		net.minecraft.world.entity.ai.navigation.PathNavigation own = mob.getNavigation();
		long now = player.level().getGameTime();
		long bodyAt = player.blockPosition().asLong(), mobAt = mob.blockPosition().asLong();
		long[] kept = REACH.get(mob);
		if (kept != null && now - kept[0] < REACH_RECHECK_TICKS && kept[2] == bodyAt && kept[3] == mobAt) return kept[1] == 1L;
		var probe = new net.minecraft.world.entity.ai.navigation.GroundPathNavigation(mob, mob.level());
		// The mob's own ways through: a door-breaking zombie opens doors, a strider floats.
		var from = own.getNodeEvaluator();
		var to = probe.getNodeEvaluator();
		to.setCanOpenDoors(from.canOpenDoors());
		to.setCanPassDoors(from.canPassDoors());
		to.setCanFloat(from.canFloat());
		to.setCanWalkOverFences(from.canWalkOverFences());
		net.minecraft.world.level.pathfinder.Path path = probe.createPath(player, 1);
		boolean unreachable = path != null && !path.canReach();
		REACH.put(mob, new long[] {now, unreachable ? 1L : 0L, bodyAt, mobAt});
		return unreachable;
	}

	/** Mobs that only get to the body on foot: with no path to it they cannot hurt it. Not endermen (teleport), wardens (a blast through walls), spiders (climb) or slimes (hop without a path). */
	static final Set<String> ON_FOOT = Set.of("minecraft:zombie", "minecraft:husk", "minecraft:zombie_villager", "minecraft:zombified_piglin",
			"minecraft:creeper", "minecraft:wither_skeleton", "minecraft:hoglin", "minecraft:zoglin", "minecraft:piglin", "minecraft:piglin_brute",
			"minecraft:vindicator", "minecraft:silverfish");
	/** Mobs that have to come nearer first, wherever they climb, swim or hop. */
	static final Set<String> FAR_WALKERS = Set.of("minecraft:zombie", "minecraft:husk", "minecraft:zombie_villager", "minecraft:drowned",
			"minecraft:creeper", "minecraft:spider", "minecraft:cave_spider", "minecraft:silverfish", "minecraft:slime");
	static final double PASS_CLOSE = ThreatPerception.PASS_MOB_CLOSE, PASS_CREEPER = ThreatPerception.PASS_CREEPER_DIG,
			PASS_CREEPER_WALK = ThreatPerception.PASS_CREEPER_WALK;
	/** A walk goes on while a walker is further than this: it stops for it when it gets here. */
	static final double PASS_FAR = 12.0D;
	/** More mobs than this after the body are a crowd, which is the model's call. */
	static final int PASS_HUNTERS = 3;
	static final float PASS_HEALTH = ThreatPerception.PASS_MOB_HEALTH;
	static final int PASS_HIT_TICKS = 200;

	/**
	 * With body.passMob, a mob the order goes on past, since it cannot get at the body from where it is: far off on a walk,
	 * or on foot with no path here. Asked again at every look, so it counts from the moment it finds a way.
	 */
	public static boolean passes(net.minecraft.server.level.ServerPlayer player, net.minecraft.world.entity.Mob mob, boolean walk, boolean digsDown) {
		if (!dev.agaminggod.mineagen.server.Switches.get("body.passMob")) return false;
		String type = net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString();
		// The game forgets who hit the body after 5 s, and at once when another mob hits it.
		long now = player.level().getGameTime();
		long last = dev.agaminggod.mineagen.server.perception.AggressionLedger.server().lastHit(player.getUUID(), mob.getUUID(), now);
		double distance = mob.distanceTo(player);
		if (!mayPass(type, distance, ThreatPerception.isRanged(mob), last != Long.MIN_VALUE && now - last < PASS_HIT_TICKS, player.getHealth(), walk)) return false;
		// A dig going down goes to the creeper, whether or not it can come up.
		if (digsDown && type.equals("minecraft:creeper") && mob.getY() < player.getY() - 1.0D) return false;
		if (player.level().getEntitiesOfClass(net.minecraft.world.entity.Mob.class, player.getBoundingBox().inflate(ThreatPerception.RANGE),
				near -> near.isAlive() && near.getTarget() == player).size() > PASS_HUNTERS) return false;
		return farOff(type, distance, walk) || ON_FOOT.contains(type) && pathFallsShort(player, mob);
	}

	/** What stops the order whatever the way here: low health, a shooter, one that has hit the body, one right here. */
	static boolean mayPass(String type, double distance, boolean ranged, boolean hit, float health, boolean walk) {
		return health >= PASS_HEALTH && !ranged && !hit
				&& distance > (!type.equals("minecraft:creeper") ? PASS_CLOSE : walk ? PASS_CREEPER_WALK : PASS_CREEPER);
	}

	/** With body.loneMob, how near one weak mob comes before the order turns to it: in reach of a sword within a step, so it is never chased. */
	static final double LONE_FIGHT = 4.0D;

	/**
	 * With body.loneMob, one weak melee mob the body beats where it stands: nobody else near who can get here, a sword or axe
	 * anywhere in the bag, 12 health and {@link #SAFE_HITS} of its hits to spare. The order goes on until it is here, fights it and goes on.
	 */
	public static boolean lone(net.minecraft.server.level.ServerPlayer player, net.minecraft.world.entity.Mob mob, float minHealth) {
		if (!dev.agaminggod.mineagen.server.Switches.get("body.loneMob")) return false;
		String type = net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString();
		float health = player.getHealth() + player.getAbsorptionAmount();
		if (health < CarryOnRules.FIGHT_HEALTH || ThreatPerception.isRanged(mob) || player.isInWater()
				|| !beatable(type, 0, CarryOnController.canDraw(player), health, minHealth, dev.agaminggod.mineagen.server.perception.ThreatDamage.expectedHit(mob, player).damage())) return false;
		return CarryOnController.pack(player, mob).size() == 1;
	}

	static boolean farOff(String type, double distance, boolean walk) {
		return walk && distance > PASS_FAR && FAR_WALKERS.contains(type);
	}

	/** Melee mobs a body with a sword or axe beats one at a time: the instincts arm fights them on the route. */
	public static final Set<String> BEATABLE = Set.of("minecraft:zombie", "minecraft:husk", "minecraft:zombie_villager", "minecraft:spider");
	/** Another hostile in view this close makes it a pack, not a lone mob. */
	public static final double LONE_RANGE = 12.0D;
	/** The body must outlast this many of the mob's hits (after armour); Defend backs away from a mob below it. */
	public static final int SAFE_HITS = 3;

	/** An angry enderman is fought while the body outlasts this many of its hits; it teleports, so it cannot be outrun. */
	public static final int ENDERMAN_SAFE_HITS = 1;

	/**
	 * Whether an enderman hunting the body is fought where it is: a sword or axe on the hotbar, health above
	 * {@code minHealth} and above one of its hits. It teleports, so it cannot be outrun.
	 */
	public static boolean fightsAngryEnderman(String typeId, boolean targeting, boolean weapon, float health, float minHealth, double hit) {
		return "minecraft:enderman".equals(typeId) && targeting && weapon && health > minHealth && hit > 0.0D && health > ENDERMAN_SAFE_HITS * hit;
	}

	/**
	 * Whether a hostile that would stop the trip is fought through (instincts arm, fightThrough unset): a listed melee mob
	 * alone within {@link #LONE_RANGE}, a sword or axe, and health above minHealth and {@link #SAFE_HITS} of its hits.
	 */
	public static boolean beatable(String typeId, int othersNear, boolean weapon, float health, float minHealth, double hit) {
		return BEATABLE.contains(typeId) && othersNear == 0 && weapon && health > minHealth && hit > 0.0D && health > SAFE_HITS * hit;
	}

	/** {@code known} was in view when the trip began; {@code previous} is its distance at the last sample, or null. */
	public static boolean stopsFor(boolean known, double distance, Double previous, boolean targeting, String typeId) {
		if (distance <= CLOSE) return true;
		if (known || !targeting) return false;
		if (RANGED.contains(typeId)) return true;
		return previous != null && previous - distance >= CLOSING_STEP;
	}

	/** A mob that has to come close to hurt; a rowed boat (8 blocks a second) leaves it behind. */
	static boolean outrunByBoat(Mob mob) {
		String type = net.minecraft.core.registries.BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString();
		return !RANGED.contains(type) && !type.endsWith("guardian") && !dev.agaminggod.mineagen.server.perception.ThreatPerception.isRanged(mob);
	}

	/** Terrain damage with no attacker, at most {@link #MINOR_HIT} and {@link #MINOR_TOTAL} per trip, above minHealth. */
	public static boolean shrugsOff(String msgId, boolean fromEntity, float lost, float shruggedSoFar, float health, float minHealth) {
		return !fromEntity && msgId != null && MINOR_SOURCES.contains(msgId) && lost <= MINOR_HIT
				&& shruggedSoFar + lost <= MINOR_TOTAL && health > minHealth;
	}
}
