package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.BooleanSupplier;

/**
 * The way a boat takes over the water seen so far: to the target when it lies on the water, to the landing that leaves the
 * shortest trip in all, or to where sight ends closer to it than the boat has been. A boat is wider than a block, so it
 * keeps to water with water all round it.
 */
final class BoatCourse {
	/** A block still to walk after landing costs this much against a block rowed (8 blocks a second against about 5). */
	static final double LAND_PRICE = 1.6D;
	/** Unseen water may end or bend, so it costs a little more than seen water. */
	static final double UNSEEN_PRICE = 1.15D;
	/** Getting out and taking the boat along, in blocks rowed. */
	static final double LANDING = 24.0D;
	static final int MAX_CELLS = 6_000;
	/** Water this far from the boat is planned when it gets there. */
	static final double HORIZON = 64.0D;
	/** Another course past sight has to be this many blocks shorter before the boat turns to it. */
	private static final double TURN = 16.0D;
	/** A landing this much further from the target than the boat has been is a way back. */
	private static final double BACK = 8.0D;
	private static final int[] DX = {1, 0, -1, 0, 1, 1, -1, -1}, DZ = {0, 1, 0, -1, 1, -1, 1, -1};
	private static final double DIAGONAL = Math.sqrt(2.0D);

	/** {@code cells}: water cells from the boat on. {@code shore}: where to step out, null when the course goes on past sight or ends on the water. */
	record Course(List<GridPosition> cells, GridPosition shore, boolean arrives, double sailed, double left) {
		GridPosition end() { return cells.getLast(); }
		boolean goesOn() { return shore == null && !arrives; }
	}

	private record Open(double total, int order, int cell) { }

	private final int water, startX, startZ;
	private final double targetX, targetZ, tolerance, nearer;
	private final List<int[]> cells = new ArrayList<>();
	private final List<double[]> costs = new ArrayList<>();
	private final Long2IntOpenHashMap byCell = new Long2IntOpenHashMap();
	private final PriorityQueue<Open> open = new PriorityQueue<>((a, b) -> a.total != b.total ? Double.compare(a.total, b.total) : Integer.compare(a.order, b.order));
	private int order;
	private int bestEnd = -1;
	private double bestTotal = Double.POSITIVE_INFINITY;
	private GridPosition bestShore;
	private boolean bestArrives, finished;
	private Course course;

	/** {@code water}: the block height of the water the boat floats on. {@code nearer}: the least distance to the target so far. */
	BoatCourse(int startX, int water, int startZ, double targetX, double targetZ, double tolerance, double nearer) {
		this.startX = startX;
		this.water = water;
		this.startZ = startZ;
		this.nearer = nearer;
		this.targetX = targetX;
		this.targetZ = targetZ;
		this.tolerance = tolerance;
		byCell.defaultReturnValue(-1);
		reach(startX, startZ, 0.0D, -1);
	}

	boolean finished() { return finished; }
	/** Null when nothing seen gets closer and there is nowhere to land. Read after {@link #finished()}. */
	Course course() { return course; }
	int cellCount() { return cells.size(); }

	void advance(WalkabilityView world, BooleanSupplier sliceOver) {
		while (!finished) {
			if (open.isEmpty() || cells.size() >= MAX_CELLS) { finish(); return; }
			if (sliceOver.getAsBoolean()) return;
			Open next = open.poll();
			double[] cost = costs.get(next.cell);
			if (cost[1] != 0.0D) continue;
			if (next.total >= bestTotal) { finish(); return; }
			cost[1] = 1.0D;
			int[] at = cells.get(next.cell);
			if (left(at[0], at[1]) <= Math.max(0.75D, tolerance - 0.5D) && targetAfloat(world, water, targetX, targetZ)) { end(next.cell, cost[0], null, true); finish(); return; }
			GridPosition shore = shoreBeside(world, at[0], at[1]);
			if (shore != null) end(next.cell, cost[0] + LANDING + LAND_PRICE * left(shore.x(), shore.z()), shore, false);
			expand(world, next.cell, at, cost[0]);
		}
	}

	private void expand(WalkabilityView world, int from, int[] at, double cost) {
		for (int side = 0; side < 8; side++) {
			int x = at[0] + DX[side], z = at[1] + DZ[side];
			WalkabilityView.Cell cell = world.cellAt(x, water, z);
			// Water seen without the air over it is not known yet, rather than closed.
			if (cell == WalkabilityView.Cell.WATER && world.cellAt(x, water + 1, z) == WalkabilityView.Cell.UNLOADED) cell = WalkabilityView.Cell.UNLOADED;
			if (cell == WalkabilityView.Cell.UNLOADED || Math.hypot(x - startX, z - startZ) > HORIZON) {
				if (cell != WalkabilityView.Cell.UNLOADED && cell != WalkabilityView.Cell.WATER) continue;
				double left = left(x, z);
				if (side < 4 && left < nearer - 2.0D) end(from, cost + 1.0D + UNSEEN_PRICE * left, null, false);
				continue;
			}
			double step = side < 4 ? 1.0D : DIAGONAL;
			if (floats(world, x, water, z)) reach(x, z, cost + step, from);
			// Against a bank the boat first has to get clear of it.
			else if (Math.max(Math.abs(x - startX), Math.abs(z - startZ)) <= 2 && cell == WalkabilityView.Cell.WATER && world.isBodyClear(x, water + 1, z)
					&& world.isBodyClear(x, water + 2, z)) reach(x, z, cost + step + 4.0D, from);
		}
	}

	/**
	 * Whether the boat, {@code cursor} cells along {@code now}, stays on it although this finished search from where it is
	 * found another. Two ways past sight can look equally good, and a boat that takes the better one each second turns between them.
	 */
	boolean keeps(WalkabilityView world, Course now, int cursor) {
		if (!now.goesOn() || now.cells.size() - cursor <= 4) return false;
		double rest = 0.0D;
		for (int next = cursor + 1; next < now.cells.size(); next++) {
			GridPosition from = now.cells.get(next - 1), to = now.cells.get(next);
			if (!floats(world, to.x(), water, to.z())) return false;
			rest += Math.hypot(to.x() - from.x(), to.z() - from.z());
		}
		if (course == null) return true;
		if (!course.goesOn()) return course.shore != null && course.left > nearer + BACK;
		return course.sailed + UNSEEN_PRICE * course.left > rest + UNSEEN_PRICE * now.left - TURN;
	}

	/** Whether the target lies on the water rather than on a bank within its tolerance. */
	static boolean targetAfloat(WalkabilityView world, int water, double targetX, double targetZ) {
		return world.cellAt((int) Math.floor(targetX), water, (int) Math.floor(targetZ)) == WalkabilityView.Cell.WATER;
	}

	/** Water with open air for the rider, and nothing a boat's side would catch on in the eight cells round it. */
	static boolean floats(WalkabilityView world, int x, int water, int z) {
		if (world.cellAt(x, water, z) != WalkabilityView.Cell.WATER || !world.isBodyClear(x, water + 1, z) || !world.isBodyClear(x, water + 2, z)) return false;
		for (int side = 0; side < 8; side++) {
			WalkabilityView.Cell beside = world.cellAt(x + DX[side], water, z + DZ[side]), over = world.cellAt(x + DX[side], water + 1, z + DZ[side]);
			if (beside != WalkabilityView.Cell.WATER && beside != WalkabilityView.Cell.UNLOADED) return false;
			if (over != WalkabilityView.Cell.CLEAR && over != WalkabilityView.Cell.CLIMBABLE && over != WalkabilityView.Cell.UNLOADED) return false;
		}
		return true;
	}

	/** Standing room two blocks off, level with the water or a step above it, as high as vanilla puts a rider down: the one that leaves the shorter walk. */
	private GridPosition shoreBeside(WalkabilityView world, int x, int z) {
		GridPosition best = null;
		for (int side = 0; side < 4; side++) for (int up = 0; up <= 1; up++) {
			int sx = x + 2 * DX[side], sz = z + 2 * DZ[side];
			if (world.cellAt(sx, water + up, sz) == WalkabilityView.Cell.WATER || !world.isStandable(new GridPosition(sx, water + up, sz))) continue;
			if (best == null || left(sx, sz) < left(best.x(), best.z())) best = new GridPosition(sx, water + up, sz);
		}
		return best;
	}

	private void reach(int x, int z, double cost, int from) {
		long key = (long) x << 32 | z & 0xFFFFFFFFL;
		int known = byCell.get(key);
		if (known >= 0) {
			double[] had = costs.get(known);
			if (had[1] != 0.0D || had[0] <= cost) return;
			had[0] = cost;
			cells.get(known)[2] = from;
		} else {
			known = cells.size();
			cells.add(new int[] {x, z, from});
			costs.add(new double[] {cost, 0.0D});
			byCell.put(key, known);
		}
		open.add(new Open(cost + left(x, z), order++, known));
	}

	private void end(int cell, double total, GridPosition shore, boolean arrives) {
		if (total >= bestTotal) return;
		bestTotal = total;
		bestEnd = cell;
		bestShore = shore;
		bestArrives = arrives;
	}

	private void finish() {
		finished = true;
		open.clear();
		if (bestEnd < 0) return;
		List<GridPosition> way = new ArrayList<>();
		for (int cursor = bestEnd; cursor >= 0; cursor = cells.get(cursor)[2]) way.add(new GridPosition(cells.get(cursor)[0], water, cells.get(cursor)[1]));
		Collections.reverse(way);
		int[] last = cells.get(bestEnd);
		course = new Course(List.copyOf(way), bestShore, bestArrives, costs.get(bestEnd)[0], bestShore == null ? left(last[0], last[1]) : left(bestShore.x(), bestShore.z()));
	}

	private double left(int x, int z) {
		return Math.hypot(targetX - x - 0.5D, targetZ - z - 0.5D);
	}

	/** The furthest cell of the way, at most {@code reach} cells on, that open water leads to in a straight line. */
	static int aimAt(WalkabilityView world, List<GridPosition> way, double x, double z, int from, int reach) {
		int aim = Math.min(from, way.size() - 1);
		for (int next = aim + 1; next < way.size() && next <= from + reach; next++) {
			GridPosition to = way.get(next);
			double dx = to.x() + 0.5D - x, dz = to.z() + 0.5D - z;
			int steps = (int) Math.ceil(Math.hypot(dx, dz) * 2.0D);
			for (int step = 1; step <= steps; step++) {
				int cx = (int) Math.floor(x + dx * step / steps), cz = (int) Math.floor(z + dz * step / steps);
				if (Math.hypot(cx + 0.5D - x, cz + 0.5D - z) > 1.5D && !floats(world, cx, to.y(), cz)) return aim;
			}
			aim = next;
		}
		return aim;
	}

	/**
	 * Which way to paddle: 1 right, -1 left, 0 straight. A turning boat turns on for nine times its last turn after the
	 * paddle stops, so it steers for where it will point.
	 */
	static int turn(float boatYaw, float lastTurn, float wantYaw) {
		float off = net.minecraft.util.Mth.wrapDegrees(wantYaw - boatYaw - lastTurn * 9.0F);
		return off > 3.0F ? 1 : off < -3.0F ? -1 : 0;
	}
}
