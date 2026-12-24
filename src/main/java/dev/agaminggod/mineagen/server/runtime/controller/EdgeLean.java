package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.runtime.DesiredBlockState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputRuntime;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import dev.agaminggod.mineagen.server.runtime.input.InputLease;
import dev.agaminggod.mineagen.server.runtime.input.InputOwner;
import dev.agaminggod.mineagen.server.runtime.input.LeasedServerInputController;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.Vec3;

/**
 * One block laid out over an edge: the body crouches (vanilla then holds it at the lip), leans past the side of the block it
 * stands on, clicks that side and steps back to the middle. Less far, it turns a bed or stairs set beside it. For {@link ServerPlanController}, switch build.plan.
 */
final class EdgeLean implements ServerController {
	/** Past the lip by this much the side shows, with the body still held up. */
	static final double OUT = 0.72D;
	/** Back against a wall, so that a block set beside the body is looked at from behind. */
	static final double STEP_BACK = 0.17D;
	/** Leaned out sideways, this far back from the middle, so that the look goes along the edge. */
	static final double STAND_BACK = 0.25D;
	/** Stepped back beside a block to come, this near to it, so that the look goes past its side. */
	static final double BED_SIDE = 0.13D;
	private static final double BACK = 0.1D, MIDDLE = 0.17D;
	private static final int MOVE_TICKS = 60, AIM_TICKS = 60, RIM = 3;

	private final BlockPos spot, at;
	private final Direction way;
	private final String item;
	private final DesiredBlockState desired;
	private final ServerPlanController.Hands hands;
	private final double far, aside;
	private AgentInputStates.MotorState motor;
	private InputLease lease;
	private LeasedServerInputController input;
	private int stage, ticks, missed;
	private ServerPlanController.Click click;
	private String why = "";
	private boolean stands;

	EdgeLean(BlockPos spot, Direction way, double aside, BlockPos at, String item, DesiredBlockState desired, double far, ServerPlanController.Hands hands) {
		this.spot = spot;
		this.way = way;
		this.aside = aside;
		this.at = at;
		this.item = item;
		this.desired = desired;
		this.far = far;
		this.hands = hands;
	}

	/** Back to the middle of the block it stands on, so that it falls straight down when that is dug. */
	static EdgeLean middle(BlockPos spot) {
		EdgeLean lean = new EdgeLean(spot, Direction.NORTH, 0.0D, spot, "", null, 0.0D, null);
		lean.stage = 2;
		lean.stands = true;
		return lean;
	}

	/** Off the rim of the ladder whose top it stands on, away from the wall, so that it goes down it. */
	static EdgeLean offRim(BlockPos spot, Direction away) {
		EdgeLean lean = new EdgeLean(spot, away, 0.0D, spot, "", null, 0.0D, null);
		lean.stage = RIM;
		return lean;
	}

	static boolean offMiddle(ServerPlayer player, BlockPos spot) {
		return Math.max(Math.abs(player.getX() - spot.getX() - 0.5D), Math.abs(player.getZ() - spot.getZ() - 0.5D)) > MIDDLE;
	}

	/** How far the body's middle is from the middle of its block, toward the edge. */
	private double out(ServerPlayer player) {
		return (player.getX() - spot.getX() - 0.5D) * way.getStepX() + (player.getZ() - spot.getZ() - 0.5D) * way.getStepZ();
	}

	/** How far it still has to go along the edge. */
	private double side(ServerPlayer player) {
		return way.getAxis() == Direction.Axis.X ? spot.getZ() + 0.5D + aside - player.getZ() : spot.getX() + 0.5D + aside - player.getX();
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		ticks++;
		if (stage == RIM) {
			if (!player.onGround() || player.getY() < spot.getY() - 0.1D) return end(player, TickResult.succeeded("OFF_RIM", "off the top of the ladder"));
			if (ticks > MOVE_TICKS) return end(player, TickResult.failed("BUILD_BLOCKED", "it could not step off the top of the ladder", 0.0D));
			move(player, 1, now);
			return TickResult.running(0.5D);
		}
		if (player.getY() < spot.getY() - 0.6D) return end(player, TickResult.failed("FELL", "it slipped off the edge at " + spot.toShortString(), 0.0D));
		return switch (stage) {
			case 0 -> {
				if (out(player) >= far && player.onGround() && (aside == 0.0D || Math.abs(side(player)) < 0.1D || ticks > MOVE_TICKS / 2)) { stage = 1; ticks = 0; hold(player, now); yield TickResult.running(0.3D); }
				if (ticks > MOVE_TICKS) { why = "it could not lean out past the edge"; back(); yield TickResult.running(0.3D); }
				move(player, 1, now);
				yield TickResult.running(0.1D);
			}
			case 1 -> aim(player, now);
			default -> {
				if (Math.abs(out(player)) <= BACK && (item.isEmpty() ? Math.abs(side(player)) <= BACK : true) || ticks > MOVE_TICKS) yield end(player, stands ? TickResult.succeeded("LAID", "laid over the edge") : TickResult.failed("BUILD_BLOCKED", why, 0.0D));
				move(player, Math.abs(out(player)) <= BACK ? 0 : out(player) > 0.0D ? -1 : 1, now);
				yield TickResult.running(0.9D);
			}
		};
	}

	private TickResult aim(ServerPlayer player, long now) {
		if (ticks > AIM_TICKS || missed > 3) { if (why.isEmpty()) why = "the click never landed"; back(); return TickResult.running(0.6D); }
		try {
			if (click == null) click = hands.aim(player, at, item, desired);
			Vec3 to = click.look().subtract(player.getEyePosition());
			float yaw = (float) Math.toDegrees(Math.atan2(-to.x, to.z)), pitch = (float) -Math.toDegrees(Math.atan2(to.y, Math.sqrt(to.x * to.x + to.z * to.z)));
			if (Math.abs(net.minecraft.util.Mth.wrapDegrees(yaw - player.getYRot())) > 1.0F || Math.abs(pitch - player.getXRot()) > 1.0F) {
				apply(player, new AgentInputStates.MotorTarget(yaw, pitch, false, false, false), now);
				return TickResult.running(0.5D);
			}
			String refused = hands.place(player, at, click.face(), item, desired);
			if (refused == null) { stands = true; back(); }
			else { why = refused; missed++; click = null; }
		} catch (AgentDomainException refused) {
			why = refused.code() + " " + refused.getMessage();
			missed++;
			click = null;
		}
		hold(player, now);
		return TickResult.running(0.6D);
	}

	private void back() { stage = 2; ticks = 0; }

	private void hold(ServerPlayer player, long now) {
		apply(player, new AgentInputStates.MotorTarget(player.getYRot(), player.getXRot(), false, false, false), now);
	}

	/** Crouched but on a ladder's rim, where that would hold it back, looking back at the block it stands on, whichever way it goes. */
	private void move(ServerPlayer player, int sign, long now) {
		double side = side(player);
		if (stage == 0 && aside != 0.0D && Math.abs(side) >= 0.1D && out(player) >= far) sign = 0;
		double dx = way.getStepX() * sign, dz = way.getStepZ() * sign;
		if (way.getAxis() == Direction.Axis.X) dz = side; else dx = side;
		apply(player, new AgentInputStates.MotorTarget(TravelBuilder.yaw(way.getOpposite()), 75.0F, true, false, false, (float) Math.toDegrees(Math.atan2(-dx, dz))), now);
	}

	private void apply(ServerPlayer player, AgentInputStates.MotorTarget target, long now) {
		if (motor == null) motor = AgentInputStates.MotorState.initial(player.getYRot(), player.getXRot());
		AgentInputStates.MotorStep step = AgentInputStates.stepMotor(motor, target, now);
		motor = step.state();
		if (lease == null) {
			input = AgentInputRuntime.controller(player);
			lease = input.acquire(AgentInputRuntime.requireAgentId(player), InputOwner.NAVIGATION, 100);
		}
		input.apply(lease, new AgentInputState(step.forward(), step.strafe(), step.jump(), stage != RIM, false, false, false,
				step.state().yaw(), step.state().pitch(), player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
	}

	private TickResult end(ServerPlayer player, TickResult result) { cancel(player); return result; }

	@Override
	public void cancel(ServerPlayer player) {
		motor = null;
		if (lease == null) return;
		try {
			input.release(lease);
		} catch (LeasedServerInputController.StaleInputLeaseException ignored) {
			// A lifecycle clear may already have invalidated every lease.
		}
		lease = null;
		input = null;
	}
}
