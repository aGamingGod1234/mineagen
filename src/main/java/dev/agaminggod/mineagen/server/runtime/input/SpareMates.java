package dev.agaminggod.mineagen.server.runtime.input;

import dev.agaminggod.mineagen.server.AgentManager;
import dev.agaminggod.mineagen.server.Switches;
import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.animal.golem.AbstractGolem;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

/**
 * A bot at work hits nobody who merely stands in the way, and does not take one blow from a player or another bot for an
 * attack. The first press of the attack key strikes whatever is in the crosshair, so a bot that began to dig hit the
 * player before the block, and the struck bot's defence fought back until one of the two was dead. An order to fight
 * names its target and never comes through here. Switch players.spareMates.
 *
 * <p>When a blow is meant: the attack key strikes once a press, and a struck player cannot be hurt again for 10 ticks, so
 * one slip is one blow. Someone who means it presses again: a full swing charges in 12.5 ticks with a sword and at most 25
 * with an axe. So the second blow aimed at the body within 100 ticks (as long as the game itself remembers who hurt
 * someone last) is an attack, and stays one for 100 ticks after the last blow. A sweep that catches the body beside the
 * attacker's real target is not aimed at it, however often it lands. A shot always counts as aimed: from afar a bow points
 * over the head, and at a walking body ahead of it, so where the shooter looks says nothing.
 *
 * <p>The game pushes overlapping bodies apart, except two on exactly the same point, where a teleport puts them. In a cell
 * with stone on every side each then had the other in every line of sight, and neither ever dug. {@link #part} moves one
 * of them a little, and the game's own push does the rest.
 */
public final class SpareMates {
	static final long REMEMBER_TICKS = 100L;
	/** Half a block either side of the box: the struck body was still in the crosshair when the blow left. */
	private static final double AIM_MARGIN = 0.5D;
	private static final double AIM_REACH = 6.0D;
	/** Entity.push does nothing to bodies closer than this on both axes, and moves others by at most {@link #PUSH} a tick. */
	private static final double SAME_POINT = 0.01D;
	private static final double PUSH = 0.05D;

	/** The last two aimed blows; {@code previous} is Long.MIN_VALUE after only one. */
	record Blows(long previous, long last) {
		Blows then(long now) {
			return new Blows(last, now);
		}

		boolean attack(long now) {
			return previous != Long.MIN_VALUE && last - previous <= REMEMBER_TICKS && now >= last && now - last <= REMEMBER_TICKS;
		}
	}

	private static final Map<UUID, Map<UUID, Blows>> BLOWS = WorldMemory.perWorld(new HashMap<>());

	private SpareMates() {
	}

	/** The pressed attack key would land on a bystander: the press waits, and the block behind is mined once the way is clear. */
	static boolean holdsBlow(ServerPlayer player, Entity struck) {
		return on() && bystander(player, struck);
	}

	/** Players, villagers and traders, golems, anything somebody owns, and a neutral mob that is not after this body. */
	static boolean bystander(ServerPlayer player, Entity struck) {
		if (struck instanceof Player || struck instanceof AbstractVillager) return true;
		if (struck instanceof Mob mob && mob.getTarget() == player) return false;
		if (struck instanceof AbstractGolem) return !(struck instanceof Enemy);
		if (struck instanceof OwnableEntity owned && owned.getOwnerReference() != null) return true;
		return struck instanceof Mob mob && ThreatPerception.isNeutral(mob);
	}

	/** Notes a blow that landed; true when it was a slip, which makes nobody a threat. */
	public static synchronized boolean slip(ServerPlayer victim, DamageSource source) {
		if (!(source.getEntity() instanceof ServerPlayer striker) || !on()) return false;
		long now = victim.level().getGameTime();
		if (source.getDirectEntity() != striker || aimedAt(striker, victim)) {
			Map<UUID, Blows> from = BLOWS.computeIfAbsent(victim.getUUID(), ignored -> new HashMap<>());
			from.values().removeIf(blows -> now < blows.last() || now - blows.last() > REMEMBER_TICKS);
			Blows before = from.get(striker.getUUID());
			from.put(striker.getUUID(), before == null ? new Blows(Long.MIN_VALUE, now) : before.then(now));
		}
		return !attacks(striker, victim, now);
	}

	/** Whoever hurt the body last is a player or bot whose blow was a slip: no reason to defend or fight back. */
	public static synchronized boolean mishap(ServerPlayer victim, Entity attacker) {
		return attacker instanceof ServerPlayer striker && on() && !attacks(striker, victim, victim.level().getGameTime());
	}

	/** Once a server tick: a bot on exactly the same point as another player or bot is moved a little to a random side. */
	public static void part(AgentManager manager) {
		if (!on()) return;
		for (var record : manager.records()) {
			ServerPlayer body = manager.findAgentPlayer(record.agentId()).orElse(null);
			if (body == null || !body.isAlive() || !body.isPushable() || body.isPassenger() || body.isSleeping()) continue;
			for (Player other : body.level().players()) {
				if (other == body || !other.isAlive() || !other.isPushable() || !samePoint(other.getX() - body.getX(), other.getZ() - body.getZ())
						|| !body.getBoundingBox().intersects(other.getBoundingBox())) continue;
				double angle = body.getRandom().nextDouble() * 2.0D * Math.PI;
				body.push(PUSH * Math.cos(angle), 0.0D, PUSH * Math.sin(angle));
				break;
			}
		}
	}

	static boolean samePoint(double dx, double dz) {
		return Math.abs(dx) < SAME_POINT && Math.abs(dz) < SAME_POINT;
	}

	private static boolean attacks(ServerPlayer striker, ServerPlayer victim, long now) {
		Map<UUID, Blows> from = BLOWS.get(victim.getUUID());
		Blows blows = from == null ? null : from.get(striker.getUUID());
		return blows != null && blows.attack(now);
	}

	private static boolean aimedAt(ServerPlayer striker, ServerPlayer victim) {
		Vec3 eye = striker.getEyePosition();
		var box = victim.getBoundingBox().inflate(AIM_MARGIN);
		double reach = Math.max(AIM_REACH, eye.distanceTo(victim.position()) + 2.0D);
		return box.contains(eye) || box.clip(eye, eye.add(striker.getViewVector(1.0F).scale(reach))).isPresent();
	}

	private static boolean on() {
		return Switches.get("players.spareMates");
	}
}
