package dev.agaminggod.mineagen.server.perception;

import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/** Lets a check outside this package fill a body's sight memory with a plain call: a room taught by reflection every tick took seconds. */
public final class SeenTerrainLessons {
	private SeenTerrainLessons() { }

	@SuppressWarnings("unchecked")
	public static void teach(Object memory, Iterable<BlockPos> cells, Function<BlockPos, BlockState> room, long tick) {
		var known = (SeenTerrain.Memory<BlockState>) memory;
		for (BlockPos at : cells) known.learn(at.asLong(), room.apply(at), tick, SeenTerrain.MEMORY_TICKS);
	}
}
