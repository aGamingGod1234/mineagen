package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/**
 * Stairs down that open over a cave: from what the eye has seen, the nearest place on this level where stairs have a floor
 * for several steps, and the level steps there. A player steps back into the rock and goes down beside the cave.
 */
final class DigOverCave {
	/** What the eye knows of a cell; HARM is a fluid or a block no step may touch. */
	enum Cell { OPEN, SOLID, UNKNOWN, HARM }

	/** Level steps to a place, one heading each, then the heading the stairs go down from there. */
	record Way(List<Direction> level, Direction down) { }

	/** {@code rock}: the way here is dug through rock the eye has seen. */
	private record Node(BlockPos at, Node from, Direction by, int steps, int cost, boolean rock) { }

	/** Steps down that must have a floor, as far as the eye knows, before a place is worth going to. */
	static final int RUN = 6;
	static final int MAX_LEVEL = 24;
	/** Places looked at in one search; it stops at the first that serves. */
	static final int MAX_LOOKED = 250;
	/** Cells one search asks the eye's memory for, and searches that find nothing one after another. */
	static final int MAX_CELLS = 3000;
	static final int MAX_EMPTY = 6;
	/** How far below an open floor the eye's memory is asked for lava or water. */
	static final int LOOK_DOWN = 24;
	/** Ways one dig takes without getting {@link #GAIN} blocks lower, and in all. */
	static final int MAX_IDLE = 4;
	static final int MAX_WAYS = 16;
	static final int GAIN = 3;
	/** Unseen cells this near to seen open space on their own level may be air out of sight, as under a ledge: no floor to count on. */
	static final int SHADOW = 3;

	private final ArrayDeque<Direction> level = new ArrayDeque<>();
	private Direction down;
	private BlockPos expected;
	/** Where the last look found nothing: from there it is not made again. */
	private BlockPos nothingAt;
	/** Looks that found nothing since the dig last got {@link #GAIN} blocks lower. */
	private int empty;
	private int emptyAt = Integer.MAX_VALUE;
	private int ways;
	private int idle;
	private int lowest = Integer.MAX_VALUE;
	private int rounds;
	private int steps;
	private int dug;
	private int laid;
	private long ms;
	private int dugBefore;
	private long before;

	/** Off unless -Dmineagen.dig.overCave=true. */
	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("dig.overCave");
	}

	boolean running() {
		return down != null;
	}

	/** Whether the dig may look for one more way from feet at {@code y}. */
	boolean mayLook(int y) {
		return ways < MAX_WAYS && (empty < MAX_EMPTY || y <= emptyAt - GAIN) && (idle < MAX_IDLE || y <= lowest - GAIN);
	}

	/** One more way from {@code feet}: round the cave, or down the pillar underfoot. */
	void tries(BlockPos feet) {
		ways++;
		if (feet.getY() <= lowest - GAIN) {
			lowest = feet.getY();
			idle = 0;
		}
		idle++;
	}

	void foundNothing(BlockPos feet) {
		nothingAt = feet.immutable();
		if (feet.getY() <= emptyAt - GAIN) {
			emptyAt = feet.getY();
			empty = 0;
		}
		empty++;
	}

	boolean foundNothingAt(BlockPos feet) {
		return feet.equals(nothingAt);
	}

	void take(Way way, BlockPos feet, int mined, long now) {
		tries(feet);
		rounds++;
		dugBefore = mined;
		before = now;
		level.clear();
		level.addAll(way.level());
		down = way.down();
		expected = feet.immutable();
	}

	/** What the way has cost up to now: blocks dug, blocks laid and time since the last count. */
	void count(int mined, long now) {
		dug += mined - dugBefore;
		ms += now - before;
		dugBefore = mined;
		before = now;
	}

	void laid() {
		if (down != null) laid++;
	}

	/** All the ways of this dig and what they cost; empty when it took none. */
	String cost() {
		return rounds == 0 ? "" : "ways round a cave: " + rounds + ", " + steps + " level steps, " + dug + " blocks dug, " + laid + " laid, " + Math.round(ms / 1000.0D) + " s";
	}

	/** The body went another way, or the step met something else to go round. */
	void drop() {
		level.clear();
		down = null;
		expected = null;
	}

	/** The next level step from {@code feet}; null at the end of the way, or when the body is not on it. */
	Direction next(BlockPos feet) {
		if (down == null) return null;
		// A step that is planned again, after a fight or a plug, leaves from the same cell.
		if (!feet.equals(expected)) {
			if (level.isEmpty() || !feet.equals(expected.relative(level.peek()))) {
				drop();
				return null;
			}
			expected = feet.immutable();
			level.pop();
			steps++;
		}
		return level.peek();
	}

	/** At the end of the way: the heading down, once. */
	Direction arrives() {
		Direction heading = down;
		drop();
		return heading;
	}

	/**
	 * The cheapest way from {@code feet}: cells to dig, floors to lay ({@code lays}) and unseen floors cost more than open
	 * ground. {@code drop} is the blocks one step goes down, {@code levels} how far the goal is below; {@code tried} are
	 * the headings already blocked here. {@code back} is where the body's own stairs came from: under them only when
	 * nothing else serves. Null when nothing within reach is known to serve.
	 */
	static Way find(BlockPos feet, int drop, int levels, Set<Direction> tried, Direction back, boolean lays, Function<BlockPos, Cell> known) {
		Map<BlockPos, Cell> seen = new HashMap<>();
		Function<BlockPos, Cell> cell = at -> {
			Cell kind = seen.get(at);
			if (kind == null) seen.put(at, kind = known.apply(at));
			return kind;
		};
		int run = Math.max(1, Math.min(RUN, (levels + drop - 1) / drop));
		PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingInt(Node::cost));
		Map<BlockPos, Integer> best = new HashMap<>();
		open.add(new Node(feet.immutable(), null, null, 0, 0, false));
		best.put(feet.immutable(), 0);
		for (int looked = 0; looked < MAX_LOOKED && seen.size() < MAX_CELLS && !open.isEmpty(); looked++) {
			Node node = open.poll();
			if (node.cost() > best.get(node.at())) {
				looked--;
				continue;
			}
			for (Direction way : headings(node.by())) {
				if (node.from() == null && (way == back || tried.contains(way)) || !hasFloor(node.at(), way, drop, run, cell)
						|| !node.rock() && !meetsRock(node.at(), way, drop, run, cell)) continue;
				List<Direction> level = new ArrayList<>();
				for (Node step = node; step.from() != null; step = step.from()) level.add(step.by());
				Collections.reverse(level);
				return new Way(List.copyOf(level), way);
			}
			if (node.steps() == MAX_LEVEL) continue;
			for (Direction way : Direction.Plane.HORIZONTAL) {
				if (node.from() == null && way == back) continue;
				BlockPos to = node.at().relative(way);
				int cost = levelCost(to, lays, cell);
				if (cost < 0) continue;
				cost += node.cost();
				Integer known0 = best.get(to);
				if (known0 != null && known0 <= cost) continue;
				best.put(to, cost);
				open.add(new Node(to, node, way, node.steps() + 1, cost, node.rock() || cell.apply(to) == Cell.SOLID || cell.apply(to.above()) == Cell.SOLID));
			}
		}
		boolean underOwnStairs = back != null && !tried.contains(back) && hasFloor(feet, back, drop, run, cell) && meetsRock(feet, back, drop, run, cell);
		return underOwnStairs ? new Way(List.of(), back) : null;
	}

	/** Straight on first, so a way does not zigzag for nothing; never back under the step that led here. */
	private static List<Direction> headings(Direction by) {
		List<Direction> all = new ArrayList<>(Arrays.asList(Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST));
		if (by != null) {
			all.remove(by);
			all.remove(by.getOpposite());
			all.addFirst(by);
		}
		return all;
	}

	private static int levelCost(BlockPos to, boolean lays, Function<BlockPos, Cell> cell) {
		int cost = 2;
		for (BlockPos at : List.of(to, to.above())) {
			if (harm(at, cell)) return -1;
			if (cell.apply(at) != Cell.OPEN) cost += 2;
		}
		return switch (floor(to.below(), cell)) {
			case SOLID -> cost;
			case UNKNOWN -> cost + 1;
			case OPEN -> lays && !harmUnder(to.below(), cell) ? cost + 4 : -1;
			case HARM -> -1;
		};
	}

	/** Whether a fluid is the first thing known under a floor to lay or under the cells beside it, where a knock would throw the body. */
	private static boolean harmUnder(BlockPos floor, Function<BlockPos, Cell> cell) {
		for (int dx = -1; dx <= 1; dx++) for (int dz = -1; dz <= 1; dz++) for (int depth = 0; depth < LOOK_DOWN; depth++) {
			Cell kind = cell.apply(floor.offset(dx, -depth, dz));
			if (kind == Cell.HARM) return true;
			if (kind != Cell.OPEN) break;
		}
		return false;
	}

	/** A floor as far as the eye knows: rock out of sight counts, but not where the next cell seen that way is open. */
	private static Cell floor(BlockPos at, Function<BlockPos, Cell> cell) {
		Cell kind = cell.apply(at);
		if (kind != Cell.UNKNOWN) return kind;
		for (Direction side : Direction.Plane.HORIZONTAL) for (int far = 1; far <= SHADOW; far++) {
			Cell beside = cell.apply(at.relative(side, far));
			if (beside == Cell.OPEN) return Cell.OPEN;
			if (beside != Cell.UNKNOWN) break;
		}
		return kind;
	}

	/**
	 * Whether the body stands on a pillar it can dig down: solid under the block underfoot, or out of sight there with
	 * ground seen on two sides at most {@code fall} blocks down and nothing harmful on any, so even a pillar that ends
	 * lets the body down gently.
	 */
	static boolean pillar(BlockPos feet, int fall, Function<BlockPos, Cell> known) {
		if (known.apply(feet.below()) != Cell.SOLID) return false;
		Cell under = known.apply(feet.below(2));
		if (under != Cell.UNKNOWN) return under == Cell.SOLID;
		int grounds = 0;
		for (Direction side : Direction.Plane.HORIZONTAL) for (int down = 1; down <= fall + 1; down++) {
			Cell kind = known.apply(feet.relative(side).below(down));
			if (kind == Cell.HARM) return false;
			if (kind == Cell.SOLID) grounds++;
			if (kind != Cell.OPEN) break;
		}
		return grounds >= 2;
	}

	/** The heading stairs can go down from {@code feet} itself, or null; not one of {@code tried}. */
	static Direction downFrom(BlockPos feet, int drop, int levels, Set<Direction> tried, Function<BlockPos, Cell> known) {
		int run = Math.max(1, Math.min(RUN, (levels + drop - 1) / drop));
		for (Direction way : Direction.Plane.HORIZONTAL) if (!tried.contains(way) && hasFloor(feet, way, drop, run, known)) return way;
		return null;
	}

	/** Whether stairs from {@code from} have a floor for {@code run} steps, and open nothing that harms. */
	private static boolean hasFloor(BlockPos from, Direction way, int drop, int run, Function<BlockPos, Cell> cell) {
		BlockPos feet = from;
		for (int step = 0; step < run; step++) {
			BlockPos ahead = feet.relative(way);
			for (int y = 1; y >= -drop; y--) if (harm(ahead.above(y), cell)) return false;
			feet = ahead.below(drop);
			Cell floor = floor(feet.below(), cell);
			if (floor == Cell.OPEN || floor == Cell.HARM) return false;
		}
		return true;
	}

	/** Whether those stairs meet rock the eye has seen: with none, what is unseen there may be open air past the end of sight. */
	private static boolean meetsRock(BlockPos from, Direction way, int drop, int run, Function<BlockPos, Cell> cell) {
		BlockPos feet = from;
		for (int step = 0; step < run; step++) {
			BlockPos ahead = feet.relative(way);
			for (int y = 1; y >= -drop - 1; y--) if (cell.apply(ahead.above(y)) == Cell.SOLID) return true;
			feet = ahead.below(drop);
		}
		return false;
	}

	private static boolean harm(BlockPos at, Function<BlockPos, Cell> cell) {
		if (cell.apply(at) == Cell.HARM) return true;
		for (Direction side : Direction.values()) if (cell.apply(at.relative(side)) == Cell.HARM) return true;
		return false;
	}
}
