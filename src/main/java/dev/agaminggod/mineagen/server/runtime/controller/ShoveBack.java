package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.server.runtime.input.VanillaSprint;
import java.util.Map;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * body.shoveBack: a body hit at a deadly edge gets back onto the floor it was hit from. Crouching does not hold it: a hit
 * lifts the body, and vanilla clips a crouched body at an edge only while it is not moving up. It costs the way back
 * instead, because the pose slows the keys to 0.3 for one more tick after the crouch is let go, and that first tick, still
 * on the ground, is worth more than the rest of the hop. So the body waits upright while something can hit it. Once hit, it
 * holds the keys that bring it down on floor nearest to where it stood, instead of keys toward its last footstep, which lies
 * beside the push when it was walking; it sprints when that is forward, takes the keys from an order that would carry it out,
 * and also turns back from a fall that would only cost it half its life.
 */
final class ShoveBack {
	static boolean ON = dev.agaminggod.mineagen.server.Switches.get("body.shoveBack");
	/** Ticks between two looks for something that can hit. */
	static final int LOOK_TICKS = 4;
	/** Ticks the body stays upright after the last such look: a blaze pauses 5 s between its bursts, a ghast 3. */
	static final int STAY_TICKS = 100;
	/** The edge guard lets a body drift 0.12 before it walks it back; a slide this far must still leave it on its floor. */
	static final double SLIDE = 0.2D;
	/** A fall that takes this part of the health left is turned back from. */
	static final double COSTLY_PART = 0.5D;
	/** Vanilla: a crouched body's keys count 0.3, one using an item 0.2; ground friction 0.6 beside the air's drag; a sprint pushes 0.026 for 0.02 in the air. */
	static final double CROUCHED = 0.3D, USING_ITEM = 0.2D, GROUND_FRICTION = 0.6D, SPRINT_IN_AIR = 1.3D;
	/** A block lower counts like this many blocks aside; any floor comes before none. */
	private static final double LOWER_COSTS = 2.0D, NO_FLOOR_COSTS = 1000.0D;
	private static final int FLIGHT_TICKS = 60;
	private static final Logger LOGGER = LoggerFactory.getLogger("mineagen/shove-back");
	private static final Map<ServerPlayer, Memory> MEMORY = WorldMemory.perBody();

	/** What a body at an edge remembers of what can hit it. Ticks are the body's own count, which starts at 0 again after a death. */
	static final class Memory {
		private static final int NEVER = -1;
		private int looked = NEVER, until = NEVER, upright = NEVER;

		/** Whether something can hit the body now: asked every {@link #LOOK_TICKS}, believed for {@link #STAY_TICKS} after the last yes. */
		boolean threatened(int now, java.util.function.BooleanSupplier hitCanCome) {
			if (now < looked) looked = until = upright = NEVER;
			if (looked == NEVER || now - looked >= LOOK_TICKS) {
				looked = now;
				if (hitCanCome.getAsBoolean()) until = now + STAY_TICKS;
			}
			return until != NEVER && now < until;
		}

		/** Whether this tick begins a stay upright, for the log. */
		boolean begins(int now) {
			boolean begins = upright == NEVER || now - upright > LOOK_TICKS;
			upright = now;
			return begins;
		}
	}

	private ShoveBack() {
	}

	/**
	 * Whether the edge guard leaves its settled body upright. Magma burns an upright body, a moving one could slide off, and one
	 * that hardly stands on its floor any more ({@link #SLIDE}) keeps the crouch, which holds small slides.
	 */
	static boolean standsUpright(ServerPlayer player, boolean settled) {
		if (!settled || !player.onGround() || BrinkGuard.onMagma(player) || slidesOff(player)) return false;
		Memory memory = MEMORY.computeIfAbsent(player, ignored -> new Memory());
		if (!memory.threatened(player.tickCount, () -> hitCanCome(player))) return false;
		if (memory.begins(player.tickCount)) LOGGER.info("SHOVE_BACK upright at an edge at={}", player.blockPosition().toShortString());
		return true;
	}

	/** A slide of {@link #SLIDE} some way takes the whole body off its floor. */
	private static boolean slidesOff(ServerPlayer player) {
		for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++)
			if ((x != 0 || z != 0) && BrinkGuard.unsupported(player, x * SLIDE, z * SLIDE)) return true;
		return false;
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

	/** The keys that bring a hit body back, and the fall they turn it from. {@code floor} is false when by this count no keys reach floor. */
	record Back(BrinkGuard.Fall from, float forward, float strafe, boolean sprint, boolean floor) {
	}

	/** One of the eight ways to press, or none, and whether it lands the body. */
	record Way(int forward, int strafe, boolean floor) {
	}

	/** How the body's next ticks go. {@code firstPush} is what a full key pushes on the ground, {@code air} upright in the air. */
	record Hop(LandHop.Flight flight, boolean grounded, double firstPush, double air, boolean canSprint) {
		/** The flight after a first tick with these keys: on the ground they push more, and its friction takes more. */
		LandHop.Flight begin(LavaStep.Read read, double[] heading, double push) {
			if (!grounded) return flight;
			LandHop.Flight next = flight.next(read, heading, push);
			return new LandHop.Flight(next.box(), next.vx() * GROUND_FRICTION, next.vy(), next.vz() * GROUND_FRICTION, next.fallen(), false);
		}
	}

	/** The way back for a body hit off its floor, or null when neither the hop without keys ({@code keyless}) nor the order's own keys end badly. */
	static Back back(ServerPlayer player, Vec3 footing, boolean unseenAllowed, BrinkGuard.Fall keyless, float forward, float strafe,
			boolean sneak, boolean shield) {
		LandHop.Flight flight = LandHop.flight(player);
		if (flight == null) return null;
		LandHop.Scene seen = LandHop.scene(player, footing, unseenAllowed);
		double life = player.getHealth() + player.getAbsorptionAmount();
		LandHop.Scene scene = new LandHop.Scene(seen.read(), (box, fallen) -> {
			BrinkGuard.Fall deadly = seen.below().at(box, fallen);
			return deadly != null ? deadly : costly(BrinkGuard.hurtingFall(player, ObservedTerrain.of(player), box), fallen, life);
		}, seen.caught(), seen.floorY(), Math.min(seen.health(), life * COSTLY_PART), seen.lavaKills());
		boolean crouched = player.isCrouching(), otherItem = player.isUsingItem() && !shield;
		double slow = (crouched ? CROUCHED : 1.0D) * (otherItem ? USING_ITEM : 1.0D);
		boolean fed = VanillaSprint.enoughFood(player.isPassenger(), player.getFoodData().getFoodLevel(), player.getAbilities().mayfly);
		Hop hop = new Hop(flight, player.onGround(), player.getSpeed() * LandHop.INPUT * slow, LandHop.STEER_AIR * (otherItem ? USING_ITEM : 1.0D),
				fed && !otherItem);
		BrinkGuard.Fall from = keyless != null ? keyless
				: orderEnds(scene, hop, BrinkGuard.worldHeading(player.getYRot(), forward, strafe), LandHop.air(player, sneak));
		if (from == null) return null;
		Way way = best(scene, hop, player.getYRot(), footing);
		return new Back(from, way.forward(), way.strafe(), fed && sprints(way.forward(), crouched, otherItem), way.floor());
	}

	/** Where the order's own keys take a hit body, when that is a bad end. */
	static BrinkGuard.Fall orderEnds(LandHop.Scene scene, Hop hop, double[] heading, double air) {
		return LandHop.end(scene, hop.begin(scene.read(), heading, hop.firstPush()), heading, air);
	}

	/** The way that lands the body nearest to {@code footing}; when none lands it, the one that is nearest as it passes the floor's height. */
	static Way best(LandHop.Scene scene, Hop hop, float yaw, Vec3 footing) {
		Way best = null;
		double nearest = Double.POSITIVE_INFINITY;
		for (int forward = -1; forward <= 1; forward++) for (int strafe = -1; strafe <= 1; strafe++) {
			double[] heading = BrinkGuard.worldHeading(yaw, forward, strafe);
			double air = forward > 0 && hop.canSprint() ? hop.air() * SPRINT_IN_AIR : hop.air();
			LandHop.Flight at = hop.begin(scene.read(), heading, hop.firstPush());
			boolean floor = LandHop.end(scene, at, heading, air) == null;
			// A flight that lands may do so on a ledge below; one that does not is judged where it passes the floor.
			double bottom = floor ? scene.floorY() - LandHop.FOLLOW_DOWN : scene.floorY();
			for (int tick = 0; tick < FLIGHT_TICKS && !at.landed() && (at.vy() > 0.0D || at.box().minY >= bottom); tick++)
				at = at.next(scene.read(), heading, air);
			Vec3 end = at.box().getCenter();
			double off = Math.hypot(end.x - footing.x, end.z - footing.z) + (floor ? LOWER_COSTS * Math.max(0.0D, footing.y - at.box().minY) : NO_FLOOR_COSTS);
			if (best == null || off < nearest) {
				nearest = off;
				best = new Way(forward, strafe, floor);
			}
		}
		return best;
	}

	static void log(ServerPlayer player, Back back) {
		LOGGER.info("SHOVE_BACK hit at an edge at={} below={} drop={} crouched={} floor={} sprint={}", player.blockPosition().toShortString(),
				back.from().below(), back.from().drop(), player.isCrouching(), back.floor(), back.sprint());
	}
}
