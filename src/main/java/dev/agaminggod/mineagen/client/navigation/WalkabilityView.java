package dev.agaminggod.mineagen.client.navigation;

import java.util.Objects;
import java.util.Set;

@FunctionalInterface
public interface WalkabilityView {
	Cell cellAt(GridPosition position);

	default Cell cellAt(int x, int y, int z) { return cellAt(new GridPosition(x, y, z)); }

	/** Navigation over acquired terrain may stop at a nearby sight boundary. Other searches keep their existing span. */
	default boolean allowsShortFrontiers() { return false; }

	/** Relative grounded movement speed. Exposure penalties must never enter ETAs or stall windows. */
	default double movementSpeedMultiplier(GridPosition position) { return 1.0D; }

	default double movementSpeedMultiplier(int x, int y, int z) { return movementSpeedMultiplier(new GridPosition(x, y, z)); }

	default boolean canJumpFrom(GridPosition position) { return true; }

	default boolean canJumpFrom(int x, int y, int z) { return canJumpFrom(new GridPosition(x, y, z)); }

	/** Whether a body can jump from {@code from} up onto {@code to}; views that know support heights check the real rise. */
	default boolean canJumpUp(GridPosition from, GridPosition to) { return canJumpFrom(from); }

	default boolean canJumpUp(int fromX, int fromY, int fromZ, int toX, int toY, int toZ) {
		return canJumpUp(new GridPosition(fromX, fromY, fromZ), new GridPosition(toX, toY, toZ));
	}

	/** Whether the full airborne body can cross a gap and settle on its landing. */
	default boolean canJumpGap(GridPosition from, GridPosition to) { return canJumpFrom(from); }

	default boolean canJumpGap(int fromX, int fromY, int fromZ, int toX, int toY, int toZ) {
		return canJumpGap(new GridPosition(fromX, fromY, fromZ), new GridPosition(toX, toY, toZ));
	}

	/** Fractional support surfaces can require a jump even when their grid feet cells have the same Y. */
	default boolean requiresJump(GridPosition from, GridPosition to) { return false; }

	default boolean requiresJump(int fromX, int fromY, int fromZ, int toX, int toY, int toZ) {
		return requiresJump(new GridPosition(fromX, fromY, fromZ), new GridPosition(toX, toY, toZ));
	}

	default boolean isGapClear(GridPosition position) { return isBodyClear(position) || cellAt(position) == Cell.WATER; }

	default boolean isGapClear(int x, int y, int z) { return isGapClear(new GridPosition(x, y, z)); }

	default int exposureCost(GridPosition position) { return 0; }

	default int exposureCost(int x, int y, int z) { return exposureCost(new GridPosition(x, y, z)); }

	/** Extra price of standing at a cell that is no hazard, such as treetop leaves a player walks only when the way round is long. */
	default int surfaceCost(GridPosition position) { return 0; }

	default int surfaceCost(int x, int y, int z) { return surfaceCost(new GridPosition(x, y, z)); }

	/** A cell whose block moves the body to another dimension the moment it touches it (an End portal or gateway). */
	default boolean teleportsOnContact(GridPosition position) { return false; }

	/**
	 * Portal cells the current move targets, entered as a player steps onto the portal: each is an arrival, and a step
	 * into one is a walk (the End portal pool has no floor; the body never reaches what lies under it).
	 */
	default Set<GridPosition> portalEntries() { return Set.of(); }

	/**
	 * Known lava level with the feet or head beside this cell, or over its head: lava spreads into the open cell next, so
	 * a body stepping there walks into the flow. Views without block states know no lava flow.
	 */
	default boolean lavaFlowsInto(GridPosition position) { return false; }

	/**
	 * Known lava that vanilla's spread puts into this open cell next (narrower than {@link #lavaFlowsInto}, which also
	 * counts lava that falls away or has no level left to spread): the cell a move must not enter. Defaults to it.
	 */
	default boolean lavaFillsNext(GridPosition position) { return lavaFlowsInto(position); }

	default boolean lavaFillsNext(int x, int y, int z) { return lavaFillsNext(new GridPosition(x, y, z)); }

	/**
	 * Whether routes over this view never enter a cell lava fills next (see {@link #lavaFillsNext}), going round it
	 * instead, unless the body already stands in such a flow and walks out through it. Off for views whose planners
	 * must keep every way out (fight, flee, hazard exits).
	 */
	default boolean refusesLavaFlowCells() { return false; }

	/**
	 * Extra cost of standing or walking in this cell because one step beside it (a slip, a hit's shove, a jump's
	 * drift) goes over an edge into a drop that kills or whose bottom is unseen. Views without block states know none.
	 */
	default int edgeDropCost(GridPosition position) { return 0; }

	default int edgeDropCost(int x, int y, int z) { return edgeDropCost(new GridPosition(x, y, z)); }

	/** A one-cell gap can be jumped, but landing failure over hazards or a deep drop is more costly. */
	default int gapExposureCost(GridPosition gap) {
		if (cellAt(gap) == Cell.HAZARD) return 40;
		for (int depth = 1; depth <= LocalPathfinder.MAX_DROP_BLOCKS + 1; depth++) {
			Cell below = cellAt(gap.below(depth));
			if (below == Cell.HAZARD) return 40;
			if (below == Cell.UNLOADED) return 40;
			if (below == Cell.SAFE_SUPPORT || below == Cell.WATER) return 0;
		}
		return 40;
	}

	default int gapExposureCost(int x, int y, int z) { return gapExposureCost(new GridPosition(x, y, z)); }

	default TraversalType traversalAt(GridPosition position) {
		if (isStandable(position) || portalEntries().contains(position)) return TraversalType.WALK;
		// A player swims at the surface (head in air) and fully submerged (head in water); breath bounds the latter.
		if (cellAt(position) == Cell.WATER
				&& (isBodyClear(position.above()) || cellAt(position.above()) == Cell.WATER)) return TraversalType.SWIM;
		if (cellAt(position) == Cell.CLIMBABLE && isBodyClear(position.above())) return TraversalType.CLIMB;
		return null;
	}

	default TraversalType traversalAt(int x, int y, int z) { return traversalAt(new GridPosition(x, y, z)); }

	/** Feet and head both in water: the eyes are under water and air drains while the body is here. */
	default boolean isSubmerged(GridPosition position) {
		return cellAt(position) == Cell.WATER && cellAt(position.above()) == Cell.WATER;
	}

	default boolean isSubmerged(int x, int y, int z) { return isSubmerged(new GridPosition(x, y, z)); }

	default boolean isBodyClear(GridPosition position) {
		Cell cell = cellAt(position);
		return cell == Cell.CLEAR || cell == Cell.CLIMBABLE;
	}

	default boolean isBodyClear(int x, int y, int z) { return isBodyClear(new GridPosition(x, y, z)); }

	default boolean isTraversable(GridPosition position) {
		return traversalAt(position) != null;
	}

	default boolean isTraversable(int x, int y, int z) { return traversalAt(x, y, z) != null; }

	default boolean isStandable(GridPosition feetPosition) {
		Objects.requireNonNull(feetPosition, "feetPosition must not be null");
		return isBodyClear(feetPosition)
				&& isBodyClear(feetPosition.above())
				&& cellAt(feetPosition.below()) == Cell.SAFE_SUPPORT;
	}

	enum Cell {
		UNLOADED,
		CLEAR,
		WATER,
		CLIMBABLE,
		SAFE_SUPPORT,
		BLOCKED,
		HAZARD
	}
}
