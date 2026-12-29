package dev.agaminggod.mineagen.world;

import dev.agaminggod.mineagen.server.WorldMemory;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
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
	/** Mods with a chunk system of their own: the holder method that reports a drop is there, but never called. */
	private static final List<String> OWN_CHUNK_SYSTEM = List.of("moonrise", "c2me");
	/** Whether this server's chunk holders report drops below full status (false for verification doubles). */
	public static final boolean DEMOTIONS_REPORTED = ChunkDemotionHook.class.isAssignableFrom(ChunkHolder.class)
			&& gameChunkSystem(FabricLoader.getInstance()::isModLoaded);
	/** Only touched on the server thread. */
	private static final Map<ServerLevel, Known> KNOWN = WorldMemory.perWorld(new IdentityHashMap<>());

	private ReadyChunks() {
	}

	static boolean gameChunkSystem(Predicate<String> modLoaded) {
		return OWN_CHUNK_SYSTEM.stream().noneMatch(modLoaded);
	}

	/**
	 * Chunks of one level found ready, one slot a chunk. A ready chunk stays the same object until it drops below full
	 * status, and it is forgotten there; that a chunk is not ready is never kept.
	 */
	static final class Known {
		private static final int SIDE = 64;
		private final long[] keys = new long[SIDE * SIDE];
		private final LevelChunk[] chunks = new LevelChunk[SIDE * SIDE];
		/** Dropped in tick {@link #droppedAt}: until the drop is through, the game still answers with the old chunk. */
		private final LongOpenHashSet dropped = new LongOpenHashSet();
		private int droppedAt;

		private static int slot(int chunkX, int chunkZ) {
			return (chunkX & SIDE - 1) * SIDE | chunkZ & SIDE - 1;
		}

		LevelChunk get(int chunkX, int chunkZ) {
			int slot = slot(chunkX, chunkZ);
			return keys[slot] == ChunkPos.pack(chunkX, chunkZ) ? chunks[slot] : null;
		}

		void put(int chunkX, int chunkZ, LevelChunk chunk, int tick) {
			long key = ChunkPos.pack(chunkX, chunkZ);
			if (!dropped.isEmpty()) {
				if (tick != droppedAt) dropped.clear();
				else if (dropped.contains(key)) return;
			}
			int slot = slot(chunkX, chunkZ);
			keys[slot] = key;
			chunks[slot] = chunk;
		}

		void forget(long key, int tick) {
			if (tick != droppedAt) dropped.clear();
			droppedAt = tick;
			dropped.add(key);
			int slot = slot(ChunkPos.getX(key), ChunkPos.getZ(key));
			if (keys[slot] == key) chunks[slot] = null;
		}
	}

	/** A chunk of {@code level} dropped a full status (ChunkHolderDemotionMixin) or unloaded, on the server thread. */
	public static void demoted(ServerLevel level, long key) {
		Known known = KNOWN.get(level);
		if (known != null) known.forget(key, level.getServer().getTickCount());
	}

	/** The game's own {@code getChunkNow}, without asking again for a chunk already known to be ready. */
	public static LevelChunk chunk(ServerLevel level, int chunkX, int chunkZ) {
		return chunk(level, level.getChunkSource(), chunkX, chunkZ);
	}

	private static LevelChunk chunk(ServerLevel level, ServerChunkCache source, int chunkX, int chunkZ) {
		MinecraftServer running = DEMOTIONS_REPORTED ? level.getServer() : null;
		if (running == null || !running.isSameThread()) return source.getChunkNow(chunkX, chunkZ);
		Known known = KNOWN.get(level);
		if (known == null) KNOWN.put(level, known = new Known());
		LevelChunk chunk = known.get(chunkX, chunkZ);
		if (chunk == null && (chunk = source.getChunkNow(chunkX, chunkZ)) != null) known.put(chunkX, chunkZ, chunk, running.getTickCount());
		return chunk;
	}

	public static boolean ready(Level level, BlockPos position) {
		ServerChunkCache source = askable(level);
		return source == null ? level.hasChunkAt(position) : chunk((ServerLevel) level, source, position.getX() >> 4, position.getZ() >> 4) != null;
	}

	public static boolean ready(Level level, int chunkX, int chunkZ) {
		ServerChunkCache source = askable(level);
		return source == null ? level.hasChunk(chunkX, chunkZ) : chunk((ServerLevel) level, source, chunkX, chunkZ) != null;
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
		LevelChunk chunk = chunk(level, source, position.getX() >> 4, position.getZ() >> 4);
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
