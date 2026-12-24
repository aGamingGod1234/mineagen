package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.Switches;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.Fallable;

/**
 * The pace of a dig's steps, never their shape. With uncut rock in view behind the next step, the body walks right off the
 * lip and mines on as it comes to rest, as a player does: the rock stops it. With anything open or unseen there it lets go
 * before the lip and waits until it stands still, as before.
 */
final class DigPace {
	private DigPace() { }

	/** Off unless -Dmineagen.dig.stepPace=true. */
	static boolean enabled() {
		return Switches.get("dig.stepPace");
	}

	/**
	 * Whether rock stops a body that steps from {@code feet} into {@code next} with its speed still on: at the height it
	 * lands on and at every height it comes down past.
	 */
	static boolean walled(BlockPos feet, BlockPos next, Direction heading, Predicate<BlockPos> rock) {
		if (feet == null || Math.abs(next.getX() - feet.getX()) + Math.abs(next.getZ() - feet.getZ()) != 1) return false;
		BlockPos behind = next.relative(heading);
		for (int up = 0; up <= Math.max(0, feet.getY() - next.getY()); up++) if (!rock.test(behind.above(up))) return false;
		return true;
	}

	static boolean walled(ServerPlayer player, BlockPos feet, BlockPos next, Direction heading) {
		var seen = SeenTerrain.of(player);
		return walled(feet, next, heading, at -> {
			var state = player.level().getBlockState(at);
			return state.equals(seen.known(at.getX(), at.getY(), at.getZ())) && state.isCollisionShapeFullBlock(player.level(), at) && !(state.getBlock() instanceof Fallable);
		});
	}
}
