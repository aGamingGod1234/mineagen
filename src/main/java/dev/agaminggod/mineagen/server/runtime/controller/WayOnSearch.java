package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.LocalPathfinder;
import dev.agaminggod.mineagen.client.navigation.TraversalType;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

/**
 * The way a player picks when nothing in front gets closer: over all the ground known so far, walk or swim to the target,
 * or to the place where known ground ends that leaves the shortest trip in all. The way may first lead away from the
 * target. Known ground only: a cell never seen is where a way ends, never a cell it passes.
 */
final class WayOnSearch {
	/** A block never seen costs this much against a block of seen, level ground: a little more than water known to lead there. */
	static final double UNSEEN_PRICE = 1.8D, UNSEEN_SWIM_PRICE = 2.2D;
	static final int MAX_CELLS = 24_000;
	private static final int HOLE = 60;
	private static final int WALK = 10, SWIM = 17, STEP_UP = 14, GAP = 18, DROP = 11, CLIMB = 16;
	private static final int[] DX = {1, 0, -1, 0}, DZ = {0, 1, 0, -1};

	/**
	 * {@code cells}: feet cells from the body on. {@code unseen}: the cell past the end that was never seen, null when the
	 * way ends at the target. {@code cost}: blocks of level walking to the end, {@code rest} the priced trip after it.
	 */
	record Way(List<GridPosition> cells, GridPosition unseen, double cost, double rest, double left) {
		boolean arrives() { return unseen == null; }
		GridPosition end() { return cells.getLast(); }
	}

	private final GridPosition start;
	private final double targetX, targetY, targetZ, tolerance, heightTolerance;
	private final Predicate<GridPosition> refused;
	private int[] x = new int[256], y = new int[256], z = new int[256], cost = new int[256], parent = new int[256], total = new int[256];
	private boolean[] closed = new boolean[256];
	private int count;
	private final Long2IntOpenHashMap byCell = new Long2IntOpenHashMap();
	private long[] heap = new long[256];
	private int heapSize;
	private int bestExit = -1;
	private double bestExitTotal = Double.POSITIVE_INFINITY;
	private GridPosition bestUnseen;
	private boolean finished;
	private Way way;

	/** {@code targetY} NaN: any height. {@code refused}: ends already tried, which a way may pass but not end at. */
	WayOnSearch(GridPosition start, double targetX, double targetY, double targetZ, double tolerance, double heightTolerance,
			Predicate<GridPosition> refused) {
		this.start = start;
		this.targetX = targetX;
		this.targetY = targetY;
		this.targetZ = targetZ;
		this.tolerance = tolerance;
		this.heightTolerance = heightTolerance;
		this.refused = refused;
		byCell.defaultReturnValue(-1);
		add(start.x(), start.y(), start.z(), 0, -1, 0);
	}

	boolean finished() { return finished; }
	/** The way found, or null when known ground is closed in. Read after {@link #finished()}. */
	Way way() { return way; }
	int cells() { return count; }

	/** Searches until done or {@code sliceOver}; resumes on the next call. */
	void advance(WalkabilityView world, java.util.function.BooleanSupplier sliceOver) {
		while (!finished) {
			if (heapSize == 0 || count >= MAX_CELLS) { finish(bestExit, bestUnseen); return; }
			if (sliceOver.getAsBoolean()) return;
			int at = pop();
			if (closed[at]) continue;
			// Every way still open costs at least this much in all, so the best end found is the best there is.
			if (total[at] >= bestExitTotal) { finish(bestExit, bestUnseen); return; }
			closed[at] = true;
			if (arrives(x[at], y[at], z[at])) { finish(at, null); return; }
			expand(world, at);
		}
	}

	private boolean arrives(int cx, int cy, int cz) {
		return Math.hypot(targetX - cx - 0.5D, targetZ - cz - 0.5D) <= Math.max(0.75D, tolerance - 0.5D)
				&& (!Double.isFinite(targetY) || Math.abs(cy - targetY) <= heightTolerance);
	}

	private double left(int cx, int cy, int cz) {
		return TravelCheckpoints.left(cx + 0.5D, cy, cz + 0.5D, targetX, targetY, targetZ, heightTolerance);
	}

	private void finish(int at, GridPosition unseen) {
		finished = true;
		heap = null;
		if (at < 0) return;
		List<GridPosition> cells = new ArrayList<>();
		for (int cursor = at; cursor >= 0; cursor = parent[cursor]) cells.add(new GridPosition(x[cursor], y[cursor], z[cursor]));
		Collections.reverse(cells);
		double walked = cost[at] / 10.0D;
		way = new Way(List.copyOf(cells), unseen, walked, unseen == null ? 0.0D : bestExitTotal / 10.0D - walked, left(x[at], y[at], z[at]));
	}

	private void expand(WalkabilityView world, int at) {
		int cx = x[at], cy = y[at], cz = z[at];
		WalkabilityView.Cell here = world.cellAt(cx, cy, cz);
		boolean swimming = here == WalkabilityView.Cell.WATER;
		if (here == WalkabilityView.Cell.CLIMBABLE) {
			if (enterable(world, cx, cy + 1, cz)) go(world, at, cx, cy + 1, cz, CLIMB);
			if (enterable(world, cx, cy - 1, cz)) go(world, at, cx, cy - 1, cz, CLIMB);
		}
		// A body that begins under water may come up through it.
		if (swimming && world.isSubmerged(cx, cy, cz) && world.traversalAt(cx, cy + 1, cz) == TraversalType.SWIM) go(world, at, cx, cy + 1, cz, SWIM);
		boolean headroom = world.isBodyClear(cx, cy + 2, cz);
		for (int side = 0; side < 4; side++) {
			int nx = cx + DX[side], nz = cz + DZ[side];
			WalkabilityView.Cell feet = world.cellAt(nx, cy, nz);
			if (feet == WalkabilityView.Cell.UNLOADED) { exit(world, at, nx, cy, nz, swimming); continue; }
			if (feet == WalkabilityView.Cell.HAZARD) continue;
			if (enterable(world, nx, cy, nz)) {
				boolean jump = !swimming && feet != WalkabilityView.Cell.WATER && world.requiresJump(cx, cy, cz, nx, cy, nz);
				if (!jump) go(world, at, nx, cy, nz, feet == WalkabilityView.Cell.WATER ? SWIM : WALK);
				else if (headroom && world.canJumpUp(cx, cy, cz, nx, cy, nz)) go(world, at, nx, cy, nz, STEP_UP);
				continue;
			}
			if (feet == WalkabilityView.Cell.SAFE_SUPPORT) {
				if (world.traversalAt(nx, cy + 1, nz) == TraversalType.WALK && headroom && world.canJumpUp(cx, cy, cz, nx, cy + 1, nz)) go(world, at, nx, cy + 1, nz, STEP_UP);
				continue;
			}
			if (!open(feet)) continue;
			WalkabilityView.Cell head = world.cellAt(nx, cy + 1, nz);
			if (head == WalkabilityView.Cell.UNLOADED) { exit(world, at, nx, cy, nz, swimming); continue; }
			if (!open(head)) continue;
			boolean landed = false;
			for (int drop = 1; drop <= LocalPathfinder.MAX_WATER_DROP_BLOCKS && !landed; drop++) {
				WalkabilityView.Cell under = world.cellAt(nx, cy - drop, nz);
				if (under == WalkabilityView.Cell.UNLOADED) {
					// Past a safe drop an unseen floor is a hole, not an end of the way.
					if (drop <= LocalPathfinder.MAX_DROP_BLOCKS) exit(world, at, nx, cy, nz, swimming);
					break;
				}
				if (!open(under) && under != WalkabilityView.Cell.WATER) break;
				if (!world.isTraversable(nx, cy - drop, nz)) continue;
				landed = true;
				boolean water = under == WalkabilityView.Cell.WATER;
				if (drop <= LocalPathfinder.MAX_DROP_BLOCKS || water && world.cellAt(nx, cy - drop - 1, nz) == WalkabilityView.Cell.WATER) go(world, at, nx, cy - drop, nz, DROP + drop);
			}
			int gx = nx + DX[side], gz = nz + DZ[side];
			if (headroom && !swimming && world.canJumpFrom(cx, cy, cz) && world.traversalAt(gx, cy, gz) == TraversalType.WALK
					&& world.canJumpGap(cx, cy, cz, gx, cy, gz)) go(world, at, gx, cy, gz, GAP + world.gapExposureCost(nx, cy, nz));
		}
	}

	private static boolean open(WalkabilityView.Cell cell) {
		return cell == WalkabilityView.Cell.CLEAR || cell == WalkabilityView.Cell.CLIMBABLE;
	}

	/** Standing, climbing, or swimming with the head out: a way never dives. */
	private static boolean enterable(WalkabilityView world, int nx, int ny, int nz) {
		return world.isTraversable(nx, ny, nz) && !world.isSubmerged(nx, ny, nz);
	}

	private void exit(WalkabilityView world, int at, int nx, int ny, int nz, boolean swimming) {
		if (world.isSubmerged(x[at], y[at], z[at]) || refused.test(new GridPosition(x[at], y[at], z[at]))) return;
		double all = cost[at] + 10.0D * (swimming || besideWater(world, nx, ny, nz) ? UNSEEN_SWIM_PRICE : UNSEEN_PRICE) * left(nx, ny, nz);
		// One dark cell with known ground behind it is a hole in the view, not where the view ends.
		if (world.cellAt(2 * nx - x[at], ny, 2 * nz - z[at]) != WalkabilityView.Cell.UNLOADED) all += HOLE;
		if (all >= bestExitTotal) return;
		bestExitTotal = all;
		bestExit = at;
		bestUnseen = new GridPosition(nx, ny, nz);
	}

	/** An unseen cell over or in known water is taken for more water. */
	private static boolean besideWater(WalkabilityView world, int nx, int ny, int nz) {
		for (int side = 0; side < 4; side++) for (int down = 0; down <= 1; down++)
			if (world.cellAt(nx + DX[side], ny - down, nz + DZ[side]) == WalkabilityView.Cell.WATER) return true;
		return false;
	}

	private void go(WalkabilityView world, int from, int nx, int ny, int nz, int price) {
		int known = byCell.get(net.minecraft.core.BlockPos.asLong(nx, ny, nz));
		if (known >= 0 && (closed[known] || cost[known] <= cost[from] + price)) return;
		// Lava or fire beside a cell, or a floor lava is coming to, is no way.
		if (world.lavaFillsNext(nx, ny, nz) || world.exposureCost(nx, ny, nz) > 0) return;
		int next = cost[from] + (int) Math.ceil(price / world.movementSpeedMultiplier(nx, ny, nz)) + world.surfaceCost(nx, ny, nz) + world.edgeDropCost(nx, ny, nz);
		if (known >= 0) {
			if (cost[known] <= next) return;
			cost[known] = next;
			parent[known] = from;
			total[known] = next + rest(world, nx, ny, nz);
			push(known);
			return;
		}
		add(nx, ny, nz, next, from, rest(world, nx, ny, nz));
	}

	/** What is left, as if it went on like here. Counting water as ground would search a whole lake before crossing it. */
	private int rest(WalkabilityView world, int nx, int ny, int nz) {
		return (int) ((world.cellAt(nx, ny, nz) == WalkabilityView.Cell.WATER ? SWIM : WALK) * left(nx, ny, nz));
	}

	private void add(int nx, int ny, int nz, int price, int from, int rest) {
		if (count == x.length) {
			int size = count * 2;
			x = Arrays.copyOf(x, size); y = Arrays.copyOf(y, size); z = Arrays.copyOf(z, size);
			cost = Arrays.copyOf(cost, size); parent = Arrays.copyOf(parent, size); total = Arrays.copyOf(total, size);
			closed = Arrays.copyOf(closed, size);
		}
		x[count] = nx; y[count] = ny; z[count] = nz; cost[count] = price; parent[count] = from;
		total[count] = price + rest;
		byCell.put(net.minecraft.core.BlockPos.asLong(nx, ny, nz), count);
		push(count++);
	}

	// A binary heap of (total cost, cell index), so equal costs come out in the order found.
	private void push(int at) {
		if (heapSize == heap.length) heap = Arrays.copyOf(heap, heapSize * 2);
		long value = (long) total[at] << 32 | at;
		int slot = heapSize++;
		while (slot > 0) {
			int up = slot - 1 >>> 1;
			if (heap[up] <= value) break;
			heap[slot] = heap[up];
			slot = up;
		}
		heap[slot] = value;
	}

	private int pop() {
		int top = (int) heap[0];
		long value = heap[--heapSize];
		int slot = 0;
		while (slot * 2 + 1 < heapSize) {
			int down = slot * 2 + 1;
			if (down + 1 < heapSize && heap[down + 1] < heap[down]) down++;
			if (heap[down] >= value) break;
			heap[slot] = heap[down];
			slot = down;
		}
		heap[slot] = value;
		return top;
	}
}
