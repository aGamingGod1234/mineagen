package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import java.util.List;

/** The course of a boat over drawn maps: banks, islands, narrow water and the edge of sight, and the steering of a boat that turns on. */
public final class BoatCourseVerification {
	private static final int WATER = 62;
	private static int assertions;

	private BoatCourseVerification() { }

	public static void main(String[] args) {
		System.out.println("BoatCourseVerification: " + verify() + " assertions passed");
	}

	public static int verify() {
		assertions = 0;
		crossesAndLands();
		goesRoundAnIsland();
		keepsOutOfNarrowWater();
		endsOnTheWater();
		landsForATargetOnTheBank();
		leavesASteepCoast();
		keepsToOneSideOfASteepCoast();
		takesUnseenAirForUnknown();
		goesOnPastSightOnlyWhenCloser();
		resumesWhereItPaused();
		savesOnlyOnWideWater();
		steersWithoutSwinging();
		return assertions;
	}

	private static void crossesAndLands() {
		BoatCourse.Course course = course(sea(40, 9), 60, 4, 1.0D);
		check(course != null && course.shore() != null && !course.arrives() && !course.goesOn(), "a sea with a far bank is crossed to the bank: " + course);
		check(course.shore().x() >= 41 && course.shore().y() == WATER + 1, "out on the far bank, a step above the water: " + course.shore());
		check(course.end().x() == course.shore().x() - 2, "from water two blocks off it: " + course.end());
	}

	private static void goesRoundAnIsland() {
		String[] rows = new String[15];
		for (int z = 0; z < 15; z++) rows[z] = "." + "~".repeat(12) + (z >= 4 && z <= 10 ? "...." : "~~~~") + "~".repeat(14) + "..";
		Map map = new Map(List.of(rows));
		BoatCourse.Course course = search(map, 2, 7, 60, 7, 1.0D);
		check(course != null && course.shore() != null && course.shore().x() >= 31, "an island is rowed round: " + course);
		check(course.cells().stream().allMatch(cell -> BoatCourse.floats(map, cell.x(), WATER, cell.z())), "keeping clear of its banks");
		BoatCourse.Course onIt = search(map, 2, 7, 14, 7, 1.0D);
		check(onIt != null && onIt.shore() != null && onIt.shore().x() >= 13 && onIt.shore().x() <= 16, "a target on the island is landed at: " + onIt);
	}

	private static void keepsOutOfNarrowWater() {
		Map map = new Map(List.of(
				"............",
				".~~~~.......",
				".~~~~~~~~~~.",
				".~~~~.......",
				"............"));
		BoatCourse.Course course = search(map, 2, 2, 30, 2, 1.0D);
		check(course == null || course.end().x() <= 4, "a channel one block wide is no way for a boat: " + course);
	}

	private static void endsOnTheWater() {
		BoatCourse.Course course = course(sea(40, 9), 20, 4, 3.0D);
		check(course != null && course.arrives() && course.shore() == null, "a target on the water is rowed to: " + course);
		check(Math.abs(course.end().x() - 20) <= 3, "to within reach of it: " + course.end());
	}

	private static void landsForATargetOnTheBank() {
		BoatCourse.Course course = course(sea(40, 9), 42, 4, 4.0D);
		check(course != null && course.shore() != null && !course.arrives(), "a target on the bank is landed for, not stopped off: " + course);
	}

	/** Vanilla puts no rider down two blocks up. */
	private static void leavesASteepCoast() {
		String[] rows = new String[30];
		for (int z = 0; z < 30; z++) rows[z] = "##" + "~".repeat(12) + "#".repeat(6);
		check(search(new Map(List.of(rows), '#'), 6, 15, 300, 15, 1.0D) == null, "a coast two blocks high is no landing");
		rows[20] = "##" + "~".repeat(12) + ".".repeat(6);
		BoatCourse.Course beach = search(new Map(List.of(rows), '#'), 6, 15, 300, 15, 1.0D);
		check(beach != null && beach.shore() != null && beach.shore().z() == 20, "the one low place in it is: " + beach);
	}

	/** Both ways along the coast look alike, and the boat looks again each second. */
	private static void keepsToOneSideOfASteepCoast() {
		Map map = new Map(List.of("##" + "~".repeat(50) + "#".repeat(80)));
		int x = 4, z = 0, cursor = 0, turns = 0, side = 0, rounds = 0;
		double nearest = Math.hypot(296, 0);
		BoatCourse.Course now = null;
		for (; rounds < 60; rounds++) {
			nearest = Math.min(nearest, Math.hypot(300 - x, z));
			BoatCourse search = new BoatCourse(x, WATER, z, 300.5D, 0.5D, 1.0D, nearest);
			search.advance(map, () -> false);
			if (now == null || !search.keeps(map, now, cursor)) {
				now = search.course();
				cursor = 0;
			}
			if (now == null) break;
			cursor = Math.min(cursor + 8, now.cells().size() - 1);
			GridPosition at = now.cells().get(cursor);
			int went = Integer.signum(at.z() - z);
			if (went != 0 && side != 0 && went != side) turns++;
			if (went != 0) side = went;
			x = at.x();
			z = at.z();
		}
		check(turns <= 1, "the boat keeps to one side: " + turns + " turns");
		check(rounds < 60, "and stops looking once the coast leads away: at " + x + "," + z);
	}

	private static void takesUnseenAirForUnknown() {
		String[] rows = new String[9];
		java.util.Arrays.fill(rows, "." + "~".repeat(10) + "?".repeat(20));
		BoatCourse.Course on = search(new Map(List.of(rows)), 2, 4, 200, 4, 1.0D);
		check(on != null && on.goesOn(), "water seen without the air over it is rowed toward: " + on);
	}

	private static void goesOnPastSightOnlyWhenCloser() {
		String[] ahead = new String[9];
		java.util.Arrays.fill(ahead, "." + "~".repeat(20) + "          ");
		BoatCourse.Course on = search(new Map(List.of(ahead)), 2, 4, 200, 4, 1.0D);
		check(on != null && on.goesOn() && on.end().x() >= 19, "water past sight toward the target is gone on over: " + on);
		// The target lies inland behind a long straight coast, and the water goes on to one side.
		String[] coast = new String[30];
		for (int z = 0; z < 30; z++) coast[z] = "~".repeat(8) + ".".repeat(6);
		BoatCourse.Course land = search(new Map(List.of(coast), ' '), 4, 15, 300, 15, 1.0D);
		check(land != null && land.shore() != null && Math.abs(land.shore().z() - 15) <= 3, "a coast before the target is landed on, not followed: " + land);
	}

	private static void resumesWhereItPaused() {
		Map map = sea(40, 9);
		BoatCourse search = new BoatCourse(2, WATER, 4, 60.5D, 4.5D, 1.0D, 58.0D);
		int slices = 0;
		while (!search.finished()) {
			int[] left = {3};
			search.advance(map, () -> left[0]-- <= 0);
			slices++;
		}
		check(slices > 5 && search.course() != null && search.course().cells().equals(course(map, 60, 4, 1.0D).cells()), "a paused search goes on and finds the same course: " + slices);
	}

	private static void savesOnlyOnWideWater() {
		Map wide = sea(80, 9), pond = sea(12, 9);
		// Rowed under the far bank's end of sight: 64 blocks at a time.
		check(BoatTrip.saved(wide, 0.5D, 4.5D, course(wide, 120, 4, 1.0D)) > BoatTrip.WORTH, "80 blocks of water are worth a boat");
		check(BoatTrip.saved(pond, 0.5D, 4.5D, course(pond, 60, 4, 1.0D)) < BoatTrip.WORTH, "12 are not");
	}

	/** Vanilla: a held paddle adds 1 degree a tick to the turn, water takes a tenth of it. */
	private static void steersWithoutSwinging() {
		for (float want : new float[] {10.0F, 45.0F, -90.0F, 170.0F}) {
			float yaw = 0.0F, turn = 0.0F, past = 0.0F;
			int ticks = 0;
			for (; ticks < 80; ticks++) {
				turn = turn * 0.9F + BoatCourse.turn(yaw, turn, want);
				yaw += turn;
				past = Math.max(past, (yaw - want) * Math.signum(want));
			}
			check(Math.abs(yaw - want) < 6.0F, "the boat points where it should: " + yaw + " for " + want);
			check(past < 6.0F, "and does not swing past it: " + past);
		}
		check(BoatCourse.turn(179.0F, 0.0F, -179.0F) == 0 && BoatCourse.turn(170.0F, 0.0F, -170.0F) == 1, "the short way round");
	}

	/** Ground, {@code wide} blocks of water, ground. */
	private static Map sea(int wide, int deep) {
		String[] rows = new String[deep];
		java.util.Arrays.fill(rows, "." + "~".repeat(wide) + "....");
		return new Map(List.of(rows));
	}

	private static BoatCourse.Course course(Map map, int targetX, int targetZ, double tolerance) { return search(map, 2, 4, targetX, targetZ, tolerance); }

	private static BoatCourse.Course search(Map map, int x, int z, int targetX, int targetZ, double tolerance) {
		BoatCourse search = new BoatCourse(x, WATER, z, targetX + 0.5D, targetZ + 0.5D, tolerance, Math.hypot(targetX - x, targetZ - z));
		search.advance(map, () -> false);
		check(search.finished(), "the search ends");
		return search.course();
	}

	/** '.' ground one step above the water, '#' two steps, '~' water, '?' water with nothing seen over it, ' ' never seen. Rows go on past the top and bottom of the drawing as {@code beyond}, or as their own edge. */
	private record Map(List<String> rows, char beyond) implements WalkabilityView {
		Map(List<String> rows) { this(rows, 'e'); }

		char at(int x, int z) {
			if (z < 0 || z >= rows.size()) {
				if (beyond != 'e') return beyond;
				z = Math.clamp(z, 0, rows.size() - 1);
			}
			return x < 0 || x >= rows.get(z).length() ? '.' : rows.get(z).charAt(x);
		}

		@Override public Cell cellAt(GridPosition position) {
			char here = at(position.x(), position.z());
			if (here == ' ') return Cell.UNLOADED;
			if (here == '#' && position.y() == WATER + 1) return Cell.SAFE_SUPPORT;
			if (position.y() > WATER) return here == '?' ? Cell.UNLOADED : Cell.CLEAR;
			return here == '~' || here == '?' ? Cell.WATER : Cell.SAFE_SUPPORT;
		}
	}

	private static void check(boolean condition, String message) {
		assertions++;
		if (!condition) throw new AssertionError(message);
	}
}
