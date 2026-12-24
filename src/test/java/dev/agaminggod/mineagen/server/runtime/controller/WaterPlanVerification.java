package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.runtime.controller.WaterPlan.Kind;
import dev.agaminggod.mineagen.server.runtime.controller.WaterPlan.Move;
import dev.agaminggod.mineagen.server.runtime.controller.WaterPlan.Step;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;

/** The way past water over made-up ground: rock everywhere (0.6 s a block), with rooms, water and lava put into it. */
public final class WaterPlanVerification {
	private WaterPlanVerification() {
	}

	private static final int MINE = 60, TUNNEL = 240, STAIR = 350;
	private static int passed;

	private static void check(boolean ok, String what) {
		if (!ok) throw new AssertionError(what);
		passed++;
	}

	private static final class Rock implements WaterPlan.Ground {
		final Map<BlockPos, Kind> put = new HashMap<>();
		Kind rest = Kind.ROCK;
		int sea = Integer.MAX_VALUE;
		final Set<BlockPos> loose = new HashSet<>(), falls = new HashSet<>();

		Rock put(Kind kind, int x0, int y0, int z0, int x1, int y1, int z1) {
			for (int x = x0; x <= x1; x++) for (int y = y0; y <= y1; y++) for (int z = z0; z <= z1; z++) put.put(new BlockPos(x, y, z), kind);
			return this;
		}

		/** The body's own two cells at 0,40,0. */
		Rock body() {
			return put(Kind.OPEN, 0, 40, 0, 0, 41, 0);
		}

		@Override public Kind at(int x, int y, int z) { return put.getOrDefault(new BlockPos(x, y, z), rest); }
		@Override public int mine(int x, int y, int z) { return MINE; }
		@Override public boolean loose(int x, int y, int z) { return loose.contains(new BlockPos(x, y, z)); }
		@Override public boolean falls(int x, int y, int z) { return falls.contains(new BlockPos(x, y, z)); }
		@Override public int sea() { return sea; }
	}

	/** A tunnel at y40 along +x to {@code x}. */
	private static WaterPlan.Goal tunnelTo(int x) {
		return goal((ax, ay, az) -> (Math.max(0, x - ax) + Math.abs(az)) * TUNNEL + Math.abs(ay - 40) * STAIR, true);
	}

	private static WaterPlan.Goal upTo(int y) {
		return goal((ax, ay, az) -> Math.max(0, y - ay) * STAIR, false);
	}

	private interface Rest { int at(int x, int y, int z); }

	private static WaterPlan.Goal goal(Rest rest, boolean level) {
		return new WaterPlan.Goal() {
			@Override public int rest(int x, int y, int z) { return rest.at(x, y, z); }
			@Override public boolean mayEnd(int x, int y, int z) { return !level || y == 40; }
		};
	}

	private static List<Step> way(Rock ground, WaterPlan.Goal goal, boolean afloat, int blocks) {
		return way(ground, goal, afloat, blocks, Set.of());
	}

	private static List<Step> way(Rock ground, WaterPlan.Goal goal, boolean afloat, int blocks, Set<BlockPos> refused) {
		WaterPlan plan = new WaterPlan(ground, goal, new BlockPos(0, 40, 0), afloat, 0, blocks, refused::contains);
		int rounds = 0;
		while (!plan.advance(400)) check(++rounds <= WaterPlan.MAX_CELLS / 400 + 1, "the search ends");
		check(plan.looked() <= WaterPlan.MAX_CELLS, "never past its count of cells");
		return plan.steps();
	}

	private static BlockPos end(List<Step> steps) {
		return steps.getLast().to();
	}

	public static int verify() {
		passed = 0;
		pocket();
		lakeOverhead();
		lakeFloor();
		openWater();
		gravel();
		wetSpot();
		lava();
		breath();
		edge();
		return passed;
	}

	private static void pocket() {
		Rock pocket = new Rock().put(Kind.WATER, 2, 40, 0, 3, 41, 0).body();
		List<Step> through = way(pocket, tunnelTo(20), false, 64);
		check(through != null && end(through).getX() >= 5 && end(through).getY() == 40, "past a pocket of water to dry rock on its far side: " + through);
		check(way(pocket, tunnelTo(20), false, 64).equals(through), "the same ground gives the same way");
		for (int i = 1; i < through.size(); i++) check(through.get(i).from().equals(through.get(i - 1).to()), "each step begins where the one before ended");
		List<Step> bare = way(pocket, tunnelTo(20), false, 0);
		check(bare == null || bare.stream().allMatch(step -> step.cut().stream().noneMatch(cell -> pocket.at(cell.getX(), cell.getY(), cell.getZ()) == Kind.WATER)),
				"with no block in the bag no water is filled");
		check(bare == null || bare.stream().allMatch(step -> step.floor() == null || pocket.at(step.floor().getX(), step.floor().getY(), step.floor().getZ()) == Kind.ROCK),
				"nor a floor laid");
	}

	private static void lakeOverhead() {
		// Two blocks of rock over the head, then three of water, then air; the shore is at y46 from x4 on.
		Rock lake = new Rock().put(Kind.WATER, -8, 43, -8, 3, 45, 8).put(Kind.OPEN, -8, 46, -8, 12, 52, 8).body();
		List<Step> up = way(lake, upTo(46), false, 64);
		check(up != null && end(up).getY() >= 46, "up past a lake to its shore: " + up);
		check(lake.at(end(up).getX(), end(up).getY() - 1, end(up).getZ()) != Kind.WATER || up.getLast().floor() != null, "and ends on something to stand on");
	}

	/** No step opens a cell under water that has nothing beside it to hold a block, but to swim up through it. */
	private static void lakeFloor() {
		Rock lake = new Rock().put(Kind.WATER, -20, 43, -20, 20, 60, 20).body();
		for (boolean unseen : new boolean[] {false, true}) {
			// Seen only straight over the head, as from below: the water beside it is not taken for a wall.
			if (unseen) {
				lake = new Rock().put(Kind.UNKNOWN, -20, 43, -20, 20, 60, 20).put(Kind.WATER, -2, 43, -2, 2, 43, 2).body();
			}
			List<Step> way = way(lake, upTo(80), false, 64);
			if (way != null) for (Step step : way) if (step.move() != Move.RISE) for (BlockPos cell : step.cut())
				check(step.cut().contains(cell.above()) || lake.at(cell.getX(), cell.getY() + 1, cell.getZ()) != Kind.WATER, "the floor of a lake stays shut: " + unseen + " " + step);
		}
		Rock tried = new Rock().put(Kind.WATER, 2, 42, 0, 2, 42, 0).body();
		check(way(tried, tunnelTo(20), false, 64).stream().anyMatch(step -> step.to().equals(new BlockPos(2, 40, 0))), "a drip in the roof with rock round it is filled");
		tried.loose.add(new BlockPos(2, 42, 0));
		check(way(tried, tunnelTo(20), false, 64).stream().noneMatch(step -> step.to().equals(new BlockPos(2, 40, 0))), "but not opened again once it took no block");
	}

	private static void gravel() {
		Rock bed = new Rock().body();
		check(way(bed, upTo(46), false, 64).getFirst().move() == Move.UP, "straight up through rock");
		bed.falls.add(new BlockPos(0, 43, 0));
		check(way(bed, upTo(46), false, 64).getFirst().move() != Move.UP, "not with gravel on the roof over its head");
	}

	/** Out on a lake with no shore in sight. */
	private static void openWater() {
		Rock lake = new Rock().put(Kind.WATER, -8, 34, -8, 8, 45, 8).put(Kind.UNKNOWN, -8, 46, -8, 8, 60, 8);
		lake.rest = Kind.SHUT;
		check(way(lake, tunnelTo(60), true, 64) == null, "never ends in the water");
		WaterPlan.Goal floats = new WaterPlan.Goal() {
			@Override public int rest(int x, int y, int z) { return Math.max(0, 60 - x) * TUNNEL; }
			@Override public boolean mayEnd(int x, int y, int z) { return true; }
			@Override public boolean mayFloat(int x, int y, int z) { return true; }
		};
		lake.sea = 46;
		List<Step> out = way(lake, floats, true, 64);
		check(out != null && end(out).getY() == 45 && end(out).getX() > 0 && out.getLast().floor() == null, "comes up to look round, on its way: " + (out == null ? null : out.size() + " steps, last " + out.getLast()));
		Rock shore = new Rock().put(Kind.WATER, -20, 30, -20, 5, 45, 20).put(Kind.OPEN, -20, 46, -20, 20, 60, 20);
		List<Step> ashore = way(shore, floats, true, 64);
		check(ashore != null && ashore.getLast().floor() != null && end(ashore).getX() > 5, "straight to a shore in sight: " + ashore);
	}

	private static void wetSpot() {
		// The body stands with water on three sides and one block to its name.
		Rock spot = new Rock().put(Kind.WATER, 1, 40, -1, 2, 41, 1).put(Kind.WATER, 0, 40, 1, 0, 41, 1).put(Kind.WATER, 0, 40, -1, 0, 41, -1).body();
		List<Step> away = way(spot, tunnelTo(20), false, 1);
		check(away != null && away.stream().flatMap(step -> step.cut().stream()).filter(cell -> spot.at(cell.getX(), cell.getY(), cell.getZ()) == Kind.WATER).count() <= 1,
				"one block fills one cell; it wades or goes round instead: " + away);
		Set<BlockPos> refused = new HashSet<>();
		Rock pocket = new Rock().put(Kind.WATER, 2, 40, 0, 3, 41, 0).body();
		refused.add(new BlockPos(1, 40, 0));
		List<Step> other = way(pocket, tunnelTo(20), false, 64, refused);
		check(other != null && other.stream().noneMatch(step -> refused.contains(step.to())), "never again into a cell that could not be entered: " + other);
	}

	private static void lava() {
		Rock pool = new Rock().put(Kind.WATER, 1, 40, 0, 1, 41, 0).put(Kind.LAVA, 3, 40, -2, 3, 41, 2).body();
		List<Step> round = way(pool, tunnelTo(20), false, 64);
		if (round != null) for (Step step : round) for (BlockPos cell : step.cut())
			for (net.minecraft.core.Direction side : net.minecraft.core.Direction.values()) {
				BlockPos beside = cell.relative(side);
				check(pool.at(beside.getX(), beside.getY(), beside.getZ()) != Kind.LAVA, "opens no cell beside lava: " + step);
			}
		Rock shut = new Rock().put(Kind.LAVA, -2, 38, -2, 2, 44, 2).put(Kind.SHUT, -1, 39, -1, 1, 42, 1).body();
		check(way(shut, tunnelTo(20), false, 64) == null, "no way out of a cell with lava all round");
	}

	private static void edge() {
		// A stream along the only corridor, with a hole of the given depth beside its second cell.
		for (int depth : new int[] {2, 8}) {
			Rock stream = new Rock().put(Kind.FLOW, 1, 40, 0, 3, 40, 0).put(Kind.OPEN, 1, 41, 0, 3, 41, 0).put(Kind.OPEN, 4, 40, 0, 12, 41, 0)
					.put(Kind.OPEN, 2, 40 - depth, 1, 2, 41, 1).put(Kind.ROCK, 2, 39 - depth, 1, 2, 39 - depth, 1).body();
			List<Step> along = way(stream, tunnelTo(12), false, 0);
			boolean beside = along != null && along.stream().anyMatch(step -> step.to().equals(new BlockPos(2, 40, 0)));
			check(beside == (depth == 2), "wades beside a drop of 2, never of 8: " + depth + " " + along);
		}
	}

	private static void breath() {
		// Afloat at the bottom of a flooded shaft in rock no pick opens.
		int far = WaterPlan.BREATH / WaterPlan.RISE + 6;
		Rock deep = new Rock().put(Kind.WATER, 0, 40, 0, 0, 40 + far, 0).put(Kind.OPEN, 0, 41 + far, 0, 6, 44 + far, 0);
		deep.rest = Kind.SHUT;
		check(way(deep, upTo(41 + far), true, 0) == null, "no swim longer than the breath");
		Rock near = new Rock().put(Kind.WATER, 0, 40, 0, 0, 46, 0).put(Kind.OPEN, 0, 47, 0, 6, 52, 0);
		near.rest = Kind.SHUT;
		List<Step> up = way(near, upTo(47), true, 0);
		check(up != null && up.getFirst().move() == Move.RISE && end(up).getY() == 47, "up a short shaft and out onto its edge: " + up);
		WaterPlan late = new WaterPlan(near, upTo(47), new BlockPos(0, 40, 0), true, WaterPlan.BREATH - 2 * WaterPlan.RISE, 0, cell -> false);
		check(late.advance(WaterPlan.MAX_CELLS + 1) && late.steps() == null, "the same shaft with the breath nearly gone is no way");
		Rock lid = new Rock().put(Kind.WATER, 0, 40, 0, 0, 43, 0).put(Kind.ROCK, 0, 44, 0, 0, 44, 0).put(Kind.OPEN, 0, 45, 0, 6, 50, 0);
		lid.rest = Kind.SHUT;
		check(way(lid, upTo(45), true, 0) == null, "no mining afloat and under water for longer than the breath");
		check(ServerDigController.crossingLeft(50_000L, Long.MAX_VALUE, 1_000L) == 50_000L, "a dig of its own crosses within its own time");
		check(ServerDigController.crossingLeft(50_000L, 31_000L, 1_000L) == 30_000L && ServerDigController.crossingLeft(20_000L, 31_000L, 41_000L) < 0L, "a walk's crossing does not count on the walk's extra time");
		check(ServerDigController.givesUp(true, false, true, true) && !ServerDigController.givesUp(true, false, false, true), "short of time afloat it gets out, while it may");
		check(ServerDigController.givesUp(false, true, true, true) && !ServerDigController.givesUp(false, true, true, false), "short of time on the bank it swims no more, but walks on");
		check(!ServerDigController.givesUp(false, false, true, true), "in the air it lands first");
	}
}
