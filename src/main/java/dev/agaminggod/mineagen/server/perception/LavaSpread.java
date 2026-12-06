package dev.agaminggod.mineagen.server.perception;

import dev.agaminggod.mineagen.world.WorldMutationRevisionAccess;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.WeakHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;

/**
 * Where seen lava flows next and when, by vanilla's spread rules over the cells the player knows: a lava cell falls into
 * an open cell below it, and one that cannot fall spreads to the open cells beside it nearest a drop, losing the
 * dimension's drop-off (1 in the Nether, 2 elsewhere) each cell, one cell per spread delay (0.5 s in the Nether, 1.5 s
 * elsewhere). Unknown cells hold the flow: only what the player knows is predicted.
 * d22-nether2 (a tunnel dug into a hidden lava pocket) and d22-lava2 (a lava fall running down a slope onto an idle body)
 * both gave a player seconds of warning that this turns into a fact, a reflex condition and the escape's exit choice.
 */
public final class LavaSpread {
	/** How far ahead the prediction looks. */
	public static final double HORIZON_SECONDS = 6.0D;
	/** Horizontal reach of the lava considered around the body (the Nether's 7-cell flow plus a cell). */
	static final int RADIUS = 8;
	static final int BELOW = 3;
	static final int ABOVE = 10;

	// Cached cell kinds inside one predict() pass (0 = unread so newly allocated byte[] needs no Arrays.fill).
	private static final byte CELL_UNREAD = 0;
	private static final byte CELL_UNKNOWN = 1;
	private static final byte CELL_OPEN = 2;
	private static final byte CELL_SOLID = 3;
	private static final byte CELL_LAVA_FLOW = 4;
	private static final byte CELL_LAVA_SOURCE = 5;

	/** A known block state, or null when the cell is unknown. */
	@FunctionalInterface
	public interface Read {
		BlockState at(int x, int y, int z);
	}

	/**
	 * Seen lava reaching a cell: the reached cell, the lava cell it spreads from, the cell it enters from (lava now or
	 * next to flow; where a block placed stops it) and about when.
	 */
	public record Arrival(BlockPos cell, BlockPos from, BlockPos via, double seconds) {
		public String describe() {
			return String.format(java.util.Locale.ROOT, "lava from %d,%d,%d reaches %d,%d,%d in about %.1f s",
					from.getX(), from.getY(), from.getZ(), cell.getX(), cell.getY(), cell.getZ(), seconds);
		}
	}

	/** Cells the seen lava reaches within the horizon, each with its spread steps and the lava cell it came from. */
	public static final class Prediction {
		static final Prediction NONE = new Prediction(new Long2IntOpenHashMap(0), new Long2LongOpenHashMap(0), new Long2LongOpenHashMap(0), 0.5D);
		private final Long2IntOpenHashMap steps;
		private final Long2LongOpenHashMap origin;
		private final Long2LongOpenHashMap parent;
		private final double stepSeconds;

		Prediction(Long2IntOpenHashMap steps, Long2LongOpenHashMap origin, Long2LongOpenHashMap parent, double stepSeconds) {
			this.steps = steps;
			this.origin = origin;
			this.parent = parent;
			this.stepSeconds = stepSeconds;
		}

		public boolean isEmpty() {
			return steps.isEmpty();
		}

		/** Seconds until the flow reaches this open cell, or {@code Double.POSITIVE_INFINITY} when it does not. */
		public double secondsUntil(int x, int y, int z) {
			if (steps.isEmpty()) return Double.POSITIVE_INFINITY;
			long key = BlockPos.asLong(x, y, z);
			return steps.containsKey(key) ? steps.get(key) * stepSeconds : Double.POSITIVE_INFINITY;
		}

		/** The earliest arrival at any cell a standing body there overlaps (feet and head), or null. */
		public Arrival standing(int x, int y, int z) {
			if (steps.isEmpty()) return null;
			Arrival feet = at(x, y, z), head = at(x, y + 1, z);
			if (feet == null) return head;
			return head == null || feet.seconds() <= head.seconds() ? feet : head;
		}

		/** The earliest arrival at any cell the box overlaps, or null. */
		public Arrival box(AABB box) {
			if (steps.isEmpty()) return null;
			Arrival best = null;
			// The edges shrink by a hair: a body standing flush against a cell boundary does not overlap the next cell.
			for (int x = Mth.floor(box.minX + 1.0E-4D); x <= Mth.floor(box.maxX - 1.0E-4D); x++) {
				for (int y = Mth.floor(box.minY + 1.0E-4D); y <= Mth.floor(box.maxY - 1.0E-4D); y++) {
					for (int z = Mth.floor(box.minZ + 1.0E-4D); z <= Mth.floor(box.maxZ - 1.0E-4D); z++) {
						Arrival arrival = at(x, y, z);
						if (arrival != null && (best == null || arrival.seconds() < best.seconds())) best = arrival;
					}
				}
			}
			return best;
		}

		private Arrival at(int x, int y, int z) {
			long key = BlockPos.asLong(x, y, z);
			if (!steps.containsKey(key)) return null;
			return new Arrival(new BlockPos(x, y, z), BlockPos.of(origin.get(key)), BlockPos.of(parent.get(key)), steps.get(key) * stepSeconds);
		}
	}

	private LavaSpread() {
	}

	static boolean open(BlockState state) {
		return state != null && state.getFluidState().isEmpty() && (state.isAir() || state.canBeReplaced(Fluids.LAVA));
	}

	static boolean lava(BlockState state) {
		return state != null && state.getFluidState().getType().isSame(Fluids.LAVA);
	}

	private static boolean isLavaState(BlockState state) {
		return !state.getFluidState().isEmpty() && state.getFluidState().getType().isSame(Fluids.LAVA);
	}

	private static boolean falling(FluidState fluid) {
		return !fluid.isSource() && fluid.hasProperty(FlowingFluid.FALLING) && fluid.getValue(FlowingFluid.FALLING);
	}

	private static byte classifyState(BlockState state) {
		if (state == null) return CELL_UNKNOWN;
		FluidState fluid = state.getFluidState();
		if (fluid.isEmpty()) return (state.isAir() || state.canBeReplaced(Fluids.LAVA)) ? CELL_OPEN : CELL_SOLID;
		if (fluid.getType().isSame(Fluids.LAVA)) return fluid.isSource() ? CELL_LAVA_SOURCE : CELL_LAVA_FLOW;
		return CELL_SOLID;
	}

	private static final class PredictScratch {
		byte[] cells = new byte[48 * 32 * 48];
		byte[] noDrop = new byte[48 * 32 * 48];
		final int[] bfsX = new int[64];
		final int[] bfsZ = new int[64];
		final int[] bfsD = new int[64];
		final int[] bfsSeen = new int[81];
		int bfsGen;
	}

	private static final ThreadLocal<PredictScratch> PREDICT_SCRATCH = ThreadLocal.withInitial(PredictScratch::new);

	private static final class LocalGrid {
		final Read read;
		final int minX, minY, minZ, sizeX, sizeY, sizeZ, strideY, strideX;
		final byte[] cells;
		final byte[] noDrop;
		Long2ByteOpenHashMap overflow;

		LocalGrid(Read read, PredictScratch scratch, int minX, int minY, int minZ, int sizeX, int sizeY, int sizeZ) {
			this.read = read;
			this.minX = minX;
			this.minY = minY;
			this.minZ = minZ;
			this.sizeX = sizeX;
			this.sizeY = sizeY;
			this.sizeZ = sizeZ;
			this.strideX = sizeZ;
			this.strideY = sizeX * sizeZ;
			int total = sizeY * strideY;
			if (scratch.cells.length < total) {
				scratch.cells = new byte[total];
				scratch.noDrop = new byte[total];
			}
			Arrays.fill(scratch.cells, 0, total, CELL_UNREAD);
			Arrays.fill(scratch.noDrop, 0, total, (byte) 0);
			this.cells = scratch.cells;
			this.noDrop = scratch.noDrop;
		}

		int index(int x, int y, int z) {
			int rx = x - minX, ry = y - minY, rz = z - minZ;
			return ((rx | ry | rz) >= 0 && rx < sizeX && ry < sizeY && rz < sizeZ)
					? ry * strideY + rx * strideX + rz : -1;
		}

		void put(int x, int y, int z, byte kind) {
			int idx = index(x, y, z);
			if (idx >= 0) {
				cells[idx] = kind;
				return;
			}
			if (overflow == null) overflow = new Long2ByteOpenHashMap(32);
			overflow.put(BlockPos.asLong(x, y, z), kind);
		}

		byte get(int x, int y, int z) {
			int idx = index(x, y, z);
			if (idx >= 0) {
				byte c = cells[idx];
				if (c != CELL_UNREAD) return c;
				c = classifyState(read.at(x, y, z));
				cells[idx] = c;
				return c;
			}
			long key = BlockPos.asLong(x, y, z);
			if (overflow != null) {
				byte c = overflow.get(key);
				if (c != CELL_UNREAD) return c;
			} else {
				overflow = new Long2ByteOpenHashMap(32);
			}
			byte c = classifyState(read.at(x, y, z));
			overflow.put(key, c);
			return c;
		}
	}

	/**
	 * The spread from the given lava cells (packed positions whose known state is lava) for at most {@code maxSteps}
	 * spread delays of {@code stepSeconds} each, as vanilla's FlowingFluid spreads: lava over an open cell falls into it
	 * and spreads no further; lava that cannot fall spreads, losing {@code dropOff}, only toward the sides nearest a drop
	 * within {@code slopeFind} cells (all open sides when none is that near, or when {@code slopeFind} is 0). Breadth
	 * first by delay; a cell is entered again only with more lava.
	 */
	public static Prediction predict(Read read, LongArrayList seeds, int dropOff, int slopeFind, double stepSeconds, int maxSteps) {
		if (seeds.isEmpty()) return Prediction.NONE;
		if (slopeFind > 64) {
			throw new IllegalArgumentException("slopeFind exceeds maximum supported radius 64: " + slopeFind);
		}
		int sMinX = Integer.MAX_VALUE, sMaxX = Integer.MIN_VALUE;
		int sMinY = Integer.MAX_VALUE, sMaxY = Integer.MIN_VALUE;
		int sMinZ = Integer.MAX_VALUE, sMaxZ = Integer.MIN_VALUE;
		for (int i = 0, n = seeds.size(); i < n; i++) {
			long key = seeds.getLong(i);
			int x = BlockPos.getX(key), y = BlockPos.getY(key), z = BlockPos.getZ(key);
			if (x < sMinX) sMinX = x; if (x > sMaxX) sMaxX = x;
			if (y < sMinY) sMinY = y; if (y > sMaxY) sMaxY = y;
			if (z < sMinZ) sMinZ = z; if (z > sMaxZ) sMaxZ = z;
		}
		int hPad = Math.min(20, maxSteps + slopeFind + 1);
		int vDown = Math.min(16, maxSteps + 1);
		int sizeX = Math.min(48, (sMaxX - sMinX) + 1 + hPad * 2);
		int sizeZ = Math.min(48, (sMaxZ - sMinZ) + 1 + hPad * 2);
		int sizeY = Math.min(32, (sMaxY - sMinY) + 1 + vDown);
		PredictScratch scratch = PREDICT_SCRATCH.get();
		LocalGrid grid = new LocalGrid(read, scratch, sMinX - hPad, sMinY - vDown, sMinZ - hPad, sizeX, sizeY, sizeZ);

		Long2IntOpenHashMap steps = new Long2IntOpenHashMap(64);
		Long2LongOpenHashMap origin = new Long2LongOpenHashMap(64);
		Long2LongOpenHashMap parent = new Long2LongOpenHashMap(64);
		Long2IntOpenHashMap amounts = new Long2IntOpenHashMap(64);

		// Primitive ring queue (eliminates per-cell long[4] allocations).
		int qCap = Math.max(64, Integer.highestOneBit(seeds.size() * 4) << 1);
		long[] qKey = new long[qCap];
		long[] qOrigin = new long[qCap];
		int[] qAmtStep = new int[qCap]; // (step << 8) | amount
		int qHead = 0, qTail = 0, qSize = 0;

		for (int i = 0; i < seeds.size(); i++) {
			long key = seeds.getLong(i);
			int sx = BlockPos.getX(key), sy = BlockPos.getY(key), sz = BlockPos.getZ(key);
			BlockState state = read.at(sx, sy, sz);
			if (!lava(state)) continue;
			FluidState fluid = state.getFluidState();
			grid.put(sx, sy, sz, fluid.isSource() ? CELL_LAVA_SOURCE : CELL_LAVA_FLOW);
			int amount = falling(fluid) ? 8 : fluid.getAmount();
			amounts.put(key, Math.max(amounts.get(key), amount));
			if (qSize == qCap) {
				int nextCap = qCap << 1;
				qKey = growRing(qKey, qHead, qSize, nextCap);
				qOrigin = growRing(qOrigin, qHead, qSize, nextCap);
				qAmtStep = growRingInt(qAmtStep, qHead, qSize, nextCap);
				qHead = 0; qTail = qSize; qCap = nextCap;
			}
			qKey[qTail] = key;
			qOrigin[qTail] = key;
			qAmtStep[qTail] = amount;
			qTail = (qTail + 1) & (qCap - 1);
			qSize++;
		}
		if (qSize == 0) return Prediction.NONE;

		int[] distances = new int[4];
		final boolean wideBfs = slopeFind > 4;
		final int bfsRadius = wideBfs ? slopeFind : 4;
		final int bfsSide = bfsRadius * 2 + 1;
		final int bfsArea = bfsSide * bfsSide;
		int[] bfsX = wideBfs ? new int[bfsArea] : scratch.bfsX;
		int[] bfsZ = wideBfs ? new int[bfsArea] : scratch.bfsZ;
		int[] bfsD = wideBfs ? new int[bfsArea] : scratch.bfsD;
		int[] bfsSeen = wideBfs ? new int[bfsArea] : scratch.bfsSeen;
		int wideBfsGen = 0;

		while (qSize > 0) {
			long key = qKey[qHead];
			long fromOrigin = qOrigin[qHead];
			int amtStep = qAmtStep[qHead];
			qHead = (qHead + 1) & (qCap - 1);
			qSize--;
			int amount = amtStep & 0xFF;
			int step = amtStep >>> 8;
			if (step >= maxSteps) continue;
			int x = BlockPos.getX(key), y = BlockPos.getY(key), z = BlockPos.getZ(key);
			byte belowKind = grid.get(x, y - 1, z);
			if (belowKind == CELL_OPEN) {
				long downKey = BlockPos.asLong(x, y - 1, z);
				if (amounts.get(downKey) < 8) {
					amounts.put(downKey, 8);
					if (!steps.containsKey(downKey)) {
						steps.put(downKey, step + 1);
						origin.put(downKey, fromOrigin);
						parent.put(downKey, key);
					}
					if (qSize == qCap) {
						int nextCap = qCap << 1;
						qKey = growRing(qKey, qHead, qSize, nextCap);
						qOrigin = growRing(qOrigin, qHead, qSize, nextCap);
						qAmtStep = growRingInt(qAmtStep, qHead, qSize, nextCap);
						qHead = 0; qTail = qSize; qCap = nextCap;
					}
					qKey[qTail] = downKey;
					qOrigin[qTail] = fromOrigin;
					qAmtStep[qTail] = ((step + 1) << 8) | 8;
					qTail = (qTail + 1) & (qCap - 1);
					qSize++;
				}
				continue;
			}
			// Lava resting on lava below that is not a source goes nowhere sideways (vanilla's "water hole").
			byte hereKind = grid.get(x, y, z);
			boolean belowIsLava = belowKind == CELL_LAVA_FLOW || belowKind == CELL_LAVA_SOURCE;
			if (belowIsLava && hereKind != CELL_LAVA_SOURCE) continue;
			int side = amount - dropOff;
			if (side <= 0) continue;
			int best = Integer.MAX_VALUE;
			for (int d = 0; d < 4; d++) {
				int nx = x + SIDES_X[d], nz = z + SIDES_Z[d];
				if (grid.get(nx, y, nz) != CELL_OPEN) {
					distances[d] = Integer.MAX_VALUE;
					continue;
				}
				// slopeFind 0: every open side (the wider reach: holes fill and the flow turns, so an exit stays clear of all).
				int dist;
				if (slopeFind <= 0 || grid.get(nx, y - 1, nz) == CELL_OPEN) {
					dist = 0;
				} else {
					int nIdx = grid.index(nx, y, nz);
					if (nIdx >= 0 && grid.noDrop[nIdx] != 0) {
						dist = NO_DROP;
					} else {
						int gen;
						if (wideBfs) {
							gen = ++wideBfsGen;
							if (gen == Integer.MAX_VALUE) { Arrays.fill(bfsSeen, 0); gen = wideBfsGen = 1; }
						} else {
							gen = ++scratch.bfsGen;
							if (gen == Integer.MAX_VALUE) { Arrays.fill(bfsSeen, 0); gen = scratch.bfsGen = 1; }
						}
						dist = slopeDistanceBfs(grid, x, y, z, nx, nz, slopeFind, bfsRadius, bfsSide, bfsX, bfsZ, bfsD, bfsSeen, gen, nIdx);
					}
				}
				distances[d] = dist;
				if (dist < best) best = dist;
			}
			if (best == Integer.MAX_VALUE) continue;
			for (int d = 0; d < 4; d++) {
				if (distances[d] != best) continue;
				long nextKey = BlockPos.asLong(x + SIDES_X[d], y, z + SIDES_Z[d]);
				if (amounts.get(nextKey) >= side) continue;
				amounts.put(nextKey, side);
				if (!steps.containsKey(nextKey)) {
					steps.put(nextKey, step + 1);
					origin.put(nextKey, fromOrigin);
					parent.put(nextKey, key);
				}
				if (qSize == qCap) {
					int nextCap = qCap << 1;
					qKey = growRing(qKey, qHead, qSize, nextCap);
					qOrigin = growRing(qOrigin, qHead, qSize, nextCap);
					qAmtStep = growRingInt(qAmtStep, qHead, qSize, nextCap);
					qHead = 0; qTail = qSize; qCap = nextCap;
				}
				qKey[qTail] = nextKey;
				qOrigin[qTail] = fromOrigin;
				qAmtStep[qTail] = ((step + 1) << 8) | side;
				qTail = (qTail + 1) & (qCap - 1);
				qSize++;
			}
		}
		return new Prediction(steps, origin, parent, stepSeconds);
	}

	private static long[] growRing(long[] old, int head, int size, int nextCap) {
		long[] next = new long[nextCap];
		int tail = old.length - head;
		System.arraycopy(old, head, next, 0, tail);
		System.arraycopy(old, 0, next, tail, head);
		return next;
	}

	private static int[] growRingInt(int[] old, int head, int size, int nextCap) {
		int[] next = new int[nextCap];
		int tail = old.length - head;
		System.arraycopy(old, head, next, 0, tail);
		System.arraycopy(old, 0, next, tail, head);
		return next;
	}

	private static final int[] SIDES_X = {1, -1, 0, 0};
	private static final int[] SIDES_Z = {0, 0, 1, -1};
	/** No drop within the slope-find distance: every open side is as near as any other. */
	private static final int NO_DROP = 1000;

	/**
	 * Shortest distance (1..slopeFind) over open cells from (sx, y, sz) without immediately stepping back to (originX, originZ)
	 * to an open cell that has an open cell below it. Exact mathematical equivalent of vanilla's DFS getSlopeDistance,
	 * computed via BFS in O(area) instead of O(3^slopeFind).
	 */
	private static int slopeDistanceBfs(LocalGrid grid, int originX, int y, int originZ,
			int sx, int sz, int slopeFind, int radius, int side, int[] qx, int[] qz, int[] qd, int[] seen, int gen, int startIdx) {
		seen[radius * side + radius] = gen;
		int odx = originX - sx + radius, odz = originZ - sz + radius;
		int originSlot = (odx >= 0 && odx < side && odz >= 0 && odz < side) ? odx * side + odz : -1;
		boolean blockedByOrigin = false;
		if (originSlot >= 0) seen[originSlot] = gen;
		int head = 0, tail = 0;
		qx[tail] = sx; qz[tail] = sz; qd[tail] = 0; tail++;
		while (head < tail) {
			int cx = qx[head], cz = qz[head], depth = qd[head];
			head++;
			int nextDepth = depth + 1;
			for (int d = 0; d < 4; d++) {
				int nx = cx + SIDES_X[d], nz = cz + SIDES_Z[d];
				int slot = (nx - sx + radius) * side + (nz - sz + radius);
				if (seen[slot] == gen) {
					if (slot == originSlot && depth > 0) blockedByOrigin = true;
					continue;
				}
				if (grid.get(nx, y, nz) != CELL_OPEN) {
					seen[slot] = gen;
					continue;
				}
				if (grid.get(nx, y - 1, nz) == CELL_OPEN) return nextDepth;
				seen[slot] = gen;
				if (nextDepth < slopeFind) {
					qx[tail] = nx; qz[tail] = nz; qd[tail] = nextDepth; tail++;
				}
			}
		}
		// If origin wasn't blocking any path (origin itself is not CELL_OPEN since it holds lava), no drop exists
		// within slopeFind from (sx, y, sz) in ANY direction — safe to cache for all other callers!
		if (startIdx >= 0 && !blockedByOrigin && grid.get(originX, y, originZ) != CELL_OPEN) {
			grid.noDrop[startIdx] = 1;
		}
		return NO_DROP;
	}

	private static final class CachedPlayer {
		long tick;
		Object level;
		long feetKey;
		long worldRevision;
		SeenTerrain.Stamp seenStamp;
		Prediction narrow;
		Prediction wide;
	}

	private static final Map<ServerPlayer, CachedPlayer> CACHE = new WeakHashMap<>();

	/**
	 * The prediction for this player's known lava around the body this tick (cached per tick), as vanilla spreads it now.
	 * Lava cells are found in the world but kept only when the player knows them as lava (seen, touched or remembered):
	 * {@link SeenTerrain}. Cells with no open cell below or beside are skipped first, so a still lake costs nothing.
	 */
	public static Prediction of(ServerPlayer player) {
		return cached(player, false);
	}

	/**
	 * The wider reach for choosing a way out: every open side, not only the one nearest a drop. Vanilla re-picks its
	 * sides as the drops below a flow fill, so a cell the present spread misses is not safe for long (d23 replay of
	 * d22-lava2: an exit upslope beside the flow filled 3.5 s after the body reached it).
	 */
	public static Prediction reach(ServerPlayer player) {
		return cached(player, true);
	}

	private static synchronized Prediction cached(ServerPlayer player, boolean wide) {
		ServerLevel level = player.level();
		long tick = level.getGameTime();
		CachedPlayer entry = CACHE.get(player);
		if (entry != null && entry.tick == tick && entry.level == level) {
			Prediction hit = wide ? entry.wide : entry.narrow;
			if (hit != null) return hit;
		}
		BlockPos feet = player.blockPosition();
		long feetKey = feet.asLong();
		long rev = level instanceof WorldMutationRevisionAccess access
				? access.mineagen$worldMutationRevision(feet, RADIUS + 1) : tick;
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		SeenTerrain.Stamp stamp = seen.stamp();
		if (entry != null && entry.level == level && entry.feetKey == feetKey
				&& entry.worldRevision == rev && stamp.equals(entry.seenStamp)) {
			Prediction hit = wide ? entry.wide : entry.narrow;
			if (hit != null) {
				entry.tick = tick;
				return hit;
			}
		}
		if (entry == null) {
			entry = new CachedPlayer();
			CACHE.put(player, entry);
		}
		if (entry.level != level || entry.feetKey != feetKey || entry.worldRevision != rev || !stamp.equals(entry.seenStamp)) {
			entry.narrow = null;
			entry.wide = null;
		}
		entry.tick = tick;
		entry.level = level;
		entry.feetKey = feetKey;
		entry.worldRevision = rev;
		entry.seenStamp = stamp;
		Prediction prediction = compute(level, feet, seen, wide);
		if (wide) entry.wide = prediction;
		else entry.narrow = prediction;
		return prediction;
	}

	private static Prediction compute(ServerLevel level, BlockPos feet, SeenTerrain.Reader<BlockState> seen, boolean wide) {
		int minX = feet.getX() - RADIUS, maxX = feet.getX() + RADIUS;
		int minY = Math.max(level.getMinY(), feet.getY() - BELOW);
		int maxY = Math.min(level.getMaxY(), feet.getY() + ABOVE);
		int minZ = feet.getZ() - RADIUS, maxZ = feet.getZ() + RADIUS;
		if (minY > maxY) return Prediction.NONE;

		LongArrayList seeds = null;
		BlockPos.MutableBlockPos at = null;
		var chunkSource = level.getChunkSource();
		if (chunkSource != null) {
			int minSection = level.getSectionIndex(minY);
			int maxSection = level.getSectionIndex(maxY);
			for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
				for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
					LevelChunk chunk = chunkSource.getChunkNow(cx, cz);
					if (chunk == null) continue;
					LevelChunkSection[] sections = chunk.getSections();
					int x0 = Math.max(cx << 4, minX), x1 = Math.min((cx << 4) + 15, maxX);
					int z0 = Math.max(cz << 4, minZ), z1 = Math.min((cz << 4) + 15, maxZ);
					for (int si = Math.max(0, minSection); si <= Math.min(sections.length - 1, maxSection); si++) {
						LevelChunkSection section = sections[si];
						if (section.hasOnlyAir() || !section.maybeHas(LavaSpread::isLavaState)) continue;
						int secY = chunk.getSectionYFromSectionIndex(si) << 4;
						int y0 = Math.max(secY, minY), y1 = Math.min(secY + 15, maxY);
						if (at == null) at = new BlockPos.MutableBlockPos();
						for (int y = y0; y <= y1; y++) {
							int ly = y & 15;
							for (int x = x0; x <= x1; x++) {
								int lx = x & 15;
								for (int z = z0; z <= z1; z++) {
									BlockState state = section.getBlockState(lx, ly, z & 15);
									if (!isLavaState(state)) continue;
									if (!spreadable(level, x, y, z, at)) continue;
									if (lava(seen.known(x, y, z))) {
										if (seeds == null) seeds = new LongArrayList(8);
										seeds.add(BlockPos.asLong(x, y, z));
									}
								}
							}
						}
					}
				}
			}
		} else {
			at = new BlockPos.MutableBlockPos();
			for (int y = minY; y <= maxY; y++) {
				for (int x = minX; x <= maxX; x++) {
					for (int z = minZ; z <= maxZ; z++) {
						if (!level.getFluidState(at.set(x, y, z)).getType().isSame(Fluids.LAVA)) continue;
						if (!spreadable(level, x, y, z, at)) continue;
						if (lava(seen.known(x, y, z))) {
							if (seeds == null) seeds = new LongArrayList(8);
							seeds.add(BlockPos.asLong(x, y, z));
						}
					}
				}
			}
		}
		if (seeds == null || seeds.isEmpty()) return Prediction.NONE;
		int delay = Fluids.LAVA.getTickDelay(level);
		double stepSeconds = delay / 20.0D;
		int maxSteps = Math.max(1, (int) Math.ceil(HORIZON_SECONDS / stepSeconds));
		// Vanilla gives the fast-lava dimension (the Nether: 10-tick delay) a drop-off of 1 and a slope search of 4 cells,
		// everywhere else 2 and 2; those getters are not public, the delay is.
		boolean fast = delay <= 10;
		return predict(seen::known, seeds, fast ? 1 : 2, wide ? 0 : fast ? 4 : 2, stepSeconds, maxSteps);
	}

	/** Some cell below or beside holds no fluid and lets lava in (world state: only a filter before the known read). */
	private static boolean spreadable(net.minecraft.world.level.Level level, int x, int y, int z, BlockPos.MutableBlockPos at) {
		if (open(level.getBlockState(at.set(x, y - 1, z)))) return true;
		for (int d = 0; d < 4; d++) {
			if (open(level.getBlockState(at.set(x + SIDES_X[d], y, z + SIDES_Z[d])))) return true;
		}
		return false;
	}

	public static Arrival towardBody(ServerPlayer player) {
		return of(player).box(player.getBoundingBox());
	}
}
