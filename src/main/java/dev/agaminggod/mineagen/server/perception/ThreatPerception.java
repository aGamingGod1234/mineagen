package dev.agaminggod.mineagen.server.perception;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.server.runtime.controller.HotbarWeapons;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.wither.WitherBoss;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.Witch;
import net.minecraft.world.entity.animal.equine.Llama;
import net.minecraft.world.entity.monster.piglin.AbstractPiglin;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Server-sensed threats for the model: mobs that target the agent, swelling or close creepers, ranged mobs with a clear
 * shot, and anyone who hurt it. Awareness facts (heard, felt), so they need no view cone. Signals latch in
 * {@link ThreatSignalLatch}; rows are highest {@link RiskModel} risk first, each with its closing trend.
 */
public final class ThreatPerception {
	public static final double RANGE = 16.0D;
	/** A latched threat is kept while it stays alive within this range, so pacing at 16 blocks cannot re-raise it. */
	public static final double RELEASE_RANGE = 20.0D;
	public static final double CREEPER_CLOSE = 5.0D;
	public static final int MAX_ENTRIES = 8;
	public static final String TARGETING = "targeting";
	public static final String SWELLING = "swelling";
	public static final String CREEPER_CLOSE_SIGNAL = "creeper_close";
	public static final String RANGED_SIGHT = "ranged_sight";
	/** A targeting ranged mob in sight that is drawing its bow or loading its crossbow at the agent. */
	public static final String RANGED_AIMING = "ranged_aiming";
	/** A player or a neutral or passive creature that hurt the agent within {@link AggressionLedger#ACTIVE_TICKS}. */
	public static final String ATTACKED = "attacked";
	/** A melee hunter or a creeper that will reach contact range within {@link #IMMINENT_SECONDS} at its closing speed. */
	public static final String IMMINENT = "imminent";
	/** Every signal this class can emit; the coordinator's protocol schema must accept exactly these. */
	public static final List<String> SIGNALS = List.of(TARGETING, SWELLING, CREEPER_CLOSE_SIGNAL, RANGED_SIGHT, RANGED_AIMING, ATTACKED, IMMINENT);
	public static final double IMMINENT_SECONDS = 3.0D;
	/** Closing faster than this (blocks per second) counts as approaching; slower is pacing or standing still. */
	public static final double APPROACH_SPEED = 0.3D;
	/** Vanilla's SwellGoal lights a creeper's fuse once its target is inside 3 blocks. */
	public static final double CREEPER_CONTACT = 3.0D;
	/** About where a hunting melee mob starts landing hits on a player. */
	public static final double MELEE_CONTACT = 2.0D;
	private static final double TICKS_PER_SECOND = 20.0D;

	// Each body controller's stop range and low-health or low-food level; one entry per controller so each tunes alone.
	/** travel_to watches hostiles this far off. */
	public static final double TRAVEL_MOB_RANGE = RANGE;
	/** A hostile already in range when a walk starts stops it only this close. */
	public static final double TRAVEL_MOB_CLOSE = 6.0D;
	/** A hostile this close always stops a walk ({@code TravelStops}). */
	public static final double TRAVEL_STOP_CLOSE = 6.0D;
	/** travel_to's default minHealth. */
	public static final float TRAVEL_LOW_HEALTH = 8.0F;
	/** Vanilla sprinting needs food above 6; a walk stops when food falls to it. */
	public static final int TRAVEL_LOW_FOOD = 6;
	public static final double DIG_MOB_RANGE = 12.0D;
	/** Any hostile this close stops a dig; farther off, only one after the body. */
	public static final double DIG_MOB_CLOSE = 4.0D;
	public static final float DIG_LOW_HEALTH = 8.0F;
	public static final int DIG_LOW_FOOD = 6;
	public static final double VEIN_MOB_RANGE = 12.0D;
	public static final double BUILD_MOB_RANGE = 10.0D;
	public static final double CAST_MOB_RANGE = 12.0D;
	public static final float CAST_LOW_HEALTH = 8.0F;
	public static final double BARTER_MOB_RANGE = 12.0D;
	public static final float BARTER_LOW_HEALTH = 8.0F;
	/** A piglin with a seen hoglin, zoglin or brute this close is passed over. */
	public static final double BARTER_PIGLIN_DANGER = 8.0D;
	/** A cornered flee stands its ground at or below this health. */
	public static final float CORNERED_LOW_HEALTH = 10.0F;
	/** With more threats, the level is this much health per threat, if that is higher. */
	public static final float CORNERED_HEALTH_PER_THREAT = 4.0F;
	/** The owed-drops habit waits under this health before walking out for loot. */
	public static final float OWED_LOW_HEALTH = 10.0F;
	/** A water hold keeps its pour while an angry enderman is this close, whatever it targets. */
	public static final double WATER_HOLD_MOB_CLOSE = 6.0D;
	/** Warped forest walks keep this far from where a hostile or a hit stopped one. */
	public static final double WARPED_MOB_KEEP = 24.0D;
	/** Health a fight inside an order starts with at least. */
	public static final float ORDER_FIGHT_HEALTH = 12.0F;
	/** A fight inside an order is broken off at this health, sooner than the model's own fights: the work is worth less than the body. */
	public static final float ORDER_FLEE_HEALTH = 9.0F;
	/** Ground the body must be able to put between itself and a creeper it lets come. */
	public static final double ORDER_CREEPER_ROOM = 7.0D;
	/** While a pickaxe is made, a hostile hunting the body, or any this near, comes first. */
	public static final double ORDER_CRAFT_CLOSE = 5.0D;
	/** Bows reach 15 blocks and tridents 20. */
	public static final double ORDER_SHOT_RANGE = 20.0D;
	/** Mobs counted as in the same fight are within this many blocks. */
	public static final double ORDER_PACK_RANGE = 12.0D;
	/** As far as a walk itself looks for mobs after the body. */
	public static final double ORDER_STRANGER_RANGE = 48.0D;
	/** A walk stops for a mob within 6 blocks and a dig within 4; one further off is not gone out to. */
	public static final double ORDER_LONE_NEAR = 6.0D;
	/** A guard goes out to a shooter or a creeper this near to whom or what it guards; any other mob it lets come this near first. */
	public static final double GUARD_WATCH_RANGE = 14.0D, GUARD_MEET_RANGE = 8.0D;
	/** It lets a mob go once it is this much further off than where it is met. */
	public static final double GUARD_LEASH = 4.0D;
	/** A mob this near that goes for the guard itself is fought wherever it stands. */
	public static final double GUARD_SELF_RANGE = 5.0D;
	/** Any mob this near is there, path or not. */
	public static final double PASS_MOB_CLOSE = 4.0D;
	/** A creeper lights at 3 and its blast reaches 6, and a walk may come 2 blocks nearer to it between two looks. */
	public static final double PASS_CREEPER_DIG = 5.0D, PASS_CREEPER_WALK = 7.0D;
	/** A mob is passed only with at least this much health. */
	public static final float PASS_MOB_HEALTH = 10.0F;

	public record Entry(String uuid, String type, double distance, double bearing, boolean targeting,
			boolean swelling, boolean lineOfSight, List<String> signals, double risk, Map<String, Double> riskFactors,
			double expectedHitDamage, Trend trend, double contactRisk, double dy, String holding, boolean targetable,
			String shot) {
		public Entry(String uuid, String type, double distance, double bearing, boolean targeting,
				boolean swelling, boolean lineOfSight, List<String> signals, double risk, Map<String, Double> riskFactors,
				double expectedHitDamage, Trend trend, double contactRisk, double dy, String holding, boolean targetable) {
			this(uuid, type, distance, bearing, targeting, swelling, lineOfSight, signals, risk, riskFactors, expectedHitDamage,
					trend, contactRisk, dy, holding, targetable, null);
		}
		public Entry(String uuid, String type, double distance, double bearing, boolean targeting,
				boolean swelling, boolean lineOfSight, List<String> signals, double risk, Map<String, Double> riskFactors,
				double expectedHitDamage, Trend trend, double contactRisk, double dy, String holding) {
			this(uuid, type, distance, bearing, targeting, swelling, lineOfSight, signals, risk, riskFactors, expectedHitDamage,
					trend, contactRisk, dy, holding, Double.isFinite(dy));
		}
		public Entry(String uuid, String type, double distance, double bearing, boolean targeting,
				boolean swelling, boolean lineOfSight, List<String> signals, double risk, Map<String, Double> riskFactors,
				double expectedHitDamage, Trend trend, double contactRisk) {
			this(uuid, type, distance, bearing, targeting, swelling, lineOfSight, signals, risk, riskFactors, expectedHitDamage,
					trend, contactRisk, Double.NaN, null);
		}

		public Entry(String uuid, String type, double distance, double bearing, boolean targeting,
				boolean swelling, boolean lineOfSight, List<String> signals, double risk, Map<String, Double> riskFactors,
				double expectedHitDamage) {
			this(uuid, type, distance, bearing, targeting, swelling, lineOfSight, signals, risk, riskFactors, expectedHitDamage,
					Trend.NONE, Double.NaN);
		}

		public Entry(String uuid, String type, double distance, double bearing, boolean targeting,
				boolean swelling, boolean lineOfSight, List<String> signals) {
			this(uuid, type, distance, bearing, targeting, swelling, lineOfSight, signals, 0.0D, Map.of(), 0.0D);
		}
	}

	/** etaSeconds is 0 at contact range and NaN unless approaching it; ranged attackers have no contact range. */
	public record Trend(double closingSpeed, boolean approaching, double contactRange, double etaSeconds) {
		public static final Trend NONE = new Trend(0.0D, false, Double.NaN, Double.NaN);
	}

	public record Snapshot(List<Entry> entries, Set<String> signalKeys, int bestWeaponSlot, String bestWeaponItemId) {
		static final Snapshot EMPTY = new Snapshot(List.of(), Set.of(), -1, null);
	}

	private record Tracked(long tick, Snapshot snapshot) {
	}

	private final Map<AgentId, ThreatSignalLatch> latches = new HashMap<>();
	// Threat signals ("uuid.signal") the coordinator has received as attention facts; absent until the first delivery.
	private final Map<AgentId, Set<String>> announced = new HashMap<>();
	private final Map<AgentId, Tracked> latest = new HashMap<>();

	public synchronized Snapshot sample(AgentId agentId, ServerPlayer agent) {
		Objects.requireNonNull(agentId, "agentId must not be null");
		long tick = agent.level().getGameTime();
		Tracked tracked = latest.get(agentId);
		if (tracked != null && tracked.tick() == tick) return tracked.snapshot();
		Snapshot snapshot = scan(agentId, agent, tick);
		latest.put(agentId, new Tracked(tick, snapshot));
		return snapshot;
	}

	public synchronized void retain(Set<AgentId> agents) {
		latches.keySet().retainAll(agents);
		latest.keySet().retainAll(agents);
		announced.keySet().retainAll(agents);
	}

	/** The signals ("uuid.signal") the coordinator has been told of, or null when unknown; unannounced ones get a row. */
	public synchronized void acknowledge(AgentId agentId, Set<String> delivered) {
		if (delivered == null) announced.remove(agentId);
		else announced.put(agentId, Set.copyOf(delivered));
	}

	public static boolean isSensedThreat(ServerPlayer agent, Entity entity) {
		if (!(entity instanceof LivingEntity living) || !living.isAlive() || entity == agent) return false;
		if (agent.distanceTo(living) > RANGE) return false;
		// Players and other non-hostile attackers count only while they actively attack the agent.
		if (RiskAssessment.attackedRecently(agent, living)) return true;
		if (!(entity instanceof Mob mob) || !isHostileTo(mob, agent)) return false;
		if (mob.isSilent()) return ObservationVisibility.frame(agent.level(), agent).canSeeEntity(mob);
		return mob.getTarget() == agent || agent.getLastHurtByMob() == mob || mob.getSensing().hasLineOfSight(agent);
	}

	/** A hostile mob, or anyone (players included) that hurt the agent within the last 30 seconds. */
	public static boolean isActiveThreat(ServerPlayer agent, LivingEntity entity) {
		if (!entity.isAlive() || entity.isDeadOrDying() || entity == agent) return false;
		if (!RiskAssessment.isRiskablePlayer(entity)) return false;
		if (entity instanceof Mob mob && isHostileTo(mob, agent)) return true;
		return RiskAssessment.attackedRecently(agent, entity);
	}

	/** Neutral mobs count as hostile only once they target this agent; hitting a calm one starts an unwanted fight. */
	public static boolean isNeutral(Mob mob) {
		return mob instanceof NeutralMob || mob instanceof AbstractPiglin;
	}

	public static boolean isHostileTo(Mob mob, ServerPlayer agent) {
		return mob instanceof Enemy && (!isNeutral(mob) || mob.getTarget() == agent);
	}

	/** Neutral mobs signal only while targeting; a close creeper counts only when it sees or hunts the agent. */
	static List<String> signals(boolean neutral, boolean targeting, boolean creeper, boolean swelling, boolean ranged,
			boolean sight, double distance) {
		return signals(neutral, targeting, creeper, swelling, ranged, sight, distance, false);
	}

	/** Adds {@link #ATTACKED} for anyone that hurt the agent recently (the only signal a player raises). */
	static List<String> signals(boolean neutral, boolean targeting, boolean creeper, boolean swelling, boolean ranged,
			boolean sight, double distance, boolean attacked) {
		return signals(neutral, targeting, creeper, swelling, ranged, sight, distance, attacked, Double.NaN);
	}

	/** Adds {@link #IMMINENT} for a melee hunter or seeing creeper due at contact within {@link #IMMINENT_SECONDS}. */
	static List<String> signals(boolean neutral, boolean targeting, boolean creeper, boolean swelling, boolean ranged,
			boolean sight, double distance, boolean attacked, double etaSeconds) {
		return signals(neutral, targeting, creeper, swelling, ranged, sight, distance, attacked, etaSeconds, false);
	}

	static List<String> signals(boolean neutral, boolean targeting, boolean creeper, boolean swelling, boolean ranged,
			boolean sight, double distance, boolean attacked, double etaSeconds, boolean aiming) {
		List<String> signals = new ArrayList<>(6);
		if (distance > RANGE) return signals;
		if (!neutral || targeting) {
			if (targeting) signals.add(TARGETING);
			if (swelling) signals.add(SWELLING);
			if (creeper && distance <= CREEPER_CLOSE && (sight || targeting)) signals.add(CREEPER_CLOSE_SIGNAL);
			if (ranged && sight) signals.add(RANGED_SIGHT);
			if (ranged && sight && targeting && aiming) signals.add(RANGED_AIMING);
			if ((targeting || (creeper && sight)) && etaSeconds <= IMMINENT_SECONDS) signals.add(IMMINENT);
		}
		// attacked never duplicates another signal for the same creature.
		if (attacked && signals.isEmpty()) signals.add(ATTACKED);
		return signals;
	}

	/** Horizontal closing speed in blocks per second; vertical is left out because gravity's pull would read as motion. */
	static double closingSpeed(double agentX, double agentZ, double agentVelX, double agentVelZ,
			double threatX, double threatZ, double threatVelX, double threatVelZ) {
		double dx = agentX - threatX;
		double dz = agentZ - threatZ;
		double length = Math.hypot(dx, dz);
		if (!(length > 1.0E-6D)) return 0.0D;
		double closingPerTick = ((threatVelX - agentVelX) * dx + (threatVelZ - agentVelZ) * dz) / length;
		return Double.isFinite(closingPerTick) ? closingPerTick * TICKS_PER_SECOND : 0.0D;
	}

	/** A body already at contact range has an ETA of 0. */
	static Trend trend(double distance, double closingSpeed, boolean creeper, boolean ranged) {
		double speed = Double.isFinite(closingSpeed) ? closingSpeed : 0.0D;
		boolean approaching = speed >= APPROACH_SPEED;
		// Ranged attackers keep distance; relative approach is not a prediction of melee contact.
		double contact = ranged ? Double.NaN : creeper ? CREEPER_CONTACT : MELEE_CONTACT;
		boolean contactApproach = approaching;
		double eta = !Double.isFinite(contact) ? Double.NaN
				: distance <= contact ? 0.0D : contactApproach ? (distance - contact) / speed : Double.NaN;
		return new Trend(round(speed), approaching, contact, Double.isFinite(eta) ? round(eta) : Double.NaN);
	}

	private Snapshot scan(AgentId agentId, ServerPlayer agent, long tick) {
		// Hostiles, neutrals already targeting the agent, and anyone who hurt it; never a player just for being near or armed.
		boolean anyAttackers = AggressionLedger.server().hasAttackers(agent.getUUID(), tick);
		ThreatSignalLatch held = latches.get(agentId);
		List<LivingEntity> candidates = agent.level().getEntitiesOfClass(LivingEntity.class, agent.getBoundingBox().inflate(RELEASE_RANGE),
				entity -> entity != agent && entity.isAlive() && !(entity instanceof EnderDragon) && !(entity instanceof WitherBoss)
						&& (scanCandidate(entity instanceof Enemy, entity instanceof Mob mob && mob.getTarget() == agent,
								anyAttackers && RiskAssessment.attackedRecently(agent, entity))
								// A latched neutral that briefly drops its target stays present so its signals debounce.
								|| held != null && held.tracks(entity.getUUID().toString())));
		if (candidates.isEmpty() && held == null) return Snapshot.EMPTY;
		Set<String> raw = new HashSet<>();
		Set<String> present = new HashSet<>();
		Map<String, LivingEntity> byId = new HashMap<>();
		Map<String, double[]> geometry = new HashMap<>();
		Map<String, boolean[]> flags = new HashMap<>();
		Map<String, Trend> trends = new HashMap<>();
		Vec3 agentVelocity = agent.getDeltaMovement();
		ObservationVisibility.Frame view = null;
		for (LivingEntity entity : candidates) {
			double distance = agent.distanceTo(entity);
			if (distance > RELEASE_RANGE) continue;
			String id = entity.getUUID().toString();
			boolean attacked = anyAttackers && RiskAssessment.attackedRecently(agent, entity);
			// A hidden, silent hunter cannot announce itself by selecting a target.
			// Actual damage remains independent evidence, even from behind.
			if (!attacked && entity.isSilent()) {
				if (view == null) view = ObservationVisibility.frame(agent.level(), agent);
				if (!view.canSeeEntity(entity)) continue;
			}
			Mob mob = entity instanceof Mob value ? value : null;
			boolean targeting = mob != null && mob.getTarget() == agent;
			boolean creeper = entity instanceof Creeper;
			boolean swelling = creeper && ((Creeper) entity).getSwellDir() > 0;
			boolean ranged = mob != null && isRanged(mob);
			// The mob's own sensing caches line of sight for this tick (its AI asks the same question).
			boolean sight = distance <= RANGE && (mob != null
					? (targeting || creeper || ranged) && mob.getSensing().hasLineOfSight(agent)
					: attacked && agent.hasLineOfSight(entity));
			present.add(id);
			byId.put(id, entity);
			geometry.put(id, new double[] {distance, bearing(agent, entity), entity.getY() - agent.getY()});
			flags.put(id, new boolean[] {targeting, swelling, sight});
			// A player's server-side delta is not its walking motion; its known speed is (as in RiskAssessment).
			Vec3 velocity = entity instanceof Player ? entity.getKnownSpeed() : entity.getDeltaMovement();
			Trend trend = trend(distance, closingSpeed(agent.getX(), agent.getZ(), agentVelocity.x, agentVelocity.z,
					entity.getX(), entity.getZ(), velocity.x, velocity.z), creeper, ranged);
			trends.put(id, trend);
			boolean neutral = mob == null || isNeutral(mob) || !(entity instanceof Enemy);
			// attacked is only for players and neutral or passive creatures; a hostile mob's hit is already damage attention.
			for (String signal : signals(neutral, targeting, creeper, swelling, ranged, sight, distance, attacked && neutral,
					trend.etaSeconds(), isAiming(entity))) {
				raw.add(ThreatSignalLatch.key(id, signal));
			}
		}
		ThreatSignalLatch latch = latches.computeIfAbsent(agentId, ignored -> new ThreatSignalLatch());
		Set<String> latched = latch.update(raw, present, tick);
		Map<String, Long> firstSeen = new HashMap<>();
		Map<String, List<String>> signals = new HashMap<>();
		for (String key : latched) {
			signals.computeIfAbsent(ThreatSignalLatch.threatId(key), ignored -> new ArrayList<>()).add(ThreatSignalLatch.signal(key));
			firstSeen.merge(ThreatSignalLatch.threatId(key), latch.firstSeen(key), Math::min);
		}
		if (signals.isEmpty()) return Snapshot.EMPTY;
		// Over 8 threats, keep the most urgent, then the first latched: a distance cut would reshuffle as mobs move, and
		// each reshuffle would look like a new signal. Risk is assessed only for the kept ones, to bound the per-tick cost.
		Map<String, Integer> urgencies = new HashMap<>();
		for (Map.Entry<String, List<String>> entry : signals.entrySet()) urgencies.put(entry.getKey(), urgency(entry.getValue()));
		Set<String> known = announced.get(agentId);
		Set<String> unannounced = new HashSet<>();
		if (known != null) for (String key : latched) {
			if (!known.contains(ThreatSignalLatch.threatId(key) + "." + ThreatSignalLatch.signal(key))) unannounced.add(ThreatSignalLatch.threatId(key));
		}
		List<String> kept = selectThreatIds(urgencies, firstSeen, unannounced);
		List<Entry> limited = new ArrayList<>(kept.size());
		for (String id : kept) {
			LivingEntity entity = byId.get(id);
			double[] where = geometry.get(id);
			boolean[] state = flags.get(id);
			// Height and held weapon only for a threat in view now; distance and bearing stay (heard, felt).
			if (view == null) view = ObservationVisibility.frame(agent.level(), agent);
			boolean seen = view.canSeeEntity(entity);
			RiskAssessment.Assessment assessment = RiskAssessment.assess(agent, entity);
			Trend trend = trends.get(id);
			// Only an approaching body still outside contact range has a different "risk at contact" worth reporting.
			double contactRisk = Double.isFinite(trend.etaSeconds()) && Double.isFinite(trend.contactRange()) && where[0] > trend.contactRange()
					? RiskAssessment.contactRisk(agent, entity, trend.contactRange()) : Double.NaN;
			limited.add(new Entry(id, BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString(),
					round(where[0]), round(where[1]), state[0], state[1], state[2], List.copyOf(signals.get(id)),
					assessment.risk(), assessment.model().factors(), assessment.hit().damage(), trend, contactRisk,
					seen ? round(where[2]) : Double.NaN, seen ? rangedWeaponId(entity) : null, seen || isSensedThreat(agent, entity),
					seen ? shotLine(agent, entity) : null));
		}
		limited.sort(RISK_ORDER);
		int weaponSlot = HotbarWeapons.bestSlotOrNone(agent);
		ItemStack weapon = weaponSlot < 0 ? ItemStack.EMPTY : agent.getInventory().getItem(weaponSlot);
		// signalKeys is the full latched set, so forced delivery tracks real edges, not the output cut.
		return new Snapshot(List.copyOf(limited), Set.copyOf(latched), weaponSlot,
				weapon.isEmpty() ? null : BuiltInRegistries.ITEM.getKey(weapon.getItem()).toString());
	}

	/**
	 * "clear" when the eye has a line to the threat's middle, box top or eye past every collision shape (what stops an
	 * arrow); otherwise the id of the first block on the line to its middle.
	 */
	static String shotLine(ServerPlayer agent, Entity entity) {
		Vec3 eye = agent.getEyePosition();
		return shotLine(entity.getBoundingBox(), entity.getEyePosition(), aim -> {
			BlockHitResult hit = agent.level().clip(new ClipContext(eye, aim, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, agent));
			return hit.getType() == HitResult.Type.BLOCK
					? BuiltInRegistries.BLOCK.getKey(agent.level().getBlockState(hit.getBlockPos()).getBlock()).toString() : "clear";
		});
	}

	static String shotLine(AABB box, Vec3 mobEye, Function<Vec3, String> firstBlockTo) {
		Vec3 middle = box.getCenter();
		String blocked = firstBlockTo.apply(middle);
		if ("clear".equals(blocked)) return "clear";
		for (Vec3 aim : List.of(new Vec3(middle.x, box.maxY - 0.1D, middle.z), mobEye))
			if ("clear".equals(firstBlockTo.apply(aim))) return "clear";
		return blocked;
	}

	static boolean scanCandidate(boolean enemy, boolean targetingAgent, boolean attackedRecently) {
		return enemy || targetingAgent || attackedRecently;
	}

	/** The at most {@link #MAX_ENTRIES} threat ids: most urgent first, then first latched, then id. */
	static List<String> selectThreatIds(Map<String, Integer> urgencies, Map<String, Long> firstSeen) {
		return selectThreatIds(urgencies, firstSeen, Set.of());
	}

	/** As above, then each unreported threat with an unannounced signal replaces the least urgent fully announced row. */
	static List<String> selectThreatIds(Map<String, Integer> urgencies, Map<String, Long> firstSeen, Set<String> unannounced) {
		List<String> ranked = new ArrayList<>(urgencies.keySet());
		ranked.sort(Comparator.<String>comparingInt(id -> -urgencies.get(id))
				.thenComparingLong(firstSeen::get).thenComparing(Comparator.naturalOrder()));
		List<String> kept = new ArrayList<>(ranked.subList(0, Math.min(MAX_ENTRIES, ranked.size())));
		for (String id : ranked.subList(kept.size(), ranked.size())) {
			if (!unannounced.contains(id)) continue;
			int replaced = -1;
			for (int index = kept.size() - 1; index >= 0; index--) {
				if (!unannounced.contains(kept.get(index))) { replaced = index; break; }
			}
			if (replaced < 0) break;
			kept.remove(replaced);
			kept.add(id);
		}
		return List.copyOf(kept);
	}

	static int urgency(List<String> signals) {
		int urgency = 0;
		for (String signal : signals) {
			urgency = Math.max(urgency, switch (signal) {
				case SWELLING -> 3;
				case CREEPER_CLOSE_SIGNAL, ATTACKED, IMMINENT, RANGED_AIMING -> 2;
				case TARGETING, RANGED_SIGHT -> 1;
				default -> 0;
			});
		}
		return urgency;
	}

	/** Highest risk first; equal risk falls back to nearest, then uuid, so the order is stable. */
	static final Comparator<Entry> RISK_ORDER = Comparator.comparingDouble(Entry::risk).reversed()
			.thenComparingDouble(Entry::distance).thenComparing(Entry::uuid);

	public static boolean isRanged(Mob mob) {
		// Weapon users depend on their held item; innate ranged attacks do not.
		return hasInnateRangedAttack(mob) || RiskAssessment.holdsRangedWeapon(mob);
	}

	private static boolean hasInnateRangedAttack(Mob mob) {
		return mob instanceof Blaze || mob instanceof Ghast || mob instanceof Witch || mob instanceof Llama
				|| mob instanceof WitherBoss;
	}

	private static boolean isAiming(LivingEntity entity) {
		return entity.isUsingItem()
				|| entity instanceof AbstractPiglin piglin
						&& (piglin.getArmPose() == net.minecraft.world.entity.monster.piglin.PiglinArmPose.CROSSBOW_CHARGE
								|| piglin.getArmPose() == net.minecraft.world.entity.monster.piglin.PiglinArmPose.CROSSBOW_HOLD)
				|| entity instanceof net.minecraft.world.entity.monster.illager.Pillager pillager && pillager.isChargingCrossbow();
	}

	public static String rangedWeaponId(LivingEntity entity) {
		for (ItemStack held : new ItemStack[] {entity.getMainHandItem(), entity.getOffhandItem()}) {
			if (held.getItem() instanceof net.minecraft.world.item.BowItem || held.getItem() instanceof net.minecraft.world.item.CrossbowItem
					|| held.is(net.minecraft.world.item.Items.TRIDENT)) {
				return BuiltInRegistries.ITEM.getKey(held.getItem()).toString();
			}
		}
		return null;
	}

	/** Same convention as landmark bearings: degrees to turn from the current view, negative is left. */
	private static double bearing(ServerPlayer agent, Entity entity) {
		Vec3 delta = entity.position().subtract(agent.position());
		double yaw = Math.toDegrees(Math.atan2(-delta.x, delta.z));
		return Mth.wrapDegrees((float) (yaw - agent.getYRot()));
	}

	private static double round(double value) {
		return Math.round(value * 10.0D) / 10.0D;
	}

	/** Null when nothing threatens the agent, so the field is omitted. */
	public static JsonObject toJson(Snapshot snapshot) {
		if (snapshot.entries().isEmpty()) return null;
		JsonObject json = new JsonObject();
		JsonArray entries = new JsonArray();
		for (Entry entry : snapshot.entries()) {
			JsonObject value = new JsonObject();
			value.addProperty("uuid", entry.uuid());
			value.addProperty("type", entry.type());
			value.addProperty("distance", entry.distance());
			value.addProperty("bearing", entry.bearing());
			// Height above (+) or below (-) the feet, and a held ranged weapon: melee reach and cover depend on both.
			if (Double.isFinite(entry.dy())) value.addProperty("dy", entry.dy());
			if (entry.holding() != null) value.addProperty("holding", entry.holding());
			if (entry.shot() != null) value.addProperty("shot", entry.shot());
			value.addProperty("targeting", entry.targeting());
			value.addProperty("swelling", entry.swelling());
			value.addProperty("lineOfSight", entry.lineOfSight());
			// Signals are latched; only eye-acquired height establishes a currently visible target.
			value.addProperty("visible", Double.isFinite(entry.dy()));
			// The same eligibility used by resolveCombatTarget, not a promise of a walkable route.
			value.addProperty("targetable", entry.targetable());
			JsonArray signals = new JsonArray();
			entry.signals().stream().sorted().forEach(signals::add);
			value.add("signals", signals);
			// riskFactors stay server-side: no reader used them.
			value.addProperty("risk", entry.risk());
			value.addProperty("expectedHitDamage", entry.expectedHitDamage());
			value.addProperty("closingSpeed", entry.trend().closingSpeed());
			value.addProperty("approaching", entry.trend().approaching());
			if (Double.isFinite(entry.trend().etaSeconds())) value.addProperty("etaSeconds", entry.trend().etaSeconds());
			if (Double.isFinite(entry.contactRisk())) value.addProperty("contactRisk", entry.contactRisk());
			entries.add(value);
		}
		json.add("entries", entries);
		if (snapshot.bestWeaponSlot() >= 0) {
			JsonObject weapon = new JsonObject();
			weapon.addProperty("slot", snapshot.bestWeaponSlot());
			weapon.addProperty("itemId", snapshot.bestWeaponItemId());
			json.add("bestWeapon", weapon);
		}
		return json;
	}
}
