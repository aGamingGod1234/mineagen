package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.LocalPathfinder;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * What a player does when the straight way stops: looks where a way on might be, remembers the ground of this trip, and
 * walks or swims round until the trip is shorter than where it stopped. Walking and swimming only, so it holds for
 * build:false trips too. {@link ServerTravelController} runs it and keeps every stop of its own (mobs, damage, time).
 */
final class WayOn {
	private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(WayOn.class);
	/** The body's keys, lent by the trip that runs this. */
	interface Body {
		void look(float yaw, float pitch);
		/** Lets go of the keys, so a leg can take them. */
		void stop();
		/** Stands still while thinking: afloat it keeps the head up, on magma it stays crouched. */
		void idle();
		/** Crouched with eyes down; {@code creep}: out to the brink, where crouching holds the body, else on the spot. */
		void lean(float yaw, boolean creep);
	}
	/** SURFACE: the head stays under water, so the trip swims up to air first. STOPPED: a leg ended on {@link #stopCode()}. */
	enum Result { RUNNING, CLOSER, NO_WAY, SURFACE, STOPPED }
	/** Leg endings that end the whole trip, on a way round as on its own legs. */
	static final java.util.Set<String> TRIP_STOPS = java.util.Set.of("AGENT_DEAD", "ACTION_DIMENSION_CHANGED", "UNSUPPORTED_NAVIGATION_MODE",
			"DISPLACED", "NAVIGATION_DAMAGED");
	/** A leg short of breath: up to air at once, before any thinking. */
	private static final java.util.Set<String> AIR_STOPS = java.util.Set.of("AIR_RESERVE_REACHED", "BREATH_NOT_COVERED");

	/** Closer than the stop by this much, the trip's own legs take over again (blocks). */
	static final double GAIN = 4.0D;
	/** The longest way round, in blocks of level walking: this many times the trip left, and a bit for short trips. */
	static final double MAX_ROUND = 3.0D, SPARE = 60.0D;
	static final int LEG_CELLS = 20, MAX_WAYS = 16, MAX_FAILED_LEGS = 4, MAX_LOOKS = 5, MAX_NARROW_WAYS = 4;
	static final double TRIED_RADIUS = 3.0D;
	private static final float LOOKED = 45.0F;
	private static final long SLICE_NANOS = 3_000_000L;
	private static final int REMEMBER_TICKS = 60, REMEMBERED_CELLS = 200_000, REMEMBERED_REACH = 96;
	/** Looks and searches in one spot, and the head under water before a search, end after this many ticks. */
	private static final int MAX_LEAN_TICKS = 50, BLOCKED_LEAN_TICKS = 15, MAX_SETTLE_TICKS = 30, MAX_THINK_TICKS = 200, MAX_UNDER_TICKS = 20, MAX_WAIT_TICKS = 400;
	// All bots' searches share one slice of a server tick.
	private static int slicedTick;
	private static long slicedNanos;

	private final double targetX, targetY, targetZ, tolerance, heightTolerance, stuckLeft, allowed;
	private final Map<BlockPos, BlockState> ground;
	private final List<GridPosition> tried = new ArrayList<>();
	private final List<Float> looked = new ArrayList<>();
	private WayOnSearch search;
	// One view of the ground for a whole search: it reads each cell once. The legs check the ground again as they go.
	private MinecraftNavigationWorld world;
	private int searchTicks;
	private long searchNanos;
	private WayOnSearch.Way way;
	private int cursor, ways, narrowWays, failedLegs, ticks, lookTicks, thinkTicks, waitTicks, underTicks;
	private boolean looking;
	/** Nothing was left beyond the tried ends' surroundings: only the tried cells themselves are out now, as in a tunnel. */
	private boolean narrow;
	// The open cell over the brink being looked down from.
	private GridPosition brink;
	private int leanTicks, leanStill, settleTicks;
	private boolean settling;
	private float lookYaw, lookPitch;
	private ServerNavigationController leg;
	private final KnockbackHolds knockbackHolds;
	private String stopCode;
	private Vec3 last;
	private double gone, moved;
	private String why = "no way round is known";

	/** The blocks one trip may go round in all, over every stop of it. */
	static double budget(double left) { return MAX_ROUND * left + SPARE; }

	/** {@code allowed}: what is left of the trip's {@link #budget}. {@code ground}: what the trip has seen, kept by it so a later stop still knows it. */
	WayOn(double targetX, double targetY, double targetZ, double tolerance, double heightTolerance, double stuckLeft, double allowed, Map<BlockPos, BlockState> ground,
			KnockbackHolds knockbackHolds) {
		this.targetX = targetX;
		this.targetY = targetY;
		this.targetZ = targetZ;
		this.tolerance = tolerance;
		this.heightTolerance = heightTolerance;
		this.stuckLeft = stuckLeft;
		this.allowed = allowed;
		this.ground = ground;
		this.knockbackHolds = knockbackHolds;
	}

	String why() { return why; }
	double gone() { return gone; }
	String stopCode() { return stopCode; }
	/** Standing to look or search: on purpose, and only for {@link #MAX_THINK_TICKS}. */
	boolean thinking() { return leg == null; }
	boolean heldForKnockback() { return leg != null && leg.heldForKnockback(); }

	void cancel(ServerPlayer player) {
		if (leg != null) leg.cancel(player);
		leg = null;
		way = null;
		search = null;
		looking = false;
		brink = null;
		looked.clear();
	}

	/** Keeps what the body has seen: its own memory lasts 10 s, a player remembers the hill they just walked round. */
	static void remember(ServerPlayer player, Map<BlockPos, BlockState> ground) {
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		for (long key : seen.rememberedPositions()) {
			BlockPos at = BlockPos.of(key);
			BlockState state = seen.recalled(at.getX(), at.getY(), at.getZ());
			if (state != null) ground.put(at, state);
		}
		if (ground.size() > REMEMBERED_CELLS) ground.keySet().removeIf(at -> !at.closerThan(player.blockPosition(), REMEMBERED_REACH));
	}

	Result tick(ServerPlayer player, Body body, long nowEpochMs) {
		Vec3 position = player.position();
		moved = last == null ? 0.0D : Math.hypot(position.x - last.x, position.z - last.z);
		gone += moved;
		last = position;
		if (ticks++ % REMEMBER_TICKS == 0) remember(player, ground);
		if (leg != null) return walk(player, body, nowEpochMs);
		if (brink != null) {
			leanTick(player, body);
			return Result.RUNNING;
		}
		if (looking) {
			body.look(lookYaw, lookPitch);
			thinkTicks++;
			boolean there = Math.abs(Mth.wrapDegrees(player.getYRot() - lookYaw)) < 4.0F && Math.abs(player.getXRot() - lookPitch) < 4.0F;
			if (!there && ++lookTicks < 20) return Result.RUNNING;
			looking = false;
			search = null;
		}
		if (left(position) <= stuckLeft - GAIN && (player.onGround() || player.isInWater()) && way == null && ways > 0) return Result.CLOSER;
		return search(player, body, nowEpochMs);
	}

	private Result search(ServerPlayer player, Body body, long nowEpochMs) {
		if (gone > allowed) return noWay("the way round grew longer than " + Math.round(allowed) + " blocks");
		if (ways >= MAX_WAYS) return noWay(MAX_WAYS + " ways round were tried");
		if (thinkTicks > MAX_THINK_TICKS) return noWay("no way round was found in " + MAX_THINK_TICKS / 20 + " s of looking");
		// The keys' hold runs out unless it is renewed, and a body afloat sinks without jump.
		body.idle();
		if (search == null) {
			if (player.isUnderWater()) return ++underTicks > MAX_UNDER_TICKS ? Result.SURFACE : Result.RUNNING;
			underTicks = 0;
			world = new MinecraftNavigationWorld(player.level(), player).withWalkedGround(ground).opensDoors();
			searchTicks = 0;
			searchNanos = 0L;
			if (looked.isEmpty()) looked.add(player.getYRot());
			search = new WayOnSearch(startCell(player, world), targetX, targetY, targetZ, tolerance, heightTolerance, this::isTried);
		}
		int serverTick = player.level().getServer().getTickCount();
		if (serverTick != slicedTick) { slicedTick = serverTick; slicedNanos = 0L; }
		long room = SLICE_NANOS - slicedNanos, began = System.nanoTime();
		if (room <= 0L) return ++waitTicks > MAX_WAIT_TICKS ? noWay("other bots kept the search waiting") : Result.RUNNING;
		search.advance(world, () -> System.nanoTime() - began > room);
		thinkTicks++;
		searchTicks++;
		searchNanos += System.nanoTime() - began;
		slicedNanos += System.nanoTime() - began;
		if (!search.finished()) return Result.RUNNING;
		remember(player, ground);
		WayOnSearch.Way found = search.way();
		int cells = search.cells();
		search = null;
		if (ServerTravelController.DEBUG) LOGGER.info("WAY_ON at={} left={} cells={} ticks={} ms={} way={}", feet(player), Math.round(left(player.position())), cells, searchTicks, searchNanos / 1_000_000L,
				found == null ? "none" : found.end() + (found.arrives() ? " arrives" : " unseen " + found.unseen()) + " cost " + Math.round(found.cost()) + " rest " + Math.round(found.rest()));
		if (found == null) {
			if (looksRound(player, body)) return Result.RUNNING;
			if (narrow || tried.isEmpty() || narrowWays >= MAX_NARROW_WAYS) return noWay("the ground seen here is closed in");
			narrow = true;
			return Result.RUNNING;
		}
		if (!found.arrives() && looked.size() <= MAX_LOOKS && looksToward(player, body, found.unseen())) return Result.RUNNING;
		if (gone + found.cost() + found.rest() > allowed) return noWay("the way round is about " + Math.round(found.cost() + found.rest()) + " blocks for " + Math.round(stuckLeft));
		if (found.cells().size() < 2 && !found.arrives()) {
			// The body already stands where sight ends and has looked there.
			tried.add(found.end());
			leansOver(player, found);
			return Result.RUNNING;
		}
		way = found;
		if (narrow) narrowWays++;
		narrow = false;
		cursor = 0;
		ways++;
		return nextLeg(player, body, nowEpochMs);
	}

	/** Turns to the unseen cell the way would end at, unless the body has looked that way from here. */
	private boolean looksToward(ServerPlayer player, Body body, GridPosition unseen) {
		Vec3 eye = player.getEyePosition();
		double dx = unseen.x() + 0.5D - eye.x, dz = unseen.z() + 0.5D - eye.z, flat = Math.hypot(dx, dz);
		if (flat < 1.0D) return false;
		return look(player, body, (float) Math.toDegrees(Math.atan2(-dx, dz)), (float) Math.toDegrees(-Math.atan2(unseen.y() + 0.5D - eye.y, flat)));
	}

	/** The way ends over a drop whose floor the block underfoot hides: the body leans out to look down it. */
	private void leansOver(ServerPlayer player, WayOnSearch.Way ended) {
		GridPosition over = ended.unseen(), end = ended.end();
		if (!player.onGround() || over == null || Math.abs(over.x() - end.x()) + Math.abs(over.z() - end.z()) != 1 || over.y() != end.y()
				|| Math.hypot(player.getX() - end.x() - 0.5D, player.getZ() - end.z() - 0.5D) > 1.0D || Math.abs(player.getY() - end.y()) > 1.0D) return;
		MinecraftNavigationWorld now = new MinecraftNavigationWorld(player.level(), player).withWalkedGround(ground);
		if (now.cellAt(over.x(), over.y(), over.z()) != WalkabilityView.Cell.CLEAR) return;
		brink = over;
		leanTicks = 0;
		leanStill = 0;
		settleTicks = 0;
		settling = false;
	}

	/** Has its own limits, so it takes nothing from the time to look and search. */
	private void leanTick(ServerPlayer player, Body body) {
		// From where the body is, not from the middle of the way's last cell: a leg may end almost a block beside it.
		float yaw = (float) Math.toDegrees(Math.atan2(player.getX() - brink.x() - 0.5D, brink.z() + 0.5D - player.getZ()));
		if (!settling) {
			leanStill = moved < 0.005D && Math.abs(Mth.wrapDegrees(player.getYRot() - yaw)) < 20.0F ? leanStill + 1 : 0;
			boolean seen = floorSeen(player);
			if (player.onGround() && !seen && leanStill <= BLOCKED_LEAN_TICKS && ++leanTicks <= MAX_LEAN_TICKS) {
				body.lean(yaw, true);
				return;
			}
			if (ServerTravelController.DEBUG) LOGGER.info("WAY_ON_LEAN at={} over={} ticks={} seen={}", feet(player), brink, leanTicks, seen);
			settling = true;
		}
		// Upright with speed left, the next leg's first step could carry the body over the lip. A lip clips the step, not the speed.
		Vec3 motion = player.getDeltaMovement();
		if (leanTicks > 0 && player.onGround() && Math.hypot(motion.x, motion.z) > 0.003D && ++settleTicks <= MAX_SETTLE_TICKS) {
			body.lean(yaw, false);
			return;
		}
		brink = null;
		remember(player, ground);
	}

	/** Whether every cell from the brink down to the first floor or water within a safe drop is seen now. */
	private boolean floorSeen(ServerPlayer player) {
		MinecraftNavigationWorld now = new MinecraftNavigationWorld(player.level(), player).withWalkedGround(ground);
		for (int drop = 1; drop <= LocalPathfinder.MAX_DROP_BLOCKS + 1; drop++) {
			WalkabilityView.Cell under = now.cellAt(brink.x(), brink.y() - drop, brink.z());
			if (under == WalkabilityView.Cell.UNLOADED) return false;
			if (under != WalkabilityView.Cell.CLEAR) return true;
		}
		return true;
	}

	private boolean look(ServerPlayer player, Body body, float yaw, float pitch) {
		for (float before : looked) if (Math.abs(Mth.wrapDegrees(before - yaw)) < LOOKED) return false;
		looked.add(yaw);
		lookYaw = Mth.wrapDegrees(yaw);
		lookPitch = Mth.clamp(pitch, -30.0F, 40.0F);
		lookTicks = 0;
		looking = true;
		body.look(lookYaw, lookPitch);
		return true;
	}

	private boolean looksRound(ServerPlayer player, Body body) {
		for (int turn = 0; turn < 4 && looked.size() <= MAX_LOOKS; turn++) if (look(player, body, player.getYRot() + turn * 90.0F, 10.0F)) return true;
		return false;
	}

	private Result noWay(String reason) {
		why = reason;
		return Result.NO_WAY;
	}

	private Result nextLeg(ServerPlayer player, Body body, long nowEpochMs) {
		body.stop();
		thinkTicks = 0;
		waitTicks = 0;
		int from = cursor;
		cursor = Math.min(way.cells().size() - 1, cursor + LEG_CELLS);
		GridPosition to = way.cells().get(cursor);
		// The cell that ends the trip may lie just inside its reach: a leg that stops a block short of it ends short of the trip too.
		double reach = way.arrives() && cursor == way.cells().size() - 1 && world.isStandable(to) ? 0.5D : 1.0D;
		leg = new ServerNavigationController(new Vec3(to.x() + 0.5D, to.y(), to.z() + 0.5D), reach, true, nowEpochMs, 5_000L + 1_000L * (cursor - from), true)
				.withWalkedGround(ground);
		if (knockbackHolds != null) leg.keepsKnockbackMargin(knockbackHolds);
		return Result.RUNNING;
	}

	private Result walk(ServerPlayer player, Body body, long nowEpochMs) {
		ServerController.TickResult result = leg.tick(player, nowEpochMs);
		boolean lastLeg = cursor == way.cells().size() - 1;
		if (result.state() == ServerController.State.RUNNING) {
			GridPosition to = way.cells().get(cursor);
			if (lastLeg || Math.hypot(to.x() + 0.5D - player.getX(), to.z() + 0.5D - player.getZ()) > 3.0D || Math.abs(player.getY() - to.y()) > 1.0D
					|| !(player.onGround() && leg.walking() || player.isInWater())) return Result.RUNNING;
			leg.cancel(player);
			return nextLeg(player, body, nowEpochMs);
		}
		leg = null;
		if (result.state() != ServerController.State.SUCCEEDED) {
			if (ServerTravelController.DEBUG) LOGGER.info("WAY_ON_LEG at={} to={} {} {}", feet(player), way.cells().get(cursor), result.reasonCode(), result.message());
			if (TRIP_STOPS.contains(result.reasonCode())) {
				stopCode = result.reasonCode();
				why = "Leg to " + way.cells().get(cursor) + " stopped: " + result.message();
				return Result.STOPPED;
			}
			if (AIR_STOPS.contains(result.reasonCode())) {
				why = "Leg to " + way.cells().get(cursor) + " stopped: " + result.message();
				return Result.SURFACE;
			}
			if (++failedLegs >= MAX_FAILED_LEGS) return noWay(result.reasonCode() + " on the way round: " + result.message().split(";")[0]);
			tried.add(way.end());
		} else if (!lastLeg) return nextLeg(player, body, nowEpochMs);
		else if (!way.arrives()) {
			tried.add(way.end());
			leansOver(player, way);
		}
		// An arrival ends the trip before the next way is looked for; four that did not are no way.
		else if (++failedLegs >= MAX_FAILED_LEGS) return noWay("the last block could not be reached");
		way = null;
		looked.clear();
		return Result.RUNNING;
	}

	private boolean isTried(GridPosition cell) {
		if (narrow) return tried.contains(cell);
		for (GridPosition at : tried) if (Math.abs(at.y() - cell.y()) <= 2 && Math.hypot(at.x() - cell.x(), at.z() - cell.z()) <= TRIED_RADIUS) return true;
		return false;
	}

	private double left(Vec3 at) {
		return TravelCheckpoints.left(at.x, at.y, at.z, targetX, targetY, targetZ, heightTolerance);
	}

	private static GridPosition feet(ServerPlayer player) {
		return new GridPosition(Mth.floor(player.getX()), ServerTravelController.standingCellY(player.getY()), Mth.floor(player.getZ()));
	}

	/** The body's own cell, or the standing cell under a body hanging over an edge, or the water surface it floats at. */
	private static GridPosition startCell(ServerPlayer player, MinecraftNavigationWorld world) {
		GridPosition at = feet(player);
		if (world.isTraversable(at)) return at;
		for (int dy : new int[] {-1, 1}) if (world.isTraversable(at.x(), at.y() + dy, at.z())) return at.offset(0, dy, 0);
		for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) {
			if (Math.abs(player.getX() - at.x() - dx - 0.5D) <= 0.8D && Math.abs(player.getZ() - at.z() - dz - 0.5D) <= 0.8D
					&& world.isStandable(at.offset(dx, 0, dz))) return at.offset(dx, 0, dz);
		}
		return at;
	}
}
