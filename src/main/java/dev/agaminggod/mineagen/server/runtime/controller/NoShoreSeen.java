package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import java.util.Arrays;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/**
 * A swimmer's searches that found no shore. In open water that search reads about 3,000 cells, and asked again the next
 * tick it reads the same ones: this gives the same answer without them, on the very tick it would change. A search
 * reads only what the body knows of its cells. While no block near it changed, a cell the body knows as it is stays so
 * until it is forgotten, so only the others (never seen, or changed out of sight) are asked again, sight rays included.
 */
final class NoShoreSeen {
	/** Everything but the cells that a search's answer rests on. {@code blocks}: the revision of the blocks it can read, negative when unknown. */
	record Asked(GridPosition feet, long blocks, int refused, double crossFromLeft, boolean magmaProtected) {
	}

	private static final class Place {
		private Asked asked;
		private SeenTerrain.Memory<?> memory;
		private long tick;
		private long until;
		// The view searched, until the first time the answer is wanted again: a body looking round never wants it.
		private MinecraftNavigationWorld searched;
		private long[] open;
		private BlockState[] known;
		private int count;

		private boolean still(SeenTerrain.Reader<BlockState> now) {
			if (now.tick() < tick || now.tick() > until || now.rechecks() || now.stamp().memory() != memory) return false;
			if (searched != null) return settle(now);
			for (int index = 0; index < count; index++) {
				long cell = open[index];
				if (now.known(BlockPos.getX(cell), BlockPos.getY(cell), BlockPos.getZ(cell)) != known[index]) return false;
			}
			return true;
		}

		/** Keeps the cells whose answer can still change; false when one has. */
		private boolean settle(SeenTerrain.Reader<BlockState> now) {
			open = new long[32];
			known = new BlockState[32];
			count = 0;
			for (var entry : searched.consulted().long2ObjectEntrySet()) {
				long cell = entry.getLongKey();
				int x = BlockPos.getX(cell), y = BlockPos.getY(cell), z = BlockPos.getZ(cell);
				BlockState state = entry.getValue();
				if (state != null && now.live(x, y, z) == state) continue;
				if (now.known(x, y, z) != state) return false;
				if (count == open.length) {
					open = Arrays.copyOf(open, count * 2);
					known = Arrays.copyOf(known, count * 2);
				}
				open[count] = cell;
				known[count++] = state;
			}
			searched = null;
			return true;
		}
	}

	/** Two: a body treading water bobs between two heights. The last one asked comes first. */
	private Place last, before;

	/** What {@code search} answers in {@code world}, a view made this tick; searched only when that can differ from the last time. */
	GridPosition orSearch(Asked asked, MinecraftNavigationWorld world, Supplier<GridPosition> search) {
		if (before != null && !asked.equals(last.asked) && asked.feet().equals(before.asked.feet())) {
			Place swap = last;
			last = before;
			before = swap;
		}
		if (last != null && asked.equals(last.asked) && last.still(world.reader())) return null;
		GridPosition found = search.get();
		boolean replaces = last != null && asked.feet().equals(last.asked.feet());
		if (found != null || asked.blocks() < 0L) {
			if (replaces) {
				last = before;
				before = null;
			}
			return found;
		}
		if (!replaces) before = last;
		last = new Place();
		last.asked = asked;
		last.memory = world.reader().stamp().memory();
		last.tick = world.reader().tick();
		last.until = world.knownUntil();
		last.searched = world;
		return null;
	}

	void forget() {
		last = null;
		before = null;
	}
}
