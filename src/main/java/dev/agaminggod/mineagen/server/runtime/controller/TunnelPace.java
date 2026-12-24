package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.Switches;
import dev.agaminggod.mineagen.server.runtime.OreHarvestFacts;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;

/**
 * The pace of a walk's tunnel, never its shape. A cut whose every wall is in view, dry and full needs no wait for a flow
 * or a fall, and on the way through it the pick already works on the block it leads to, as a player holds forward and
 * attack. Anything unseen, wet, open or loose beside the cut keeps the wait.
 */
final class TunnelPace {
	private BlockPos ahead;

	/** Off unless -Dmineagen.travel.tunnelPace=true. */
	static boolean enabled() {
		return Switches.get("travel.tunnelPace");
	}

	/**
	 * Whether nothing can flow or fall into the cut {@code cells} long and two high ahead of the body.
	 *
	 * @param now a cell's block when it is in view this tick, else null
	 */
	static boolean closedIn(BlockPos feet, Direction direction, int cells, Function<BlockPos, BlockState> now, Predicate<BlockPos> fullBlock) {
		if (cells < 1) return false;
		for (int distance = 1; distance <= cells; distance++) for (int row = 0; row <= 1; row++) {
			BlockPos cell = feet.relative(direction, distance).above(row);
			for (Direction side : Direction.values()) {
				if (side == direction.getOpposite() || side == (row == 0 ? Direction.UP : Direction.DOWN) || side == direction && distance < cells) continue;
				BlockPos wall = cell.relative(side);
				BlockState state = now.apply(wall);
				if (state == null || !state.getFluidState().isEmpty() || !fullBlock.test(wall)) return false;
				if (side == Direction.UP && state.getBlock() instanceof FallingBlock) return false;
			}
		}
		return true;
	}

	static boolean closedIn(ServerPlayer player, BlockPos feet, Direction direction, int cells) {
		var seen = dev.agaminggod.mineagen.server.perception.SeenTerrain.of(player);
		return closedIn(feet, direction, cells, at -> seen.seesNow(at.getX(), at.getY(), at.getZ()) ? player.level().getBlockState(at) : null,
				at -> player.level().getBlockState(at).isCollisionShapeFullBlock(player.level(), at));
	}

	/** The head block the tunnel goes on with past {@code goal}, or null: the caller has judged that the tunnel does. */
	void walksTo(BlockPos head) {
		ahead = head;
	}

	/** The block to mine while walking up to it, with the tool in hand; null when there is none to begin on. */
	BlockPos mineAhead(ServerPlayer player) {
		if (ahead == null) return null;
		BlockState state = player.level().getBlockState(ahead);
		if (state.isAir() || !state.getFluidState().isEmpty() || !state.isCollisionShapeFullBlock(player.level(), ahead)
				|| state.getBlock() instanceof FallingBlock || TravelBuilder.toolSlot(player, state) != player.getInventory().getSelectedSlot()
				|| OreHarvestFacts.stopReason(player, state, ahead) != null) return ahead = null;
		return player.getEyePosition().distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(ahead)) > 4.5D ? null : ahead;
	}

	static boolean aimedAt(ServerPlayer player, BlockPos block) {
		BlockHitResult hit = TravelBuilder.crosshair(player);
		return hit != null && hit.getBlockPos().equals(block);
	}
}
