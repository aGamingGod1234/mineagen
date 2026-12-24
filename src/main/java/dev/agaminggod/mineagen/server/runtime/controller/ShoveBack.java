package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import java.util.Map;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * body.shoveBack: a body hit at a deadly edge gets back onto the floor it was hit from. Crouching does not hold it: a hit
 * lifts the body, and vanilla clips a crouched body at an edge only while it is not moving up. It costs the way back
 * instead, because the pose slows the keys to 0.3 for one more tick after the crouch is let go, and that first tick, still
 * on the ground, is worth more than the rest of the hop. So the body waits upright while something can hit it, sprints on
 * the way back, and also turns back from a fall that would only cost it half its life.
 */
final class ShoveBack {
	static boolean ON = dev.agaminggod.mineagen.server.Switches.get("body.shoveBack");
	/** Ticks between two looks for something that can hit. */
	static final int LOOK_TICKS = 4;
	/** Ticks the body stays upright after the last such look: a blaze pauses 5 s between its bursts, a ghast 3. */
	static final int STAY_TICKS = 100;
	/** A fall that takes this part of the health left is turned back from. */
	static final double COSTLY_PART = 0.5D;
	private static final Logger LOGGER = LoggerFactory.getLogger("mineagen/shove-back");
	private static final Map<ServerPlayer, Memory> MEMORY = WorldMemory.perBody();

	private static final class Memory {
		private int look = Integer.MIN_VALUE;
		private int until = Integer.MIN_VALUE;
		private int upright = Integer.MIN_VALUE;
	}

	private ShoveBack() {
	}

	/** Whether the edge guard leaves its settled body upright. Magma burns an upright body, and a moving one could slide off. */
	static boolean standsUpright(ServerPlayer player, boolean settled) {
		if (!settled || !player.onGround() || BrinkGuard.onMagma(player)) return false;
		Memory memory = MEMORY.computeIfAbsent(player, ignored -> new Memory());
		int now = player.tickCount;
		// A respawned body counts its ticks from 0 again.
		if (now < memory.look || now - memory.look >= LOOK_TICKS) {
			if (now < memory.look) memory.until = memory.upright = Integer.MIN_VALUE;
			memory.look = now;
			if (hitCanCome(player)) memory.until = now + STAY_TICKS;
		}
		if (now >= memory.until) return false;
		if (memory.upright == Integer.MIN_VALUE || now - memory.upright > LOOK_TICKS)
			LOGGER.info("SHOVE_BACK upright at an edge at={}", player.blockPosition().toShortString());
		memory.upright = now;
		return true;
	}

	/** Something after this body can hit or shoot it from where it is, or did so lately. */
	private static boolean hitCanCome(ServerPlayer player) {
		LivingEntity hitter = player.getLastHurtByMob();
		if (hitter != null && hitter.isAlive() && player.tickCount - player.getLastHurtByMobTimestamp() <= STAY_TICKS) return true;
		return !player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(ThreatPerception.SHOVE_SHOT_RANGE),
				mob -> mob.isAlive() && mob.getTarget() == player && inReach(player.distanceTo(mob), ThreatPerception.isRanged(mob))
						&& mob.hasLineOfSight(player)).isEmpty();
	}

	static boolean inReach(double distance, boolean ranged) {
		return distance <= (ranged ? ThreatPerception.SHOVE_SHOT_RANGE : ThreatPerception.SHOVE_MELEE_RANGE);
	}

	/** A survivable fall that is still worth turning back from: {@code hurting} when it takes half the health left, else null. */
	static BrinkGuard.Fall costly(BrinkGuard.Fall hurting, double fallen, double health) {
		return hurting != null && !hurting.unknown() && hurting.drop() + fallen - 3.0D >= health * COSTLY_PART ? hurting : null;
	}

	/** As a client starts a sprint, in the air too: a forward key, not in the crouched pose, no item slowing it (the guard lowers a shield first). */
	static boolean sprints(float forward, boolean crouchedPose, boolean usesOtherItem) {
		return forward > 0.0F && !crouchedPose && !usesOtherItem;
	}

	static void log(ServerPlayer player, BrinkGuard.Fall landing, boolean sprint) {
		LOGGER.info("SHOVE_BACK hit at an edge at={} below={} drop={} crouched={} sprint={}", player.blockPosition().toShortString(),
				landing.below(), landing.drop(), player.isCrouching(), sprint);
	}
}
