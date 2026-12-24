package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView.Cell;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * The way a ridden horse takes over the ground seen so far. A horse is wider than a block, so a place on the way is the
 * corner where four blocks meet and all four must be free. It steps up a whole block, drops up to three and keeps out of
 * deep water, which throws its rider off. Past the edge of sight the way ends where the least seems left.
 */
final class RideCourse {
	static final int MAX_CELLS = 6_000;
	/** Ground this far from the horse is planned when it gets there. */
	static final double HORIZON = 48.0D;
	/** Unseen ground may bend or end, so it costs a little more than seen ground. */
	static final double UNSEEN_PRICE = 1.15D;
	/** Extra for an edge of sight close to one the horse went to before without getting on from there. */
	private static final double TRIED = 24.0D;
	private static final double TRIED_WITHIN = 6.0D;
	private static final int MAX_DROP = 3;
	/** Half a horse, and a little, as the straight line between two places must be free for. */
	private static final double HALF = 0.72D;
	private static final int[] DX = {1, 0, -1, 0, 1, 1, -1, -1}, DZ = {0, 1, 0, -1, 1, -1, 1, -1};
	private static final double DIAGONAL = Math.sqrt(2.0D);

	enum End { ARRIVES, GOES_ON, NEAREST }

	/** {@code cells}: corners from the horse on, each the block south-east of it. {@code left}: blocks from its end to the target. */
	record Course(List<GridPosition> cells, End end, double left) {
		GridPosition last() { return cells.getLast(); }
	}

	private record Open(double total, int order, int cell) { }

	private final GridPosition start;
	private final double targetX, targetY, targetZ, tolerance;
	private final int tall;
	private final Set<GridPosition> blocked;
	private final List<GridPosition> tried;
	private final List<GridPosition> cells = new ArrayList<>();
	private final List<double[]> costs = new ArrayList<>();
	private final List<Integer> parents = new ArrayList<>();
	private final Long2IntOpenHashMap byCell = new Long2IntOpenHashMap();
	private final PriorityQueue<Open> open = new PriorityQueue<>((a, b) -> a.total != b.total ? Double.compare(a.total, b.total) : Integer.compare(a.order, b.order));
	private int order, best = -1, nearest = -1;
	private double bestTotal = Double.POSITIVE_INFINITY;
	private End end = End.NEAREST;
	private boolean finished;
	private Course course;

	/** {@code tall}: free blocks the horse and its rider need. {@code blocked}: places it got stuck at. {@code tried}: edges of sight it went to. */
	RideCourse(GridPosition start, int tall, double targetX, double targetY, double targetZ, double tolerance, Set<GridPosition> blocked, List<GridPosition> tried) {
		this.start = start;
		this.tall = tall;
		this.targetX = targetX;
		this.targetY = targetY;
		this.targetZ = targetZ;
		this.tolerance = tolerance;
		this.blocked = Set.copyOf(blocked);
		this.tried = List.copyOf(tried);
		byCell.defaultReturnValue(-1);
		reach(start, 0.0D, -1);
	}

	/** The free corner nearest to where the horse stands; null when it has no room to go anywhere. */
	static GridPosition from(WalkabilityView world, double x, double y, double z, int tall) {
		GridPosition best = null;
		double least = 1.6D;
		int feet = (int) Math.floor(y + 0.51D), atX = (int) Math.round(x), atZ = (int) Math.round(z);
		for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) for (int dy : new int[] {0, 1, -1}) {
			double off = Math.hypot(atX + dx - x, atZ + dz - z) + 0.4D * Math.abs(dy);
			if (off < least && stands(world, atX + dx, feet + dy, atZ + dz, tall)) {
				least = off;
				best = new GridPosition(atX + dx, feet + dy, atZ + dz);
			}
		}
		return best;
	}

	boolean finished() { return finished; }
	/** Null when there is no step to take. Read after {@link #finished()}. */
	Course course() { return course; }

	void advance(WalkabilityView world, BooleanSupplier sliceOver) {
		while (!finished) {
			if (open.isEmpty() || cells.size() >= MAX_CELLS) { finish(); return; }
			if (sliceOver.getAsBoolean()) return;
			Open next = open.poll();
			double[] cost = costs.get(next.cell);
			if (cost[1] != 0.0D) continue;
			if (next.total >= bestTotal) { finish(); return; }
			cost[1] = 1.0D;
			GridPosition at = cells.get(next.cell);
			if (nearest < 0 || left(at) < left(cells.get(nearest))) nearest = next.cell;
			if (flat(at) <= tolerance && Math.abs(at.y() - targetY) <= 3.0D) {
				end(next.cell, cost[0], End.ARRIVES);
				finish();
				return;
			}
			expand(world, next.cell, at, cost[0]);
		}
	}

	private void expand(WalkabilityView world, int from, GridPosition at, double cost) {
		for (int side = 0; side < 8; side++) {
			int x = at.x() + DX[side], z = at.z() + DZ[side];
			if (Math.hypot(x - start.x(), z - start.z()) > HORIZON) {
				goesOn(from, at, cost);
				continue;
			}
			if (side >= 4) {
				// Cutting a corner: level only, with room on both sides of it.
				GridPosition to = new GridPosition(x, at.y(), z);
				if (stands(world, x, at.y(), z, tall) && stands(world, at.x(), at.y(), z, tall) && stands(world, x, at.y(), at.z(), tall) && !blocked.contains(to)) reach(to, cost + DIAGONAL, from);
				continue;
			}
			if (unseen(world, x, at.y(), z)) {
				goesOn(from, at, cost);
				continue;
			}
			if (stands(world, x, at.y() + 1, z, tall)) {
				if (free(world, at.x(), at.y() + tall, at.z(), 1) && !blocked.contains(new GridPosition(x, at.y() + 1, z))) reach(new GridPosition(x, at.y() + 1, z), cost + 1.5D, from);
				continue;
			}
			if (!free(world, x, at.y(), z, tall)) continue;
			for (int down = 0; down <= MAX_DROP; down++) {
				if (down > 0 && !free(world, x, at.y() - down, z, 1)) {
					// Ground nobody has seen below an edge: nearer the edge it comes into sight.
					if (unseenIn(world, x, at.y() - down, z)) goesOn(from, at, cost + 2.0D);
					break;
				}
				if (!stands(world, x, at.y() - down, z, tall)) continue;
				GridPosition to = new GridPosition(x, at.y() - down, z);
				if (!blocked.contains(to)) reach(to, cost + 1.0D + down * 0.5D, from);
				break;
			}
		}
	}

	private void goesOn(int from, GridPosition at, double cost) {
		double again = tried.stream().filter(one -> Math.hypot(one.x() - at.x(), one.z() - at.z()) <= TRIED_WITHIN).count() * TRIED;
		end(from, cost + 1.0D + UNSEEN_PRICE * left(at) + again, End.GOES_ON);
	}

	/** All four blocks free over firm ground: at least one holds the horse up, and beside it is no pit, no deep water and nothing that burns. */
	static boolean stands(WalkabilityView world, int x, int y, int z, int tall) {
		if (!free(world, x, y, z, tall)) return false;
		boolean held = false;
		for (int side = 0; side < 4; side++) {
			int cx = x - (side & 1), cz = z - (side >> 1);
			boolean floor = false;
			for (int down = 1; down <= MAX_DROP + 1 && !floor; down++) {
				Cell under = world.cellAt(cx, y - down, cz);
				if (under == Cell.HAZARD || under == Cell.WATER || under == Cell.UNLOADED) return false;
				// The top of a fence stands half a block into the horse.
				if (under == Cell.BLOCKED && down == 1) return false;
				floor = under == Cell.SAFE_SUPPORT || under == Cell.BLOCKED;
				if (floor && down == 1) held = true;
			}
			if (!floor) return false;
		}
		return held;
	}

	private static boolean free(WalkabilityView world, int x, int y, int z, int tall) {
		for (int up = 0; up < tall; up++) for (int side = 0; side < 4; side++) if (!world.isBodyClear(x - (side & 1), y + up, z - (side >> 1))) return false;
		return true;
	}

	private static boolean unseen(WalkabilityView world, int x, int y, int z) {
		return unseenIn(world, x, y, z) || unseenIn(world, x, y + 1, z);
	}

	private static boolean unseenIn(WalkabilityView world, int x, int y, int z) {
		for (int side = 0; side < 4; side++) if (world.cellAt(x - (side & 1), y, z - (side >> 1)) == Cell.UNLOADED) return true;
		return false;
	}

	private void reach(GridPosition at, double cost, int from) {
		long key = ((long) at.x() & 0x3FFFFFFL) << 38 | ((long) at.z() & 0x3FFFFFFL) << 12 | (long) at.y() & 0xFFFL;
		int known = byCell.get(key);
		if (known >= 0) {
			double[] had = costs.get(known);
			if (had[1] != 0.0D || had[0] <= cost) return;
			had[0] = cost;
			parents.set(known, from);
		} else {
			known = cells.size();
			cells.add(at);
			costs.add(new double[] {cost, 0.0D});
			parents.add(from);
			byCell.put(key, known);
		}
		open.add(new Open(cost + flat(at), order++, known));
	}

	private void end(int cell, double total, End how) {
		if (total >= bestTotal) return;
		bestTotal = total;
		best = cell;
		end = how;
	}

	private void finish() {
		finished = true;
		open.clear();
		int last = best >= 0 ? best : nearest;
		if (last < 0) return;
		List<GridPosition> way = new ArrayList<>();
		for (int cursor = last; cursor >= 0; cursor = parents.get(cursor)) way.add(cells.get(cursor));
		Collections.reverse(way);
		course = new Course(List.copyOf(way), end, flat(cells.get(last)));
	}

	private double flat(GridPosition at) {
		return Math.hypot(targetX - at.x(), targetZ - at.z());
	}

	private double left(GridPosition at) {
		return flat(at) + 0.5D * Math.max(0.0D, Math.abs(at.y() - targetY) - 3.0D);
	}

	/** The furthest place of the way, at most {@code reach} on from {@code from}, that a straight free line leads to. */
	static int aimAt(WalkabilityView world, List<GridPosition> way, double x, double z, int from, int reach, int tall) {
		int aim = Math.min(from, way.size() - 1);
		for (int next = aim + 1; next < way.size() && next <= from + reach; next++) {
			GridPosition to = way.get(next);
			double dx = to.x() - x, dz = to.z() - z;
			int steps = (int) Math.ceil(Math.hypot(dx, dz) * 2.0D);
			for (int step = 1; step <= steps; step++) {
				// How high the way runs about here: the line must be free over the higher of the two places it lies between.
				double along = from + (next - from) * (step / (double) steps);
				int high = Math.max(way.get((int) Math.floor(along)).y(), way.get((int) Math.ceil(along)).y());
				int low = Math.min(way.get((int) Math.floor(along)).y(), way.get((int) Math.ceil(along)).y());
				if (!line(world, x + dx * step / steps, low, high, z + dz * step / steps, tall)) return aim;
			}
			aim = next;
		}
		return aim;
	}

	private static boolean line(WalkabilityView world, double x, int low, int high, double z, int tall) {
		boolean held = false;
		for (int cx = (int) Math.floor(x - HALF); cx <= (int) Math.floor(x + HALF); cx++) for (int cz = (int) Math.floor(z - HALF); cz <= (int) Math.floor(z + HALF); cz++) {
			for (int up = high; up < high + tall; up++) if (!world.isBodyClear(cx, up, cz)) return false;
			boolean floor = false;
			for (int y = high - 1; y >= low - 1 - MAX_DROP && !floor; y--) {
				Cell under = world.cellAt(cx, y, cz);
				if (under == Cell.HAZARD || under == Cell.WATER || under == Cell.UNLOADED || under == Cell.BLOCKED && y >= low - 1) return false;
				floor = under == Cell.SAFE_SUPPORT || under == Cell.BLOCKED;
				held |= under == Cell.SAFE_SUPPORT && y >= low - 1;
			}
			if (!floor) return false;
		}
		return held;
	}
}
