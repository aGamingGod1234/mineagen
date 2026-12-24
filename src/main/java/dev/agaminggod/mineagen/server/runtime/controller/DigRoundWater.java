package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.ArrayDeque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/**
 * A dig that meets a body of water walls off the cell that opened onto it and digs round it, as a player does: another
 * heading, a climb a few steps level first so it comes out from under the water, or a few steps back when every side is wet.
 */
final class DigRoundWater {
	/** Steps one dig goes back up its own cut to start round the water from there. */
	static final int MAX_BACKS = 6;
	/** Level steps a climb takes from under the water before it goes up again: twice as many each next time, up to four times. */
	static final int LEVEL_STEPS = 4;
	/** Times a dig turns for water without coming nearer its goal before it stops: such water has no end the dig can find. */
	static final int MAX_MEETS = 10;
	/** Game ticks a dig may go round water without coming nearer its goal, counted when it meets water again. */
	static final int NO_GAIN_TICKS = 1_200;
	static final long BACK_MS = 8_000L;

	/** One step dug: the feet it left and the heading it took. */
	record Step(BlockPos from, Direction heading) { }

	private final ArrayDeque<Step> trail = new ArrayDeque<>();
	private final Map<BlockPos, Set<Direction>> tried = new HashMap<>();
	private final Set<BlockPos> plugs = new HashSet<>();
	private final Set<BlockPos> lavaPlugs = new HashSet<>();
	private int meets;
	private int nearest;
	private long gainedAt;
	private int backs;
	private int level;
	private int levels;

	/** Off unless -Dmineagen.dig.roundWater=true. */
	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("dig.roundWater");
	}

	void stepped(BlockPos from, Direction heading) {
		trail.push(new Step(from.immutable(), heading));
		if (level > 0) level--;
	}

	/** The body went somewhere the steps do not lead back from. */
	void forget() {
		trail.clear();
		level = 0;
	}

	/** Goes on level and says for how many steps; only water makes the next run longer. */
	int levelOff(boolean water) {
		level = LEVEL_STEPS << (water ? Math.min(levels++, 2) : 0);
		return level;
	}

	/** Game ticks the order spent on something else, a fight or a new pickaxe: they do not count as digging without gain. */
	void waited(long ticks) {
		gainedAt += ticks;
	}

	/** The dig goes on from another place: its plugs and wet sides hold, its steps and limits begin again. */
	void elsewhere() {
		forget();
		meets = backs = levels = 0;
	}

	boolean level() {
		return level > 0;
	}

	void plugged(BlockPos at) {
		plugs.add(at.immutable());
	}

	void pluggedLava(BlockPos at) {
		plugged(at);
		lavaPlugs.add(at.immutable());
	}

	/** Whether that plug holds lava rather than water. */
	boolean holdsLava(BlockPos at) {
		return lavaPlugs.contains(at);
	}

	/** Whether the dig put that block there against water, so breaking it lets the water in again. */
	boolean holdsWater(BlockPos at) {
		return plugs.contains(at);
	}

	/**
	 * Counts one more meeting with water, {@code left} blocks short of the goal; false once there were too many, or the
	 * dig came no nearer for {@link #NO_GAIN_TICKS}: it is wearing out the pickaxe along water that has no end.
	 */
	boolean another(int left, long tick) {
		if (meets++ == 0 || left < nearest) {
			nearest = left;
			gainedAt = tick;
			meets = 1;
		}
		return meets <= MAX_MEETS && tick - gainedAt <= NO_GAIN_TICKS;
	}

	int meets() {
		return meets;
	}

	/** Steps to go along the water before turning to the target again: longer the more often it was met. */
	int detour(int steps) {
		return steps << Math.min(meets / 3, 2);
	}

	/** The headings already found wet from a cell, for the whole dig: coming back to it tries another. */
	Set<Direction> tried(BlockPos at) {
		return tried.computeIfAbsent(at.immutable(), cell -> EnumSet.noneOf(Direction.class));
	}

	/**
	 * The step to undo from feet at {@code y}, or null when there is none, the dig went back often enough, or the step
	 * dropped further than a jump gets back up.
	 */
	Step back(int y) {
		if (backs >= MAX_BACKS || trail.isEmpty() || trail.peek().from().getY() - y > 1) return null;
		backs++;
		return trail.pop();
	}

	/** The heading that led to where the last step left from, or null at the start of the dig. */
	Direction arrivedBy() {
		return trail.isEmpty() ? null : trail.peek().heading();
	}
}
