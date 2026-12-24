package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView.Cell;
import dev.agaminggod.mineagen.server.runtime.controller.RideCourse.Course;
import dev.agaminggod.mineagen.server.runtime.controller.RideCourse.End;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/** The way a ridden horse takes: wide enough for it, up a block, down three, out of deep water, and on past the edge of sight. */
public final class RideCourseVerification {
	private static final int TALL = 3;
	private static int assertions;

	private RideCourseVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " ride course assertions");
	}

	public static int verify() {
		assertions = 0;
		Course open = course(flat(at -> null), 20, 0);
		check(open.end() == End.ARRIVES && open.cells().size() <= 21, "straight over a field: " + open);

		Course narrow = course(flat(at -> at.x() == 8 && at.z() != 5 ? wall(at) : null), 20, 0);
		check(narrow == null || narrow.end() != End.ARRIVES, "a gap one block wide is too narrow for a horse");
		Course wide = course(flat(at -> at.x() == 8 && at.z() != 5 && at.z() != 6 ? wall(at) : null), 20, 0);
		check(wide.end() == End.ARRIVES, "a gap two blocks wide lets it through");
		check(wide.cells().stream().anyMatch(at -> at.x() == 8 && at.z() == 6), "through the middle of it");

		Course low = course(flat(at -> at.x() == 8 && at.y() == 66 ? Cell.SAFE_SUPPORT : null), 20, 0);
		check(low.end() != End.ARRIVES, "under a beam two blocks up the rider hits it");

		Course up = course(steps(1), 20, 3);
		check(up.end() == End.ARRIVES && up.last().y() == 67, "up a slope of single steps: " + up);
		Course cliff = course(steps(2), 20, 4);
		check(cliff.end() != End.ARRIVES, "not up two blocks at once");
		Course down = course(drop(3), 20, -3);
		check(down.end() == End.ARRIVES && down.last().y() == 61, "down three blocks");
		check(course(drop(6), 20, -6).end() != End.ARRIVES, "not down six");

		Course river = course(flat(at -> at.x() >= 8 && at.x() <= 11 && at.y() <= 63 ? Cell.WATER : null), 20, 0);
		check(river.end() != End.ARRIVES, "deep water throws the rider off");
		Course ford = course(flat(at -> at.x() >= 8 && at.x() <= 11 && at.y() <= 63 && at.z() < 6 ? Cell.WATER : null), 20, 0);
		check(ford.end() == End.ARRIVES && ford.cells().stream().noneMatch(at -> at.x() > 7 && at.x() < 13 && at.z() < 7), "round the water: " + ford);
		check(course(flat(at -> at.x() == 8 && at.y() == 63 ? Cell.HAZARD : null), 20, 0).end() != End.ARRIVES, "not over fire or magma");

		Course far = course(flat(at -> Math.abs(at.x()) > 12 || Math.abs(at.z()) > 12 ? Cell.UNLOADED : null), 60, 0);
		check(far.end() == End.GOES_ON && far.last().x() >= 11, "to the edge of sight: " + far);
		RideCourse again = new RideCourse(new GridPosition(0, 64, 0), TALL, 60.5D, 64.0D, 0.5D, 2.5D, Set.of(), List.of(far.last(), far.last()));
		again.advance(flat(at -> Math.abs(at.x()) > 12 || Math.abs(at.z()) > 12 ? Cell.UNLOADED : null), () -> false);
		check(Math.hypot(again.course().last().x() - far.last().x(), again.course().last().z() - far.last().z()) > 6.0D, "an edge that led nowhere twice is passed for another");

		WalkabilityView field = flat(at -> null);
		check(RideCourse.aimAt(field, open.cells(), 0.0D, 0.0D, 1, 8, TALL) == 9, "aims eight places on over open ground");
		int short_ = RideCourse.aimAt(flat(at -> at.x() == 8 && at.z() != 5 && at.z() != 6 ? wall(at) : null), wide.cells(), 0.0D, 0.0D, 1, 30, TALL);
		check(wide.cells().get(short_).x() <= 9, "but not across the corner of a wall");
		check(RideCourse.from(field, 3.4D, 64.0D, -2.6D, TALL).equals(new GridPosition(3, 64, -3)), "starts at the corner it stands on");
		check(RideCourse.from(flat(at -> wall(at)), 0.5D, 64.0D, 0.5D, TALL) == null, "no room, no start");
		return assertions;
	}

	private static Cell wall(GridPosition at) {
		return at.y() >= 64 && at.y() <= 67 ? Cell.BLOCKED : null;
	}

	/** Ground at 63 everywhere but where {@code other} says otherwise; the world ends 30 blocks to each side in a wall. */
	private static WalkabilityView flat(Function<GridPosition, Cell> other) {
		return at -> {
			Cell special = other.apply(at);
			if (special != null) return special;
			if (Math.abs(at.z()) > 14 || at.x() < -14) return Cell.BLOCKED;
			return at.y() <= 63 ? Cell.SAFE_SUPPORT : Cell.CLEAR;
		};
	}

	/** Three rises of {@code high} blocks at x 5, 9 and 13. */
	private static WalkabilityView steps(int high) {
		return flat(at -> {
			int top = 63 + high * ((at.x() >= 5 ? 1 : 0) + (at.x() >= 9 ? 1 : 0) + (at.x() >= 13 ? 1 : 0));
			return Math.abs(at.z()) > 14 || at.x() < -14 ? null : at.y() <= top ? Cell.SAFE_SUPPORT : Cell.CLEAR;
		});
	}

	private static WalkabilityView drop(int deep) {
		return flat(at -> Math.abs(at.z()) > 14 || at.x() < -14 ? null : at.y() <= (at.x() >= 8 ? 63 - deep : 63) ? Cell.SAFE_SUPPORT : Cell.CLEAR);
	}

	private static Course course(WalkabilityView world, int toX, int up) {
		RideCourse search = new RideCourse(new GridPosition(0, 64, 0), TALL, toX + 0.5D, 64.0D + up, 0.5D, 2.5D, Set.of(), List.of());
		search.advance(world, () -> false);
		return search.course();
	}

	private static void check(boolean condition, String what) {
		assertions++;
		if (!condition) throw new AssertionError(what);
	}
}
