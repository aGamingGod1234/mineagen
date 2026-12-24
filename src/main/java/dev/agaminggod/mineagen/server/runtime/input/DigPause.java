package dev.agaminggod.mineagen.server.runtime.input;

import dev.agaminggod.mineagen.server.Switches;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

/**
 * Whether a freshly pressed attack key may drop what is left of the 5-tick pause after a broken block. On a client the
 * pause waits for the next block however long ago the last one broke, and a new press does not end it: the press only
 * starts the block, whose progress waits. A block that breaks at the first touch never waits.
 */
public final class DigPause {
	private DigPause() { }

	public static boolean dropped(ServerPlayer player, BlockPos target) {
		return !enabled() || dropped(player.hasInfiniteMaterials(),
				player.level().getBlockState(target).getDestroyProgress(player, player.level(), target));
	}

	static boolean dropped(boolean creative, float progressPerTick) {
		return creative || progressPerTick >= 1.0F;
	}

	/** Off unless -Dmineagen.body.digPauseKept=true. */
	static boolean enabled() {
		return Switches.get("body.digPauseKept");
	}
}
