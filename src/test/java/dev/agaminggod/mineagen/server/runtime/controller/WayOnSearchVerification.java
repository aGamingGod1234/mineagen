package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import java.util.List;
import java.util.function.Predicate;

/** The way round a trip takes when nothing seen gets closer, over drawn maps: walls, lakes, dead ends and the edge of sight. */
public final class WayOnSearchVerification {
	private static int assertions;

	private WayOnSearchVerification() {
	}

	public static void main(String[] args) {
		System.out.println("WayOnSearchVerification: " + verify() + " assertions passed");
	}

	public static int verify() {
		assertions = 0;
		walksBackOutOfADeadEnd();
		swimsAPondAndGoesRoundALake();
		stopsAtTheEdgeOfSight();
		refusesClosedGroundAndLava();
		resumesWhereItPaused();
		dropsAndGapsWithinABodysReach();
		return assertions;
	}

	private static void walksBackOutOfADeadEnd() {
		WayOnSearch.Way way = way(map(
				"...........",
				".#########.",
				".........#.",
				".S.......#T",
				".........#.",
				".#########.",
				"..........."), 0.9D);
		check(way != null && way.arrives(), "a dead end is walked back out of: " + way);
		check(way.cells().stream().anyMatch(cell -> cell.x() < 1), "first away from the target");
		check(way.cost() > 14.0D, "and the whole way round is counted: " + way.cost());
	}

	private static void swimsAPondAndGoesRoundALake() {
		WayOnSearch.Way across = way(map(
				"~~~~~~~~~~~",
				"S~~~~~~~~~T",
				"~~~~~~~~~~~"), 0.9D);
		check(across != null && across.arrives(), "water with no way round is swum: " + across);
		WayOnSearch.Way round = way(map(
				"...........",
				".~~~~~~~~~.",
				"S~~~~~~~~~T",
				".~~~~~~~~~."), 0.9D);
		check(round != null && round.cells().stream().noneMatch(cell -> cell.z() == 2 && cell.x() > 0 && cell.x() < 10), "a short walk round beats the swim: " + round);
	}

	private static void stopsAtTheEdgeOfSight() {
		String[] rows = {
				"......     ",
				".#####     ",
				"S....#    T",
				".#####     ",
				"...        "};
		WayOnSearch.Way way = way(map(rows), 0.9D);
		check(way != null && !way.arrives() && way.unseen() != null, "a way ends where sight does: " + way);
		check(way.end().z() == 0 && way.end().x() == 5, "at the end that leaves the shorter trip: " + way.end());
		WayOnSearch.Way other = way(map(rows), 0.9D, cell -> cell.z() == 0);
		check(other != null && other.end().z() == 4, "an end already tried is not chosen again: " + other);
	}

	private static void refusesClosedGroundAndLava() {
		check(way(map(
				"#####  ",
				"#S..# T",
				"#####  "), 0.9D) == null, "closed ground has no way on");
		check(way(map(
				"#######",
				"#S.L..T",
				"#######"), 0.9D) == null, "lava is no way");
	}

	private static void resumesWhereItPaused() {
		Map map = map("....................", ".##################.", "S#................#T", ".##################.", "....................");
		WayOnSearch search = search(map, 0.9D, cell -> false, 0);
		int slices = 0;
		while (!search.finished()) {
			int[] left = {3};
			search.advance(map, () -> left[0]-- <= 0);
			slices++;
		}
		check(slices > 5 && search.way() != null && search.way().arrives(), "a paused search goes on: " + slices);
		check(search.way().cells().equals(way(map, 0.9D).cells()), "and finds the same way");
	}

	private static void dropsAndGapsWithinABodysReach() {
		WayOnSearch.Way down = way(map("#######", "#S.33T3", "#######"), 0.9D, cell -> false, -3);
		check(down != null && down.arrives() && down.end().y() == 61, "a drop of 3 is taken: " + down);
		check(way(map("#######", "#S.99T9", "#######"), 0.9D, cell -> false, -9) == null, "a drop of 9 is not");
		WayOnSearch.Way gap = way(map("#######", "#S.v.T#", "#######"), 0.9D);
		check(gap != null && gap.arrives() && gap.cells().stream().noneMatch(cell -> cell.x() == 3), "a gap of 1 is jumped: " + gap);
		check(way(map("########", "#S.vvv.T", "########"), 0.9D) == null, "a gap of 3 is not");
		check(way(map("#######", "#S.LL.T", "#######"), 0.9D) == null, "nor 2 blocks of lava");
	}

	private static WayOnSearch.Way way(Map map, double tolerance) { return way(map, tolerance, cell -> false); }

	private static WayOnSearch.Way way(Map map, double tolerance, Predicate<GridPosition> tried) { return way(map, tolerance, tried, 0); }

	private static WayOnSearch.Way way(Map map, double tolerance, Predicate<GridPosition> tried, int targetAbove) {
		WayOnSearch search = search(map, tolerance, tried, targetAbove);
		search.advance(map, () -> false);
		check(search.finished(), "the search ends");
		return search.way();
	}

	private static WayOnSearch search(Map map, double tolerance, Predicate<GridPosition> tried, int targetAbove) {
		GridPosition from = map.find('S'), to = map.find('T');
		return new WayOnSearch(from, to.x() + 0.5D, to.y() + targetAbove, to.z() + 0.5D, tolerance, 1.0D, tried);
	}

	private static Map map(String... rows) { return new Map(List.of(rows)); }

	/** One flat floor at y 64: '.' ground, '#' a wall, '1' to '9' ground that much lower, 'v' a hole, '~' water, 'L' lava, ' ' never seen. */
	private record Map(List<String> rows) implements WalkabilityView {
		char at(int x, int z) { return z < 0 || z >= rows.size() || x < 0 || x >= rows.get(z).length() ? '#' : rows.get(z).charAt(x); }

		GridPosition find(char wanted) {
			for (int z = 0; z < rows.size(); z++) if (rows.get(z).indexOf(wanted) >= 0) return new GridPosition(rows.get(z).indexOf(wanted), 64, z);
			throw new IllegalStateException("no " + wanted);
		}

		@Override public Cell cellAt(GridPosition position) {
			char here = at(position.x(), position.z());
			// The target stands at the height of the ground right of it.
			if (here == 'T' && at(position.x() + 1, position.z()) >= '1' && at(position.x() + 1, position.z()) <= '9') here = at(position.x() + 1, position.z());
			if (here == ' ') return Cell.UNLOADED;
			if (here == '#') return Cell.SAFE_SUPPORT;
			if (position.y() > 64) return Cell.CLEAR;
			if (here == 'v') return Cell.CLEAR;
			if (here >= '1' && here <= '9') return position.y() >= 64 - (here - '0') ? Cell.CLEAR : Cell.SAFE_SUPPORT;
			if (position.y() < 63) return Cell.SAFE_SUPPORT;
			if (here == '~') return Cell.WATER;
			if (here == 'L') return Cell.HAZARD;
			return position.y() == 64 ? Cell.CLEAR : Cell.SAFE_SUPPORT;
		}
	}

	private static void check(boolean condition, String message) {
		assertions++;
		if (!condition) throw new AssertionError(message);
	}
}
