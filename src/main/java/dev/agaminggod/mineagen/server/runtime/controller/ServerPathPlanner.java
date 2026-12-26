package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.LocalPathfinder;
import dev.agaminggod.mineagen.client.navigation.PathOutcome;
import dev.agaminggod.mineagen.client.navigation.PathPlan;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;

import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;

public final class ServerPathPlanner {
	public static final int MAX_EXPANDED_NODES_PER_TICK = LocalPathfinder.MAX_EXPANDED_NODES;
	public static final long MAX_PLANNING_TIME_NANOS_PER_TICK = LocalPathfinder.MAX_PLANNING_TIME_NANOS;

	private static final ThreadLocal<TickBudget> CURRENT_BUDGET = new ThreadLocal<>();
	private final LocalPathfinder pathfinder;

	public ServerPathPlanner() {
		this(new LocalPathfinder());
	}

	ServerPathPlanner(LocalPathfinder pathfinder) {
		this.pathfinder = Objects.requireNonNull(pathfinder, "pathfinder must not be null");
	}

	public PathPlan findPath(
			WalkabilityView view,
			GridPosition start,
			GridPosition destination
	) {
		return planPath(view, start, destination).plan();
	}

	public PlanningResult planPath(
			WalkabilityView view,
			GridPosition start,
			GridPosition destination
	) {
		return planPath(view, start, destination, CURRENT_BUDGET.get());
	}

	/** Plans against an explicitly shared budget, useful for nested controller tests. */
	public PlanningResult planPath(
			WalkabilityView view,
			GridPosition start,
			GridPosition destination,
			TickBudget budget
	) {
		if (budget == null) {
			return new PlanningResult(pathfinder.findPath(view, start, destination), false);
		}
		return budget.plan(pathfinder, view, start, destination);
	}

	public static TickScope beginServerTick() {
		return beginServerTick(
				MAX_EXPANDED_NODES_PER_TICK,
				MAX_PLANNING_TIME_NANOS_PER_TICK,
				System::nanoTime
		);
	}

	public static TickScope beginServerTick(
			int maximumExpandedNodes,
			long timeBudgetNanos,
			LongSupplier monotonicClock
	) {
		TickBudget budget = new TickBudget(maximumExpandedNodes, timeBudgetNanos, monotonicClock);
		TickBudget previous = CURRENT_BUDGET.get();
		CURRENT_BUDGET.set(budget);
		return new TickScope(budget, previous);
	}

	public static TickBudget currentBudget() {
		return CURRENT_BUDGET.get();
	}

	public LocalPathfinder.Search beginSearch(GridPosition start, Set<GridPosition> goals,
			GridPosition destination, int radius, Set<GridPosition> previousFrontiers) {
		return pathfinder.beginSearch(start, goals, destination, radius, previousFrontiers);
	}

	/** As above; the start's submerged run is bounded by the swimmer's remaining breath in cells. */
	public LocalPathfinder.Search beginSearch(GridPosition start, Set<GridPosition> goals,
			GridPosition destination, int radius, Set<GridPosition> previousFrontiers, int startBreathNodes) {
		return pathfinder.beginSearch(start, goals, destination, radius, previousFrontiers, startBreathNodes);
	}

	public PlanningResult resume(LocalPathfinder.Search search, WalkabilityView view) {
		return resume(search, view, () -> false);
	}

	/** As above, also pausing once the caller's own share of this tick ({@code sliceOver}) is spent. */
	public PlanningResult resume(LocalPathfinder.Search search, WalkabilityView view, java.util.function.BooleanSupplier sliceOver) {
		LocalPathfinder.SearchBudget budget = searchBudget();
		PathPlan result = search.advance(view, budget, sliceOver);
		return new PlanningResult(result, !search.finished());
	}

	/** What is left of this server tick's search budget, which every bot takes from; outside a server tick, a fresh one. */
	static LocalPathfinder.SearchBudget searchBudget() {
		TickBudget tick = CURRENT_BUDGET.get();
		return tick == null
				? new LocalPathfinder.SearchBudget(MAX_EXPANDED_NODES_PER_TICK, MAX_PLANNING_TIME_NANOS_PER_TICK, System::nanoTime)
				: tick.searchBudget;
	}

	/** Whether every bot's planning together has used up this server tick; never outside one. */
	static boolean tickSpent() {
		TickBudget tick = CURRENT_BUDGET.get();
		return tick != null && tick.spent();
	}

	public record PlanningResult(PathPlan plan, boolean deferred) {
		public PlanningResult {
			Objects.requireNonNull(plan, "plan must not be null");
		}

		public static PlanningResult deferred(PathPlan plan) {
			return new PlanningResult(plan, true);
		}
	}

	/**
	 * Fight reachability checks together get this much of a server tick (2 ms), however many fights are checking: the
	 * checks read terrain through the player's eyes, which costs far more per cell than plain navigation.
	 */
	public static final long COMBAT_ALLOWANCE_NANOS = 2_000_000L;

	/** One mutable search budget shared by every path request in a server tick. */
	public static final class TickBudget {
		private final LocalPathfinder.SearchBudget searchBudget;
		private final LongSupplier monotonicClock;
		private long combatNanosLeft = COMBAT_ALLOWANCE_NANOS;

		public TickBudget(int maximumExpandedNodes, long timeBudgetNanos, LongSupplier monotonicClock) {
			this.searchBudget = new LocalPathfinder.SearchBudget(
					maximumExpandedNodes,
					timeBudgetNanos,
					monotonicClock
			);
			this.monotonicClock = monotonicClock;
		}

		public int expandedNodes() {
			return searchBudget.expandedNodes();
		}

		public boolean tryPrepare() { return searchBudget.tryPrepare(); }

		/** Whether this tick has no planning left: work that cannot be cut in half waits for the next tick. */
		public boolean spent() { return searchBudget.spent(); }

		public int preparationWork() { return searchBudget.preparationWork(); }

		public long combatNanosLeft() { return combatNanosLeft; }

		/**
		 * Starts one fight's share of the combat allowance: it lasts until the allowance is spent and charges the time
		 * it actually used when closed. Fights take it in the executor's action order, which rotates every tick, so
		 * no fight is permanently last.
		 */
		public CombatSlice combatSlice() {
			return new CombatSlice(this, monotonicClock.getAsLong());
		}

		private PlanningResult plan(
				LocalPathfinder pathfinder,
				WalkabilityView view,
				GridPosition start,
				GridPosition destination
		) {
			PathPlan plan = pathfinder.findPath(view, start, destination, searchBudget);
			if (plan.outcome() == PathOutcome.INVALID
					|| (plan.outcome() == PathOutcome.FOUND
					&& plan.expandedNodes() == 0)) {
				return new PlanningResult(plan, false);
			}
			return searchBudget.exhausted() ? PlanningResult.deferred(plan) : new PlanningResult(plan, false);
		}
	}

	/** One fight's use of the tick's combat allowance; {@link #over()} once the allowance is spent. */
	public static final class CombatSlice implements AutoCloseable {
		private final TickBudget budget;
		private final long startedAt;
		private boolean closed;

		private CombatSlice(TickBudget budget, long startedAt) {
			this.budget = budget;
			this.startedAt = startedAt;
		}

		public boolean over() {
			return budget.monotonicClock.getAsLong() - startedAt >= budget.combatNanosLeft;
		}

		@Override
		public void close() {
			if (closed) return;
			closed = true;
			budget.combatNanosLeft = Math.max(0L, budget.combatNanosLeft - (budget.monotonicClock.getAsLong() - startedAt));
		}
	}

	/** Installs a budget for nested navigation and restores the previous scope on close. */

	public static final class TickScope implements AutoCloseable {
		private final TickBudget budget;
		private final TickBudget previous;
		private boolean closed;

		private TickScope(TickBudget budget, TickBudget previous) {
			this.budget = budget;
			this.previous = previous;
		}

		public TickBudget budget() {
			return budget;
		}

		@Override
		public void close() {
			if (closed) return;
			closed = true;
			if (previous == null) CURRENT_BUDGET.remove();
			else CURRENT_BUDGET.set(previous);
		}
	}
}
