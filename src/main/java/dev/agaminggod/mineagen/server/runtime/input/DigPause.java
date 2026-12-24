package dev.agaminggod.mineagen.server.runtime.input;

import dev.agaminggod.mineagen.server.OfflineAgentPlayers;
import dev.agaminggod.mineagen.server.Switches;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

/**
 * What a freshly pressed attack key does to the 5-tick pause after a broken block. On a client the pause waits for the
 * next block however long ago the last one broke, and a new press does not end it: the press only starts the block, whose
 * progress waits. A block that breaks at the first touch does so inside the pause, which then still stands.
 */
public final class DigPause {
	/** The body's action pack, which holds the pause. */
	public interface Pack {
		/** @param owed whether what is left of the pause comes back after the press */
		void mineagen$passPause(boolean owed);
	}

	private DigPause() { }

	/** Before a press that starts on {@code target}. */
	public static void press(ServerPlayer player, BlockPos target) {
		boolean kept = enabled() && !player.hasInfiniteMaterials();
		if (kept && !firstTouch(player.level().getBlockState(target).getDestroyProgress(player, player.level(), target))) return;
		((Pack) (Object) OfflineAgentPlayers.actions(player)).mineagen$passPause(kept);
	}

	static boolean firstTouch(float progressPerTick) {
		return progressPerTick >= 1.0F;
	}

	/** Off unless -Dmineagen.body.digPauseKept=true. */
	static boolean enabled() {
		return Switches.get("body.digPauseKept");
	}
}
