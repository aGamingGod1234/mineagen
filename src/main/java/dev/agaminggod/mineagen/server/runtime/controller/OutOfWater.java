package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import dev.agaminggod.mineagen.server.runtime.reflex.EscapeMoves;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * What a player does in water with no bank in reach, for {@link ServerEscapeController}: a flooded step counts as climbed
 * once the body floats at its height, the water that runs into the body's own cut is blocked where it comes in, stairs
 * are cut on beside water that stays, and over open water the body swims to land in sight.
 */
final class OutOfWater {
	private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(OutOfWater.class);
	/** Steps climbed do not use up tries; this many moves in all, so a current that carries the body back down ends it. */
	static final int MAX_STEPS = 64;
	static final int MAX_PLUGS = 6, MAX_CUTS = 2, MAX_SWIMS = 3;
	/** Water comes into a cut from one or two sides; from more it is a lake, and blocks do not stop it. */
	static final int LEAK_SIDES = 2;
	/** Levels the stairs beside the water rise: water does not run up, so the second is dry with a block between. */
	static final int CUT_RISE = 2;
	/** Ticks for a cut to run dry once its leak is blocked. */
	private static final int DRAIN_TICKS = 40;
	private static final int LOOK_TICKS = 60;
	private static final int SINK_TICKS = 30;
	/** A body 0.6 wide has this much play in a one-wide column. */
	private static final double OVER_STEP = 0.21D;

	private int steps, plugs, cuts, swims, sinkTicks;
	private boolean noLand;
	private final Set<Direction> cutWays = EnumSet.noneOf(Direction.class);
	private final List<BlockPos> refusedLand = new ArrayList<>();
	/** Cells that took no block (a waterlogged rail, kelp behind a corner): not tried again. */
	private final Set<BlockPos> refusedPlugs = new HashSet<>();
	private final Set<BlockPos> plugged = new HashSet<>();
	private final Map<java.util.UUID, double[]> mobDistances = new HashMap<>();

	/** Off unless -Dmineagen.body.outOfWater=true. */
	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("body.outOfWater");
	}

	/**
	 * Afloat with the feet at the step's height and the whole body over it: the next step is in reach from there. A body half
	 * over the step before is still under that one's lower roof.
	 */
	static boolean onStep(double x, double y, double z, BlockPos step) {
		return Math.abs(x - step.getX() - 0.5D) <= OVER_STEP && Math.abs(z - step.getZ() - 0.5D) <= OVER_STEP && y >= step.getY() - 0.05D;
	}

	/** Whether one more climbed step gives its try back. */
	boolean climbed() {
		return ++steps < MAX_STEPS;
	}

	boolean mayPlug() {
		return plugs < MAX_PLUGS;
	}

	boolean mayCut() {
		return cuts < MAX_CUTS;
	}

	boolean maySwim() {
		return swims < MAX_SWIMS && !noLand;
	}

	void plugging(BlockPos at) {
		plugs++;
		LOGGER.info("OUT_OF_WATER blocks the leak at {}", at.toShortString());
	}

	/** A reflex broke into the move: the block was not refused. */
	void plugInterrupted() {
		plugs--;
	}

	boolean plugRefused(BlockPos cell) {
		return refusedPlugs.contains(cell);
	}

	/** The cells its blocks hold water back in: whoever digs on leaves them be. */
	Set<BlockPos> plugged() {
		return plugged;
	}

	void cutting(BlockPos from, Direction way) {
		cuts++;
		cutWays.add(way);
		sinkTicks = 0;
		LOGGER.info("OUT_OF_WATER cuts on beside the water from {} heading {}", from.toShortString(), way.getName());
	}

	ShoreSwim swimming(BlockPos from, long leftMs) {
		swims++;
		LOGGER.info("OUT_OF_WATER looks for land from {}", from.toShortString());
		return new ShoreSwim(null, refusedLand, leftMs);
	}

	/** A look that found nowhere to swim to finds nothing the next time either. */
	void swam(ShoreSwim swim) {
		if (!swim.swims()) noLand = true;
	}

	/** The nearest mob a player stops swimming for, looked for four times a second with the head up; or null. */
	Mob mobNear(ServerPlayer player) {
		if (player.isUnderWater() || player.tickCount % 5 != 0) return null;
		return player.level().getEntitiesOfClass(Mob.class, player.getBoundingBox().inflate(ServerDigController.HOSTILE_RANGE),
				mob -> player.distanceTo(mob) <= ServerDigController.HOSTILE_RANGE && ThreatPerception.isSensedThreat(player, mob)
						&& ServerDigController.stopsDig(player, mob, mobDistances, false))
				.stream().min((a, b) -> Double.compare(player.distanceTo(a), player.distanceTo(b))).orElse(null);
	}

	/** A cut starts from the floor: a second to sink onto it, where one is right under the body. */
	boolean waitsToSink(boolean onGround) {
		return !onGround && sinkTicks++ < SINK_TICKS;
	}

	/**
	 * The cell the water in the body's own cell (or the one at its head) runs in from: a side with more water in it. Null in
	 * still water, which no block drains, where it comes from too many sides to be a leak, and for water falling on the head,
	 * whose cell a body afloat reaches into.
	 */
	static BlockPos leak(BlockPos feet, Function<BlockPos, FluidState> fluid, Predicate<BlockPos> open) {
		for (BlockPos own : List.of(feet.above(), feet)) if (fluid.apply(own).isSource()) return null;
		for (BlockPos own : List.of(feet.above(), feet)) {
			FluidState in = fluid.apply(own);
			if (!water(in)) continue;
			BlockPos from = null;
			int sides = 0;
			for (Direction side : Direction.Plane.HORIZONTAL) {
				BlockPos beside = own.relative(side);
				FluidState there = fluid.apply(beside);
				if (!water(there) || !open.test(beside) || !feeds(in, there)) continue;
				if (from == null) from = beside;
				sides++;
			}
			if (from != null) return sides > LEAK_SIDES ? null : from.immutable();
		}
		return null;
	}

	/** By its kind, not its tag: the rule holds before any tags are loaded. */
	private static boolean water(FluidState state) {
		return Fluids.WATER.isSame(state.getType());
	}

	private static boolean feeds(FluidState in, FluidState there) {
		return there.isSource() || there.getAmount() > in.getAmount();
	}

	/** A side to cut stairs into: rock at the step and its headroom, no water beside them or at the head, and not tried before. */
	Direction cutWay(BlockPos feet, Predicate<BlockPos> rock, Predicate<BlockPos> water, Predicate<Direction> digs) {
		// The first cell a stair opens is at the head's height: water there runs straight into it.
		if (water.test(feet.above())) return null;
		for (Direction way : Direction.Plane.HORIZONTAL) {
			if (cutWays.contains(way)) continue;
			BlockPos step = feet.relative(way);
			boolean dry = rock.test(step) && digs.test(way);
			for (int up = 1; up <= 2 && dry; up++) {
				BlockPos cell = step.above(up);
				dry = !water.test(cell);
				for (Direction side : Direction.values()) if (!cell.relative(side).equals(feet.above(up)) && water.test(cell.relative(side))) dry = false;
			}
			if (dry) return way;
		}
		return null;
	}

	/**
	 * A block into {@code cell} against whichever solid neighbour can be aimed at, then time for the cut to run dry. Done
	 * once it is placed, failed when no side of it takes a block in 3 s.
	 */
	EscapeMoves.Move plug(ServerEscapeController.Environment hands, String item, BlockPos cell) {
		int[] ticks = {0, 0};
		return (player, input) -> {
			boolean placed = !player.level().getBlockState(cell).getCollisionShape(player.level(), cell).isEmpty();
			if (placed) {
				plugged.add(cell);
				if (!player.isInWater() || ++ticks[1] > DRAIN_TICKS) return new EscapeMoves.Result(EscapeMoves.Status.DONE, "blocked the water at " + cell.toShortString());
				input.accept(keys(player, 0.0F, player.isUnderWater(), player.getYRot(), player.getXRot()));
				return new EscapeMoves.Result(EscapeMoves.Status.RUNNING, "waiting for the cut to run dry");
			}
			if (++ticks[0] > LOOK_TICKS) {
				refusedPlugs.add(cell);
				return new EscapeMoves.Result(EscapeMoves.Status.FAILED, "could not place a block into " + cell.toShortString() + " in 3 s");
			}
			// The body reaches into the cell: back to the middle of its own first.
			if (player.getBoundingBox().intersects(new AABB(cell))) {
				double dx = player.getBlockX() + 0.5D - player.getX(), dz = player.getBlockZ() + 0.5D - player.getZ();
				float yaw = AgentInputStates.turnYaw(player.getYRot(), Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz))));
				input.accept(keys(player, Math.hypot(dx, dz) > 0.1D ? 0.5F : 0.0F, player.isUnderWater(), yaw, player.getXRot()));
				return new EscapeMoves.Result(EscapeMoves.Status.RUNNING, "stepping clear of " + cell.toShortString());
			}
			for (Direction face : Direction.values()) {
				BlockPos against = cell.relative(face.getOpposite());
				if (!player.level().getBlockState(against).isFaceSturdy(player.level(), against, face)) continue;
				Vec3 aim;
				try { aim = hands.aim(player, cell, face, item); }
				catch (RuntimeException refused) { continue; }
				var look = AgentInputStates.lookingAt(player, aim, 0, 0, player.isUnderWater(), false, false, false, false, InteractionHand.MAIN_HAND);
				float yaw = AgentInputStates.turnYaw(player.getYRot(), look.yaw()), pitch = AgentInputStates.turnPitch(player.getXRot(), look.pitch());
				input.accept(keys(player, 0.0F, player.isUnderWater(), yaw, pitch));
				if (Math.abs(AgentInputStates.shortestAngleDelta(yaw, look.yaw())) <= 1.0F && Math.abs(pitch - look.pitch()) <= 1.0F) {
					try { hands.place(player, cell, face, item); } catch (RuntimeException refused) { /* not ready yet; next tick */ }
				}
				return new EscapeMoves.Result(EscapeMoves.Status.RUNNING, "blocking the water at " + cell.toShortString());
			}
			input.accept(keys(player, 0.0F, player.isUnderWater(), player.getYRot(), player.getXRot()));
			return new EscapeMoves.Result(EscapeMoves.Status.RUNNING, "looking for a side of " + cell.toShortString() + " to build against");
		};
	}

	private static AgentInputState keys(ServerPlayer player, float forward, boolean jump, float yaw, float pitch) {
		return new AgentInputState(forward, 0.0F, jump, false, false, false, false, yaw, pitch, player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND);
	}
}
