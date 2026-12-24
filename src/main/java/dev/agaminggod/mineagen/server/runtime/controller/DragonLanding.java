package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.TraversalType;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.server.Switches;
import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.phases.EnderDragonPhase;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Being where the dragon's head comes down (switch {@code end.meetLanding}). A landing dragon, trailing its breath particles,
 * swings to and fro over the fountain on one line; its flight follows from where it is and how it moves, so a player who
 * knows it reads some seconds ahead on which side the head will be. Off, the body leaves for the dragon once it sits.
 */
public final class DragonLanding {
	private static final Logger LOGGER = LoggerFactory.getLogger(DragonLanding.class);
	/** Vanilla's landing flight speed (DragonLandingPhase.getFlySpeed); its turn speed is 1 at any speed it flies. */
	private static final double FLY_SPEED = 1.5D;
	/** Longer than any descent from the height it flies at. */
	static final int MAX_FLIGHT_TICKS = 400;
	/** The head's middle from the dragon's, and the neck's. */
	static final double HEAD_AHEAD = 6.5D, NECK_AHEAD = 5.5D;
	/** Straight before the head: clear of its contact box and in reach of it (vanilla sword reach 3). */
	static final double STRIKE_OUT = 9.0D;
	/** Clear of the wings while it still swings low over the fountain. */
	static final double HOLD_OUT = 10.8D;
	/** Its wings are past by now (they swept the strike spot no later than 16 ticks before it sat, 51 recorded flights). */
	static final int STEP_IN_TICKS = 15;
	/** Under its path to the other side only while it is still this far from sitting. */
	static final int CROSS_TICKS = 50;
	/** Within this of the fountain's middle the way passes under the dragon. */
	static final double UNDER = 8.0D, ROUND = 12.5D;
	/** A sprint's blocks a tick, and how late the body may still come. */
	static final double RUN = 0.26D;
	static final int LATE_TICKS = 40;
	/** Met no earlier than this, so that most of one firing (20 s) is left for the head. */
	static final int SOONEST_TICKS = 160;
	/** Eye to the head's box: a hand less than the sword's reach. */
	static final double REACH = 2.85D;
	/** The rule's own range counts to the sitting dragon; a landing one is met from this much further. */
	public static final double FURTHER = 12.0D;
	private static final double STANDING = 1.8D, EYE = 1.62D;

	/** The dragon as seen: place, motion a tick, facing and how fast that turns (vanilla's yRotA: ten times degrees a tick). */
	record Flight(double x, double y, double z, double vx, double vy, double vz, double yaw, double turn) { }

	/** Where it will sit, facing {@code yaw}, in {@code ticks}. */
	public record Seat(double x, double y, double z, double yaw, int ticks) {
		/** Unit vector the head points along (the dragon model faces against its yaw). */
		double aheadX() { return Math.sin(Math.toRadians(yaw)); }
		double aheadZ() { return -Math.cos(Math.toRadians(yaw)); }

		AABB head() {
			double hx = x + aheadX() * HEAD_AHEAD, hz = z + aheadZ() * HEAD_AHEAD;
			return new AABB(hx - 0.5D, y - 1.0D, hz - 0.5D, hx + 0.5D, y, hz + 0.5D);
		}

		AABB neck() {
			double nx = x + aheadX() * NECK_AHEAD, nz = z + aheadZ() * NECK_AHEAD;
			return new AABB(nx - 1.5D, y - 1.0D, nz - 1.5D, nx + 1.5D, y + 2.0D, nz + 1.5D);
		}
	}

	private DragonLanding() { }

	public static boolean on() { return Switches.get("end.meetLanding"); }

	/** It comes down to the fountain now: vanilla shows it by the breath particles it trails in this phase only. */
	public static boolean landing(EnderDragon dragon) {
		return dragon.isAlive() && dragon.getPhaseManager().getCurrentPhase().getPhase() == EnderDragonPhase.LANDING;
	}

	/** Where a landing dragon will sit, or null when it is not landing (or has only just begun). */
	static Seat seat(EnderDragon dragon) {
		if (!landing(dragon)) return null;
		Vec3 fountain = dragon.getPhaseManager().getCurrentPhase().getFlyTargetLocation();
		if (fountain == null) return null;
		Vec3 motion = dragon.getDeltaMovement();
		return fly(new Flight(dragon.getX(), dragon.getY(), dragon.getZ(), motion.x, motion.y, motion.z, dragon.getYRot(), dragon.yRotA), fountain);
	}

	/** Vanilla's flight (EnderDragon.aiStep) toward {@code to} until it sits, a block away from it; null when it does not. */
	static Seat fly(Flight from, Vec3 to) {
		double x = from.x(), y = from.y(), z = from.z(), vx = from.vx(), vy = from.vy(), vz = from.vz(), yaw = from.yaw(), turn = from.turn();
		for (int tick = 0; tick < MAX_FLIGHT_TICKS; tick++) {
			double dx = to.x - x, dy = to.y - y, dz = to.z - z;
			double far = dx * dx + dy * dy + dz * dz;
			if (far < 1.0D) return new Seat(x, y, z, yaw, tick);
			double level = Math.sqrt(dx * dx + dz * dz), length = Math.sqrt(far);
			vy += (level > 0.0D ? Mth.clamp(dy / level, -FLY_SPEED, FLY_SPEED) : dy) * 0.01D;
			double sin = Math.sin(Math.toRadians(yaw)), cos = -Math.cos(Math.toRadians(yaw)), slope = Math.sqrt(1.0D + vy * vy);
			double ax = sin / slope, ay = vy / slope, az = cos / slope;
			double aligned = Math.max(((ax * dx + ay * dy + az * dz) / length + 0.5D) / 1.5D, 0.0D);
			if (Math.abs(dx) > 1.0E-5D || Math.abs(dz) > 1.0E-5D) {
				turn = turn * 0.8D + Mth.clamp(Mth.wrapDegrees(180.0D - Math.toDegrees(Math.atan2(dx, dz)) - yaw), -50.0D, 50.0D);
				yaw = Mth.wrapDegrees(yaw + turn * 0.1D);
				sin = Math.sin(Math.toRadians(yaw));
				cos = -Math.cos(Math.toRadians(yaw));
			}
			double near = 2.0D / (far + 1.0D), push = 0.06D * (aligned * near + (1.0D - near));
			vx += sin * push;
			vz += cos * push;
			x += vx;
			y += vy;
			z += vz;
			double speed = Math.sqrt(vx * vx + vy * vy + vz * vz);
			double keep = 0.8D + 0.15D * ((speed < 1.0E-5D ? 0.0D : (vx * ax + vy * ay + vz * az) / speed) + 1.0D) / 2.0D;
			vx *= keep;
			vz *= keep;
			vy *= 0.91D;
		}
		return null;
	}

	/** Its landing is worth running to: the body stands level with the fountain, gets there in time, and sees no crystal left. */
	public static boolean worthMeeting(ServerPlayer player, EnderDragon dragon, ObservationVisibility.Frame frame) {
		Seat seat = seat(dragon);
		if (seat == null || seat.ticks() > SOONEST_TICKS || player.getY() < seat.y() - 8.0D || player.getY() > seat.y() + 3.0D) return false;
		Vec3 spot = out(seat, STRIKE_OUT);
		if (wayTo(player.position(), spot, seat).blocks() / RUN > seat.ticks() + LATE_TICKS) return false;
		for (EndCrystal crystal : player.level().getEntitiesOfClass(EndCrystal.class, player.getBoundingBox().inflate(96.0D), EndCrystal::isAlive))
			if (frame.hasLineOfSight(crystal)) return false;
		return true;
	}

	/** The point this far out before the head (its height is the seat's). */
	static Vec3 out(Seat seat, double blocks) {
		return new Vec3(seat.x() + seat.aheadX() * blocks, seat.y(), seat.z() + seat.aheadZ() * blocks);
	}

	/** Where to walk next toward {@code to} and how far it is in all. */
	record Way(Vec3 next, double blocks) { }

	/** Straight, or round the fountain when the straight way would pass under the dragon as it comes down. */
	static Way wayTo(Vec3 body, Vec3 to, Seat seat) {
		double straight = Math.hypot(to.x - body.x, to.z - body.z);
		double from = Math.atan2(body.z - seat.z(), body.x - seat.x()), goal = Math.atan2(to.z - seat.z(), to.x - seat.x());
		double turn = Math.atan2(Math.sin(goal - from), Math.cos(goal - from));
		double along = straight < 1.0E-6D ? 0.0D
				: Mth.clamp(((seat.x() - body.x) * (to.x - body.x) + (seat.z() - body.z) * (to.z - body.z)) / (straight * straight), 0.0D, 1.0D);
		double passes = Math.hypot(body.x + (to.x - body.x) * along - seat.x(), body.z + (to.z - body.z) * along - seat.z());
		if (passes >= UNDER || Math.abs(turn) < Math.toRadians(40.0D) || seat.ticks() - straight * along / RUN > CROSS_TICKS) return new Way(to, straight);
		double step = Math.copySign(Math.min(Math.abs(turn), Math.toRadians(60.0D)), turn), at = from + step;
		Vec3 next = new Vec3(seat.x() + Math.cos(at) * ROUND, to.y, seat.z() + Math.sin(at) * ROUND);
		return new Way(next, Math.hypot(next.x - body.x, next.z - body.z) + Math.abs(turn - step) * ROUND);
	}

	/** A body at this cell's middle hits the head as it sits, standing clear of its contact boxes. */
	static boolean strikes(Seat seat, double x, double feetY, double z) {
		AABB body = new AABB(x - 0.3D, feetY, z - 0.3D, x + 0.3D, feetY + STANDING + DragonPerchSafety.STEP_MARGIN, z + 0.3D);
		double side = 1.0D + DragonPerchSafety.SIDE_MARGIN + 0.1D;
		return !seat.head().inflate(side, 1.0D, side).intersects(body) && !seat.neck().inflate(side, 1.0D, side).intersects(body)
				&& seat.head().distanceToSqr(new Vec3(x, feetY + EYE, z)) <= REACH * REACH;
	}

	/** Seen ground nearest {@code to} within {@code within} blocks of it; with {@code strike} only where the head is in reach. */
	static GridPosition ground(WalkabilityView view, Vec3 to, double within, Seat seat, boolean strike) {
		GridPosition best = null;
		double nearest = within;
		int reach = (int) Math.ceil(within), cx = Mth.floor(to.x), cz = Mth.floor(to.z), top = Mth.floor(seat.y()) - 1;
		for (int dx = -reach; dx <= reach; dx++) for (int dz = -reach; dz <= reach; dz++) {
			double x = cx + dx + 0.5D, z = cz + dz + 0.5D, off = Math.hypot(x - to.x, z - to.z);
			if (off >= nearest) continue;
			for (int y = top; y >= top - 7; y--) {
				GridPosition cell = new GridPosition(cx + dx, y, cz + dz);
				if (view.traversalAt(cell) != TraversalType.WALK) continue;
				if (!strike || strikes(seat, x, y, z)) {
					best = cell;
					nearest = off;
				}
				break;
			}
		}
		return best;
	}

	/** One landing met: runs to the side the head comes down on, waits clear of the wings, and steps up to it as it sits. */
	public static final class Meeting {
		/** Ground this near the point aimed at will do. */
		private static final double GROUND_WITHIN = 4.0D;
		/** The spot moved this far is a new walk. */
		private static final double NEW_WALK = 1.5D;
		private static final double STEPS = 3.0D;
		private static final long WALK_MS = 15_000L;
		/** No new way search every tick when there is none. */
		private static final long WALK_AGAIN_MS = 400L;
		private final CombatInputLease input = new CombatInputLease();
		private ServerNavigationController walk;
		private Vec3 walkingTo;
		private long walkAgainAt;
		private Seat last;
		private Seat first;
		private int ticks;
		private double startDistance;

		/** One tick of it; what the body does, or null when the dragon is not landing any more. */
		public String tick(ServerPlayer player, EnderDragon dragon, long now) {
			if (!landing(dragon)) return null;
			// Out of sight it keeps to what it last saw.
			Seat seat = seen(player, dragon) ? seat(dragon) : last == null ? null
					: new Seat(last.x(), last.y(), last.z(), last.yaw(), Math.max(0, last.ticks() - 1));
			if (seat == null) return null;
			if (first == null) {
				first = seat;
				startDistance = Math.hypot(player.getX() - seat.x(), player.getZ() - seat.z());
			}
			last = seat;
			ticks++;
			ObservedTerrain view = ObservedTerrain.of(player);
			boolean in = seat.ticks() <= STEP_IN_TICKS;
			GridPosition strike = ground(view, out(seat, STRIKE_OUT), GROUND_WITHIN, seat, true);
			GridPosition hold = in ? strike : ground(view, out(seat, HOLD_OUT), GROUND_WITHIN, seat, false);
			GridPosition cell = hold == null ? strike : hold;
			Vec3 goal = cell == null ? out(seat, in ? STRIKE_OUT : HOLD_OUT) : new Vec3(cell.x() + 0.5D, cell.y(), cell.z() + 0.5D);
			Way way = wayTo(player.position(), goal, seat);
			Vec3 next = way.next();
			if (next != goal) {
				GridPosition round = ground(view, next, GROUND_WITHIN, seat, false);
				if (round != null) next = new Vec3(round.x() + 0.5D, round.y(), round.z() + 0.5D);
			}
			double off = Math.hypot(next.x - player.getX(), next.z - player.getZ());
			boolean level = cell != null && next == goal && Math.abs(player.getY() - goal.y) < 0.6D && player.onGround();
			if (level && off <= STEPS) step(player, seat, view, next, off);
			else run(player, next, now);
			return off < 0.5D ? "waiting where its head comes down" : "going to where its head comes down";
		}

		private static boolean seen(ServerPlayer player, EnderDragon dragon) {
			for (var part : dragon.getSubEntities()) if (player.hasLineOfSight(part)) return true;
			return false;
		}

		private void run(ServerPlayer player, Vec3 next, long now) {
			if (walk != null && walkingTo.distanceTo(next) > NEW_WALK) {
				walk.cancel(player);
				walk = null;
			}
			if (walk == null) {
				if (now < walkAgainAt) return;
				input.release();
				walkingTo = next;
				walk = new ServerNavigationController(next, 0.6D, true, now, WALK_MS, true);
			}
			if (walk.tick(player, now).state() != ServerController.State.RUNNING) {
				walk.cancel(player);
				walk = null;
				walkAgainAt = now + WALK_AGAIN_MS;
			}
		}

		/** The last steps by hand, eyes on where the head will be. */
		private void step(ServerPlayer player, Seat seat, ObservedTerrain view, Vec3 to, double off) {
			if (walk != null) walk.cancel(player);
			walk = null;
			Vec3 look = seat.head().getCenter().subtract(player.getEyePosition());
			float yaw = AgentInputStates.turnYaw(player.getYRot(), Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(-look.x, look.z))));
			float pitch = AgentInputStates.turnPitch(player.getXRot(), Mth.clamp((float) -Math.toDegrees(Math.atan2(look.y, Math.hypot(look.x, look.z))), -90.0F, 90.0F));
			pitch = EndermanGaze.clearStepPitch(player, yaw, pitch);
			float[] keys = off < 0.25D ? new float[]{0.0F, 0.0F} : BrinkGuard.keysToward(yaw, to.x - player.getX(), to.z - player.getZ());
			double[] way = BrinkGuard.worldHeading(yaw, keys[0], keys[1]);
			// A step without seen level ground under it is not taken by hand.
			if (off >= 0.25D && !view.isTraversable(new GridPosition(Mth.floor(player.getX() + way[0] * 0.6D), Mth.floor(player.getY() + 0.2D), Mth.floor(player.getZ() + way[1] * 0.6D))))
				keys = new float[]{0.0F, 0.0F};
			int slot = CombatPlanning.bestWeaponSlot(HotbarWeapons.candidates(player), player.getInventory().getSelectedSlot());
			input.apply(player, new AgentInputState(keys[0], keys[1], false, false, false, false, false, yaw, pitch, slot, InteractionHand.MAIN_HAND));
		}

		/** The meeting is over (the dragon sits, or something else has the body): lets go of the keys and says how it went. */
		public void end(ServerPlayer player, EnderDragon dragon) {
			if (walk != null) walk.cancel(player);
			walk = null;
			input.release();
			if (first == null) return;
			boolean sits = dragon != null && dragon.isAlive() && dragon.getPhaseManager().getCurrentPhase().isSitting();
			LOGGER.info("[meet-landing] {} saw it come down {} ticks ahead from {} blocks out, {} ticks on the way; {} {} blocks from the fountain, {} degrees off its head; the first look was {} degrees off",
					player.getGameProfile().name(), first.ticks(), Math.round(startDistance), ticks, sits ? "it sat with the body" : "left with the body",
					String.format(java.util.Locale.ROOT, "%.1f", Math.hypot(player.getX() - last.x(), player.getZ() - last.z())),
					Math.round(bearingOff(player, sits ? dragon.getYRot() : last.yaw(), last)),
					sits ? String.valueOf(Math.round(Math.abs(Mth.wrapDegrees(first.yaw() - dragon.getYRot())))) : "?");
			first = null;
		}

		private static double bearingOff(ServerPlayer player, double yaw, Seat seat) {
			double body = Math.toDegrees(Math.atan2(player.getX() - seat.x(), -(player.getZ() - seat.z())));
			return Math.abs(Mth.wrapDegrees(body - yaw));
		}
	}
}
