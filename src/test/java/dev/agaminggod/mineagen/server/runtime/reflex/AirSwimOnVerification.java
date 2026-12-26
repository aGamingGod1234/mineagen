package dev.agaminggod.mineagen.server.runtime.reflex;

import dev.agaminggod.mineagen.server.runtime.controller.SwimPlanning;
import dev.agaminggod.mineagen.server.runtime.controller.SwimPlanning.Cell;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;

/** Out of breath under a roof: where the swimmer goes to look round next, over what it has seen. */
public final class AirSwimOnVerification {
	private static final BlockPos EYE = new BlockPos(0, 50, 0);

	private AirSwimOnVerification() {
	}

	public static int verify() {
		int checks = 0;
		// A flooded tunnel, two high, going east under rock: seen to x=4, its end not seen.
		Map<BlockPos, Cell> tunnel = tunnel(4);
		List<BlockPos> way = AirSwimOn.next(view(tunnel), EYE, Set.of(EYE));
		checks += check(way.size() == 5 && way.getFirst().equals(EYE) && way.getLast().equals(EYE.east(4)), "swims to the end of the water it has seen, not against the roof: " + way);
		checks += check(AirSwimOn.next(view(tunnel), EYE, Set.of(EYE, EYE.east(4))).isEmpty(), "a place it looked round at is not gone to again");
		tunnel.put(EYE.east(5), Cell.SOLID);
		tunnel.put(EYE.east(5).below(), Cell.SOLID);
		checks += check(AirSwimOn.next(view(tunnel), EYE, Set.of(EYE)).isEmpty(), "a tunnel seen to its closed end leads nowhere");
		// Unseen roof over x=2, nearer than the unseen end.
		Map<BlockPos, Cell> hole = tunnel(4);
		hole.remove(EYE.east(2).above());
		checks += check(AirSwimOn.next(view(hole), EYE, Set.of(EYE)).getLast().equals(EYE.east(2)), "the nearest unseen place first");
		// A shaft up at x=3, its top unseen, just past the nearer unseen place.
		hole.put(EYE.east(3).above(), Cell.WATER);
		checks += check(AirSwimOn.next(view(hole), EYE, Set.of(EYE)).getLast().equals(EYE.east(3).above()), "of the nearest few the highest: air is up");
		// The way on leads down and under a ledge.
		Map<BlockPos, Cell> dive = tunnel(0);
		dive.put(EYE.east(), Cell.SOLID);
		dive.put(EYE.west(), Cell.SOLID);
		dive.put(EYE.below(2), Cell.WATER);
		dive.put(EYE.below(3), Cell.WATER);
		dive.put(EYE.east().below(), Cell.SOLID);
		dive.put(EYE.west().below(), Cell.SOLID);
		for (int side : new int[] {-1, 1}) {
			dive.put(EYE.below().offset(0, 0, side), Cell.SOLID);
			dive.put(EYE.below(2).offset(0, 0, side), Cell.SOLID);
		}
		dive.put(EYE.below(2).east(), Cell.WATER);
		dive.put(EYE.below(3).east(), Cell.WATER);
		dive.put(EYE.below(2).west(), Cell.SOLID);
		way = AirSwimOn.next(view(dive), EYE, Set.of(EYE));
		checks += check(!way.isEmpty() && way.getLast().equals(EYE.below(2).east()), "down and round a ledge when that is the only way on: " + way);
		// A gap one high does not take the body.
		Map<BlockPos, Cell> low = tunnel(4);
		low.put(EYE.east(2).below(), Cell.SOLID);
		checks += check(AirSwimOn.next(view(low), EYE, Set.of(EYE)).isEmpty(), "no way through a gap one block high");
		Map<BlockPos, Cell> sinking = tunnel(4);
		sinking.put(EYE.east(2), Cell.SINKING_WATER);
		checks += check(AirSwimOn.next(view(sinking), EYE, Set.of(EYE)).isEmpty(), "not into a current that pulls down");
		checks += check(AirSwimOn.way(view(tunnel), EYE.east(), EYE.east(3)).equals(List.of(EYE.east(), EYE.east(2), EYE.east(3))), "pushed off its line, it finds the way from where it is");
		checks += check(AirSwimOn.way(view(tunnel), EYE, EYE.above(3)).isEmpty(), "no way into rock");
		// Open water all round stays within what one tick may read.
		int[] reads = {0};
		AirSwimOn.next((x, y, z) -> {
			reads[0]++;
			return Cell.WATER;
		}, EYE, new HashSet<>());
		checks += check(reads[0] <= AirSwimOn.SEARCH_CELLS * 18, "a search reads a bounded number of cells: " + reads[0]);
		checks += check(AirSwimOn.TURN_TICKS * AirSwimOn.LOOK_PITCHES.length <= 30, "looking all round costs a second and a half of breath at most");
		return checks;
	}

	private static SwimPlanning.ColumnView view(Map<BlockPos, Cell> cells) {
		return (x, y, z) -> cells.getOrDefault(new BlockPos(x, y, z), Cell.UNKNOWN);
	}

	/** Water at eye and feet height from x=0 to {@code length}, rock over it and on both sides, rock behind. */
	private static Map<BlockPos, Cell> tunnel(int length) {
		Map<BlockPos, Cell> cells = new HashMap<>();
		for (int x = 0; x <= length; x++) {
			BlockPos eye = EYE.east(x);
			cells.put(eye, Cell.WATER);
			cells.put(eye.below(), Cell.WATER);
			cells.put(eye.above(), Cell.SOLID);
			cells.put(eye.below(2), Cell.SOLID);
			for (int side : new int[] {-1, 1}) {
				cells.put(eye.offset(0, 0, side), Cell.SOLID);
				cells.put(eye.below().offset(0, 0, side), Cell.SOLID);
				cells.put(eye.above().offset(0, 0, side), Cell.SOLID);
			}
		}
		cells.put(EYE.west(), Cell.SOLID);
		cells.put(EYE.west().below(), Cell.SOLID);
		return cells;
	}

	private static int check(boolean ok, String what) {
		if (!ok) throw new AssertionError("AirSwimOn: " + what);
		return 1;
	}
}
