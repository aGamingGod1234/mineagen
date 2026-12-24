package dev.agaminggod.mineagen.client.navigation;

import java.util.Objects;
import java.util.Set;

@FunctionalInterface
public interface WalkabilityView {
	Cell cellAt(GridPosition position);

	default Cell cellAt(int x, int y, int z) { return cellAt(new GridPosition(x, y, z)); }

	/** Whether navigation over acquired terrain may stop at a nearby sight boundary. */
	default boolean allowsShortFrontiers() { return false; }

	/** Relative grounded speed; exposure penalties must never enter ETAs or stall windows. */
	default double movementSpeedMultiplier(GridPosition position) { return 1.0D; }

	default double movementSpeedMultiplier(int x, int y, int z) { return movementSpeedMultiplier(new GridPosition(x, y, z)); }

	default boolean canJumpFrom(GridPosition position) { return true; }

	default boolean canJumpFrom(int x, int y, int z) { return canJumpFrom(new GridPosition(x, y, z)); }

	/** Views that know support heights check the real rise. */
	default boolean canJumpUp(GridPosition from, GridPosition to) { return canJumpFrom(from); }

	default boolean canJumpUp(int fromX, int fromY, int fromZ, int toX, int toY, int toZ) {
		return canJumpUp(new GridPosition(fromX, fromY, fromZ), new GridPosition(toX, toY, toZ));
	}

	/** Whether the whole airborne body can cross a gap and settle on its landing. */
	default boolean canJumpGap(GridPosition from, GridPosition to) { return canJumpFrom(from); }

	default boolean canJumpGap(int fromX, int fromY, int fromZ, int toX, int toY, int toZ) {
		return canJumpGap(new GridPosition(fromX, fromY, fromZ), new GridPosition(toX, toY, toZ));
	}

	/** Fractional support surfaces can need a jump even when the feet cells share a Y. */
	default boolean requiresJump(GridPosition from, GridPosition to) { return false; }

	default boolean requiresJump(int fromX, int fromY, int fromZ, int toX, int toY, int toZ) {
		return requiresJump(new GridPosition(fromX, fromY, fromZ), new GridPosition(toX, toY, toZ));
	}

	default boolean isGapClear(GridPosition position) { return isBodyClear(position) || cellAt(position) == Cell.WATER; }

	default boolean isGapClear(int x, int y, int z) { return isGapClear(new GridPosition(x, y, z)); }

	default int exposureCost(GridPosition position) { return 0; }

	default int exposureCost(int x, int y, int z) { return exposureCost(new GridPosition(x, y, z)); }

	/** Extra price of a non-hazard cell, such as treetop leaves a player walks only when the way round is long. */
	default int surfaceCost(GridPosition position) { return 0; }

	default int surfaceCost(int x, int y, int z) { return surfaceCost(new GridPosition(x, y, z)); }

	/** An End portal or gateway: touching it moves the body to another dimension. */
	default boolean teleportsOnContact(GridPosition position) { return false; }

	/** Portal cells the current move targets: each is an arrival, reached by a walk (the End portal pool has no floor). */
	default Set<GridPosition> portalEntries() { return Set.of(); }

	/** Known lava beside or over this open cell spreads into it next. Views without block states know none. */
	default boolean lavaFlowsInto(GridPosition position) { return false; }

	/** Narrower than {@link #lavaFlowsInto}: lava vanilla's spread puts here next, a cell a move must not enter. */
	default boolean lavaFillsNext(GridPosition position) { return lavaFlowsInto(position); }

	default boolean lavaFillsNext(int x, int y, int z) { return lavaFillsNext(new GridPosition(x, y, z)); }

	/**
	 * Routes never enter a cell lava fills next unless the body already stands in that flow. Off for planners that must
	 * keep every way out (fight, flee, hazard exits).
	 */
	default boolean refusesLavaFlowCells() { return false; }

	/** Cost of a cell one slip, shove or jump drift from an edge over a lethal or unseen drop. */
	default int edgeDropCost(GridPosition position) { return 0; }

	default int edgeDropCost(int x, int y, int z) { return edgeDropCost(new GridPosition(x, y, z)); }

	/** A one-cell gap can be jumped, but a failed landing over hazards or a deep drop costs more. */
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

	/** Deepest drop a route may take onto dry ground. */
	default int maxDropBlocks() { return LocalPathfinder.MAX_DROP_BLOCKS; }

	/** Whether the ground under this cell takes a fall that already hurts without hurting more or giving way. */
	default boolean firmLanding(int x, int y, int z) { return true; }

	default TraversalType traversalAt(GridPosition position) {
		if (isStandable(position) || portalEntries().contains(position)) return TraversalType.WALK;
		// A player swims at the surface or submerged; breath bounds only the latter.
		if (cellAt(position) == Cell.WATER
				&& (isBodyClear(position.above()) || cellAt(position.above()) == Cell.WATER)) return TraversalType.SWIM;
		if (cellAt(position) == Cell.CLIMBABLE && isBodyClear(position.above())) return TraversalType.CLIMB;
		return null;
	}

	default TraversalType traversalAt(int x, int y, int z) { return traversalAt(new GridPosition(x, y, z)); }

	/** Feet and head both in water: air drains while the body is here. */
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
