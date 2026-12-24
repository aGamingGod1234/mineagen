package dev.agaminggod.mineagen.world;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;

/**
 * Whether a chunk can be read right now. {@code hasChunk} says yes as soon as a chunk is wanted, while it may still be
 * generating; reading a block there stops the server thread until generation ends. A chunk that is still being made has
 * not reached a player's screen either, so it counts as not loaded.
 */
public final class ReadyChunks {
	private ReadyChunks() {
	}

	public static boolean ready(Level level, BlockPos position) {
		return level.hasChunkAt(position) && finished(level, position.getX() >> 4, position.getZ() >> 4);
	}

	public static boolean ready(Level level, int chunkX, int chunkZ) {
		return level.hasChunk(chunkX, chunkZ) && finished(level, chunkX, chunkZ);
	}

	/** Wanted but still being made: the answer changes on its own soon, so nothing should remember it as unloaded. */
	public static boolean pending(Level level, BlockPos position) {
		return level.hasChunkAt(position) && !finished(level, position.getX() >> 4, position.getZ() >> 4);
	}

	private static boolean finished(Level level, int chunkX, int chunkZ) {
		if (!(level instanceof ServerLevel server)) return true;
		ServerChunkCache source = server.getChunkSource();
		// Verification doubles have no chunk source.
		if (source == null) return true;
		MinecraftServer running = server.getServer();
		// getChunkNow answers null off the server thread, whatever the chunk's state.
		if (running != null && !running.isSameThread()) return true;
		return source.getChunkNow(chunkX, chunkZ) != null;
	}
}
