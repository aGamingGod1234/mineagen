package dev.agaminggod.mineagen.world;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;

/**
 * Whether a chunk can be read right now. {@code hasChunk} says yes as soon as a chunk is wanted, while it may still be
 * generating; reading a block there stops the server thread until generation ends. A chunk that is still being made has
 * not reached a player's screen either, so it counts as not loaded.
 */
public final class ReadyChunks {
	private ReadyChunks() {
	}

	public static boolean ready(Level level, BlockPos position) {
		ServerChunkCache source = askable(level);
		return source == null ? level.hasChunkAt(position) : source.getChunkNow(position.getX() >> 4, position.getZ() >> 4) != null;
	}

	public static boolean ready(Level level, int chunkX, int chunkZ) {
		ServerChunkCache source = askable(level);
		return source == null ? level.hasChunk(chunkX, chunkZ) : source.getChunkNow(chunkX, chunkZ) != null;
	}

	/** Whether every chunk a collision check of {@code box} reads can be read right now: the game also asks one block around it. */
	public static boolean ready(Level level, AABB box) {
		int west = Mth.floor(box.minX - 1.0E-7D) - 1 >> 4, east = Mth.floor(box.maxX + 1.0E-7D) + 1 >> 4;
		int north = Mth.floor(box.minZ - 1.0E-7D) - 1 >> 4, south = Mth.floor(box.maxZ + 1.0E-7D) + 1 >> 4;
		for (int x = west; x <= east; x++) for (int z = north; z <= south; z++) if (!ready(level, x, z)) return false;
		return true;
	}

	/** The block here now, or null when its chunk cannot be read right now. The position must be inside the build height. */
	public static BlockState state(ServerLevel level, BlockPos position) {
		ServerChunkCache source = askable(level);
		if (source == null) return level.hasChunkAt(position) ? level.getBlockState(position) : null;
		LevelChunk chunk = source.getChunkNow(position.getX() >> 4, position.getZ() >> 4);
		return chunk == null ? null : chunk.getBlockState(position);
	}

	/** Wanted but still being made: the answer changes on its own soon, so nothing should remember it as unloaded. */
	public static boolean pending(Level level, BlockPos position) {
		return level.hasChunkAt(position) && !ready(level, position);
	}

	/** The chunks to ask, or null where only {@code hasChunk} can answer: a client's level and verification doubles. */
	private static ServerChunkCache askable(Level level) {
		if (!(level instanceof ServerLevel server)) return null;
		ServerChunkCache source = server.getChunkSource();
		if (source == null) return null;
		MinecraftServer running = server.getServer();
		// getChunkNow answers null off the server thread, whatever the chunk's state.
		return running != null && !running.isSameThread() ? null : source;
	}
}
