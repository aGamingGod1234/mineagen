package dev.agaminggod.mineagen.server.runtime.reflex;

import dev.agaminggod.mineagen.protocol.ActionType;
import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * body.outOfShot: a body with no work of its own leaves the sight of a shooter it cannot walk up to (a drowned in the water, a
 * blaze or ghast in the air), instead of blocking shot after shot until one gets past the shield. Due after one shot that hurt,
 * or the second that reached the body. It only makes default-blaze-cover due earlier; that rule's own cover does the rest.
 */
final class OutOfShot {
	private static final Logger LOGGER = LoggerFactory.getLogger(OutOfShot.class);
	/** The coordinator's rule whose cover this uses. */
	static final String RULE = "default-blaze-cover";
	/** Nearer than this a shooter is struck, not hidden from. */
	static final double OUT_OF_REACH = 5.0D;
	/** With this much open air under it a mob is flying. */
	private static final double AIR_UNDER = 2.0D;
	/** Shots of one mob this close together are one: a blaze shoots three at a time. */
	static final int ONE_VOLLEY_TICKS = 20;
	/** A blaze shoots again about 9 s after its last volley. */
	static final int REMEMBERED_TICKS = 240;
	static final int VOLLEYS = 2;
	/** Damage shows on the health in the same tick; fire takes its first bite within a second. */
	static final int HURT_SHOWS_TICKS = 20;
	/** Ground that gives no lasting cover is not asked again and again: this many goes in a minute. */
	static final int GOES = 3;
	static final int GOES_TICKS = 1200;
	/** Still due and not started after this long, the rule is started anew: a start that waits is kept no longer than this. */
	static final int ASK_AGAIN_TICKS = (int) ReflexScheduler.PENDING_TICKS;

	private static final Map<UUID, Shots> SHOTS = WorldMemory.perWorld(new HashMap<>());

	private OutOfShot() {
	}

	private record Volley(UUID shooter, long tick, float healthBefore) {
	}

	/**
	 * What the rule reads this tick: {@code shooter} to leave the sight of, or null; {@code pause}: false for this one tick, so
	 * the rule starts anew (it fires only when it turns true, and below 11 health it may have been true all along).
	 */
	record Call(Mob shooter, boolean pause) {
		static final Call NONE = new Call(null, false);

		boolean decides(ReflexSpec.Rule rule) {
			return shooter != null && RULE.equals(rule.id());
		}
	}

	private static final class Shots {
		final Deque<Volley> volleys = new ArrayDeque<>();
		final Deque<Long> goes = new ArrayDeque<>();
		boolean hurt;
		boolean covering;
		/** The rule was told to go and has not started: another rule may have the body. */
		boolean asked;
		long askAgain;
	}

	static boolean on() {
		return dev.agaminggod.mineagen.server.Switches.get("body.outOfShot");
	}

	/** A projectile reached the body or its shield; called before the damage. Server thread. */
	static void reached(ServerPlayer player, Entity owner) {
		if (!on() || !(owner instanceof Mob mob) || !outOfReach(player, mob)) return;
		note(SHOTS.computeIfAbsent(player.getUUID(), key -> new Shots()), mob.getUUID(), player.level().getGameTime(), player.getHealth());
	}

	private static void note(Shots shots, UUID shooter, long now, float health) {
		for (Volley volley : shots.volleys) if (volley.shooter().equals(shooter) && now - volley.tick() <= ONE_VOLLEY_TICKS) return;
		shots.volleys.addLast(new Volley(shooter, now, health));
	}

	/** {@code covering}: a cover firing has the body. */
	static Call call(ServerPlayer player, ActionType active, boolean covering) {
		if (!on()) return Call.NONE;
		Shots shots = SHOTS.get(player.getUUID());
		if (shots == null) return Call.NONE;
		long now = player.level().getGameTime();
		if (shots.covering && !covering && shots.asked) LOGGER.info("OUT_OF_SHOT ends at {} at health {}, {}", player.blockPosition().toShortString(), health(player),
				ShelterHold.shooterSees(player) ? "still in sight of a shooter" : "out of sight");
		if (shots.covering && !covering) shots.asked = false;
		boolean started = covering && !shots.covering;
		shots.covering = covering;
		if (covering) {
			// These shots are answered; the next go needs new ones.
			if (started && shots.asked) {
				shots.goes.addLast(now);
				LOGGER.info("OUT_OF_SHOT goes at {} at health {} after {} shot(s){}", player.blockPosition().toShortString(), health(player),
						shots.volleys.size(), shots.hurt ? ", hurt" : "");
			}
			shots.volleys.clear();
			shots.hurt = false;
			return Call.NONE;
		}
		Mob shooter = shooter(player, active, shots, now);
		if (shooter == null) {
			shots.asked = false;
			return Call.NONE;
		}
		boolean pause = !shots.asked || now >= shots.askAgain;
		if (pause) shots.askAgain = now + ASK_AGAIN_TICKS;
		shots.asked = true;
		return new Call(shooter, pause);
	}

	/** The shooter to leave the sight of now, or null. */
	private static Mob shooter(ServerPlayer player, ActionType active, Shots shots, long now) {
		while (!shots.volleys.isEmpty() && now - shots.volleys.getFirst().tick() > REMEMBERED_TICKS) shots.volleys.removeFirst();
		while (!shots.goes.isEmpty() && now - shots.goes.getFirst() > GOES_TICKS) shots.goes.removeFirst();
		if (shots.volleys.isEmpty()) {
			shots.hurt = false;
			return null;
		}
		for (Volley volley : shots.volleys) shots.hurt |= now - volley.tick() <= HURT_SHOWS_TICKS && player.getHealth() < volley.healthBefore();
		if (!judge(shots.volleys.size(), shots.hurt, shots.goes.size(), freeToGo(active))) return null;
		// Whoever fights by hand comes first: walking off turns the back to it.
		if (!ReflexActions.meleeNear(player, ReflexActions.PACK_RANGE).isEmpty()) return null;
		for (Mob mob : ShelterHold.shooters(player)) if (outOfReach(player, mob)) return mob;
		return null;
	}

	static boolean judge(int volleys, boolean hurt, int goesLately, boolean freeToGo) {
		return freeToGo && goesLately < GOES && (volleys >= VOLLEYS || volleys > 0 && hurt);
	}

	/** Between orders, or under a few seconds of hand steering. A walk, a flight and a fight are answers of their own. */
	static boolean freeToGo(ActionType active) {
		return active == null || active == ActionType.CONTROL || active == ActionType.CONTROL_SEQUENCE;
	}

	/** Too far to strike, and swimming or flying: nothing the body can walk up to. */
	static boolean outOfReach(ServerPlayer player, Mob mob) {
		return mob.isAlive() && ThreatPerception.isRanged(mob) && player.distanceTo(mob) > OUT_OF_REACH
				&& (mob.isInWater() || !mob.onGround() && player.level().noBlockCollision(mob, mob.getBoundingBox().expandTowards(0.0D, -AIR_UNDER, 0.0D)));
	}

	private static String health(ServerPlayer player) {
		return String.format(Locale.ROOT, "%.1f", player.getHealth());
	}
}
