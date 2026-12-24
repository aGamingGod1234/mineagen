package dev.agaminggod.mineagen.server.runtime.controller;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/**
 * The quickest way past water for a body with a pick and blocks, over the ground it has seen: water costs a block and a
 * second to fill, or a swim, and the only thing it can't do is take the breath. Ground never seen is taken for rock, dearer
 * beside water. It stops on a count of cells, so the same ground gives the same way on every machine.
 */
final class WaterPlan {
	/** {@code WATER} stands still (a source); {@code FLOW} runs, and is gone once its source is filled; {@code SHUT} is never mined. */
	enum Kind { UNKNOWN, OPEN, FLOW, WATER, ROCK, SHUT, LAVA }

	enum Move { LEVEL, UP, DOWN, SWIM, RISE }

	interface Ground {
		Kind at(int x, int y, int z);
		/** Hundredths of a second to mine a {@link Kind#ROCK} cell. */
		int mine(int x, int y, int z);
		/** Gravel or sand: opened from below, all of it comes down. */
		default boolean falls(int x, int y, int z) { return false; }
		/** Water that took no block when it was tried. */
		default boolean loose(int x, int y, int z) { return false; }
		/** The height from which a column of water never seen to its top is taken to have ended. */
		default int sea() { return Integer.MAX_VALUE; }
	}

	/** What is left of the order from a cell, in hundredths of a second, and whether the way may end there. */
	interface Goal {
		int rest(int x, int y, int z);
		boolean mayEnd(int x, int y, int z);
		/** Whether the way may stop here at the top of the water with the head out, to look round and be planned on from. */
		default boolean mayFloat(int x, int y, int z) { return false; }
	}

	/** {@code cut}: the cells that must be open, in the order to open them; {@code floor}: what the body stands on after, or null afloat. */
	record Step(Move move, BlockPos from, BlockPos to, List<BlockPos> cut, BlockPos floor, boolean unseen) { }

	static final int NEVER = 1_000_000;
	static final int MAX_CELLS = 5_000;
	static final int WALK = 25, JUMP = 45, STEP_DOWN = 35, PLACE = 80, SWIM = 60, RISE = 37, GUESS = 120, LOOK = 50;
	/** The breath is worth something too: with the head out where that is as quick. */
	static final int DIVE = 10;
	/** Water at the feet with nothing beside it to put a block against: waded through. Any higher it fills the cut, and is never opened. */
	static final int LOOSE_WATER = 400;
	/** A way that ends at the top of the water has the rest of the water still to go. */
	static final int FLOAT_END = 1_500;
	/** Mining with the head under water is this much slower than on dry ground, and as much again with no floor underfoot. */
	static final int WET_MINING = 5;
	/** Steps into ground never seen before the way ends and is planned again. */
	static final int UNSEEN_STEPS = 5;
	/** Hundredths of a second in a row with the head under water: full breath down to the air a crossing keeps back. */
	static final int BREATH = (300 - WaterCrossing.LEAST_AIR) * 5;
	/** Water that runs carries the body along: never into it beside a fall longer than this. */
	static final int SAFE_FALL = 3;
	/** An end this near water is likely to meet it again at once. */
	static final int WET_END = 600;

	private static final class Node {
		final int x, y, z;
		final boolean afloat;
		int cost, under, unseen, placed;
		Node parent;
		Step step;
		boolean closed;

		Node(int x, int y, int z, boolean afloat) {
			this.x = x;
			this.y = y;
			this.z = z;
			this.afloat = afloat;
		}
	}

	private record Entry(int total, int order, int cost, Node node) { }

	private final Ground ground;
	private final Goal goal;
	private final int blocks;
	private final java.util.function.Predicate<BlockPos> refused;
	private final Long2IntOpenHashMap index = new Long2IntOpenHashMap();
	private final List<Node> nodes = new ArrayList<>();
	private final PriorityQueue<Entry> open = new PriorityQueue<>((a, b) -> a.total() != b.total() ? Integer.compare(a.total(), b.total()) : Integer.compare(a.order(), b.order()));
	private int pushed, looked;
	private Node bestEnd;
	private int bestTotal = Integer.MAX_VALUE;
	private boolean finished;
	// Set by open(): blocks the last priced cell needs.
	private int needs;

	/** {@code afloat}: the body starts in water. {@code under}: how much of {@link #BREATH} is gone already. {@code refused}: cells an earlier way could not get into. */
	WaterPlan(Ground ground, Goal goal, BlockPos start, boolean afloat, int under, int blocks, java.util.function.Predicate<BlockPos> refused) {
		this.ground = ground;
		this.goal = goal;
		this.blocks = blocks;
		this.refused = refused;
		index.defaultReturnValue(-1);
		Node first = new Node(start.getX(), start.getY(), start.getZ(), afloat);
		first.under = under;
		nodes.add(first);
		index.put(key(first.x, first.y, first.z, afloat, under, 0), 0);
		push(first);
	}

	/** Looks at up to {@code cells} more places; true once the search is over. */
	boolean advance(int cells) {
		for (int done = 0; !finished && done < cells; ) {
			Entry entry = open.poll();
			if (entry == null || looked >= MAX_CELLS || entry.total() >= bestTotal) {
				finished = true;
				break;
			}
			Node at = entry.node();
			if (at.closed || entry.cost() != at.cost) continue;
			at.closed = true;
			looked++;
			done++;
			end(at);
			if (at.unseen < UNSEEN_STEPS) expand(at);
		}
		return finished;
	}

	/** The steps to the best end found, or null when there is none. */
	List<Step> steps() {
		if (bestEnd == null) return null;
		List<Step> out = new ArrayList<>();
		for (Node at = bestEnd; at.step != null; at = at.parent) out.add(at.step);
		Collections.reverse(out);
		return out;
	}

	int looked() {
		return looked;
	}

	private void end(Node at) {
		if (at.parent == null || at.under > 0) return;
		if (at.afloat ? !clear(at.x, at.y + 1, at.z) || !goal.mayFloat(at.x, at.y, at.z) : !goal.mayEnd(at.x, at.y, at.z)) return;
		int rest = goal.rest(at.x, at.y, at.z);
		int total = at.cost + rest;
		if (at.afloat) total += FLOAT_END;
		else if (rest > 0) {
			int near = nearestWater(at);
			if (near <= 1) return;
			if (near == 2) total += WET_END;
			else if (near == 3) total += WET_END / 3;
		}
		if (total >= bestTotal) return;
		bestTotal = total;
		bestEnd = at;
	}

	/** Blocks from the feet or the head to the nearest still water seen, or 4 when none is that near. */
	private int nearestWater(Node at) {
		int best = 4;
		for (int dx = -3; dx <= 3; dx++) for (int dz = -3; dz <= 3; dz++) for (int dy = -3; dy <= 4; dy++) {
			int away = Math.abs(dx) + Math.abs(dz) + (dy < 0 ? -dy : Math.max(0, dy - 1));
			if (away < best && ground.at(at.x + dx, at.y + dy, at.z + dz) == Kind.WATER) best = away;
		}
		return best;
	}

	private void expand(Node at) {
		int x = at.x, y = at.y, z = at.z;
		if (at.afloat) rise(at);
		else opensRoof(at);
		for (Direction side : Direction.Plane.HORIZONTAL) {
			int nx = x + side.getStepX(), nz = z + side.getStepZ();
			swim(at, nx, y, nz);
			if (dry(nx, y, nz) && dry(nx, y + 1, nz)) swim(at, nx, y - 1, nz);
			level(at, nx, nz);
			up(at, nx, nz);
			if (!at.afloat) down(at, nx, nz);
		}
	}

	private void level(Node at, int nx, int nz) {
		int y = at.y;
		List<BlockPos> cut = List.of(new BlockPos(nx, y + 1, nz), new BlockPos(nx, y, nz));
		dig(at, Move.LEVEL, new BlockPos(nx, y, nz), cut, new BlockPos(nx, y - 1, nz), WALK);
	}

	private void up(Node at, int nx, int nz) {
		int y = at.y;
		if (buries(at)) return;
		List<BlockPos> cut = List.of(new BlockPos(nx, y + 1, nz), new BlockPos(at.x, y + 2, at.z), new BlockPos(nx, y + 2, nz));
		dig(at, Move.UP, new BlockPos(nx, y + 1, nz), cut, new BlockPos(nx, y, nz), JUMP);
	}

	/** Whether opening the roof over the body lets loose blocks down on it. */
	private boolean buries(Node at) {
		Kind roof = ground.at(at.x, at.y + 2, at.z);
		return (roof == Kind.ROCK || roof == Kind.UNKNOWN) && (ground.falls(at.x, at.y + 3, at.z)
				|| ground.falls(at.x, at.y + 2, at.z) && ground.at(at.x, at.y + 3, at.z) == Kind.UNKNOWN);
	}

	private void down(Node at, int nx, int nz) {
		int y = at.y;
		List<BlockPos> cut = List.of(new BlockPos(nx, y + 1, nz), new BlockPos(nx, y, nz), new BlockPos(nx, y - 1, nz));
		dig(at, Move.DOWN, new BlockPos(nx, y - 1, nz), cut, new BlockPos(nx, y - 2, nz), STEP_DOWN);
	}

	private void dig(Node at, Move move, BlockPos to, List<BlockPos> cut, BlockPos floor, int price) {
		int put = 0;
		boolean unseen = false, headWet = headWet(at);
		int slower = slower(at);
		for (int i = 0; i < cut.size(); i++) {
			BlockPos cell = cut.get(i);
			int cost = open(cell, cut, i, to.getY(), at);
			if (cost >= NEVER) return;
			price += cost * slower;
			put += needs;
			unseen |= kind(cell) == Kind.UNKNOWN;
		}
		switch (kind(floor)) {
			case ROCK, SHUT -> { }
			// Beside the water the body swims in there is more of it, until ground shows.
			case UNKNOWN -> { if (at.afloat) return; price += LOOK; unseen = true; }
			case OPEN, FLOW, WATER -> {
				// The block goes against the ground the body stands on, or whatever holds it from beside or below.
				if ((move != Move.LEVEL || at.afloat) && hold(floor, cut, cut.size()) < 2) return;
				price += PLACE;
				put++;
			}
			default -> { return; }
		}
		if (headWet && at.under + price > BREATH) return;
		// The water over the head comes along into a cut beside or below it; a step up leaves it at the feet.
		go(at, move, to, false, cut, floor, price, headWet && move != Move.UP ? at.under + price : 0, unseen, put);
	}

	private boolean headWet(Node at) {
		return at.under > 0 || ground.at(at.x, at.y + 1, at.z) == Kind.WATER;
	}

	private int slower(Node at) {
		// Water running in over the head slows the pick as much; it is gone once its source is filled, so it takes no breath here.
		return (headWet(at) || ground.at(at.x, at.y + 1, at.z) == Kind.FLOW ? WET_MINING : 1) * (at.afloat ? WET_MINING : 1);
	}

	/** Into water without filling it: feet and head in water, or the head out. */
	private void swim(Node at, int nx, int y, int nz) {
		Kind feet = ground.at(nx, y, nz), head = ground.at(nx, y + 1, nz);
		if (feet != Kind.WATER || head != Kind.WATER && head != Kind.FLOW && !clear(nx, y + 1, nz)) return;
		if (hot(nx, y, nz) || hot(nx, y + 1, nz)) return;
		boolean wet = head == Kind.WATER || head == Kind.FLOW;
		go(at, Move.SWIM, new BlockPos(nx, y, nz), true, List.of(), null, SWIM + (wet ? DIVE : 0), wet ? at.under + SWIM : 0, false, 0);
	}

	private boolean dry(int x, int y, int z) {
		Kind kind = ground.at(x, y, z);
		return kind == Kind.OPEN || kind == Kind.FLOW;
	}

	/** Air over the water, or taken for it above the height water stands at. */
	private boolean clear(int x, int y, int z) {
		Kind kind = ground.at(x, y, z);
		return kind == Kind.OPEN || kind == Kind.UNKNOWN && y >= ground.sea();
	}

	/** Afloat: straight up, through what is over the head when that has to be mined. */
	private void rise(Node at) {
		BlockPos over = new BlockPos(at.x, at.y + 2, at.z);
		Kind kind = kind(over);
		// Never seen above water is taken for more of the same water.
		int price = switch (kind) {
			case WATER, FLOW, OPEN, UNKNOWN -> RISE;
			case ROCK -> RISE + (int) Math.min(NEVER, (long) slower(at) * ground.mine(over.getX(), over.getY(), over.getZ()));
			default -> NEVER;
		};
		if (price >= NEVER || hot(over.getX(), over.getY(), over.getZ())) return;
		// Above the surface there is nothing to float on.
		if (clear(at.x, at.y + 2, at.z) && clear(at.x, at.y + 1, at.z)) return;
		if (kind == Kind.ROCK && buries(at)) return;
		boolean under = kind == Kind.WATER || kind == Kind.FLOW || kind == Kind.UNKNOWN && over.getY() < ground.sea() || kind == Kind.ROCK;
		if (headWet(at) && at.under + price > BREATH) return;
		go(at, Move.RISE, new BlockPos(at.x, at.y + 1, at.z), true, List.of(over), null, price, under ? at.under + price : 0, kind == Kind.UNKNOWN, 0);
	}

	/** Lets the water over the roof in and swims up through it, as a player comes up under a lake. */
	private void opensRoof(Node at) {
		BlockPos roof = new BlockPos(at.x, at.y + 2, at.z), above = roof.above();
		Kind kind = kind(roof);
		// Open already and running: the water is on its way in.
		if (kind != Kind.WATER && (kind(above) != Kind.WATER || kind != Kind.ROCK && kind != Kind.FLOW)) return;
		if (hot(roof.getX(), roof.getY(), roof.getZ()) || hot(above.getX(), above.getY(), above.getZ())) return;
		if (buries(at)) return;
		long mine = kind == Kind.ROCK ? (long) slower(at) * ground.mine(roof.getX(), roof.getY(), roof.getZ()) : 0L;
		if (mine >= NEVER) return;
		int price = RISE + LOOK + (int) mine;
		go(at, Move.RISE, new BlockPos(at.x, at.y + 1, at.z), true, List.of(roof), null, price, headWet(at) ? at.under + price : RISE + LOOK, false, 0);
	}

	/** Hundredths of a second until {@code cell} is open and dry; {@link #NEVER} beside lava. Leaves the blocks it takes in {@link #needs}. */
	private int open(BlockPos cell, List<BlockPos> passage, int turn, int feet, Node at) {
		needs = 0;
		int x = cell.getX(), y = cell.getY(), z = cell.getZ();
		Kind kind = kind(cell);
		if (kind == Kind.LAVA || kind == Kind.SHUT || hot(x, y, z)) return NEVER;
		if (kind == Kind.OPEN || kind == Kind.FLOW) return 0;
		int price;
		if (kind == Kind.WATER) {
			if (hold(cell, passage, turn) == 0) return NEVER;
			price = 2 * PLACE;
			needs++;
		} else price = kind == Kind.ROCK ? ground.mine(x, y, z) : GUESS;
		if (price >= NEVER) return NEVER;
		for (Direction side : Direction.values()) {
			BlockPos beside = cell.relative(side);
			if (kind(beside) != Kind.WATER || passage.contains(beside) || beside.getX() == at.x && beside.getZ() == at.z && (beside.getY() == at.y || beside.getY() == at.y + 1)) continue;
			int hold = hold(beside, passage, turn + 1);
			// From above or beside the head it fills the cut faster than the body gets on: the floor of a lake stays shut.
			if (hold == 0 && beside.getY() > feet) return NEVER;
			price += hold == 0 ? LOOSE_WATER : kind == Kind.UNKNOWN ? GUESS : hold == 1 ? 2 * PLACE : PLACE;
			if (hold > 0) needs++;
		}
		return price;
	}

	/**
	 * What takes a block put into the cell: 2 when it was seen, 1 when it is guessed, 0 for nothing. The first {@code gone}
	 * cells of the passage are open by then. Beside water that lies on top of the passage there is more water, not a wall.
	 */
	private int hold(BlockPos cell, List<BlockPos> passage, int gone) {
		if (ground.loose(cell.getX(), cell.getY(), cell.getZ())) return 0;
		int best = 0;
		int here = passage.indexOf(cell);
		boolean onTop = here < 0 && passage.contains(cell.below());
		for (Direction side : Direction.values()) {
			BlockPos beside = cell.relative(side);
			int turn = passage.indexOf(beside);
			Kind kind = kind(beside);
			if (turn >= 0 && turn < gone && kind != Kind.WATER) continue;
			if (kind == Kind.ROCK || kind == Kind.SHUT) return 2;
			// Two cells of water in the way: the one with a wall is filled first and holds the other.
			if (kind == Kind.UNKNOWN && !onTop || here >= 0 && turn >= 0 && kind == Kind.WATER && walled(beside, passage)) best = 1;
		}
		return best;
	}

	private boolean walled(BlockPos cell, List<BlockPos> passage) {
		for (Direction side : Direction.values()) {
			BlockPos beside = cell.relative(side);
			if (!passage.contains(beside) && (kind(beside) == Kind.ROCK || kind(beside) == Kind.SHUT)) return true;
		}
		return false;
	}

	private boolean hot(int x, int y, int z) {
		for (Direction side : Direction.values())
			if (ground.at(x + side.getStepX(), y + side.getStepY(), z + side.getStepZ()) == Kind.LAVA) return true;
		return false;
	}

	/** Whether water in the body's place there could wash it over an edge; an edge whose foot was not seen counts as deep. */
	private boolean carriedOver(BlockPos at, boolean afloat) {
		int x = at.getX(), y = at.getY(), z = at.getZ();
		if (!afloat && ground.at(x, y, z) != Kind.FLOW && ground.at(x, y + 1, z) != Kind.FLOW) return false;
		for (Direction side : Direction.Plane.HORIZONTAL) {
			int nx = x + side.getStepX(), nz = z + side.getStepZ(), fall = 0;
			if (!dry(nx, y, nz)) continue;
			while (fall <= SAFE_FALL && dry(nx, y - 1 - fall, nz)) fall++;
			if (fall > SAFE_FALL || fall > 0 && ground.at(nx, y - 1 - fall, nz) == Kind.UNKNOWN || ground.at(nx, y - 1 - fall, nz) == Kind.LAVA) return true;
		}
		return false;
	}

	private Kind kind(BlockPos at) {
		return ground.at(at.getX(), at.getY(), at.getZ());
	}

	private void go(Node from, Move move, BlockPos to, boolean afloat, List<BlockPos> cut, BlockPos floor, int price, int under, boolean unseen, int put) {
		int placed = from.placed + put, cost = from.cost + price;
		if (under > BREATH || placed > blocks || carriedOver(to, afloat)) return;
		long key = key(to.getX(), to.getY(), to.getZ(), afloat, under, placed);
		int known = index.get(key);
		Node node;
		if (known >= 0) {
			node = nodes.get(known);
			if (node.closed || node.cost <= cost) return;
		} else {
			if (refused.test(to)) return;
			node = new Node(to.getX(), to.getY(), to.getZ(), afloat);
			index.put(key, nodes.size());
			nodes.add(node);
		}
		node.cost = cost;
		node.under = under;
		// Up through water the breath is the limit, not what was seen.
		node.unseen = unseen && move != Move.RISE ? from.unseen + 1 : from.unseen;
		node.placed = placed;
		node.parent = from;
		node.step = new Step(move, new BlockPos(from.x, from.y, from.z), to, cut, floor, unseen);
		push(node);
	}

	/** What is left counts half here: ground already open goes much quicker than the order's own digging. */
	private void push(Node node) {
		open.add(new Entry(node.cost + goal.rest(node.x, node.y, node.z) / 2, pushed++, node.cost, node));
	}

	/** A dearer way that saved half the breath or half the blocks is kept beside the cheapest one. */
	private long key(int x, int y, int z, boolean afloat, int under, int placed) {
		return BlockPos.asLong(x, y, z) * 8L + (afloat ? 1L : 0L) + (2 * under > BREATH ? 2L : 0L) + (2 * placed > blocks ? 4L : 0L);
	}
}
