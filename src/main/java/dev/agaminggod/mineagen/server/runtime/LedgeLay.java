package dev.agaminggod.mineagen.server.runtime;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.runtime.controller.ServerController;
import dev.agaminggod.mineagen.server.runtime.controller.ServerShelterController;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * One whole block that cannot be clicked from where the body stands, laid from where it can: {@link PlaceStep} finds the spot,
 * mostly crouched out over the edge, and takes the body back in before this ends. Never ends with the body over the edge.
 */
final class LedgeLay implements ServerController {
	private static final int AIM_TICKS = 40, CLICKS = 3;

	private final BlockPos at;
	private final Direction face;
	private final long until;
	private final ServerShelterController.Environment hands;
	private final PlaceStep.Keys keys;
	private final PlaceStep step;
	private TickResult done;
	private int aimed, clicks;

	LedgeLay(BlockPos at, Direction face, long until, ServerShelterController.Environment hands, Consumer<AgentInputState> press, Runnable let) {
		this.at = at.immutable();
		this.face = face;
		this.until = until;
		this.hands = hands;
		this.step = new PlaceStep(at, face, false, new AABB(BlockPos.ZERO));
		this.keys = new PlaceStep.Keys() {
			public void press(AgentInputState state) { press.accept(state); }
			public void let() { let.run(); }
		};
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		if (done == null && now >= until) done = failed("no time left to lay it");
		if (done == null && step.steps(player, now, keys, () -> refusal(player))) return TickResult.running(0.3D);
		if (done == null) done = lay(player);
		if (done == null || step.back(player, now, keys)) return TickResult.running(0.7D);
		return done;
	}

	private AgentDomainException refusal(ServerPlayer player) {
		try {
			hands.aim(player, at, face);
			return null;
		} catch (AgentDomainException refused) {
			return refused;
		}
	}

	/** Turns to the face and clicks it; null while it is still turning. */
	private TickResult lay(ServerPlayer player) {
		try {
			Vec3 aim = hands.aim(player, at, face);
			AgentInputState look = AgentInputStates.lookingAt(player, aim, 0.0F, 0.0F, false, step.crouched(), false, false, false, InteractionHand.MAIN_HAND);
			float yaw = AgentInputStates.turnYaw(player.getYRot(), look.yaw()), pitch = AgentInputStates.turnPitch(player.getXRot(), look.pitch());
			keys.press(new AgentInputState(0.0F, 0.0F, false, step.crouched(), false, false, false, yaw, pitch, player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
			if (Math.abs(AgentInputStates.shortestAngleDelta(yaw, look.yaw())) > 1.0F || Math.abs(pitch - look.pitch()) > 1.0F)
				return ++aimed > AIM_TICKS ? failed("the view did not settle") : null;
			String why = hands.place(player, at, face);
			if (why == null) return TickResult.succeeded("LAID", "laid at " + at.toShortString());
			return ++clicks >= CLICKS ? failed(why) : null;
		} catch (AgentDomainException refused) {
			return TickResult.failed(refused.code(), refused.getMessage(), 0.0D);
		}
	}

	private TickResult failed(String why) {
		return TickResult.failed("BUILD_BLOCKED", "could not lay the floor at " + at.toShortString() + ": " + why, 0.0D);
	}

	@Override
	public void resumed(ServerPlayer player) {
		aimed = 0;
		step.resumed(player);
	}

	@Override
	public void cancel(ServerPlayer player) {
		step.cancel(player);
		keys.let();
	}
}
