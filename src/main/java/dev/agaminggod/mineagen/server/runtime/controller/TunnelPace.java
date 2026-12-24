package dev.agaminggod.mineagen.server.runtime.controller;

import carpet.script.utils.Tracer;
import dev.agaminggod.mineagen.server.Switches;
import dev.agaminggod.mineagen.server.runtime.OreHarvestFacts;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Fallable;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

/**
 * The pace of a walk's tunnel, never its shape. A cut whose every wall is in view, dry and firm needs no wait for a flow
 * or a fall, and on the way through it the pick already works on the block it leads to, as a player holds forward and
 * attack. Anything unseen, wet, open or loose beside the cut keeps the wait.
 */
final class TunnelPace {
	private BlockPos ahead, opened;
	private boolean pressed;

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
				// Loose ground hangs where the block that held it was just mined: a floor of it falls two ticks later.
				if (state.getBlock() instanceof Fallable) return false;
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
		opened = null;
		pressed = false;
	}

	/** The block to mine while walking up to it, with the tool in hand; null when there is none to begin on. Asked every tick. */
	BlockPos mineAhead(ServerPlayer player, BiPredicate<ServerPlayer, BlockPos> mayModify) {
		if (ahead == null) return null;
		BlockState state = player.level().getBlockState(ahead);
		if (state.isAir() || !state.getFluidState().isEmpty()) {
			opened = ahead;
			return ahead = null;
		}
		// The questions the tunnel step asks of every block on every tick: lava may have come into view on the way.
		if (!state.isCollisionShapeFullBlock(player.level(), ahead) || state.getBlock() instanceof Fallable || TravelBuilder.unmineable(state) != null
				|| TravelBuilder.seenLavaBeside(new MinecraftNavigationWorld(player.level(), player), ahead) || !mayModify.test(player, ahead)
				|| TravelBuilder.mineTicks(player, state, state.getDestroySpeed(player.level(), ahead))[1] > TravelBuilder.maximumTunnelMineTicks(state)
				|| TravelBuilder.toolSlot(player, state) != player.getInventory().getSelectedSlot()
				|| OreHarvestFacts.stopReason(player, state, ahead) != null) return ahead = null;
		return player.getEyePosition().distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(ahead)) > 4.5D ? null : ahead;
	}

	/** Whether the crosshair is on the block to mine, with no creature before it, and so the attack key goes down. */
	boolean press(ServerPlayer player, BlockPos block) {
		return press(Tracer.rayTrace(player, 1.0F, player.blockInteractionRange(), false), block);
	}

	boolean press(HitResult crosshair, BlockPos block) {
		return pressed = crosshair instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(block);
	}

	/** On arrival: whether the key is still down with its block gone, so that it would start on whatever stands behind. */
	boolean letGo(ServerPlayer player) {
		boolean stale = pressed && (ahead == null || player.level().getBlockState(ahead).isAir());
		pressed = false;
		return stale;
	}

	/** The block mined on the way, once fluid stands in it; the walk backs off as from a flooded cut. */
	BlockPos flooded(ServerPlayer player) {
		return opened != null && !player.level().getBlockState(opened).getFluidState().isEmpty() ? opened : null;
	}

	/** Whether the block mined on the way opened onto lava in view: the walk goes no nearer. */
	boolean lavaBehind(ServerPlayer player) {
		return opened != null && TravelBuilder.seenLavaBeside(new MinecraftNavigationWorld(player.level(), player), opened);
	}
}
