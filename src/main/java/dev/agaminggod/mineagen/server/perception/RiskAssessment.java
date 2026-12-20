package dev.agaminggod.mineagen.server.perception;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

/**
 * Risk of one creature or player to one agent, split into potential (what it could do) and active (engaging the agent
 * now, or it hurt the agent in the last 30 seconds per {@link AggressionLedger}). Facts only; the mod never acts on them.
 */
public final class RiskAssessment {
	public record Assessment(double risk, boolean active, RiskModel.Result model, ThreatDamage.Estimate hit) {
	}

	private record Key(int entityId, int agentId) {
	}

	private static final ThreadLocal<Map<Key, Assessment>> CACHE = ThreadLocal.withInitial(HashMap::new);
	private static final ThreadLocal<long[]> CACHE_TICK = ThreadLocal.withInitial(() -> new long[] {Long.MIN_VALUE});

	private RiskAssessment() {
	}

	/** Passive animals and items carry no risk at all. */
	public static boolean carriesRisk(ServerPlayer agent, Entity entity) {
		if (!(entity instanceof LivingEntity living) || entity == agent || !living.isAlive()) return false;
		if (entity instanceof Player player) return !player.isCreative() && !player.isSpectator();
		if (entity instanceof Enemy || (entity instanceof Mob mob && (ThreatPerception.isNeutral(mob) || mob.getTarget() == agent))) return true;
		return attackedRecently(agent, living);
	}

	/** Engaging the agent now: calm neutral mobs and players stay potential until they attack. */
	public static boolean isActive(ServerPlayer agent, LivingEntity entity) {
		if (!entity.isAlive() || entity == agent) return false;
		if (attackedRecently(agent, entity)) return true;
		if (!(entity instanceof Mob mob)) return false;
		boolean targeting = mob.getTarget() == agent;
		if (targeting) return agent.distanceTo(mob) <= ThreatPerception.RELEASE_RANGE;
		if (!(mob instanceof Enemy) || ThreatPerception.isNeutral(mob)) return false;
		double distance = agent.distanceTo(mob);
		if (distance > ThreatPerception.RANGE) return false;
		boolean creeper = mob instanceof Creeper;
		boolean swelling = creeper && ((Creeper) mob).getSwellDir() > 0;
		boolean ranged = ThreatPerception.isRanged(mob);
		if (!creeper && !ranged) return false;
		boolean sight = mob.getSensing().hasLineOfSight(agent);
		return !ThreatPerception.signals(false, false, creeper, swelling, ranged, sight, distance).isEmpty();
	}

	/** Whether {@code entity} hurt the agent within the last {@code ticks} (projectiles credited to their shooter). */
	public static boolean hitWithin(ServerPlayer agent, LivingEntity entity, long ticks) {
		if (agent == null || entity == null) return false;
		long now = agent.level().getGameTime();
		long last = AggressionLedger.server().lastHit(agent.getUUID(), entity.getUUID(), now);
		return last != Long.MIN_VALUE && now - last <= ticks;
	}

	/** Creative and spectator players never count as attackers or targets (an operator's stray hit is not a fight). */
	public static boolean attackedRecently(ServerPlayer agent, LivingEntity entity) {
		return isRiskablePlayer(entity)
				&& AggressionLedger.server().attackedRecently(agent.getUUID(), entity.getUUID(), agent.level().getGameTime());
	}

	public static boolean isRiskablePlayer(LivingEntity entity) {
		return !(entity instanceof Player player) || (!player.isCreative() && !player.isSpectator());
	}

	/** Cached for one game tick per entity and agent. */
	public static Assessment assess(ServerPlayer agent, LivingEntity entity) {
		long tick = agent.level().getGameTime();
		long[] cachedTick = CACHE_TICK.get();
		Map<Key, Assessment> cache = CACHE.get();
		if (cachedTick[0] != tick) {
			cache.clear();
			cachedTick[0] = tick;
		}
		return cache.computeIfAbsent(new Key(entity.getId(), agent.getId()), ignored -> compute(agent, entity));
	}

	private static Assessment compute(ServerPlayer agent, LivingEntity entity) {
		boolean active = isActive(agent, entity);
		boolean player = entity instanceof Player;
		double distance = agent.distanceTo(entity);
		ThreatDamage.Estimate hit = ThreatDamage.expectedHit(entity, agent);
		AttributeInstance speed = entity.getAttribute(Attributes.MOVEMENT_SPEED);
		// Knockback is not the entity's own speed; while it is reeling from a hit only the attribute counts.
		Vec3 motion = entity.hurtTime > 0 ? Vec3.ZERO : player ? entity.getKnownSpeed() : entity.getDeltaMovement();
		boolean ranged = entity instanceof Mob mob ? ThreatPerception.isRanged(mob) : holdsRangedWeapon(entity);
		boolean sight = ranged && distance <= ThreatPerception.RANGE
				&& (entity instanceof Mob mob ? mob.getSensing().hasLineOfSight(agent) : entity.hasLineOfSight(agent));
		boolean creeper = entity instanceof Creeper;
		boolean swelling = creeper && ((Creeper) entity).getSwellDir() > 0;
		RiskModel.Result result = RiskModel.score(new RiskModel.Input(
				entity.getBbWidth(), entity.getBbHeight(), entity.getHealth(), entity.getArmorValue(), player,
				speed == null ? Double.NaN : speed.getValue(), Math.hypot(motion.x, motion.z), distance,
				hit.damage(), ranged, sight, active, swelling,
				creeper ? ((Creeper) entity).getSwelling(1.0F) : 0.0D));
		return new Assessment(result.risk(), active, result, hit);
	}

	/** The risk once this opponent reaches {@code contactRange} still hunting: risk is dominated by distance, so this tells what is coming. */
	public static double contactRisk(ServerPlayer agent, LivingEntity entity, double contactRange) {
		Assessment now = assess(agent, entity);
		double hit = entity instanceof Creeper creeper ? ThreatDamage.creeperBlastAt(creeper, agent, contactRange) : now.hit().damage();
		AttributeInstance speed = entity.getAttribute(Attributes.MOVEMENT_SPEED);
		Vec3 motion = entity.hurtTime > 0 ? Vec3.ZERO : entity instanceof Player ? entity.getKnownSpeed() : entity.getDeltaMovement();
		return RiskModel.score(new RiskModel.Input(entity.getBbWidth(), entity.getBbHeight(), entity.getHealth(), entity.getArmorValue(),
				entity instanceof Player, speed == null ? Double.NaN : speed.getValue(), Math.hypot(motion.x, motion.z), contactRange,
				hit, false, false, true, false, 0.0D)).risk();
	}

	static boolean holdsRangedWeapon(LivingEntity entity) {
		ItemStack held = entity.getMainHandItem();
		return held.getItem() instanceof BowItem || held.getItem() instanceof CrossbowItem || held.is(Items.TRIDENT);
	}
}
