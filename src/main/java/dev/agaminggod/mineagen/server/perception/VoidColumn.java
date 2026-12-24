package dev.agaminggod.mineagen.server.perception;

import dev.agaminggod.mineagen.world.ReadyChunks;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;

/**
 * Whether a column is empty from a height down past the world's bottom, as past an End island edge. Footing facts
 * otherwise stop at the first unseen cell and say "at least N blocks", which reads like a survivable drop.
 */
public final class VoidColumn {
	private VoidColumn() {
	}

	/** True when every cell from {@code fromY} down to the world's lowest cell at (x, z) is air with no fluid. */
	public static boolean below(Level level, int x, int fromY, int z) {
		int bottom = level.getMinY();
		if (fromY < bottom) return true;
		if (!ReadyChunks.ready(level, new BlockPos(x, fromY, z))) return false;
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		for (int y = fromY; y >= bottom; y--) {
			var state = level.getBlockState(cursor.set(x, y, z));
			if (!state.isAir() || !state.getFluidState().isEmpty()) return false;
		}
		return true;
	}
}
