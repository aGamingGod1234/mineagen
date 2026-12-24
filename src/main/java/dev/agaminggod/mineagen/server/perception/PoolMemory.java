package dev.agaminggod.mineagen.server.perception;

import dev.agaminggod.mineagen.compat.McCompat;
import dev.agaminggod.mineagen.server.Switches;
import dev.agaminggod.mineagen.server.WorldMemory;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;

/**
 * The lava sources a body has seen, kept past sight memory ({@link SeenTerrain#MEMORY_TICKS}) for every order that takes
 * lava: build, cast_obsidian and dig_to write to it, build and cast_obsidian read it. An entry says where to look again,
 * never that the lava is still there; one seen as anything else is dropped. Used while pool.sharedMemory is on.
 */
public final class PoolMemory {
	/** How long a source is remembered after it was last seen: 60 min. */
	public static final long REMEMBER_TICKS = 72_000L;
	/** How far across from its frame build takes lava. */
	public static final int BUILD_RANGE = 64;
	/** How far across from the body cast_obsidian takes lava. */
	public static final int CAST_RANGE = 16;
	private static final int MAX_CELLS = 4096;
	// Server thread only. By player id: it survives a death, a portal trip and leaving, and goes when the world closes.
	private static final Map<UUID, PoolMemory> BODIES = WorldMemory.perWorld(new HashMap<>());

	// Each dimension's cells in the order they were last seen, oldest first.
	private final Map<ResourceKey<Level>, Map<BlockPos, Long>> seen = new HashMap<>();

	PoolMemory() {
	}

	public static boolean enabled() {
		return Switches.get("pool.sharedMemory");
	}

	private static PoolMemory of(ServerPlayer player) {
		return BODIES.computeIfAbsent(player.getUUID(), id -> new PoolMemory());
	}

	/** The eye sees lava at {@code at} now: remembered when it is a source. */
	public static void saw(ServerPlayer player, BlockPos at) {
		if (at != null && enabled() && lavaSource(player.level().getBlockState(at))) saw(player, List.of(at));
	}

	/** Sources known by sight now; nothing is written while the switch is off. */
	public static void saw(ServerPlayer player, Iterable<BlockPos> sources) {
		if (enabled()) of(player).add(player.level().dimension(), sources, player.level().getGameTime());
	}

	/** The body took this source, or saw something else there. */
	public static void forget(ServerPlayer player, BlockPos at) {
		PoolMemory memory = BODIES.get(player.getUUID());
		if (memory != null) memory.drop(player.level().dimension(), at);
	}

	/** Sources to look at again within {@code across} of {@code around} and from {@code below} under to {@code above} over it, nearest the eye first. */
	public static List<BlockPos> near(ServerPlayer player, BlockPos around, int across, int below, int above) {
		PoolMemory memory = enabled() ? BODIES.get(player.getUUID()) : null;
		if (memory == null) return new ArrayList<>();
		var terrain = SeenTerrain.of(player);
		List<BlockPos> out = memory.within(player.level().dimension(), around, across, below, above, player.level().getGameTime(),
				at -> terrain.known(at.getX(), at.getY(), at.getZ()));
		var eye = player.getEyePosition();
		out.sort(Comparator.comparingDouble(at -> at.distToCenterSqr(eye)));
		return out;
	}

	/** Seconds since the source was last seen, or -1 when it is not remembered. */
	public static long secondsSince(ServerPlayer player, BlockPos at) {
		PoolMemory memory = BODIES.get(player.getUUID());
		Map<BlockPos, Long> cells = memory == null ? null : memory.seen.get(player.level().dimension());
		Long tick = cells == null ? null : cells.get(at);
		return tick == null ? -1L : Math.max(0L, (player.level().getGameTime() - tick) / 20L);
	}

	void add(ResourceKey<Level> dimension, Iterable<BlockPos> sources, long tick) {
		Map<BlockPos, Long> cells = seen.computeIfAbsent(dimension, key -> new LinkedHashMap<>());
		for (BlockPos at : sources) {
			cells.remove(at);
			if (cells.size() >= MAX_CELLS) cells.remove(cells.keySet().iterator().next());
			cells.put(at.immutable(), tick);
		}
	}

	void drop(ResourceKey<Level> dimension, BlockPos at) {
		Map<BlockPos, Long> cells = seen.get(dimension);
		if (cells != null) cells.remove(at);
	}

	List<BlockPos> within(ResourceKey<Level> dimension, BlockPos around, int across, int below, int above, long tick, Function<BlockPos, BlockState> known) {
		List<BlockPos> out = new ArrayList<>();
		Map<BlockPos, Long> cells = seen.get(dimension);
		if (cells == null) return out;
		cells.entrySet().removeIf(entry -> {
			BlockPos at = entry.getKey();
			if (expired(entry.getValue(), tick)) return true;
			if (Math.abs(at.getX() - around.getX()) > across || Math.abs(at.getZ() - around.getZ()) > across
					|| at.getY() < around.getY() - below || at.getY() > around.getY() + above) return false;
			BlockState now = known.apply(at);
			if (now != null && !lavaSource(now)) return true;
			out.add(at);
			return false;
		});
		return out;
	}

	private static boolean expired(long last, long tick) {
		return tick < last || tick - last > REMEMBER_TICKS;
	}

	public static boolean lavaSource(BlockState state) {
		return state != null && state.getFluidState().isSource() && McCompat.sameFluid(state.getFluidState().getType(), Fluids.LAVA);
	}
}
