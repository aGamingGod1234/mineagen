package dev.agaminggod.mineagen.server.perception;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

/**
 * Where lava runs and when, against a second way of working it out: the flow is played one delay at a time over random
 * caves, each side's way to a drop walked out in full as vanilla does, with none of {@link LavaSpread}'s queues, grids
 * or shortcuts. The caves lie round 0,0 and far from it, and some are longer than the prediction's own grid.
 */
public final class LavaFlowVerification {
	private static final int[][] SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
	private static final int[][] CORNERS = {{0, 64, 0}, {-5_003, -40, 12_345}, {1_234_567, 100, -7_654_321}, {-9, 30, -6}};
	private static int assertions;

	private LavaFlowVerification() {
	}

	private enum Kind { ROCK, OPEN, UNKNOWN, WATER, SOURCE, FLOW }

	public static int verify() {
		assertions = 0;
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		Random random = new Random(20261224L);
		int reached = 0, still = 0;
		for (int round = 0; round < 160; round++) {
			boolean nether = round % 2 == 0;
			int[] corner = CORNERS[round % CORNERS.length];
			// Now and then a cave longer than the prediction's grid, and a shaft taller than it.
			Cave cave = round % 16 == 2 || round % 16 == 9 ? new Cave(random, corner, 75, 4, 7) : round % 16 == 10 ? new Cave(random, corner, 7, 40, 7) : new Cave(random, corner, 15, 5, 15);
			int slopeFind = new int[] {nether ? 4 : 2, 0, nether ? 4 : 2, 5}[round / 4 % 4];
			int most = nether ? 12 : 4;
			double seconds = nether ? 0.5D : 1.5D;
			Map<Long, Integer> first = cave.play(nether ? 1 : 2, slopeFind, most);
			LavaSpread.Prediction told = LavaSpread.predict(cave::at, cave.seeds, nether ? 1 : 2, slopeFind, seconds, most);
			String where = "cave " + round;
			check(told.isEmpty() == first.isEmpty(), where + ": whether any lava runs");
			if (first.isEmpty()) still++;
			cave.compare(told, first, seconds, where);
			cave.bodies(told, first, seconds, random, where);
			reached += first.size();
		}
		check(reached > 3_000 && still < 40, "the caves have lava running in them: " + reached + " cells, " + still + " still");
		return assertions;
	}

	private static final class Cave {
		final int[] corner;
		final int wide, high, deep;
		final Kind[] kinds;
		final BlockState[] states;
		final LongArrayList seeds = new LongArrayList();
		/** What each seed can still give: 8 for a source or falling lava, less for a flow. */
		final Map<Long, Integer> amounts = new HashMap<>();

		Cave(Random random, int[] corner, int wide, int high, int deep) {
			this.corner = corner;
			this.wide = wide;
			this.high = high;
			this.deep = deep;
			kinds = new Kind[wide * high * deep];
			states = new BlockState[kinds.length];
			double rock = random.nextDouble() * 0.4D, floor = 0.6D + random.nextDouble() * 0.4D, odd = random.nextInt(3) * 0.03D;
			for (int x = 0; x < wide; x++) for (int y = 0; y < high; y++) for (int z = 0; z < deep; z++) {
				// Floors on every other level, with holes in them; pillars in between.
				Kind kind = random.nextDouble() < (y % 2 == 0 ? floor : rock) ? Kind.ROCK : Kind.OPEN;
				if (high > 10 && x > 1 && x < 5 && z > 1 && z < 5) kind = random.nextInt(60) == 0 ? Kind.ROCK : Kind.OPEN;
				double other = random.nextDouble();
				if (other < odd) kind = other < odd / 3.0D ? Kind.WATER : Kind.UNKNOWN;
				put(x, y, z, kind, kind == Kind.ROCK ? Blocks.NETHERRACK.defaultBlockState() : kind == Kind.OPEN ? Blocks.AIR.defaultBlockState()
						: kind == Kind.WATER ? Blocks.WATER.defaultBlockState() : null);
			}
			int lava = 1 + random.nextInt(random.nextInt(4) == 0 ? 24 : 4);
			for (int i = 0; i < lava; i++) {
				// The first at one end and the second at the other, so a long cave has both.
				int x = i == 0 ? 0 : i == 1 ? wide - 1 : random.nextInt(wide), z = random.nextInt(deep);
				int y = random.nextInt(high);
				if (high > 10) { x = 2 + random.nextInt(3); z = 2 + random.nextInt(3); }
				int level = random.nextInt(3) == 0 ? 0 : random.nextInt(9);
				put(x, y, z, level == 0 ? Kind.SOURCE : Kind.FLOW, Blocks.LAVA.defaultBlockState().setValue(LiquidBlock.LEVEL, level));
				long key = key(x, y, z);
				// Some lava is there, but not among what the prediction starts from.
				if (random.nextInt(5) == 0) continue;
				if (!seeds.contains(key)) seeds.add(key);
				amounts.put(key, level == 0 || level == 8 ? 8 : 8 - level);
			}
			// A cell that was lava when it was noted and is no longer.
			int x = random.nextInt(wide), z = random.nextInt(deep);
			if (kind(x, 1, z) == Kind.ROCK) seeds.add(key(x, 1, z));
			// A cell given twice as lava of two strengths keeps the last.
			for (long key : new ArrayList<>(amounts.keySet())) {
				BlockState state = at(BlockPos.getX(key), BlockPos.getY(key), BlockPos.getZ(key));
				int level = state.getValue(LiquidBlock.LEVEL);
				amounts.put(key, level == 0 || level == 8 ? 8 : 8 - level);
			}
		}

		private void put(int x, int y, int z, Kind kind, BlockState state) {
			kinds[(x * high + y) * deep + z] = kind;
			states[(x * high + y) * deep + z] = state;
		}

		private boolean inside(int x, int y, int z) {
			return x >= 0 && x < wide && y >= 0 && y < high && z >= 0 && z < deep;
		}

		private Kind kind(int x, int y, int z) {
			return inside(x, y, z) ? kinds[(x * high + y) * deep + z] : Kind.ROCK;
		}

		private long key(int x, int y, int z) {
			return BlockPos.asLong(corner[0] + x, corner[1] + y, corner[2] + z);
		}

		BlockState at(int worldX, int worldY, int worldZ) {
			int x = worldX - corner[0], y = worldY - corner[1], z = worldZ - corner[2];
			return inside(x, y, z) ? states[(x * high + y) * deep + z] : Blocks.NETHERRACK.defaultBlockState();
		}

		/** The delay in which each cell first has lava, played delay by delay. */
		Map<Long, Integer> play(int dropOff, int slopeFind, int most) {
			Map<Long, Integer> first = new HashMap<>(), strongest = new HashMap<>(amounts), now = new HashMap<>(amounts);
			for (int delay = 1; delay <= most && !now.isEmpty(); delay++) {
				Map<Long, Integer> next = new HashMap<>();
				for (var lava : now.entrySet()) {
					int x = BlockPos.getX(lava.getKey()) - corner[0], y = BlockPos.getY(lava.getKey()) - corner[1], z = BlockPos.getZ(lava.getKey()) - corner[2];
					Kind below = kind(x, y - 1, z);
					if (below == Kind.OPEN) {
						next.merge(key(x, y - 1, z), 8, Math::max);
						continue;
					}
					if ((below == Kind.SOURCE || below == Kind.FLOW) && kind(x, y, z) != Kind.SOURCE) continue;
					int left = lava.getValue() - dropOff;
					if (left <= 0) continue;
					int nearest = Integer.MAX_VALUE;
					List<int[]> ways = new ArrayList<>();
					for (int[] side : SIDES) {
						int sx = x + side[0], sz = z + side[1];
						if (kind(sx, y, sz) != Kind.OPEN) continue;
						int drop = slopeFind == 0 || kind(sx, y - 1, sz) == Kind.OPEN ? 0 : dropFrom(sx, y, sz, x, z, 1, slopeFind);
						nearest = Math.min(nearest, drop);
						ways.add(new int[] {sx, sz, drop});
					}
					for (int[] way : ways) if (way[2] == nearest) next.merge(key(way[0], y, way[1]), left, Math::max);
				}
				next.entrySet().removeIf(lava -> strongest.getOrDefault(lava.getKey(), 0) >= lava.getValue());
				strongest.putAll(next);
				for (long cell : next.keySet()) first.putIfAbsent(cell, delay);
				now = next;
			}
			return first;
		}

		/** How many cells on from here the nearest drop is, never stepping straight back; 1000 when there is none near. */
		private int dropFrom(int x, int y, int z, int fromX, int fromZ, int depth, int slopeFind) {
			int nearest = 1_000;
			for (int[] side : SIDES) {
				int sx = x + side[0], sz = z + side[1];
				if (sx == fromX && sz == fromZ || kind(sx, y, sz) != Kind.OPEN) continue;
				if (kind(sx, y - 1, sz) == Kind.OPEN) return depth;
				if (depth < slopeFind) nearest = Math.min(nearest, dropFrom(sx, y, sz, x, z, depth + 1, slopeFind));
			}
			return nearest;
		}

		void compare(LavaSpread.Prediction told, Map<Long, Integer> first, double seconds, String where) {
			for (int x = -1; x <= wide; x++) for (int y = -1; y <= high; y++) for (int z = -1; z <= deep; z++) {
				Integer delay = first.get(key(x, y, z));
				double expected = delay == null ? Double.POSITIVE_INFINITY : delay * seconds;
				double at = told.secondsUntil(corner[0] + x, corner[1] + y, corner[2] + z);
				if (at != expected) throw new AssertionError(where + ": lava at " + x + "," + y + "," + z + " after " + expected + " s, told " + at);
			}
			assertions++;
		}

		/** What a body standing or lying anywhere in the cave is told: the earliest lava in any cell it is in, and where that comes from. */
		void bodies(LavaSpread.Prediction told, Map<Long, Integer> first, double seconds, Random random, String where) {
			for (int i = 0; i < 40; i++) {
				int x = random.nextInt(wide), y = random.nextInt(high), z = random.nextInt(deep);
				Integer feet = first.get(key(x, y, z)), head = first.get(key(x, y + 1, z));
				LavaSpread.Arrival standing = told.standing(corner[0] + x, corner[1] + y, corner[2] + z);
				arrival(standing, feet == null && head == null ? null : Math.min(feet == null ? 99 : feet, head == null ? 99 : head), first, seconds, where + ", standing at " + x + "," + y + "," + z);
				if (standing != null) check(standing.cell().asLong() == (feet != null && (head == null || feet <= head) ? key(x, y, z) : key(x, y + 1, z)), where + ": feet or head");

				// In sixteenths, so many boxes end flush with a cell and must not count the next one.
				double x0 = x + random.nextInt(16) / 16.0D, y0 = y + random.nextInt(4) / 4.0D, z0 = z + random.nextInt(16) / 16.0D;
				double x1 = x0 + (1 + random.nextInt(32)) / 16.0D, y1 = y0 + (1 + random.nextInt(8)) / 4.0D, z1 = z0 + (1 + random.nextInt(32)) / 16.0D;
				Integer soonest = null;
				for (int cx = x; cx < x1; cx++) for (int cy = y; cy < y1; cy++) for (int cz = z; cz < z1; cz++) {
					Integer delay = first.get(key(cx, cy, cz));
					if (delay != null && (soonest == null || delay < soonest)) soonest = delay;
				}
				LavaSpread.Arrival box = told.box(new AABB(corner[0] + x0, corner[1] + y0, corner[2] + z0, corner[0] + x1, corner[1] + y1, corner[2] + z1));
				arrival(box, soonest, first, seconds, where + ", a box from " + x0 + "," + y0 + "," + z0 + " to " + x1 + "," + y1 + "," + z1);
			}
		}

		private void arrival(LavaSpread.Arrival told, Integer delay, Map<Long, Integer> first, double seconds, String where) {
			check((told == null) == (delay == null), where + ": lava " + (delay == null ? "never comes" : "comes") + ", told " + told);
			if (told == null) return;
			check(told.seconds() == delay * seconds && first.get(told.cell().asLong()).equals(delay), where + ": in " + delay + " delays, told " + told);
			check(amounts.containsKey(told.from().asLong()), where + ": it comes from lava that is there, told " + told);
			long via = told.via().asLong();
			int dx = Math.abs(told.via().getX() - told.cell().getX()), dy = told.via().getY() - told.cell().getY(), dz = Math.abs(told.via().getZ() - told.cell().getZ());
			check(dy == 1 && dx + dz == 0 || dy == 0 && dx + dz == 1, where + ": it enters from beside or above, told " + told);
			check(delay == 1 ? amounts.containsKey(via) : first.containsKey(via) && first.get(via) < delay, where + ": through a cell that has it before, told " + told);
		}
	}

	private static void check(boolean condition, String label) {
		if (!condition) throw new AssertionError(label);
		assertions++;
	}
}
