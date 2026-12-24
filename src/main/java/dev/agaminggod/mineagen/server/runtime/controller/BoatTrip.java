package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.runtime.ArmSwing;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.item.BoatItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * What a player with a boat in the bag does at wide water: puts it down, rows, gets out at the landing that leaves the
 * shortest trip and takes the boat along. {@link ServerTravelController} runs it and keeps every stop of its own.
 */
final class BoatTrip {
	private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(BoatTrip.class);
	/** The body's keys, lent by the trip that runs this. */
	interface Body {
		void look(float yaw, float pitch);
		/** Paddles: {@code turn} 1 right, -1 left. */
		void row(float yaw, float pitch, boolean forward, int turn);
		/** Brings the item in this slot to the hand; false when it cannot. */
		boolean hold(int slot);
		void stop();
		/** Whether the target's height allows arriving where the body is. */
		boolean levelWithTarget();
	}
	/** ARRIVED: at the target, still seated. DONE: out of the boat. GAVE_UP: no use of a boat here; the trip goes on without. */
	enum Result { RUNNING, ARRIVED, DONE, GAVE_UP }
	private enum Step { LAUNCH, BOARD, ROW, LAND, BREAK, FETCH, COLLECT }

	/** Seconds a block takes: swum, walked, rowed; and putting the boat down and taking it up again. */
	static final double SWIM = 0.5D, WALK = 0.2D, ROW = 0.125D, HANDLING = 8.0D;
	/** A boat has to save this many seconds. */
	static final double WORTH = 3.0D;
	private static final double SEAT_REACH = 2.9D, HALF_BOAT = 0.69D, WATER_TOP = 0.88D;
	/** A boat put down has to bring the trip this much closer. */
	private static final double GAIN = 8.0D;
	/** Near a landing the mobs on it count again. */
	private static final double OFF_SHORE = 12.0D;
	/** The bot goes back this far for its own boat. */
	private static final double FETCH = 16.0D;
	/** The boat each bot put down and has not taken up again, by the bot's id: the only one it breaks up, in whichever order it lands. */
	private static final Map<UUID, UUID> OWN = WorldMemory.perWorld(new java.util.concurrent.ConcurrentHashMap<>());
	private static final int REPLAN_TICKS = 20, AIM_TICKS = 4, REMEMBER_TICKS = 60, MAX_LAUNCH_TICKS = 60, MAX_BOARD_TICKS = 80, MAX_LAND_TICKS = 80,
			MAX_BREAK_TICKS = 80, MAX_NO_COURSE = 3, MAX_FETCHES = 2, REST_TICKS = 20;
	private static final long COLLECT_MS = 6_000L, FETCH_MS = 12_000L, SLICE_NANOS = 1_500_000L;
	// All bots' courses share one slice of a server tick.
	private static int slicedTick;
	private static long slicedNanos;

	private final double targetX, targetZ, tolerance;
	private final BiPredicate<ServerPlayer, BlockPos> mayModify;
	private final Map<BlockPos, BlockState> ground = new HashMap<>();
	private Step step;
	private int ticks, stepTicks, noCourse;
	private GridPosition launch;
	private BoatCourse search;
	private MinecraftNavigationWorld searchWorld;
	private BoatCourse.Course course;
	private int cursor, aim, replanAt;
	private double nearest = Double.POSITIVE_INFINITY;
	private AbstractBoat boat;
	private boolean launched, quits;
	private float lastBoatYaw;
	private ServerItemPickupController pickup;
	/** Back on foot to the boat, after a fight or a dodge led away from it. */
	private ServerTravelController fetch;
	private int fetches;
	private String why = "";
	private double rowed;
	private Vec3 rowedFrom;
	/** Boats in the bag before this order's own was put down. */
	private int bagged;

	BoatTrip(double targetX, double targetZ, double tolerance, BiPredicate<ServerPlayer, BlockPos> mayModify) {
		this.targetX = targetX;
		this.targetZ = targetZ;
		this.tolerance = tolerance;
		this.mayModify = mayModify;
	}

	/** Seated at the paddles of a boat, not as someone's passenger. */
	static boolean rows(ServerPlayer player) { return player.getControlledVehicle() instanceof AbstractBoat; }

	/** The first slot with a boat, or -1. */
	static int slot(ServerPlayer player) {
		for (int slot = 0; slot < 36; slot++) if (player.getInventory().getItem(slot).getItem() instanceof BoatItem) return slot;
		return -1;
	}

	private static int boats(ServerPlayer player) {
		int count = 0;
		for (int slot = 0; slot < 36; slot++) if (player.getInventory().getItem(slot).getItem() instanceof BoatItem) count += player.getInventory().getItem(slot).getCount();
		return count;
	}

	String why() { return why; }
	/** It has the body, rather than only looking over the water while the trip walks on. */
	boolean started() { return step != null; }
	/** Under way on open water, where a mob that has to come close is left behind. */
	boolean rowing() { return step == Step.ROW && course != null && boat != null && (course.shore() == null || off(boat.position(), course.end()) > OFF_SHORE); }
	/** No boat again in this order: this one did not get it closer. */
	boolean quits() { return quits; }

	/** Lets go of everything but the seat and what the order learnt. When the trip goes on it rows on, or takes up the boat it had got out of. */
	void cancel(ServerPlayer player) {
		if (pickup != null) pickup.cancel(player);
		pickup = null;
		if (fetch != null) fetch.cancel(player);
		fetch = null;
		search = null;
		if (step == Step.LAUNCH) step = null;
		else if (step == Step.LAND) go(Step.ROW);
		else if (step != null && step != Step.ROW) go(Step.BREAK);
	}

	/** The boat's part is over: the trip has the body again. */
	void ends(ServerPlayer player) {
		cancel(player);
		step = null;
		course = null;
	}

	/** What the order's own report says of the boat; empty when none was used. */
	String report(ServerPlayer player) {
		if (rowed < 1.0D && !launched) return "";
		String kept = !launched ? "" : boat != null && player.getVehicle() == boat ? ", still in it" : boats(player) >= bagged ? ", boat back in the bag" : ", boat not in the bag";
		return "rowed " + Math.round(rowed) + " blocks" + kept;
	}

	/**
	 * Looks over the water from the bank or afloat while the trip goes its way. True once a boat saves time from here; the
	 * next {@link #tick} puts it down.
	 */
	boolean scouts(ServerPlayer player) {
		if (rows(player)) {
			boat = (AbstractBoat) player.getControlledVehicle();
			lastBoatYaw = boat.getYRot();
			nearest = left(player.position());
			course = null;
			go(Step.ROW);
			return true;
		}
		AbstractBoat own = player.isPassenger() ? null : own(player);
		if (own != null) {
			// An earlier order was stopped before it had taken its boat up.
			boat = own;
			bagged = boats(player) + 1;
			launched = true;
			go(Step.BREAK);
			return true;
		}
		if (player.isPassenger() || player.isUnderWater() || !player.onGround() && !player.isInWater() || slot(player) < 0) { search = null; return false; }
		if (search == null) {
			if (ticks++ % REPLAN_TICKS != 0 || left(player.position()) < 24.0D) return false;
			MinecraftNavigationWorld world = new MinecraftNavigationWorld(player.level(), player);
			launch = launchCell(player, world);
			if (launch == null) return false;
			search(launch.x(), launch.y(), launch.z(), left(player.position()), world);
		}
		if (!advances(player)) return false;
		BoatCourse.Course found = search.course();
		search = null;
		if (found == null || found.left() > left(launch) - GAIN || !reaches(player, launch) || !mayModify.test(player, new BlockPos(launch.x(), launch.y(), launch.z()))) return false;
		double saved = saved(searchWorld, player.getX(), player.getZ(), found);
		if (ServerTravelController.DEBUG) LOGGER.info("BOAT_SCOUT launch={} end={} shore={} sailed={} saves={}s", launch, found.end(), found.shore(), Math.round(found.sailed()), Math.round(saved));
		if (saved < WORTH) return false;
		course = found;
		nearest = left(player.position());
		noCourse = 0;
		rowedFrom = null;
		why = "";
		go(Step.LAUNCH);
		return true;
	}

	/** Seconds a boat saves against going straight to the same place, swimming what is water on that line and walking the rest. */
	static double saved(WalkabilityView world, double x, double z, BoatCourse.Course course) {
		GridPosition to = course.shore() == null ? course.end() : course.shore();
		double dx = to.x() + 0.5D - x, dz = to.z() + 0.5D - z, flat = Math.hypot(dx, dz), without = 0.0D;
		int steps = Math.max(1, (int) Math.ceil(flat));
		for (int at = 1; at <= steps; at++) {
			boolean wet = world.cellAt(Mth.floor(x + dx * at / steps), course.end().y(), Mth.floor(z + dz * at / steps)) == WalkabilityView.Cell.WATER;
			without += (wet ? SWIM : WALK) * flat / steps;
		}
		return without - course.sailed() * ROW - HANDLING;
	}

	Result tick(ServerPlayer player, Body body, long nowEpochMs) {
		stepTicks++;
		if (ticks++ % REMEMBER_TICKS == 0) WayOn.remember(player, ground);
		return switch (step) {
			case LAUNCH -> launch(player, body);
			case BOARD -> board(player, body);
			case ROW -> row(player, body);
			case LAND -> land(player, body);
			case BREAK -> breakUp(player, body, nowEpochMs);
			case FETCH -> fetch(player, body, nowEpochMs);
			case COLLECT -> collect(player, nowEpochMs);
		};
	}

	private Result launch(ServerPlayer player, Body body) {
		if (stepTicks > MAX_LAUNCH_TICKS || player.isUnderWater() && stepTicks > 20) return gaveUp(body, "the boat could not be put down at " + launch);
		int slot = slot(player);
		if (slot < 0) return gaveUp(body, "the boat is gone from the bag");
		if (!(player.getMainHandItem().getItem() instanceof BoatItem)) return body.hold(slot) ? Result.RUNNING : gaveUp(body, "the boat could not be taken in hand");
		Vec3 spot = surface(launch);
		if (!looks(player, body, spot)) return Result.RUNNING;
		// Moving water or a wave of the body can bring another block into the line: only a clear click is made.
		if (!clicks(player, launch)) return stepTicks > 30 ? gaveUp(body, "the water at " + launch + " is out of reach") : Result.RUNNING;
		bagged = boats(player);
		if (!player.gameMode.useItem(player, player.level(), player.getMainHandItem(), InteractionHand.MAIN_HAND).consumesAction())
			return stepTicks > 30 ? gaveUp(body, "the boat did not go down at " + launch) : Result.RUNNING;
		ArmSwing.use(player, InteractionHand.MAIN_HAND);
		boat = null;
		for (AbstractBoat near : player.level().getEntitiesOfClass(AbstractBoat.class, player.getBoundingBox().inflate(6.0D), at -> at.isAlive() && at.getPassengers().isEmpty()))
			if (near.tickCount <= 1 && (boat == null || near.distanceToSqr(spot) < boat.distanceToSqr(spot))) boat = near;
		if (boat == null) return gaveUp(body, "the boat put down was not found");
		OWN.put(player.getUUID(), boat.getUUID());
		launched = true;
		go(Step.BOARD);
		return Result.RUNNING;
	}

	private Result board(ServerPlayer player, Body body) {
		if (rows(player)) {
			boat = (AbstractBoat) player.getControlledVehicle();
			lastBoatYaw = boat.getYRot();
			go(Step.ROW);
			return Result.RUNNING;
		}
		if (!boat.isAlive()) return gaveUp(body, "the boat broke");
		if (stepTicks > MAX_BOARD_TICKS || !boat.getPassengers().isEmpty()) {
			why = "the boat could not be boarded";
			return leaves(player);
		}
		Vec3 seat = boat.getBoundingBox().getCenter();
		if (looks(player, body, seat) && player.isWithinEntityInteractionRange(boat, 0.0D) && !player.isSecondaryUseActive())
			player.interactOn(boat, InteractionHand.MAIN_HAND, seat.subtract(boat.position()));
		return Result.RUNNING;
	}

	private Result row(ServerPlayer player, Body body) {
		if (!rows(player)) {
			if (boat != null && boat.isAlive() && boat.getPassengers().isEmpty() && player.isWithinEntityInteractionRange(boat, 0.0D)) {
				go(Step.BOARD);
				return Result.RUNNING;
			}
			body.stop();
			return leaves(player);
		}
		boat = (AbstractBoat) player.getControlledVehicle();
		Vec3 at = boat.position();
		if (rowedFrom != null && stepTicks > 1) rowed += at.distanceTo(rowedFrom);
		rowedFrom = at;
		double left = left(at);
		nearest = Math.min(nearest, left);
		int x = Mth.floor(at.x), z = Mth.floor(at.z), water = waterCell(player, boat);
		if (left <= tolerance && BoatCourse.targetAfloat(new MinecraftNavigationWorld(player.level(), player).withWalkedGround(ground), water, targetX, targetZ)) {
			if (body.levelWithTarget()) {
				body.row(player.getYRot(), 10.0F, false, 0);
				return Result.ARRIVED;
			}
			why = "got out over the target, which is at another height";
			quits = true;
			return getsOut(player, body);
		}
		if (search == null && stepTicks >= replanAt) search(x, water, z, nearest, new MinecraftNavigationWorld(player.level(), player).withWalkedGround(ground));
		if (search != null && advances(player)) {
			BoatCourse finished = search;
			BoatCourse.Course found = finished.course();
			search = null;
			replanAt = stepTicks + REPLAN_TICKS;
			boolean keeps = course != null && finished.keeps(searchWorld, course, cursor);
			noCourse = found == null && !keeps ? noCourse + 1 : 0;
			if (found != null && !keeps) {
				course = found;
				cursor = aim = 0;
			}
			if (noCourse >= MAX_NO_COURSE) {
				why = "no water seen gets closer and there is no landing";
				quits = true;
				return getsOut(player, body);
			}
		}
		float turned = Mth.wrapDegrees(boat.getYRot() - lastBoatYaw);
		lastBoatYaw = boat.getYRot();
		if (course == null) {
			body.row(boat.getYRot(), 10.0F, false, 0);
			return Result.RUNNING;
		}
		List<GridPosition> way = course.cells();
		while (cursor < way.size() - 1 && off(at, way.get(cursor + 1)) <= off(at, way.get(cursor))) cursor++;
		if (course.shore() != null && off(at, course.end()) < 1.2D) {
			// No landing ahead, so back to a bank it has passed: the next boat would end there too.
			if (course.left() > nearest + GAIN) quits = true;
			go(Step.LAND);
			return land(player, body);
		}
		if (stepTicks % AIM_TICKS == 0 || aim <= cursor) aim = BoatCourse.aimAt(new MinecraftNavigationWorld(player.level(), player).withWalkedGround(ground), way, at.x, at.z, Math.min(cursor + 1, way.size() - 1), 10);
		steer(body, at, way.get(aim), turned);
		return Result.RUNNING;
	}

	/** A minute without getting closer: out of the boat, which comes along, and on without one. */
	Result quit(ServerPlayer player, Body body) {
		why = "no closer to the target for a while in the boat";
		quits = true;
		if (step == Step.ROW || step == Step.LAND) return getsOut(player, body);
		body.stop();
		return Result.GAVE_UP;
	}

	private void steer(Body body, Vec3 at, GridPosition to, float turned) {
		float want = yaw(to.x() + 0.5D - at.x, to.z() + 0.5D - at.z);
		body.row(want, 10.0F, Math.abs(Mth.wrapDegrees(want - boat.getYRot())) < 50.0F, BoatCourse.turn(boat.getYRot(), turned, want));
	}

	/** Rows against the bank, looks at it and gets out: vanilla puts the rider down where they look when there is ground. */
	private Result land(ServerPlayer player, Body body) {
		if (!rows(player)) return leaves(player);
		boat = (AbstractBoat) player.getControlledVehicle();
		Vec3 at = boat.position();
		GridPosition shore = course.shore();
		float turned = Mth.wrapDegrees(boat.getYRot() - lastBoatYaw);
		lastBoatYaw = boat.getYRot();
		double gap = Math.max(Math.abs(shore.x() + 0.5D - at.x), Math.abs(shore.z() + 0.5D - at.z)) - 0.5D;
		boolean stopped = stepTicks > 15 && boat.getDeltaMovement().horizontalDistance() < 0.02D;
		if (gap > 0.85D && !stopped && stepTicks < MAX_LAND_TICKS) {
			steer(body, at, shore, turned);
			return Result.RUNNING;
		}
		float want = yaw(shore.x() + 0.5D - at.x, shore.z() + 0.5D - at.z);
		body.row(want, 20.0F, false, 0);
		if (Math.abs(Mth.wrapDegrees(player.getYRot() - want)) > 10.0F && stepTicks < MAX_LAND_TICKS + 20) return Result.RUNNING;
		return getsOut(player, body);
	}

	private Result getsOut(ServerPlayer player, Body body) {
		body.stop();
		player.stopRiding();
		if (player.isPassenger()) return Result.GAVE_UP;
		return leaves(player);
	}

	/** Out of the boat: this order's own boat is broken up and taken along, anyone else's stays. */
	private Result leaves(ServerPlayer player) {
		if (boat == null || !boat.isAlive() || !boat.getUUID().equals(OWN.get(player.getUUID())) || !boat.getPassengers().isEmpty() || !mayModify.test(player, boat.blockPosition())) return Result.DONE;
		go(Step.BREAK);
		return Result.RUNNING;
	}

	/** The boat this bot put down and has not taken up, when it stands empty near by. */
	private AbstractBoat own(ServerPlayer player) {
		UUID id = OWN.get(player.getUUID());
		return id != null && fetches < MAX_FETCHES && player.level().getEntity(id) instanceof AbstractBoat left && left.isAlive() && left.getPassengers().isEmpty()
				&& left.distanceTo(player) <= FETCH && mayModify.test(player, left.blockPosition()) ? left : null;
	}

	private Result fetch(ServerPlayer player, Body body, long nowEpochMs) {
		boolean there = !boat.isAlive() || player.isWithinEntityInteractionRange(boat, 0.0D);
		if (!there && fetch.tick(player, nowEpochMs).state() == ServerController.State.RUNNING) return Result.RUNNING;
		fetch.cancel(player);
		fetch = null;
		// A mob on the way stops the walk; the trip deals with it, and the boat is tried for again.
		go(Step.BREAK);
		return Result.RUNNING;
	}

	private Result leftBehind(ServerPlayer player, Body body) {
		OWN.remove(player.getUUID(), boat.getUUID());
		body.stop();
		why = "the boat was left at " + boat.blockPosition().toShortString();
		return Result.DONE;
	}

	private Result breakUp(ServerPlayer player, Body body, long nowEpochMs) {
		if (rows(player)) {
			go(Step.ROW);
			return Result.RUNNING;
		}
		if (!boat.isAlive()) {
			OWN.remove(player.getUUID(), boat.getUUID());
			ItemStack dropped = boat.getPickResult();
			ItemEntity item = null;
			for (ItemEntity near : player.level().getEntitiesOfClass(ItemEntity.class, boat.getBoundingBox().inflate(3.0D), at -> at.isAlive() && dropped != null && at.getItem().is(dropped.getItem())))
				if (item == null || near.tickCount < item.tickCount) item = near;
			if (item == null) return Result.DONE;
			body.stop();
			pickup = new ServerItemPickupController(player, item, dev.agaminggod.mineagen.server.runtime.GameClock.nowMs(), COLLECT_MS);
			go(Step.COLLECT);
			return Result.RUNNING;
		}
		if (stepTicks > MAX_BREAK_TICKS) return leftBehind(player, body);
		if (!player.isWithinEntityInteractionRange(boat, 0.0D)) {
			if (fetches > 0 && stepTicks < REST_TICKS) return Result.RUNNING;
			if (own(player) != boat) return leftBehind(player, body);
			fetches++;
			body.stop();
			fetch = new ServerTravelController(boat.getX(), Double.NaN, boat.getZ(), 1.5D, FETCH_MS, false, null, null, mayModify, nowEpochMs);
			go(Step.FETCH);
			return Result.RUNNING;
		}
		if (stepTicks == 1) {
			int weapon = weapon(player);
			if (weapon >= 0 && weapon != player.getInventory().getSelectedSlot()) body.hold(weapon);
		}
		if (looks(player, body, boat.getBoundingBox().getCenter()) && player.getAttackStrengthScale(0.5F) >= 0.9F) {
			player.attack(boat);
			ArmSwing.attack(player, InteractionHand.MAIN_HAND);
		}
		return Result.RUNNING;
	}

	private Result collect(ServerPlayer player, long nowEpochMs) {
		ServerController.TickResult result = pickup.tick(player, nowEpochMs);
		if (result.state() == ServerController.State.RUNNING) return Result.RUNNING;
		pickup = null;
		if (result.state() != ServerController.State.SUCCEEDED) why = "the boat was not picked up: " + result.reasonCode();
		return Result.DONE;
	}

	/** A blow or two of a sword or an axe breaks a boat; a bare hand takes about eight. */
	private static int weapon(ServerPlayer player) {
		for (int slot = 0; slot < 9; slot++) {
			ItemStack held = player.getInventory().getItem(slot);
			if (held.is(ItemTags.SWORDS) || held.is(ItemTags.AXES)) return slot;
		}
		return -1;
	}

	private void go(Step next) {
		step = next;
		stepTicks = 0;
		replanAt = 0;
	}

	private Result gaveUp(Body body, String reason) {
		why = reason;
		body.stop();
		return Result.GAVE_UP;
	}

	private void search(int x, int water, int z, double nearer, MinecraftNavigationWorld world) {
		searchWorld = world;
		search = new BoatCourse(x, water, z, targetX, targetZ, tolerance, nearer);
	}

	/** One slice of the search; true when it is done. */
	private boolean advances(ServerPlayer player) {
		int serverTick = player.level().getServer().getTickCount();
		if (serverTick != slicedTick) { slicedTick = serverTick; slicedNanos = 0L; }
		long room = SLICE_NANOS - slicedNanos, began = System.nanoTime();
		if (room <= 0L) return false;
		search.advance(searchWorld, () -> System.nanoTime() - began > room);
		slicedNanos += System.nanoTime() - began;
		return search.finished();
	}

	/** Water wide enough for a boat within reach of hand and seat: the cell that lies nearest the target. */
	private GridPosition launchCell(ServerPlayer player, MinecraftNavigationWorld world) {
		int px = Mth.floor(player.getX()), pz = Mth.floor(player.getZ()), py = Mth.floor(player.getY() + 0.5D);
		GridPosition best = null;
		for (int dx = -3; dx <= 3; dx++) for (int dz = -3; dz <= 3; dz++) for (int down = 0; down <= 3; down++) {
			GridPosition cell = new GridPosition(px + dx, py - down, pz + dz);
			if (world.cellAt(cell) != WalkabilityView.Cell.WATER || !BoatCourse.floats(world, cell.x(), cell.y(), cell.z())) continue;
			if (best != null && left(cell) >= left(best) || !reaches(player, cell)) continue;
			best = cell;
		}
		return best;
	}

	private static boolean reaches(ServerPlayer player, GridPosition cell) {
		Vec3 spot = surface(cell), eye = player.getEyePosition();
		double flat = Math.hypot(spot.x - eye.x, spot.z - eye.z);
		return flat >= 1.0D && Math.hypot(Math.max(0.0D, flat - HALF_BOAT), eye.y - spot.y) <= SEAT_REACH && clicks(player, cell);
	}

	/** Whether the line from the eye to the middle of this water meets it before any other block, as vanilla's boat item asks. */
	private static boolean clicks(ServerPlayer player, GridPosition cell) {
		Vec3 eye = player.getEyePosition(), spot = surface(cell);
		BlockHitResult hit = player.level().clip(new ClipContext(eye, eye.add(spot.subtract(eye).scale(1.1D)), ClipContext.Block.OUTLINE, ClipContext.Fluid.ANY, player));
		return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(new BlockPos(cell.x(), cell.y(), cell.z()));
	}

	private static Vec3 surface(GridPosition cell) { return new Vec3(cell.x() + 0.5D, cell.y() + WATER_TOP, cell.z() + 0.5D); }

	private static int waterCell(ServerPlayer player, AbstractBoat boat) {
		int y = Mth.floor(boat.getY());
		return player.level().getFluidState(new BlockPos(boat.getBlockX(), y, boat.getBlockZ())).isEmpty() ? y - 1 : y;
	}

	private static boolean looks(ServerPlayer player, Body body, Vec3 at) {
		Vec3 eye = player.getEyePosition();
		double dx = at.x - eye.x, dz = at.z - eye.z;
		float yaw = yaw(dx, dz), pitch = (float) Math.toDegrees(-Math.atan2(at.y - eye.y, Math.hypot(dx, dz)));
		boolean there = Math.abs(Mth.wrapDegrees(player.getYRot() - yaw)) < 3.0F && Math.abs(player.getXRot() - pitch) < 3.0F;
		body.look(yaw, pitch);
		return there;
	}

	private static float yaw(double dx, double dz) { return (float) Math.toDegrees(Math.atan2(-dx, dz)); }
	private static double off(Vec3 at, GridPosition cell) { return Math.hypot(cell.x() + 0.5D - at.x, cell.z() + 0.5D - at.z); }
	private double left(Vec3 at) { return Math.hypot(targetX - at.x, targetZ - at.z); }
	private double left(GridPosition at) { return Math.hypot(targetX - at.x() - 0.5D, targetZ - at.z() - 0.5D); }
}
