package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.VoidColumn;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * body.landHop: a body in the air whose keys carry it down over a deadly drop is steered onto floor it can still reach.
 * The edge guard stops a walk at the lip and judges a jump before take-off; nothing watched the flight itself, where a hop
 * slides along a wall past the end of the floor, or loses its keys halfway.
 */
final class LandHop {
	static boolean ON = dev.agaminggod.mineagen.server.Switches.get("body.landHop");
	/** Ticks the body's own keys get while floor stays in reach after them: a walker often turns in the air by itself. */
	static final int WAIT_TICKS = 2;
	/** How far (blocks) the feet must overlap the floor for a landing to count. */
	static final double GRIP = 0.08D;
	/** Blocks below the take-off floor to which the flight is followed; under that the straight fall is judged. */
	static final double FOLLOW_DOWN = 4.0D;
	/** Damage that is no reason to steer unless it kills: what a hop down a planned drop (three blocks) can cost, or such a hop would be begun for ever. */
	static final double SMALL_FALL = 3.0D;
	private static final int MAX_TICKS = 60;
	private static final double[] NONE = {0.0D, 0.0D};

	private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("mineagen");

	private LandHop() {
	}

	/** One line each time the rule acts, in every game: {@code steered}, {@code refused} (a jump not begun), {@code stopped} (a step not taken) or {@code landed}. */
	static void log(ServerPlayer player, String what, BrinkGuard.Fall fall) {
		LOGGER.info("LAND_HOP {} {} at={} v={} below={}", player.getName().getString(), what, player.position(), player.getDeltaMovement(),
				fall == null ? "floor" : fall.below() + " " + fall.drop());
	}

	/** What a body meets that leaves the followed flight at {@code box}, having fallen {@code fallen} blocks; null when it lives. */
	@FunctionalInterface
	interface Below {
		BrinkGuard.Fall at(AABB box, double fallen);
	}

	/** Water or a hold (ladder, vine) at the feet: the flight ends there without harm. */
	@FunctionalInterface
	interface Caught {
		boolean at(AABB box);
	}

	/** The place a flight is judged in. {@code health} is what a fall may take, {@code floorY} the take-off floor. */
	record Scene(LavaStep.Read read, Below below, Caught caught, double floorY, double health, boolean lavaKills) {
	}

	/** An airborne body before its next tick of vanilla motion. */
	record Flight(AABB box, double vx, double vy, double vz, double fallen, boolean landed) {
		/** One tick with the keys' push {@code (heading * air)}: up or down first, then the larger side, each up to the block in the way. */
		Flight next(LavaStep.Read read, double[] heading, double air) {
			double dx = vx + heading[0] * air, dz = vz + heading[1] * air;
			double dy = LavaStep.clip(read, box, 0.0D, 0.0D, 0.0D, 1, vy, 0.0D);
			AABB at = box.move(0.0D, dy, 0.0D);
			boolean zFirst = Math.abs(dx) < Math.abs(dz);
			for (int axis = 0; axis < 2; axis++) {
				boolean alongX = (axis == 0) != zFirst;
				double want = alongX ? dx : dz;
				if (want == 0.0D) continue;
				double moved = LavaStep.clip(read, at, 0.0D, 0.0D, 0.0D, alongX ? 0 : 2, want, 0.0D);
				at = at.move(alongX ? moved : 0.0D, 0.0D, alongX ? 0.0D : moved);
				if (moved != want) {
					if (alongX) dx = 0.0D;
					else dz = 0.0D;
				}
			}
			boolean stopped = dy != vy;
			boolean floor = stopped && vy < 0.0D && LavaStep.blocked(read, grip(at).move(0.0D, -0.05D, 0.0D), 0.0D);
			return new Flight(at, dx * LavaStep.AIR_DRAG, ((stopped ? 0.0D : vy) - LavaStep.GRAVITY) * LavaStep.VERTICAL_DRAG, dz * LavaStep.AIR_DRAG,
					fallen + Math.max(0.0D, -dy), floor);
		}
	}

	/** The part of the box that must have floor under it to hold the body: all but {@link #GRIP} at each side. */
	static AABB grip(AABB box) {
		return box.inflate(-GRIP, 0.0D, -GRIP);
	}

	/** The damage that is too much for a body with this much health: half of it. */
	static double mayLose(double health) {
		return Math.max(Math.min(health, SMALL_FALL), health * dev.agaminggod.mineagen.server.perception.ThreatPerception.HOP_FALL_SHARE);
	}

	/**
	 * What a step off the floor to {@code over} costs when it costs too much (see {@link #mayLose}), or null: the edge guard itself
	 * stops only a fall that takes all the health there is. Water, a ladder or a vine under the edge carries the body down.
	 */
	static BrinkGuard.Fall costlyStep(ServerPlayer player, dev.agaminggod.mineagen.client.navigation.WalkabilityView world, AABB over) {
		var level = player.level();
		if (player.hasEffect(net.minecraft.world.effect.MobEffects.SLOW_FALLING)
				|| level.getBlockState(BlockPos.containing(over.getCenter().x, over.minY - 0.5D, over.getCenter().z)).is(net.minecraft.tags.BlockTags.CLIMBABLE)) return null;
		BrinkGuard.Fall fall = BrinkGuard.fall(world, over, level.getMinY(), (x, y, z) -> VoidColumn.below(level, x, y, z), player.fallDistance,
				mayLose(player.getHealth() + player.getAbsorptionAmount()), true);
		return fall != null && "drop".equals(fall.below()) ? fall : null;
	}

	/** Whether the box touches an End portal or gateway: it takes the body before anything under it (a stronghold's lava) can. */
	static boolean portal(LavaStep.Read read, AABB box) {
		AABB body = box.deflate(1.0E-3D);
		for (BlockPos at : BlockPos.betweenClosed(BlockPos.containing(body.minX, body.minY, body.minZ), BlockPos.containing(body.maxX, body.maxY, body.maxZ))) {
			var state = read.at(at.getX(), at.getY(), at.getZ());
			if (state != null && (state.is(net.minecraft.world.level.block.Blocks.END_PORTAL) || state.is(net.minecraft.world.level.block.Blocks.END_GATEWAY))) return true;
		}
		return false;
	}

	/** The deadly end of a flight with these keys held, or null when it comes down on floor, in water or on a hold. */
	static BrinkGuard.Fall end(Scene scene, Flight flight, double[] heading, double air) {
		for (int tick = 0; tick < MAX_TICKS && !flight.landed(); tick++) {
			flight = flight.next(scene.read(), heading, air);
			if (portal(scene.read(), flight.box())) return null;
			if (LavaStep.touched(scene.read(), flight.box()) != null) return scene.lavaKills() ? new BrinkGuard.Fall("lava", (int) flight.fallen()) : null;
			if (scene.caught().at(flight.box())) return null;
			if (!flight.landed() && flight.box().minY < scene.floorY() - FOLLOW_DOWN) return scene.below().at(flight.box(), flight.fallen());
		}
		double damage = flight.fallen() - 3.0D;
		return flight.landed() && damage > 0.0D && damage >= scene.health() ? new BrinkGuard.Fall("drop", (int) flight.fallen()) : null;
	}

	/** The heading among {@code headings} that lands the body, the nearest to where it goes now, or null. */
	static double[] landing(Scene scene, Flight flight, double[][] headings, double air) {
		double[] best = null;
		double bestAlong = Double.NEGATIVE_INFINITY;
		for (double[] heading : headings) {
			double along = heading[0] * flight.vx() + heading[1] * flight.vz();
			if (along > bestAlong && end(scene, flight, heading, air) == null) {
				best = heading;
				bestAlong = along;
			}
		}
		return best;
	}

	/** The deadly end of a jump that no keys can bring down on floor any more, or null: such a jump is not begun. */
	static BrinkGuard.Fall doomed(Scene scene, AABB box, double[] launch, double[] keys, double keysAir, double[][] headings, double air) {
		Flight flight = new Flight(box, launch[0], LavaStep.JUMP_VELOCITY, launch[1], 0.0D, false).next(scene.read(), NONE, 0.0D);
		BrinkGuard.Fall end = end(scene, flight, keys, keysAir);
		return end != null && landing(scene, flight, headings, air) == null ? end : null;
	}

	/** Whether floor is still in reach after the body's own keys had {@link #WAIT_TICKS} more ticks. */
	static boolean canWait(Scene scene, Flight flight, double[] keys, double keysAir, double[][] headings, double air) {
		for (int tick = 0; tick < WAIT_TICKS; tick++) {
			flight = flight.next(scene.read(), keys, keysAir);
			if (flight.landed() || LavaStep.touched(scene.read(), flight.box()) != null) return false;
		}
		return landing(scene, flight, headings, air) != null;
	}

	/** The scene around this body now. */
	static Scene scene(ServerPlayer player, Vec3 footing, boolean unseenAllowed) {
		var level = player.level();
		boolean fireResistant = HazardExits.fireResistant(player), nether = level.dimension() == net.minecraft.world.level.Level.NETHER;
		double health = mayLose(player.getHealth() + player.getAbsorptionAmount());
		Below below = (box, fallen) -> {
			BrinkGuard.Fall fall = BrinkGuard.fall(ObservedTerrain.of(player), box, level.getMinY(),
					(x, y, z) -> VoidColumn.below(level, x, y, z), fallen, health, true);
			if (fall != null && fall.unknown() && unseenAllowed) return null;
			return BrinkGuard.refusedForEverySource(fall, nether, fireResistant) ? fall : null;
		};
		Caught caught = box -> {
			var state = level.getBlockState(BlockPos.containing(box.getCenter().x, box.minY + 1.0E-3D, box.getCenter().z));
			return state.getFluidState().is(net.minecraft.tags.FluidTags.WATER) || state.is(net.minecraft.tags.BlockTags.CLIMBABLE);
		};
		return new Scene((x, y, z) -> level.getBlockState(new BlockPos(x, y, z)), below, caught,
				footing == null ? player.getY() : Math.min(footing.y, player.getY()), health, !fireResistant);
	}

	/** This body's flight now, or null while an effect holds it up or lifts it. */
	static Flight flight(ServerPlayer player) {
		if (player.hasEffect(net.minecraft.world.effect.MobEffects.LEVITATION) || player.hasEffect(net.minecraft.world.effect.MobEffects.SLOW_FALLING)) return null;
		Vec3 motion = player.getDeltaMovement();
		return new Flight(player.getBoundingBox(), motion.x, motion.y, motion.z, player.fallDistance, false);
	}

	/** What the held keys push in the air: less while an item is in use or the body sneaks, none without keys. */
	static double air(ServerPlayer player, boolean sneak) {
		return BrinkGuard.jumpAirControl(player.isSprinting()) * INPUT * (player.isUsingItem() ? 0.2D : sneak ? 0.3D : 1.0D);
	}

	/** Vanilla takes 0.98 of a held key. */
	static final double INPUT = 0.98D;
	/** The push of the keys this rule holds: upright, no sprint counted. */
	static final double STEER_AIR = BrinkGuard.jumpAirControl(false) * INPUT;

	/** The nine things the keys can do under this yaw: eight ways and none. */
	static double[][] headings(float yaw) {
		double[][] ways = new double[9][];
		int at = 0;
		for (int forward = -1; forward <= 1; forward++) for (int strafe = -1; strafe <= 1; strafe++) ways[at++] = BrinkGuard.worldHeading(yaw, forward, strafe);
		return ways;
	}
}
