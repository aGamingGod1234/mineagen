package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import dev.agaminggod.mineagen.server.runtime.input.InputLease;
import dev.agaminggod.mineagen.server.runtime.input.InputOwner;
import dev.agaminggod.mineagen.server.runtime.input.LeasedServerInputController;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * animal job ride: takes the bot's own horse, donkey, mule or camel, else a wild one, breaks it in, saddles it, gets on and
 * rides to the place, where it gets off. Without a place it stays in the saddle.
 */
public final class ServerRideController extends ServerAnimalController {
	private static final double ARRIVED = 2.5D;
	/** This close with no nearer way counts as there. */
	private static final double ALMOST_THERE = 8.0D;
	/** Off by more than this the horse is turned before it is urged on. */
	private static final float FACING = 35.0F;
	private static final int REPLAN_TICKS = 20, AIM_TICKS = 3, STILL_TICKS = 20, NO_GAIN_TICKS = 1_200, MOST_STUCK = 12, MOST_NO_COURSE = 4;
	private static final double GAIN = 4.0D;
	private static final long SLICE_NANOS = 1_500_000L;
	// All bots' courses share one slice of a server tick.
	private static int slicedTick;
	private static long slicedNanos;

	private Mob mount;
	private boolean broken;
	private int saddling, mounting;
	private InputLease lease;
	private LeasedServerInputController inputs;
	private final Map<BlockPos, BlockState> ground = new HashMap<>();
	private final Set<GridPosition> blocked = new HashSet<>();
	private final List<GridPosition> tried = new ArrayList<>();
	private RideCourse search;
	private MinecraftNavigationWorld searchWorld;
	private RideCourse.Course course;
	private int cursor, aim, rideTicks, replanAt, stillSince, gainedAt, stuck, noCourse;
	private Vec3 stillAt, riddenFrom;
	private double nearest = Double.POSITIVE_INFINITY, ridden;

	ServerRideController(AnimalJobs.Order order, long now, FarmJobs.Hands hands) {
		super(order, null, now, hands);
	}

	@Override
	boolean wanted(ServerPlayer player, Mob animal) {
		return AnimalPlan.STEERED.contains(id(animal)) && !animal.isBaby() && (!animal.isVehicle() || animal == player.getVehicle());
	}

	/** In the saddle a mob is left behind; a hit still ends the ride. */
	@Override
	boolean stopsForMobs(ServerPlayer player) {
		return !player.isPassenger();
	}

	@Override
	TickResult next(ServerPlayer player, long now) {
		if (mount == null) {
			if (player.getVehicle() instanceof Mob under && wanted(player, under) && (order.type() == null || order.type().equals(id(under)))) {
				seen.put(under.getUUID(), under.position());
				mount = under;
			} else if (player.isPassenger()) {
				player.stopRiding();
				return running();
			} else mount = pick(player, Comparator.<Mob>comparingInt(animal -> ready(player, animal)).thenComparing(nearest(player)));
			if (mount == null) return noneLeft(order.type() == null ? "grown horse, donkey, mule or camel" : "grown " + name());
			target = mount.getUUID();
		}
		if (!mount.isAlive()) return stop(player, "MOUNT_LOST", "The " + name(mount) + " died");
		boolean seated = player.getVehicle() == mount;
		if (!mount.isSaddled() && slotOf(player, item("minecraft:saddle")) < 0) return shortOf("NO_SADDLE", "no saddle in the bag for the " + name(mount) + " (3 leather and 1 iron ingot make one)");
		if (mount instanceof AbstractHorse horse && !horse.isTamed()) {
			broken = true;
			return after(breakIn(player, horse, now));
		}
		if (!mount.isSaddled()) {
			if (seated) {
				player.stopRiding();
				return running();
			}
			if (saddling >= 5) return after(give(mount, "does not take the saddle"));
			Click click = click(player, mount, item("minecraft:saddle"), now);
			if (click == Click.DONE) saddling++;
			return after(click);
		}
		if (!seated) {
			if (riddenFrom != null) return stop(player, "MOUNT_LOST", String.format(Locale.ROOT, "Off the %s after %.0f blocks", name(mount), ridden));
			if (find(player, target) == null) return after(give(mount, "went out of sight"));
			if (mounting >= 5) return after(give(mount, "does not let the body on"));
			Click click = click(player, mount, null, now);
			if (click == Click.DONE) mounting++;
			return after(click);
		}
		if (riddenFrom == null) {
			LOGGER.info("ANIMAL mounted {} {} tame={} mounts={}", id(mount), mount.getUUID(), !broken, mountsOf(mount));
			own(player, mount);
		}
		return order.to() == null ? mounted(player, now) : ride(player, now);
	}

	private TickResult after(Click click) {
		if (click == Click.GONE) mount = null;
		return running();
	}

	/** One to ride off on at once first, then a tame one, a wild one last. */
	private static int ready(ServerPlayer player, Mob animal) {
		if (mine(player, animal)) return animal.isSaddled() ? 0 : 1;
		return tame(animal) || "minecraft:camel".equals(id(animal)) ? 2 : 3;
	}

	private static String name(Mob animal) {
		return id(animal).replace("minecraft:", "");
	}

	private TickResult mounted(ServerPlayer player, long now) {
		return TickResult.succeeded("ANIMAL_MOUNTED", "in the saddle of a " + name(mount) + " " + mount.getUUID() + (broken ? ", tamed on the way" : "")
				+ String.format(Locale.ROOT, " in %.0f s", seconds(now)) + "; ride with x,y,z goes somewhere on it, dismount gets off" + leftAlone());
	}

	private TickResult ride(ServerPlayer player, long now) {
		Vec3 at = mount.position(), to = Vec3.atBottomCenterOf(order.to());
		int tall = (int) Math.ceil(mount.getBbHeight() + 1.2F);
		if (rideTicks++ == 0) {
			riddenFrom = stillAt = at;
			gainedAt = stillSince = 0;
		}
		ridden += Math.hypot(at.x - riddenFrom.x, at.z - riddenFrom.z);
		riddenFrom = at;
		double left = Math.hypot(to.x - at.x, to.z - at.z);
		if (left < nearest - GAIN) {
			nearest = left;
			gainedAt = rideTicks;
		}
		if (left <= ARRIVED + 0.5D && Math.abs(at.y - to.y) <= 3.5D) return getOff(player, now, left);
		if (rideTicks - gainedAt > NO_GAIN_TICKS) return noWay(player, now, left, "a minute without getting closer");
		if (rideTicks % 40 == 1) WayOn.remember(player, ground);
		MinecraftNavigationWorld world = new MinecraftNavigationWorld(player.level(), player).withWalkedGround(ground);
		if (search == null && (course == null || rideTicks >= replanAt)) {
			GridPosition start = RideCourse.from(world, at.x, at.y, at.z, tall);
			if (start == null) {
				if (++noCourse > MOST_NO_COURSE * REPLAN_TICKS) return noWay(player, now, left, penned() ? "a fence round it" : "no room to go anywhere");
				return turnAbout(player);
			}
			searchWorld = world;
			search = new RideCourse(start, tall, to.x, to.y, to.z, ARRIVED, blocked, tried);
		}
		if (search != null && advances(player)) {
			RideCourse.Course found = search.course();
			search = null;
			replanAt = rideTicks + REPLAN_TICKS;
			if (found == null || found.cells().size() < 2 && found.end() != RideCourse.End.ARRIVES) {
				course = null;
				// Nothing beyond what is seen: look about before giving up.
				if (++noCourse > MOST_NO_COURSE) return noWay(player, now, left, penned() ? "a fence round it" : "no way on that a horse fits through");
			} else {
				if (found.end() != RideCourse.End.NEAREST) noCourse = 0;
				if (!keeps(world, found, tall)) {
					course = found;
					cursor = aim = 0;
				}
			}
		}
		if (course == null) return turnAbout(player);
		List<GridPosition> way = course.cells();
		while (cursor < way.size() - 1 && off(at, way.get(cursor + 1)) <= off(at, way.get(cursor))) cursor++;
		if (cursor >= way.size() - 1 && off(at, course.last()) < 1.5D) {
			if (course.end() == RideCourse.End.NEAREST && ++noCourse > MOST_NO_COURSE) return noWay(player, now, left, penned() ? "a fence round it" : "no nearer way that a horse fits through");
			if (course.end() == RideCourse.End.GOES_ON) tried.add(course.last());
			course = null;
			return turnAbout(player);
		}
		if (rideTicks % AIM_TICKS == 0 || aim <= cursor) aim = RideCourse.aimAt(world, way, at.x, at.z, Math.min(cursor + 1, way.size() - 1), 8, tall);
		if (at.distanceTo(stillAt) > 0.6D) {
			stillAt = at;
			stillSince = rideTicks;
		} else if (rideTicks - stillSince > STILL_TICKS) {
			if (++stuck > MOST_STUCK) return noWay(player, now, left, "stuck");
			LOGGER.info("ANIMAL ride stuck at {} before {}", at, way.get(Math.min(cursor + 1, way.size() - 1)));
			blocked.add(way.get(Math.min(cursor + 1, way.size() - 1)));
			course = null;
			stillSince = rideTicks;
			return running();
		}
		GridPosition toward = way.get(aim);
		float want = (float) Math.toDegrees(Math.atan2(-(toward.x() - at.x), toward.z() - at.z));
		steer(player, want, Math.abs(AgentInputStates.shortestAngleDelta(player.getYRot(), want)) <= FACING);
		return running();
	}

	/** Whether the horse stays on the course it follows: of two ways past sight that look alike it takes one and keeps to it. */
	private boolean keeps(MinecraftNavigationWorld world, RideCourse.Course found, int tall) {
		if (course == null || course.end() != RideCourse.End.GOES_ON || found.end() != RideCourse.End.GOES_ON || course.cells().size() - cursor <= 6) return false;
		double rest = 0.0D;
		for (int next = cursor + 1; next < course.cells().size(); next++) {
			GridPosition from = course.cells().get(next - 1), at = course.cells().get(next);
			if (blocked.contains(at) || !RideCourse.stands(world, at.x(), at.y(), at.z(), tall)) return false;
			rest += Math.hypot(at.x() - from.x(), at.z() - from.z());
		}
		return found.cells().size() + RideCourse.UNSEEN_PRICE * found.left() > rest + RideCourse.UNSEEN_PRICE * course.left() - 12.0D;
	}

	private boolean advances(ServerPlayer player) {
		int tick = player.level().getServer().getTickCount();
		if (tick != slicedTick) {
			slicedTick = tick;
			slicedNanos = 0L;
		}
		long from = System.nanoTime(), budget = SLICE_NANOS - slicedNanos;
		// Whoever comes last in a full tick still gets a few steps.
		int[] steps = {0};
		search.advance(searchWorld, () -> ++steps[0] > 8 && System.nanoTime() - from >= budget);
		slicedNanos += System.nanoTime() - from;
		return search.finished();
	}

	private boolean penned() {
		BlockPos at = mount.blockPosition();
		return AnimalPlan.penned(at, cell -> {
			BlockState state = ground.get(cell);
			if (state == null) return AnimalPlan.Ground.UNKNOWN;
			return fence(state) ? AnimalPlan.Ground.FENCE : state.getCollisionShape(mount.level(), cell).isEmpty() ? AnimalPlan.Ground.OPEN : AnimalPlan.Ground.SOLID;
		});
	}

	private static double off(Vec3 at, GridPosition cell) {
		return Math.hypot(cell.x() - at.x, cell.z() - at.z);
	}

	/** Stands and turns, to see what is round it. */
	private TickResult turnAbout(ServerPlayer player) {
		steer(player, player.getYRot() + 20.0F, false);
		stillSince = rideTicks;
		return running();
	}

	private void steer(ServerPlayer player, float yaw, boolean forward) {
		if (inputs == null) inputs = AgentInputRuntime.controller(player);
		var agent = lease == null ? AgentInputRuntime.requireAgentId(player) : lease.agentId();
		lease = inputs.acquireOrReuse(agent, InputOwner.NAVIGATION, 100, lease);
		inputs.apply(lease, new AgentInputState(forward ? 1.0F : 0.0F, 0.0F, false, false, false, false, false,
				AgentInputStates.turnYaw(player.getYRot(), yaw), AgentInputStates.turnPitch(player.getXRot(), 15.0F), player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
	}

	private void letGo() {
		if (lease != null) {
			try {
				inputs.release(lease);
			} catch (LeasedServerInputController.StaleInputLeaseException ignored) {
				// A lifecycle clear may already have ended every lease.
			}
		}
		lease = null;
		inputs = null;
	}

	private TickResult getOff(ServerPlayer player, long now, double left) {
		letGo();
		player.stopRiding();
		LOGGER.info("ANIMAL rode {} blocks in {} s, {} from the target, stuck {}", Math.round(ridden), Math.round(rideTicks / 20.0D), Math.round(left), stuck);
		return TickResult.succeeded("RIDE_ARRIVED", facts(player) + String.format(Locale.ROOT, " in %.0f s, got off %.0f blocks from %s; the %s %s stands here", seconds(now), left, cell(order.to()), name(mount), mount.getUUID()) + leftAlone());
	}

	/** Close enough it gets off and says so; else it stays in the saddle and the order fails. */
	private TickResult noWay(ServerPlayer player, long now, double left, String why) {
		if (left <= ALMOST_THERE && Math.abs(mount.getY() - order.to().getY()) <= 4.0D) return getOff(player, now, left);
		LOGGER.info("ANIMAL no riding way: {} at {} after {} blocks, {} left", why, mount.position(), Math.round(ridden), Math.round(left));
		String open = why.startsWith("a fence") ? "; a horse needs an opening two blocks wide" : "; dismount and travel_to goes the rest on foot";
		return stop(player, "NO_RIDING_WAY", String.format(Locale.ROOT, "Still %.0f blocks from %s, %s", left, cell(order.to()), why) + open);
	}

	@Override
	public void cancel(ServerPlayer player) {
		letGo();
		search = null;
		course = null;
		super.cancel(player);
	}

	@Override
	TickResult finish(ServerPlayer player, long now) {
		if (shortWhy == null) noneLeft("horse to ride");
		return TickResult.failed(shortCode, shortWhy + leftAlone(), progress());
	}

	@Override
	String facts(ServerPlayer player) {
		if (riddenFrom == null) return broken && mount instanceof AbstractHorse horse && horse.isTamed() ? "tamed the " + name(mount) : "";
		return (broken ? "tamed a " + name(mount) + " and " : "") + "rode " + Math.round(ridden) + " blocks on " + (broken ? "it" : "a " + name(mount)) + (player.isPassenger() ? ", still in the saddle" : "");
	}

	@Override
	double progress() {
		return riddenFrom == null || order.to() == null ? 0.0D : Math.min(0.99D, ridden / Math.max(1.0D, ridden + Math.min(nearest, 1.0e6D)));
	}
}
