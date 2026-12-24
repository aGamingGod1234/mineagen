package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.Vec3;

/** Farm's tree job: logs of the tree set under the feet in the cut trunk's place, one jump each, to reach its top. */
final class TrunkLadder {
	/** With the reach from the ground, enough for trunks of eleven logs. */
	static final int MOST_RUNGS = 5;
	private static final int STEP_TICKS = 40;

	enum Step { GOING, UP, FAILED }

	/** Logs set and not taken away again, lowest first. */
	final List<BlockPos> rungs = new ArrayList<>();
	private final CombatInputLease input = new CombatInputLease();
	/** The cell the feet stood in when this step began, where its log goes; null between steps. */
	private BlockPos cell;
	private int ticks;

	boolean climbing() {
		return cell != null;
	}

	/** Whether the body stands on what was set. */
	boolean carries(ServerPlayer player) {
		return !rungs.isEmpty() && player.getY() >= rungs.getLast().getY() + 0.9D && player.blockPosition().getX() == rungs.getLast().getX()
				&& player.blockPosition().getZ() == rungs.getLast().getZ();
	}

	/** One tick of the step up; the caller holds the log and saw the cell over the head open. */
	Step climb(ServerPlayer player, FarmJobs.Hands hands) {
		if (cell == null) {
			cell = player.blockPosition();
			ticks = 0;
		}
		if (++ticks > STEP_TICKS) return end(Step.FAILED);
		Vec3 floor = Vec3.atBottomCenterOf(cell);
		if (player.onGround() && player.getY() < cell.getY() + 0.5D) {
			boolean down = ServerLookController.turnToward(player, floor);
			// In the middle first: off it, the head meets the leaves beside the shaft.
			double dx = floor.x - player.getX(), dz = floor.z - player.getZ();
			boolean centred = Math.max(Math.abs(dx), Math.abs(dz)) <= 0.15D;
			float[] to = centred ? new float[2] : BrinkGuard.keysToward(player.getYRot(), dx, dz);
			keys(player, to[0], to[1], down && centred);
			return Step.GOING;
		}
		keys(player, 0.0F, 0.0F, false);
		if (player.getY() < cell.getY() + 1.001D) return Step.GOING;
		try {
			hands.useBlock(player, cell.below(), Direction.UP);
		} catch (AgentDomainException refused) {
			return Step.GOING;
		}
		if (player.level().getBlockState(cell).getCollisionShape(player.level(), cell).isEmpty()) return Step.GOING;
		rungs.add(cell);
		return end(Step.UP);
	}

	/** Lets go of the keys; the logs stay known. */
	void stop() {
		input.release();
		cell = null;
	}

	private Step end(Step how) {
		stop();
		return how;
	}

	private void keys(ServerPlayer player, float forward, float strafe, boolean jump) {
		input.apply(player, new AgentInputState(forward, strafe, jump, false, false, false, false,
				player.getYRot(), player.getXRot(), player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
	}
}
