package dev.agaminggod.mineagen.server.perception;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;

/**
 * Land a look may read now. {@code hasChunkAt} already says yes while a chunk is still being read from disk or made (after a
 * respawn, a portal or a teleport), and the first block read there then holds the whole server until it is done.
 * A look leaves such land out; it is seen by the next look after the chunk has arrived.
 */
final class ReadyLand {
	private ReadyLand() {}

	static boolean at(ServerLevel level, BlockPos position) {
		return level.getChunkSource() instanceof ServerChunkCache ? at(level, position.getX() >> 4, position.getZ() >> 4) : level.hasChunkAt(position);
	}

	static boolean at(ServerLevel level, int chunkX, int chunkZ) {
		// Verification worlds have no chunk source of the server's own.
		if (!(level.getChunkSource() instanceof ServerChunkCache chunks)) return level.hasChunk(chunkX, chunkZ);
		if (chunks.getChunkNow(chunkX, chunkZ) != null) return true;
		MinecraftServer server = level.getServer();
		// getChunkNow answers null to every other thread.
		return server != null && !server.isSameThread() && level.hasChunk(chunkX, chunkZ);
	}
}
