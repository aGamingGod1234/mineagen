package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import dev.agaminggod.mineagen.server.runtime.input.InputLease;
import dev.agaminggod.mineagen.server.runtime.input.InputOwner;
import dev.agaminggod.mineagen.server.runtime.input.LeasedServerInputController;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Afloat with no bank near: comes up, looks once round from the top of the water and swims to the nearest land it sees, as a
 * player does. It ends a few blocks off, where {@link DigWaterExit} finds the bank to climb.
 */
final class ShoreSwim implements ServerController {
	/** How far it looks for land, and how near it brings the body: well inside what the way out of the water searches. */
	static final int REACH = 64, STOPS_OFF = 6;
	/** Land this close was there for the way out already. */
	static final int LEAST = 8;
	/** Land that let no body out is not swum to again, nor the land right beside it. */
	private static final double REFUSED_APART = 12.0D;
	/** Blocks a second at the top of the water, and the time kept for climbing out. */
	private static final double SPEED = 1.6D;
	private static final long CLIMB_MS = 5_000L;
	private static final float TURN = 9.0F, AHEAD = 20.0F, FACING = 30.0F;
	private static final int COLUMNS_PER_TICK = 100, MAX_UNDER_TICKS = 100, STUCK_TICKS = 80;
	private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(ShoreSwim.class);

	/** A column of the look round, by its place from the body and how far round from the first view it lies. */
	record Column(int dx, int dz, float turn) { }

	private final List<BlockPos> refused;
	private final BlockPos column;
	private final long leftMs;
	private long startedAt = -1L;
	private List<Column> columns;
	private int next, underTicks, stuckTicks;
	private float turned;
	private BlockPos eye, land;
	private double nearest = Double.MAX_VALUE;
	private boolean swims;
	private InputLease lease;
	private LeasedServerInputController input;

	/** {@code column}: open water to swim to instead of land, or null. {@code refused}: land tried before; the land this one swims to is added. */
	ShoreSwim(BlockPos column, List<BlockPos> refused, long leftMs) {
		this.column = column;
		this.refused = refused;
		this.leftMs = leftMs;
	}

	/** Off unless -Dmineagen.dig.swimAshore=true. */
	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("dig.swimAshore");
	}

	boolean toColumn() {
		return column != null;
	}

	/** Whether it had somewhere to swim to; without that another look finds nothing either. */
	boolean swims() {
		return swims;
	}

	/** Whether the eye sees open water at the order's height and at the top of the water there, near enough to swim to. */
	static boolean openWater(ServerPlayer player, BlockPos at, long leftMs) {
		double away = Math.hypot(at.getX() + 0.5D - player.getX(), at.getZ() + 0.5D - player.getZ());
		return away <= REACH && inTime(away, leftMs) && water(player, at) && water(player, at.atY(top(player)));
	}

	private static boolean water(ServerPlayer player, BlockPos at) {
		BlockState state = SeenTerrain.of(player).known(at.getX(), at.getY(), at.getZ());
		return state != null && state.getFluidState().is(FluidTags.WATER) && state.getCollisionShape(player.level(), at).isEmpty();
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		if (startedAt < 0L) startedAt = now;
		if (now - startedAt >= leftMs) return failed("ran out of time on the way to land");
		boolean under = player.isUnderWater();
		underTicks = under ? underTicks + 1 : 0;
		if (underTicks > MAX_UNDER_TICKS) return failed("the water kept the head under");
		if (!swims && column != null) {
			land = column;
			swims = true;
		}
		return swims ? swim(player) : look(player, under);
	}

	private TickResult look(ServerPlayer player, boolean under) {
		if (columns == null) {
			columns = columns(player.getYRot());
			eye = player.blockPosition();
		}
		if (under || !player.isInWater()) {
			apply(player, player.getYRot(), 0.0F, false);
			return TickResult.running(0.0D);
		}
		SeenTerrain.Reader<BlockState> sight = SeenTerrain.of(player);
		int top = top(player), asked = 0;
		while (next < columns.size() && columns.get(next).turn() <= turned + AHEAD && asked++ < COLUMNS_PER_TICK) {
			Column at = columns.get(next++);
			double away = Math.hypot(at.dx(), at.dz());
			if (away >= nearest) continue;
			BlockPos cell = new BlockPos(eye.getX() + at.dx(), top, eye.getZ() + at.dz());
			if (refused(refused, cell) || !ground(player, sight, cell) && !ground(player, sight, cell.above())) continue;
			nearest = away;
			land = cell;
		}
		if (next >= columns.size()) {
			if (land == null) return failed("no land in sight within " + REACH + " blocks");
			if (!inTime(nearest, leftMs)) return failed("the land in sight at " + text(land) + " is " + Math.round(nearest) + " blocks off, too far for the time left");
			if (ServerTravelController.DEBUG) LOGGER.info("SHORE_SWIM from {} to {}", eye, land);
			swims = true;
			nearest = Double.MAX_VALUE;
			return TickResult.running(0.0D);
		}
		// The view goes on once everything in it has been looked at.
		boolean seen = columns.get(next).turn() > turned + AHEAD;
		if (seen) turned += TURN;
		apply(player, player.getYRot() + (seen ? TURN : 0.0F), 5.0F, false);
		return TickResult.running(0.0D);
	}

	private TickResult swim(ServerPlayer player) {
		double dx = land.getX() + 0.5D - player.getX(), dz = land.getZ() + 0.5D - player.getZ(), away = Math.hypot(dx, dz);
		float yaw = (float) Math.toDegrees(Math.atan2(-dx, dz));
		if (column == null ? away <= STOPS_OFF : player.blockPosition().getX() == column.getX() && player.blockPosition().getZ() == column.getZ()) {
			if (column == null) refused.add(land);
			return TickResult.succeeded("SHORE_NEAR", "swam to " + text(land));
		}
		// Turns first: what the water ahead runs into is unknown until the eye has been on it.
		if (!faces(player.getYRot(), yaw)) {
			apply(player, yaw, 0.0F, false);
			return TickResult.running(0.0D);
		}
		if (away < nearest - 0.5D) {
			nearest = away;
			stuckTicks = 0;
		} else if (++stuckTicks > STUCK_TICKS) return failed("got no nearer to " + text(land));
		WalkabilityView world = new MinecraftNavigationWorld(player.level(), player);
		if (ServerTravelController.dropAhead(world, player.getX(), Mth.floor(player.getY()), player.getZ(), yaw)) return failed("the water runs over a drop on the way to " + text(land));
		apply(player, yaw, player.isUnderWater() ? SwimPlanning.SURFACING_PITCH : 0.0F, true);
		return TickResult.running(0.0D);
	}

	/** Seen, solid and dry: something to climb onto, or the foot of a cliff beside it. */
	private static boolean ground(ServerPlayer player, SeenTerrain.Reader<BlockState> sight, BlockPos cell) {
		BlockState state = sight.known(cell.getX(), cell.getY(), cell.getZ());
		return state != null && state.getFluidState().isEmpty() && state.isCollisionShapeFullBlock(player.level(), cell);
	}

	/** The highest water in the body's own column. */
	private static int top(ServerPlayer player) {
		return top(player.blockPosition(), cell -> player.level().getFluidState(cell).is(FluidTags.WATER));
	}

	static int top(BlockPos body, java.util.function.Predicate<BlockPos> water) {
		BlockPos at = water.test(body) ? body : body.below();
		while (water.test(at.above()) && at.getY() - body.getY() < 3) at = at.above();
		return at.getY();
	}

	static boolean refused(List<BlockPos> refused, BlockPos land) {
		for (BlockPos before : refused) if (Math.hypot(before.getX() - land.getX(), before.getZ() - land.getZ()) < REFUSED_APART) return true;
		return false;
	}

	static boolean faces(float yaw, float wanted) {
		return Math.abs(Mth.wrapDegrees(wanted - yaw)) <= FACING;
	}

	static boolean inTime(double blocks, long leftMs) {
		return blocks / SPEED * 1000.0D + CLIMB_MS <= leftMs;
	}

	/** Every column near, each second and third one further off, in the order the turning view comes to them. */
	static List<Column> columns(float yaw) {
		List<Column> out = new ArrayList<>();
		for (int dx = -REACH; dx <= REACH; dx++) for (int dz = -REACH; dz <= REACH; dz++) {
			double away = Math.hypot(dx, dz);
			if (away < LEAST || away > REACH) continue;
			int apart = away <= 20.0D ? 1 : away <= 40.0D ? 2 : 3;
			if (dx % apart != 0 || dz % apart != 0) continue;
			out.add(new Column(dx, dz, Mth.positiveModulo((float) Math.toDegrees(Math.atan2(-dx, dz)) - yaw, 360.0F)));
		}
		out.sort(Comparator.comparingDouble(Column::turn));
		return out;
	}

	private void apply(ServerPlayer player, float yaw, float pitch, boolean forward) {
		if (lease == null) {
			input = AgentInputRuntime.controller(player);
			lease = input.acquire(AgentInputRuntime.requireAgentId(player), InputOwner.NAVIGATION, 100);
		}
		boolean jump = SwimPlanning.floatJump(player.isInWater(), player.onGround(), player.isUnderWater()) || forward && player.horizontalCollision;
		input.apply(lease, new AgentInputState(forward ? 1.0F : 0.0F, 0.0F, jump, false, false, false, false, Mth.wrapDegrees(yaw), pitch,
				player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
	}

	private TickResult failed(String why) {
		if (land != null && swims && column == null) refused.add(land);
		return TickResult.failed("SHORE_NOT_REACHED", why, 0.0D);
	}

	@Override
	public void resumed(ServerPlayer player) {
		// Pushed and turned about meanwhile: how near it was no longer counts, and a look round begins again.
		stuckTicks = 0;
		nearest = Double.MAX_VALUE;
		if (swims) return;
		columns = null;
		next = 0;
		turned = 0.0F;
		land = null;
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (lease == null) return;
		try {
			input.release(lease);
		} catch (LeasedServerInputController.StaleInputLeaseException ignored) {
			// A lifecycle clear may already have invalidated every lease.
		}
		lease = null;
		input = null;
	}

	private static String text(BlockPos at) {
		return at.getX() + "," + at.getY() + "," + at.getZ();
	}
}
