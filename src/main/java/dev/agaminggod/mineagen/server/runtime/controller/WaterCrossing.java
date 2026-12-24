package dev.agaminggod.mineagen.server.runtime.controller;

import carpet.script.utils.Tracer;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.runtime.TargetSightline;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import dev.agaminggod.mineagen.server.runtime.input.InputLease;
import dev.agaminggod.mineagen.server.runtime.input.InputOwner;
import dev.agaminggod.mineagen.server.runtime.input.LeasedServerInputController;
import dev.agaminggod.mineagen.server.runtime.controller.WaterPlan.Kind;
import dev.agaminggod.mineagen.server.runtime.controller.WaterPlan.Move;
import dev.agaminggod.mineagen.server.runtime.controller.WaterPlan.Step;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * Gets a dig or a walk past the water that would end it, as a player does: fills what leaks with blocks from the bag, digs
 * those out again where the way goes, wades, swims up, or begins again some way off, whichever {@link WaterPlan} finds
 * quickest over the ground seen. It acts only where the order would stop, and hands back once the body stands dry.
 */
final class WaterCrossing {
	/** The body's hands, from the order that crosses. */
	interface Hands {
		String lavaBehind(ServerPlayer player, BlockPos cell);
		String place(ServerPlayer player, BlockPos cell, Direction face, String itemId);
		String filler(ServerPlayer player);
		int fillers(ServerPlayer player);
		/** Whether the order may mine another block after the {@code mined} of this crossing. */
		boolean mayMine();
	}

	enum State { RUNNING, PAST, FAILED }

	/** Times one order crosses water, and what all its crossings may take. */
	static final int MAX_CROSSINGS = 6;
	static final int MAX_TICKS = 2_400;
	static final int MAX_PLANS = 80;
	static final int MAX_SEALS = 96;
	/** Breath (300 is full) at which the body goes for air instead, and what a crossing needs to begin under water. */
	static final int LEAST_AIR = 110;
	static final int START_AIR = 180;
	/** With the head out of the water it waits for this much breath before the next step; it comes back four times as fast as it goes. */
	private static final int FULL_AIR = 280;
	private static final int CELLS_PER_TICK = 200;
	private static final int LOOK_REACH = 4, RECALL_REACH = 9;
	/** From the top of the water the shore shows further off than a dig looks. */
	private static final int SHORE_REACH = 14, TOP_REACH = 24;
	private static final int MAX_FLOATS = 6, FLOATS_APART = 8;
	private static final int PLUG_TICKS = 40;
	private static final double FLOATS_LOW = 0.5D;
	private static final int AIM_TICKS = 20;
	private static final int STEP_TICKS = 500;
	private static final int MOVE_TICKS = 100;
	private static final double REACH = 4.4D;
	private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(WaterCrossing.class);

	private final Hands hands;
	/** What the order has seen: it holds longer than sight remembers, so water met once is never tried as dry again. */
	private Long2ObjectOpenHashMap<Kind> seen = new Long2ObjectOpenHashMap<>();
	private Long2IntOpenHashMap price = new Long2IntOpenHashMap();
	private Set<BlockPos> refused = new HashSet<>();
	private Set<BlockPos> ends = new HashSet<>();
	private Map<BlockPos, Integer> tries = new HashMap<>();
	/** Cells not to be mined now: lava behind them, or no tool for them. */
	private final LongOpenHashSet shut = new LongOpenHashSet();
	/** Water that took no block: nothing beside it holds one. */
	private LongOpenHashSet loose = new LongOpenHashSet();
	private LongOpenHashSet falling = new LongOpenHashSet();
	/** Hundredths of a second to mine a kind of block, for one look round. */
	private final Map<BlockState, Integer> prices = new HashMap<>();
	/** Crouched out over an edge from here: back before standing up. */
	private BlockPos edge;
	private int edgeTicks;
	private boolean lava;
	/** Where the body has come up and looked round. */
	private List<BlockPos> floated = new ArrayList<>();
	/** The opened cell such water comes in by: shut again before anything else. */
	private BlockPos plug;
	private int plugTicks;
	private Used used = new Used();
	private int mined;

	/** What all the crossings of one order have taken, its staircases' too. */
	private static final class Used {
		int crossings, ticks, plans, seals;
	}

	private WaterPlan.Goal goal;
	private WaterPlan plan;
	private List<Step> steps;
	private int at;
	private BlockPos began, planned;
	private Direction lastWay;
	private String why = "";
	private int stepTicks, moveTicks, aimTicks;
	private BlockPos aimedAt, mining;
	private InputLease lease;
	private LeasedServerInputController input;

	WaterCrossing(Hands hands) {
		this.hands = hands;
		price.defaultReturnValue(WaterPlan.NEVER);
	}

	/** Off unless -Dmineagen.dig.throughWater=true. */
	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("dig.throughWater");
	}

	/** An order begun again keeps the water it has met and what its crossings have used up. */
	void goesOnFrom(WaterCrossing before) {
		seen = before.seen;
		price = before.price;
		refused = before.refused;
		ends = before.ends;
		tries = before.tries;
		loose = before.loose;
		falling = before.falling;
		floated = before.floated;
		used = before.used;
	}

	boolean running() {
		return goal != null;
	}

	/** Whether its next step has no floor under it. */
	boolean swimsNext() {
		return running() && steps != null && at < steps.size() && steps.get(at).floor() == null;
	}

	/** Whether the crossing goes on with the head under water; below {@link #LEAST_AIR} the breath comes first. */
	boolean breathes(ServerPlayer player) {
		return running() && player.getAirSupply() > LEAST_AIR;
	}

	/** Begins where the order would have stopped; false when it has had its share, or has no air for it. */
	boolean start(ServerPlayer player, WaterPlan.Goal toward) {
		if (running() || used.crossings >= MAX_CROSSINGS || used.ticks >= MAX_TICKS || used.plans >= MAX_PLANS) return false;
		if (player.isInLava() || player.isUnderWater() && player.getAirSupply() < START_AIR) return false;
		used.crossings++;
		goal = new WaterPlan.Goal() {
			@Override public int rest(int x, int y, int z) { return toward.rest(x, y, z); }
			@Override public boolean mayEnd(int x, int y, int z) { return toward.mayEnd(x, y, z) && !ends.contains(new BlockPos(x, y, z)); }
			@Override public boolean mayFloat(int x, int y, int z) {
				if (floated.size() >= MAX_FLOATS || y - planned.getY() < 3 && Math.abs(x - planned.getX()) + Math.abs(z - planned.getZ()) < FLOATS_APART) return false;
				for (BlockPos before : floated) if (before.distManhattan(new BlockPos(x, y, z)) < FLOATS_APART) return false;
				return true;
			}
		};
		began = planned = player.blockPosition();
		plug = null;
		edge = null;
		lava = false;
		lastWay = null;
		plan = null;
		steps = null;
		recall(player);
		return true;
	}

	State tick(ServerPlayer player) {
		if (++used.ticks > MAX_TICKS) return fail(player, "it took over " + MAX_TICKS / 20 + " s");
		if (player.isUnderWater() && !breathes(player)) return fail(player, "short of breath");
		if (edge != null && steps == null && back(player)) return State.RUNNING;
		if (plug != null) return plug(player);
		if (steps == null) return plan(player);
		if (at >= steps.size()) return past(player);
		return step(player, steps.get(at));
	}

	private State plan(ServerPlayer player) {
		idle(player);
		if (plan == null) {
			// Between two steps, or on its way down: from where it comes to rest.
			if (!player.onGround() && !player.isInWater()) return State.RUNNING;
			if (++used.plans > MAX_PLANS) return fail(player, "planned " + MAX_PLANS + " times");
			look(player, LOOK_REACH);
			if (player.isInWater()) lookFromWater(player);
			boolean swims = !player.onGround() && player.isInWater();
			planned = swims ? BlockPos.containing(player.getX(), player.getY() + FLOATS_LOW, player.getZ()) : player.blockPosition();
			int sea = player.level().getSeaLevel();
			plan = new WaterPlan(new WaterPlan.Ground() {
				@Override public Kind at(int x, int y, int z) { long key = BlockPos.asLong(x, y, z); return shut.contains(key) ? Kind.SHUT : seen.getOrDefault(key, Kind.UNKNOWN); }
				@Override public int mine(int x, int y, int z) { return price.get(BlockPos.asLong(x, y, z)); }
				@Override public boolean falls(int x, int y, int z) { return falling.contains(BlockPos.asLong(x, y, z)); }
				@Override public boolean loose(int x, int y, int z) { return loose.contains(BlockPos.asLong(x, y, z)); }
				@Override public int sea() { return sea; }
			}, goal, planned, swims,
					player.isUnderWater() ? Math.max(0, (300 - player.getAirSupply()) * 5) : 0, Math.min(hands.fillers(player), MAX_SEALS - used.seals), refused::contains);
			// Looking round was this tick's work.
			return State.RUNNING;
		}
		if (!plan.advance(CELLS_PER_TICK)) return State.RUNNING;
		steps = plan.steps();
		if (ServerTravelController.DEBUG) LOGGER.info("WATER_PLAN {} at={} air={} looked={} steps={}", used.plans, text(player.blockPosition()), player.getAirSupply(), plan.looked(),
				steps == null ? "none" : steps.stream().map(step -> step.move() + "@" + text(step.to()) + (step.unseen() ? "?" : "")).toList());
		plan = null;
		at = 0;
		stepTicks = moveTicks = 0;
		if (steps == null) return fail(player, "no way past it over the ground seen" + (hands.filler(player) == null ? ", and no block to fill it with" : ""));
		return State.RUNNING;
	}

	/** Drops the way it was on; the next tick plans from here. */
	private State again() {
		steps = null;
		plan = null;
		aimedAt = null;
		return State.RUNNING;
	}

	private State refuse(BlockPos cell) {
		if (ServerTravelController.DEBUG) LOGGER.info("WATER_REFUSED {} stepTicks={} moveTicks={} aimed={}", text(cell), stepTicks, moveTicks, aimedAt);
		refused.add(cell.immutable());
		return again();
	}

	private State step(ServerPlayer player, Step step) {
		ServerLevel level = player.level();
		if (++stepTicks > STEP_TICKS) return refuse(step.to());
		if (stepTicks % 5 == 0) look(player, 2);
		boolean arrived = arrived(player, step);
		if (!arrived && moveTicks == 0 && !near(player, step.from())) return again();
		// Pushed off its place by the water, but not far: back to the middle first, or its clicks fall short.
		if (!arrived && moveTicks == 0 && step.floor() != null && player.onGround() && off(player, step.from()) > 0.65D) {
			walkTo(player, step.from());
			return State.RUNNING;
		}
		SeenTerrain.Reader<BlockState> sight = SeenTerrain.of(player);
		BlockPos hot = lavaBeside(level, sight, step);
		if (hot != null) {
			note(player, hot, level.getBlockState(hot));
			// A block into the lava while it is still out of the way; with none to place, or no face for it, another way.
			return tries.getOrDefault(hot, 0) < 3 && hands.filler(player) != null && !inBody(player, hot)
					&& hot.distToCenterSqr(player.getEyePosition()) <= REACH * REACH ? fill(player, hot, true) : again();
		}
		for (BlockPos cell : step.cut()) {
			if (!sight.seesNow(cell.getX(), cell.getY(), cell.getZ()) || !level.getFluidState(cell).is(FluidTags.LAVA)) continue;
			note(player, cell, level.getBlockState(cell));
			lava = true;
			return fail(player, "lava came into the cut at " + text(cell));
		}
		boolean breathes = moveTicks == 0 && !player.isUnderWater() && player.getAirSupply() < FULL_AIR;
		if (step.move() != Move.SWIM && step.move() != Move.RISE) {
			BlockPos leak = leak(player, step, arrived);
			// A water plant has to go before a block fits in its place.
			if (leak != null) return level.getBlockState(leak).canBeReplaced() ? fill(player, leak, true) : mine(player, leak, level.getBlockState(leak));
			if (!arrived && moveTicks == 0 && floods(player, step)) return State.RUNNING;
		}
		if (arrived) return next(player, step);
		// Leaks and lava first, then the breath, then the next cell.
		if (breathes) {
			idle(player);
			return State.RUNNING;
		}
		if (moveTicks == 0) {
			for (BlockPos cell : step.cut()) {
				if (!known(sight, cell)) return lookAt(player, cell, step);
				BlockState state = level.getBlockState(cell);
				if (free(level, cell, state)) {
					if (cell.equals(mining)) {
						mining = null;
						mined++;
					}
					continue;
				}
				return mine(player, cell, state);
			}
			if (step.floor() != null && !known(sight, step.floor())) return lookAt(player, step.floor(), step);
			if (step.floor() != null && !ServerDigController.standable(level, step.floor(), level.getBlockState(step.floor()))) {
				if (!level.getBlockState(step.floor()).canBeReplaced() || tries.getOrDefault(step.floor(), 0) >= 3) return refuse(step.to());
				return fill(player, step.floor(), false);
			}
		}
		return move(player, step);
	}

	/** Lava that shows beside a cell this step has opened. */
	private static BlockPos lavaBeside(ServerLevel level, SeenTerrain.Reader<BlockState> sight, Step step) {
		for (BlockPos cell : step.cut()) {
			if (!sight.seesNow(cell.getX(), cell.getY(), cell.getZ()) || !free(level, cell, level.getBlockState(cell))) continue;
			for (Direction side : Direction.values()) {
				BlockPos beside = cell.relative(side);
				if (level.getFluidState(beside).is(FluidTags.LAVA) && sight.seesNow(beside.getX(), beside.getY(), beside.getZ())) return beside;
			}
		}
		return null;
	}

	private boolean known(SeenTerrain.Reader<BlockState> sight, BlockPos cell) {
		return sight.seesNow(cell.getX(), cell.getY(), cell.getZ()) || sight.known(cell.getX(), cell.getY(), cell.getZ()) != null;
	}

	/** A cell taken for rock without being seen: seen first, then judged. */
	private State lookAt(ServerPlayer player, BlockPos cell, Step step) {
		aim(cell);
		if (++aimTicks > 2 * AIM_TICKS) return refuse(step.to());
		turn(player, Vec3.atCenterOf(cell), false);
		look(player, LOOK_REACH);
		return State.RUNNING;
	}

	private State next(ServerPlayer player, Step step) {
		if (step.to().getX() != step.from().getX() || step.to().getZ() != step.from().getZ())
			lastWay = ServerDigController.towardTarget(step.to().getX(), step.to().getZ(), step.from());
		at++;
		stepTicks = moveTicks = 0;
		aimedAt = null;
		edge = null;
		boolean wetter = look(player, LOOK_REACH);
		// More of the water it swims in changes nothing.
		if (step.floor() == null) wetter = false;
		// Something new about the water, or the end of what was seen: is this still the best way?
		if (at >= steps.size() || wetter || step.unseen()) {
			if (standsDry(player) && goal.mayEnd(step.to().getX(), step.to().getY(), step.to().getZ()) && at >= steps.size()) return past(player);
			return at >= steps.size() && step.floor() == null ? past(player) : again();
		}
		return State.RUNNING;
	}

	private State past(ServerPlayer player) {
		BlockPos here = player.blockPosition();
		// Shallow water it came up in, or a place off the order's own height, is no end.
		if (!standsDry(player) || !goal.mayEnd(here.getX(), here.getY(), here.getZ())) {
			if (steps != null && !steps.isEmpty() && steps.getLast().floor() == null) floated.add(steps.getLast().to());
			return again();
		}
		ends.add(player.blockPosition());
		stop(player);
		return State.PAST;
	}

	private static boolean standsDry(ServerPlayer player) {
		return player.onGround() && !player.isUnderWater();
	}

	/** Still water next to the way that shows from here and takes a block; not in the body, nor in a cell of the next step. */
	private BlockPos leak(ServerPlayer player, Step step, boolean arrived) {
		if (used.seals >= MAX_SEALS || hands.filler(player) == null) return null;
		ServerLevel level = player.level();
		Set<BlockPos> way = new HashSet<>(step.cut());
		if (at + 1 < steps.size()) way.addAll(steps.get(at + 1).cut());
		way.add(step.to());
		way.add(step.to().above());
		if (!arrived) {
			way.add(step.from());
			way.add(step.from().above());
		}
		SeenTerrain.Reader<BlockState> sight = SeenTerrain.of(player);
		List<BlockPos> wet = new ArrayList<>();
		for (BlockPos cell : arrived ? List.of(step.to(), step.to().above()) : step.cut()) {
			if (!free(level, cell, level.getBlockState(cell))) continue;
			if (still(level, cell)) wet.add(cell);
			for (Direction side : Direction.values()) {
				BlockPos beside = cell.relative(side);
				if (!way.contains(beside) && still(level, beside)) wet.add(beside);
			}
		}
		BlockPos best = null;
		double nearest = Double.MAX_VALUE;
		for (BlockPos cell : wet) {
			double away = cell.distToCenterSqr(player.getEyePosition());
			if (away >= nearest || away > REACH * REACH || tries.getOrDefault(cell, 0) >= 2 || inBody(player, cell)) continue;
			if (!free(level, cell, level.getBlockState(cell)) || !sight.seesNow(cell.getX(), cell.getY(), cell.getZ()) || face(player, cell) == null) continue;
			best = cell;
			nearest = away;
		}
		return best;
	}

	private State fill(ServerPlayer player, BlockPos cell, boolean leak) {
		String block = hands.filler(player);
		Direction face = block == null ? null : face(player, cell);
		if (face == null || inBody(player, cell)) {
			if (leak) {
				tries.merge(cell, 1, Integer::sum);
				return State.RUNNING;
			}
			aim(cell);
			BlockPos from = steps.get(at).from();
			// A floor at the height of the feet shows from where the body stands: out of its cell, never toward it.
			if (cell.getY() >= from.getY()) {
				if (block == null || aimTicks++ >= AIM_TICKS) return refuse(steps.get(at).to());
				if (off(player, from) > 0.15D) walkTo(player, from);
				else turn(player, Vec3.atCenterOf(cell), false);
				return State.RUNNING;
			}
			// The floor ahead shows only from the edge of the one underfoot.
			if (block != null && !inBody(player, cell) && aimTicks++ < 2 * AIM_TICKS) {
				lean(player, cell);
				return State.RUNNING;
			}
			return refuse(steps.get(at).to());
		}
		aim(cell);
		BlockPos support = cell.relative(face.getOpposite());
		Vec3 spot = TargetSightline.block(player.level(), CollisionContext.of(player), player.getEyePosition(), support, player.blockInteractionRange(), face);
		if (spot == null) return State.RUNNING;
		if (!turn(player, spot, false) && ++aimTicks < AIM_TICKS) return State.RUNNING;
		tries.merge(cell.immutable(), 1, Integer::sum);
		aimedAt = null;
		String refusal = hands.place(player, cell, face, block);
		if (refusal == null) {
			used.seals++;
			note(player, cell, player.level().getBlockState(cell));
		} else if (ServerTravelController.DEBUG) LOGGER.info("WATER_NO_PLACE {} against {} at={} {}", text(cell), text(support), player.position(), refusal);
		return State.RUNNING;
	}

	/** Water over the feet has come into the cut and nothing takes a block there: remember it, and shut the cut it comes in by. */
	private boolean floods(ServerPlayer player, Step step) {
		if (used.seals >= MAX_SEALS || hands.filler(player) == null) return false;
		ServerLevel level = player.level();
		SeenTerrain.Reader<BlockState> sight = SeenTerrain.of(player);
		for (BlockPos cell : step.cut()) {
			if (!free(level, cell, level.getBlockState(cell)) || inBody(player, cell)) continue;
			for (Direction side : Direction.values()) {
				BlockPos beside = cell.relative(side);
				if (beside.getY() <= step.to().getY() || step.cut().contains(beside) || !still(level, beside) || inBody(player, beside)
						|| !sight.seesNow(beside.getX(), beside.getY(), beside.getZ()) || loose.contains(beside.asLong())) continue;
				// Still to be filled from here.
				if (tries.getOrDefault(beside, 0) < 2 && beside.distToCenterSqr(player.getEyePosition()) <= REACH * REACH && face(player, beside) != null) continue;
				loose.add(beside.asLong());
				plug = cell.immutable();
				plugTicks = 0;
			}
		}
		if (plug != null && ServerTravelController.DEBUG) LOGGER.info("WATER_LOOSE over {} at={}", text(plug), text(player.blockPosition()));
		return plug != null;
	}

	private State plug(ServerPlayer player) {
		ServerLevel level = player.level();
		String block = hands.filler(player);
		if (block == null || ++plugTicks > PLUG_TICKS || !free(level, plug, level.getBlockState(plug)) || inBody(player, plug) || tries.getOrDefault(plug, 0) >= 4) {
			plug = null;
			return again();
		}
		if (face(player, plug) == null) {
			turn(player, Vec3.atCenterOf(plug), false);
			return State.RUNNING;
		}
		return fill(player, plug, true);
	}

	private void aim(BlockPos cell) {
		if (cell.equals(aimedAt)) return;
		aimedAt = cell.immutable();
		aimTicks = 0;
	}

	/** Crouched back over the block it leaned out from; false once it stands there. */
	private boolean back(ServerPlayer player) {
		if (!player.onGround() || off(player, edge) < 0.3D || ++edgeTicks > AIM_TICKS) {
			edge = null;
			return false;
		}
		Vec3 to = Vec3.atBottomCenterOf(edge);
		float yaw = AgentInputStates.turnYaw(player.getYRot(), yaw(player, to));
		boolean facing = Math.abs(AgentInputStates.shortestAngleDelta(yaw, yaw(player, to))) < 25.0F;
		apply(player, facing ? 1.0F : 0.0F, false, true, false, yaw, player.getXRot(), player.getInventory().getSelectedSlot());
		return true;
	}

	private void lean(ServerPlayer player, BlockPos cell) {
		edge = steps.get(at).from();
		edgeTicks = 0;
		Vec3 to = Vec3.atCenterOf(cell);
		float yaw = AgentInputStates.turnYaw(player.getYRot(), yaw(player, to));
		boolean facing = Math.abs(AgentInputStates.shortestAngleDelta(yaw, yaw(player, to))) < 10.0F;
		apply(player, facing ? 1.0F : 0.0F, false, true, false, yaw, AgentInputStates.turnPitch(player.getXRot(), 70.0F), player.getInventory().getSelectedSlot());
	}

	private State mine(ServerPlayer player, BlockPos cell, BlockState state) {
		if (hands.lavaBehind(player, cell) != null || TravelBuilder.unmineable(state) != null) {
			shut.add(cell.asLong());
			return again();
		}
		if (!hands.mayMine()) return fail(player, "the blocks the order may mine are used up");
		aim(cell);
		mining = cell;
		int slot = ServerDigController.toolSlot(player, state);
		if (slot == -2 || slot == -3) {
			shut.add(cell.asLong());
			return again();
		}
		int selected = player.getInventory().getSelectedSlot();
		selected = slot >= 0 ? slot : slot == MiningTools.KEEP ? MiningTools.sparingSlot(player.getInventory(), state, selected) : selected;
		Vec3 spot = TargetSightline.block(player.level(), CollisionContext.of(player), player.getEyePosition(), cell, player.blockInteractionRange(), null);
		if (spot == null) {
			if (++aimTicks > 2 * AIM_TICKS) return refuse(steps.get(at).to());
			lean(player, cell);
			return State.RUNNING;
		}
		AgentInputState look = AgentInputStates.lookingAt(player, spot, 0.0F, 0.0F, false, false, false, false, false, InteractionHand.MAIN_HAND);
		boolean onTarget = Tracer.rayTrace(player, 1.0F, player.blockInteractionRange(), false) instanceof BlockHitResult hit
				&& hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(cell);
		if (!onTarget && ++aimTicks > 4 * AIM_TICKS) return refuse(steps.get(at).to());
		// Afloat the body has to keep swimming up, or it sinks away from what it mines.
		apply(player, 0.0F, floats(player), false, onTarget, AgentInputStates.turnYaw(player.getYRot(), look.yaw()),
				AgentInputStates.turnPitch(player.getXRot(), look.pitch()), selected);
		return State.RUNNING;
	}

	private static double off(ServerPlayer player, BlockPos from) {
		return Math.hypot(player.getX() - from.getX() - 0.5D, player.getZ() - from.getZ() - 0.5D);
	}

	private void walkTo(ServerPlayer player, BlockPos cell) {
		Vec3 to = Vec3.atBottomCenterOf(cell);
		float yaw = AgentInputStates.turnYaw(player.getYRot(), yaw(player, to));
		boolean facing = Math.abs(AgentInputStates.shortestAngleDelta(yaw, yaw(player, to))) < 25.0F;
		apply(player, facing ? 1.0F : 0.0F, floats(player), false, false, yaw, player.getXRot(), player.getInventory().getSelectedSlot());
	}

	private State move(ServerPlayer player, Step step) {
		if (++moveTicks > MOVE_TICKS) return refuse(step.to());
		// Carried off its line by water or a hit: from where it is now.
		if (strayed(player, step)) return again();
		// Falling stone, or a block washed in: open the step again.
		if (moveTicks % 10 == 0) for (BlockPos cell : step.cut()) if (!free(player.level(), cell, player.level().getBlockState(cell))) {
			moveTicks = 0;
			return State.RUNNING;
		}
		Vec3 to = Vec3.atBottomCenterOf(step.to());
		double away = Math.hypot(to.x - player.getX(), to.z - player.getZ());
		float want = away < 0.2D ? player.getYRot() : yaw(player, to);
		float yaw = AgentInputStates.turnYaw(player.getYRot(), want);
		boolean facing = Math.abs(AgentInputStates.shortestAngleDelta(yaw, want)) < 25.0F;
		boolean water = player.isInWater();
		boolean higher = player.getY() < step.to().getY() + (water && step.floor() == null ? 0.3D : -0.05D);
		boolean jump = water ? higher : higher && player.onGround() && away < 1.3D;
		// Down a step it lets go before the edge, and holds the landing crouched.
		boolean over = away < 0.35D;
		boolean down = step.move() == Move.DOWN;
		apply(player, facing && !over ? 1.0F : 0.0F, jump, down && over && player.onGround(), false, yaw,
				AgentInputStates.turnPitch(player.getXRot(), step.move() == Move.RISE ? -60.0F : down ? 35.0F : 10.0F), player.getInventory().getSelectedSlot());
		return State.RUNNING;
	}

	private static boolean strayed(ServerPlayer player, Step step) {
		double fx = step.from().getX() + 0.5D, fz = step.from().getZ() + 0.5D, dx = step.to().getX() + 0.5D - fx, dz = step.to().getZ() + 0.5D - fz;
		double along = dx == 0.0D && dz == 0.0D ? 0.0D : Math.clamp(((player.getX() - fx) * dx + (player.getZ() - fz) * dz) / (dx * dx + dz * dz), 0.0D, 1.0D);
		return Math.hypot(player.getX() - fx - along * dx, player.getZ() - fz - along * dz) > 0.9D
				|| player.getY() < Math.min(step.from().getY(), step.to().getY()) - 1.3D;
	}

	/** Afloat the body holds the height it works at: letting go it sinks, holding on it rises to the top. */
	private boolean floats(ServerPlayer player) {
		return player.isInWater() && !player.onGround() && (steps == null || at >= steps.size() || player.getY() < steps.get(at).from().getY() + 0.1D);
	}

	private static boolean arrived(ServerPlayer player, Step step) {
		BlockPos body = player.blockPosition();
		if (body.getX() != step.to().getX() || body.getZ() != step.to().getZ()) return false;
		// At the top of the water the feet bob about the height of their cell.
		if (step.floor() == null) return player.getY() >= step.to().getY() - FLOATS_LOW && (player.isInWater() || player.onGround()) && body.getY() <= step.to().getY() + 1;
		return body.getY() == step.to().getY() && player.onGround() && Math.hypot(player.getX() - step.to().getX() - 0.5D, player.getZ() - step.to().getZ() - 0.5D) < 0.4D;
	}

	private static boolean near(ServerPlayer player, BlockPos from) {
		return off(player, from) < 1.2D && Math.abs(player.getY() - from.getY()) < 1.3D;
	}

	/** Nothing left to mine: air, water, or a plant the body walks through. */
	private static boolean free(ServerLevel level, BlockPos at, BlockState state) {
		return state.getCollisionShape(level, at).isEmpty();
	}

	private static boolean still(ServerLevel level, BlockPos at) {
		var fluid = level.getFluidState(at);
		return fluid.is(FluidTags.WATER) && fluid.isSource();
	}

	private static boolean inBody(ServerPlayer player, BlockPos at) {
		return player.getBoundingBox().intersects(new AABB(at));
	}

	/** A face that shows from the eye and takes a block into {@code at}. */
	private static Direction face(ServerPlayer player, BlockPos at) {
		ServerLevel level = player.level();
		for (Direction face : new Direction[] { Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN }) {
			BlockPos support = at.relative(face.getOpposite());
			BlockState state = level.getBlockState(support);
			if (!state.getFluidState().isEmpty() || !state.isFaceSturdy(level, support, face)) continue;
			if (TargetSightline.block(level, CollisionContext.of(player), player.getEyePosition(), support, player.blockInteractionRange(), face) != null) return face;
		}
		return null;
	}

	/** Notes what the eye sees now within {@code reach} blocks; true when water showed that was not known. */
	private boolean look(ServerPlayer player, int reach) {
		SeenTerrain.Reader<BlockState> sight = SeenTerrain.of(player);
		BlockPos eye = player.blockPosition();
		prices.clear();
		boolean wetter = false;
		for (int dy = -reach; dy <= reach + 1; dy++) for (int dx = -reach; dx <= reach; dx++) for (int dz = -reach; dz <= reach; dz++) {
			BlockPos cell = eye.offset(dx, dy, dz);
			BlockState state = sight.known(cell.getX(), cell.getY(), cell.getZ());
			if (state != null) wetter |= note(player, cell, state);
		}
		return wetter;
	}

	/** Up through the water to its top, and from the top to its shores. */
	private void lookFromWater(ServerPlayer player) {
		SeenTerrain.Reader<BlockState> sight = SeenTerrain.of(player);
		BlockPos body = BlockPos.containing(player.getX(), player.getY() + FLOATS_LOW, player.getZ());
		boolean under = player.isUnderWater();
		int reach = under ? 0 : SHORE_REACH;
		for (int dy = 0; dy <= (under ? TOP_REACH : 1); dy++) for (int dx = -reach; dx <= reach; dx++) for (int dz = -reach; dz <= reach; dz++) {
			BlockPos cell = body.offset(dx, dy, dz);
			BlockState state = sight.known(cell.getX(), cell.getY(), cell.getZ());
			if (state != null) note(player, cell, state);
		}
	}

	/** What the order saw in its last seconds, further off, without looking again. */
	private void recall(ServerPlayer player) {
		prices.clear();
		BlockPos eye = player.blockPosition();
		for (int dy = -RECALL_REACH; dy <= RECALL_REACH; dy++) for (int dx = -RECALL_REACH; dx <= RECALL_REACH; dx++) for (int dz = -RECALL_REACH; dz <= RECALL_REACH; dz++) {
			BlockPos cell = eye.offset(dx, dy, dz);
			BlockState state = SeenTerrain.remembered(player, cell.getX(), cell.getY(), cell.getZ());
			if (state != null) note(player, cell, state);
		}
		look(player, LOOK_REACH);
	}

	private boolean note(ServerPlayer player, BlockPos cell, BlockState state) {
		ServerLevel level = player.level();
		long key = cell.asLong();
		Kind kind = kind(state, level, cell);
		Kind before = seen.put(key, kind);
		if (kind == Kind.ROCK) {
			price.put(key, (int) prices.computeIfAbsent(state, block -> {
				double ticks = TravelBuilder.mineTicks(player, block, block.getDestroySpeed(level, cell))[1];
				return (int) Math.min(WaterPlan.NEVER, 10 + ticks * 5.0D * (block.getBlock() instanceof FallingBlock ? 3 : 1));
			}));
		}
		if (state.getBlock() instanceof FallingBlock) falling.add(key);
		else falling.remove(key);
		return kind == Kind.WATER && before != Kind.WATER;
	}

	static Kind kind(BlockState state, ServerLevel level, BlockPos cell) {
		var fluid = state.getFluidState();
		if (fluid.is(FluidTags.LAVA) || state.is(net.minecraft.world.level.block.Blocks.MAGMA_BLOCK) || state.is(net.minecraft.world.level.block.Blocks.FIRE)
				|| state.is(net.minecraft.world.level.block.Blocks.SOUL_FIRE)) return Kind.LAVA;
		boolean clear = state.getCollisionShape(level, cell).isEmpty();
		// It pulls the body up or down.
		if (state.is(net.minecraft.world.level.block.Blocks.BUBBLE_COLUMN)) return Kind.SHUT;
		if (!fluid.isEmpty()) return !clear ? Kind.SHUT : fluid.isSource() ? Kind.WATER : Kind.FLOW;
		if (clear) return state.is(net.minecraft.world.level.block.Blocks.COBWEB) || state.is(net.minecraft.world.level.block.Blocks.POWDER_SNOW) ? Kind.SHUT : Kind.OPEN;
		return TravelBuilder.unmineable(state) != null || !state.isCollisionShapeFullBlock(level, cell) ? Kind.SHUT : Kind.ROCK;
	}

	private void idle(ServerPlayer player) {
		apply(player, 0.0F, floats(player), false, false, player.getYRot(), player.getXRot(), player.getInventory().getSelectedSlot());
	}

	/** Turns toward the spot; true once the view is on it. */
	private boolean turn(ServerPlayer player, Vec3 spot, boolean sneak) {
		AgentInputState look = AgentInputStates.lookingAt(player, spot, 0.0F, 0.0F, false, false, false, false, false, InteractionHand.MAIN_HAND);
		float yaw = AgentInputStates.turnYaw(player.getYRot(), look.yaw()), pitch = AgentInputStates.turnPitch(player.getXRot(), look.pitch());
		apply(player, 0.0F, floats(player), sneak, false, yaw, pitch, player.getInventory().getSelectedSlot());
		return Math.abs(AgentInputStates.shortestAngleDelta(yaw, look.yaw())) <= 1.0F && Math.abs(pitch - look.pitch()) <= 1.0F;
	}

	private static float yaw(ServerPlayer player, Vec3 to) {
		return (float) Math.toDegrees(Math.atan2(-(to.x - player.getX()), to.z - player.getZ()));
	}

	private void apply(ServerPlayer player, float forward, boolean jump, boolean sneak, boolean attack, float yaw, float pitch, int slot) {
		if (lease == null) {
			input = AgentInputRuntime.controller(player);
			lease = input.acquire(AgentInputRuntime.requireAgentId(player), InputOwner.NAVIGATION, 100);
		}
		input.apply(lease, new AgentInputState(forward, 0.0F, jump, sneak, false, attack, false, yaw, pitch, slot, InteractionHand.MAIN_HAND));
	}

	private State fail(ServerPlayer player, String reason) {
		why = reason;
		if (ServerTravelController.DEBUG) LOGGER.info("WATER_FAILED {} at={}", reason, text(player.blockPosition()));
		stop(player);
		return State.FAILED;
	}

	private void stop(ServerPlayer player) {
		cancel(player);
		goal = null;
	}

	/** Something else had the body meanwhile: from where it is now. */
	void resumed() {
		if (running()) again();
	}

	void cancel(ServerPlayer player) {
		plan = null;
		steps = null;
		if (lease == null) return;
		try {
			input.release(lease);
		} catch (LeasedServerInputController.StaleInputLeaseException ignored) {
			// A lifecycle clear may already have invalidated every lease.
		}
		lease = null;
		input = null;
	}

	/** The way out of the water is used up: no more of this crossing. */
	void giveUp(ServerPlayer player, String reason) {
		fail(player, reason);
	}

	/** It ended for lava, not water. */
	boolean metLava() {
		return lava;
	}

	String why() {
		return why;
	}

	/** The way the body went last, or null when it went straight up. */
	Direction lastWay() {
		return lastWay;
	}

	int blocks() {
		return used.seals;
	}

	/** Blocks mined in all the order's crossings. */
	int mined() {
		return mined;
	}

	BlockPos began() {
		return began;
	}

	private static String text(BlockPos at) {
		return at.getX() + "," + at.getY() + "," + at.getZ();
	}
}
