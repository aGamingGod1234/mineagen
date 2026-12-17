package dev.agaminggod.mineagen.client.navigation;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

public final class LocalPathfinder implements PathPlanner {
	public static final int MAX_EXPANDED_NODES = 8_192;
	public static final long MAX_PLANNING_TIME_NANOS = TimeUnit.MILLISECONDS.toNanos(40L);
	public static final int MAX_DROP_BLOCKS = 3;
	/**
	 * The deepest drop taken into water at least two blocks deep: entering water ends a fall with no damage, so a player
	 * steps off a ledge over a deep pool or river instead of looking for stairs down to it.
	 */
	public static final int MAX_WATER_DROP_BLOCKS = 12;
	public static final int MAX_RETAINED_NODES = 32_768;
	public static final int MAX_EXPANDED_NODES_PER_SLICE = 512;
	/**
	 * Consecutive submerged cells a route may cross on one full breath: vanilla 300 air less a 60-tick reserve is 12 s,
	 * at a conservative 2 blocks/s. Callers pass the live breath for the run that contains the start.
	 */
	public static final int FULL_BREATH_SUBMERGED_NODES = 24;
	/**
	 * Arrivals kept beyond one per reached cell (other breath levels, other route histories). They have their own
	 * budget so they can never use up {@link #MAX_RETAINED_NODES}; once it is spent each cell keeps one arrival.
	 */
	static final int MAX_EXTRA_ARRIVALS = 4_096;

	private static final int WALK_COST = 10;
	private static final int JUMP_UP_COST = 14;
	private static final int JUMP_GAP_COST = 18;
	private static final int DROP_BASE_COST = 11;
	private static final int DROP_PER_BLOCK_COST = 1;
	private static final int SURFACE_SWIM_COST = 16;
	/** Submerged swimming costs more so a dry or surface route of similar length wins. */
	private static final int SUBMERGED_SWIM_COST = 20;
	private static final int HEIGHT_HEURISTIC_COST = 1;
	private static final int[] CARDINAL_DX = {1, 0, -1, 0};
	private static final int[] CARDINAL_DZ = {0, 1, 0, -1};
	private static final TraversalType[] TRAVERSALS = TraversalType.values();
	private static final byte LABEL_CLOSED = 1;
	private static final byte LABEL_DISCARDED = 2;
	private static final byte CELL_HAS_CLOSED = 1;
	private static final byte CELL_CLOSED_CLEAN = 2;

	@Override
	public PathPlan findPath(
			WalkabilityView view,
			GridPosition start,
			GridPosition destination
	) {
		return findPath(
				view,
				start,
				destination,
				MAX_EXPANDED_NODES,
				MAX_PLANNING_TIME_NANOS,
				System::nanoTime
		);
	}

	public PathPlan findPath(
			WalkabilityView view,
			GridPosition start,
			GridPosition destination,
			int maximumExpandedNodes,
			long timeBudgetNanos,
			LongSupplier monotonicClock
	) {
		if (view == null || start == null || destination == null || monotonicClock == null
				|| maximumExpandedNodes <= 0 || timeBudgetNanos <= 0L) {
			return PathPlan.failed(PathOutcome.INVALID, 0);
		}
		return findPath(
				view,
				start,
				destination,
				new SearchBudget(maximumExpandedNodes, timeBudgetNanos, monotonicClock)
		);
	}

	/**
	 * Plans against a caller-owned budget. Reusing the budget across requests makes
	 * its expansion and deadline limits aggregate instead of multiplying per path.
	 */
	public PathPlan findPath(
			WalkabilityView view,
			GridPosition start,
			GridPosition destination,
			SearchBudget budget
	) {
		if (view == null || start == null || destination == null || budget == null) {
			return PathPlan.failed(PathOutcome.INVALID, 0);
		}
		if (!view.isTraversable(start.x(), start.y(), start.z())
				|| !view.isTraversable(destination.x(), destination.y(), destination.z())) {
			return PathPlan.failed(PathOutcome.INVALID, 0);
		}
		if (start.equals(destination)) return new PathPlan(List.of(new PathNode(start, TraversalType.START)), PathOutcome.FOUND, 0);
		return new Search(start, Set.of(destination), destination, 0, Set.of(), FULL_BREATH_SUBMERGED_NODES).advance(view, budget);
	}

	/** Retains one bounded search. The caller must discard it when its terrain snapshot changes. */
	public Search beginSearch(GridPosition start, Set<GridPosition> goals, GridPosition destination,
			int radius, Set<GridPosition> previousFrontiers) {
		return beginSearch(start, goals, destination, radius, previousFrontiers, FULL_BREATH_SUBMERGED_NODES);
	}

	/**
	 * As {@link #beginSearch(GridPosition, Set, GridPosition, int, Set)} where the start's submerged run may continue
	 * for at most {@code startBreathNodes} cells (the swimmer's remaining air); later runs get a full breath.
	 */
	public Search beginSearch(GridPosition start, Set<GridPosition> goals, GridPosition destination,
			int radius, Set<GridPosition> previousFrontiers, int startBreathNodes) {
		if (radius < 1 || radius > 64) throw new IllegalArgumentException("local search radius must be 1..64");
		return new Search(start, goals, destination, radius, previousFrontiers, startBreathNodes);
	}

	public static final class Search {
		private static final int INITIAL_LABELS = 64;
		private static final int INITIAL_CELLS = 64;
		private static final int INITIAL_TABLE = 128;

		private final GridPosition start;
		private final int startX, startY, startZ;
		private final int destX, destY, destZ;
		private final CoordSet goalSet;
		private final boolean singleGoal;
		private final int goal0X, goal0Y, goal0Z;
		private final int radius;
		private final CoordSet previousFrontierSet;
		private final boolean hasPreviousFrontiers;
		private final int startBreathNodes;

		// Structure-of-Arrays for all search labels (index 0 is start).
		private int[] lx = new int[INITIAL_LABELS];
		private int[] ly = new int[INITIAL_LABELS];
		private int[] lz = new int[INITIAL_LABELS];
		private long[] lg = new long[INITIAL_LABELS];
		private long[] lh = new long[INITIAL_LABELS];
		private int[] lParent = new int[INITIAL_LABELS];
		private int[] lNextInCell = new int[INITIAL_LABELS];
		private byte[] lBreath = new byte[INITIAL_LABELS];
		private byte[] lTraversal = new byte[INITIAL_LABELS];
		private byte[] lFlags = new byte[INITIAL_LABELS];
		private Deficit[] lRun;
		private Deficit[] lBarred;
		private int labelCount;

		// Distinct reached cells: open-addressed table mapping (x, y, z) -> cellIdx + 1.
		// cellRep stores the immutable first label allocated for each cell so coordinates stay valid if cellHead becomes -1.
		private int[] cellHead = new int[INITIAL_CELLS];
		private int[] cellRep = new int[INITIAL_CELLS];
		private byte[] cellFlags = new byte[INITIAL_CELLS];
		private int[] cellTable = new int[INITIAL_TABLE];
		private int cellCount;

		// Primitive binary min-heap of label indices.
		private int[] heap = new int[INITIAL_LABELS];
		private int heapSize;

		// Reusable per-expansion neighbor scratch buffers.
		private final int[] nbX = new int[10];
		private final int[] nbY = new int[10];
		private final int[] nbZ = new int[10];
		private final int[] nbCost = new int[10];
		private final byte[] nbTrav = new byte[10];

		private int retainedLabels;
		private int frontierLabel = -1;
		private long frontierHeuristic;
		private long frontierPathCost;
		private boolean finished;
		private boolean boundaryReached;
		private boolean unknownFrontier;
		private boolean allowStartFrontier;
		private boolean frontierHasKnownContinuation;

		private Search(GridPosition start, Set<GridPosition> goals, GridPosition destination,
				int radius, Set<GridPosition> previousFrontiers, int startBreathNodes) {
			this.start = Objects.requireNonNull(start);
			this.startX = start.x();
			this.startY = start.y();
			this.startZ = start.z();
			Objects.requireNonNull(destination);
			this.destX = destination.x();
			this.destY = destination.y();
			this.destZ = destination.z();
			this.startBreathNodes = Math.max(0, Math.min(FULL_BREATH_SUBMERGED_NODES, startBreathNodes));
			if (goals.isEmpty()) {
				this.goalSet = null;
				this.singleGoal = false;
				this.goal0X = this.goal0Y = this.goal0Z = 0;
			} else if (goals.size() == 1) {
				GridPosition only = goals.iterator().next();
				this.goalSet = null;
				this.singleGoal = true;
				this.goal0X = only.x();
				this.goal0Y = only.y();
				this.goal0Z = only.z();
			} else {
				this.goalSet = CoordSet.of(goals);
				this.singleGoal = false;
				this.goal0X = this.goal0Y = this.goal0Z = 0;
			}
			this.radius = radius;
			this.previousFrontierSet = previousFrontiers.isEmpty() ? null : CoordSet.of(previousFrontiers);
			this.hasPreviousFrontiers = this.previousFrontierSet != null;

			int startIdx = allocLabel(startX, startY, startZ, 0L, 0L, (byte) -1, -1, (byte) TraversalType.START.ordinal(), null, null);
			insertNewCell(startX, startY, startZ, startIdx);
			retainedLabels = 1;
			heapPush(startIdx);
		}

		public boolean finished() { return finished; }
		/** Distinct cells the search reached (its start included); bounded by {@link #MAX_RETAINED_NODES}. */
		public int retainedNodes() { return cellCount; }
		/** All retained arrivals: one per reached cell plus at most {@link #MAX_EXTRA_ARRIVALS} more. */
		int retainedLabels() { return retainedLabels; }
		/** True once a legal move led out of the search box: the explored area is cut off there, not closed. */
		public boolean boundaryReached() { return boundaryReached; }
		/** The returned partial route ends where acquired terrain stops. */
		public boolean endedAtUnknown() { return unknownFrontier; }

		/** Recheck a reached sight frontier without substituting a worse boundary when no continuation was acquired. */
		public void allowStartFrontier() { allowStartFrontier = true; }
		/** True when the search reached this cell (its start included). */
		public boolean explored(GridPosition position) {
			return findCell(position.x(), position.y(), position.z()) >= 0;
		}
		/** The largest per-axis distance from the start of any reached cell; read once when a search fails. */
		public int farthestExplored() {
			int farthest = 0;
			for (int i = 0; i < cellCount; i++) {
				int rep = cellRep[i];
				int dist = distanceFromStart(lx[rep], ly[rep], lz[rep]);
				if (dist > farthest) farthest = dist;
			}
			return farthest;
		}

		public PathPlan advance(WalkabilityView view, SearchBudget budget) {
			return advance(view, budget, () -> false);
		}

		/**
		 * As {@link #advance(WalkabilityView, SearchBudget)}, also pausing (unfinished, resumable) once
		 * {@code sliceOver} says this caller's own share of the tick is spent.
		 */
		public PathPlan advance(WalkabilityView view, SearchBudget budget, java.util.function.BooleanSupplier sliceOver) {
			if (finished) throw new IllegalStateException("search has already finished");
			int expandedAtStart = budget.expandedNodes();
			if (!view.isTraversable(startX, startY, startZ)) return finish(PathPlan.failed(PathOutcome.INVALID, 0));
			if (lBreath[0] < 0) lBreath[0] = (byte) (view.isSubmerged(startX, startY, startZ) ? startBreathNodes : FULL_BREATH_SUBMERGED_NODES);
			while (heapSize > 0) {
				if (budget.timeExceeded()) return PathPlan.failed(budget.exhaustionOutcome(), budget.expandedNodes() - expandedAtStart);
				if (sliceOver.getAsBoolean()) return PathPlan.failed(PathOutcome.TIME_LIMIT, budget.expandedNodes() - expandedAtStart);
				if (radius > 0 && budget.expandedNodes() - expandedAtStart >= MAX_EXPANDED_NODES_PER_SLICE) {
					return PathPlan.failed(PathOutcome.NODE_LIMIT, budget.expandedNodes() - expandedAtStart);
				}
				int currentIdx = heap[0];
				if ((lFlags[currentIdx] & (LABEL_DISCARDED | LABEL_CLOSED)) != 0) {
					heapPop();
					continue;
				}
				int cx = lx[currentIdx], cy = ly[currentIdx], cz = lz[currentIdx];
				if (isGoal(cx, cy, cz)) {
					return finish(reconstruct(currentIdx, budget.expandedNodes() - expandedAtStart));
				}
				if (!budget.tryExpand()) return PathPlan.failed(budget.exhaustionOutcome(), budget.expandedNodes() - expandedAtStart);
				heapPop();
				lFlags[currentIdx] |= LABEL_CLOSED;
				int currentCell = findCell(cx, cy, cz);
				byte cf = (byte) (cellFlags[currentCell] | CELL_HAS_CLOSED);
				int currentBreath = lBreath[currentIdx];
				Deficit currentBarred = lBarred == null ? null : lBarred[currentIdx];
				if (currentBreath >= FULL_BREATH_SUBMERGED_NODES && currentBarred == null) cf |= CELL_CLOSED_CLEAN;
				cellFlags[currentCell] = cf;

				long currentCost = lg[currentIdx];
				if (radius > 0 && isFrontier(view, currentIdx, cx, cy, cz)) {
					// The start's queue priority is zero; frontier comparisons need its actual destination cost.
					long candH = (cx == startX && cy == startY && cz == startZ)
							? heuristic(view, startX, startY, startZ, destX, destY, destZ, view.movementSpeedMultiplier(startX, startY, startZ))
							: lh[currentIdx];
					if (frontierLabel < 0 || candH < frontierHeuristic
							|| (candH == frontierHeuristic && currentCost < frontierPathCost)) {
						frontierLabel = currentIdx;
						frontierHeuristic = candH;
						frontierPathCost = currentCost;
						frontierHasKnownContinuation = false;
					}
				}
				int nbCount = collectNeighbors(view, cx, cy, cz);
				// Nether lava safety: a cell seen lava fills next is no route cell at all, unless already inside that flow.
				boolean filterLavaFlow = nbCount > 0 && view.refusesLavaFlowCells() && !view.lavaFillsNext(cx, cy, cz);
				double sourceSpeed = nbCount == 0 ? 1.0D : view.movementSpeedMultiplier(cx, cy, cz);
				double invSourceSpeed = 1.0D / sourceSpeed;
				Deficit currentRun = lRun == null ? null : lRun[currentIdx];
				for (int i = 0; i < nbCount; i++) {
					int nx = nbX[i], ny = nbY[i], nz = nbZ[i];
					if (filterLavaFlow && view.lavaFillsNext(nx, ny, nz)) continue;
					int knownCell = findCell(nx, ny, nz);
					// Do not reopen: a closed arrival with full breath and no air-short history covers every later one.
					// Inconsistent weights can lose a cheaper route, but cannot change validated edges or create a cycle.
					if (knownCell >= 0 && (cellFlags[knownCell] & CELL_CLOSED_CLEAN) != 0) continue;
					if (radius > 0 && distanceFromStart(nx, ny, nz) > radius) {
						boundaryReached = true;
						if (frontierLabel >= 0 && cx == lx[frontierLabel] && cy == ly[frontierLabel] && cz == lz[frontierLabel]
								&& (!view.isSubmerged(nx, ny, nz) || currentBreath > 0)) frontierHasKnownContinuation = true;
						continue;
					}
					double targetSpeed = view.movementSpeedMultiplier(nx, ny, nz);
					double timeMultiplier = (invSourceSpeed + 1.0D / targetSpeed) * 0.5D;
					int edgeCost = (int) Math.ceil(nbCost[i] * timeMultiplier)
							+ view.exposureCost(nx, ny, nz) + view.surfaceCost(nx, ny, nz) + view.edgeDropCost(nx, ny, nz);
					byte trav = nbTrav[i];
					if (trav == TraversalType.JUMP_GAP.ordinal()) {
						edgeCost += view.gapExposureCost(cx + (nx - cx) / 2, cy, cz + (nz - cz) / 2);
					}
					long candidateCost = saturatedAdd(currentCost, edgeCost);
					// Reaching air (or never leaving it) restores a full breath; each submerged cell spends one.
					boolean submerged = view.isSubmerged(nx, ny, nz);
					int neighborBreath = submerged ? currentBreath - 1 : FULL_BREATH_SUBMERGED_NODES;
					if (neighborBreath < 0) continue;
					Deficit run = currentRun;
					Deficit barred = currentBarred;
					if (submerged) {
						if (neighborBreath < FULL_BREATH_SUBMERGED_NODES - 1) run = new Deficit(nx, ny, nz, run);
					} else if (run != null) {
						barred = run;
						run = null;
					}
					int discarded = 0;
					if (knownCell >= 0) {
						// An arrival no cheaper and with no more air than a retained (or expanded) one adds only its route
						// history: worth keeping only if it may still enter a cell every retained arrival here is barred from.
						if (coveredIgnoringHistory(knownCell, candidateCost, neighborBreath)
								&& !freesCommonlyBarredCell(knownCell, currentIdx, nx, ny, nz)) continue;
						// PathPlan forbids repeated cells; every closed label on this chain shares its cell with a closed arrival.
						if ((cellFlags[knownCell] & CELL_HAS_CLOSED) != 0 && onChain(currentIdx, nx, ny, nz)) continue;
						discarded = unlinkDominatedOpenLabels(knownCell, candidateCost, neighborBreath, barred);
						if (discarded == 0 && retainedLabels - cellCount >= MAX_EXTRA_ARRIVALS) {
							// Extra arrivals are spent: keep one arrival per cell, as a position-keyed search does.
							if ((cellFlags[knownCell] & CELL_HAS_CLOSED) != 0
									|| candidateCost >= cheapestOpenCost(knownCell)) continue;
							discarded = discardAllLabelsInCell(knownCell);
						}
					} else if (cellCount >= MAX_RETAINED_NODES) {
						unknownFrontier = frontierLabel >= 0 && !frontierHasKnownContinuation
								&& bordersUnknown(view, lx[frontierLabel], ly[frontierLabel], lz[frontierLabel]);
						return finish(frontierPlan(PathOutcome.NODE_LIMIT, budget.expandedNodes() - expandedAtStart));
					}
					long h = heuristic(view, nx, ny, nz, destX, destY, destZ, targetSpeed);
					int newIdx = allocLabel(nx, ny, nz, candidateCost, h, (byte) neighborBreath, currentIdx, trav, run, barred);
					if (knownCell < 0) {
						insertNewCell(nx, ny, nz, newIdx);
					} else {
						lNextInCell[newIdx] = cellHead[knownCell];
						cellHead[knownCell] = newIdx;
					}
					retainedLabels += 1 - discarded;
					heapPush(newIdx);
				}
			}
			unknownFrontier = frontierLabel >= 0 && !frontierHasKnownContinuation
					&& bordersUnknown(view, lx[frontierLabel], ly[frontierLabel], lz[frontierLabel]);
			return finish(frontierPlan(PathOutcome.NO_PATH, budget.expandedNodes() - expandedAtStart));
		}

		private boolean isGoal(int x, int y, int z) {
			if (singleGoal) return x == goal0X && y == goal0Y && z == goal0Z;
			return goalSet != null && goalSet.contains(x, y, z);
		}

		private int allocLabel(int x, int y, int z, long g, long h, byte breath, int parent, byte traversal,
				Deficit run, Deficit barred) {
			int idx = labelCount;
			if (idx == lx.length) growLabels();
			lx[idx] = x;
			ly[idx] = y;
			lz[idx] = z;
			lg[idx] = g;
			lh[idx] = h;
			lParent[idx] = parent;
			lNextInCell[idx] = -1;
			lBreath[idx] = breath;
			lTraversal[idx] = traversal;
			lFlags[idx] = 0;
			if (run != null) {
				if (lRun == null) lRun = new Deficit[lx.length];
				lRun[idx] = run;
			} else if (lRun != null) {
				lRun[idx] = null;
			}
			if (barred != null) {
				if (lBarred == null) lBarred = new Deficit[lx.length];
				lBarred[idx] = barred;
			} else if (lBarred != null) {
				lBarred[idx] = null;
			}
			labelCount = idx + 1;
			return idx;
		}

		private void growLabels() {
			int next = lx.length + (lx.length >>> 1);
			lx = Arrays.copyOf(lx, next);
			ly = Arrays.copyOf(ly, next);
			lz = Arrays.copyOf(lz, next);
			lg = Arrays.copyOf(lg, next);
			lh = Arrays.copyOf(lh, next);
			lParent = Arrays.copyOf(lParent, next);
			lNextInCell = Arrays.copyOf(lNextInCell, next);
			lBreath = Arrays.copyOf(lBreath, next);
			lTraversal = Arrays.copyOf(lTraversal, next);
			lFlags = Arrays.copyOf(lFlags, next);
			if (lRun != null) lRun = Arrays.copyOf(lRun, next);
			if (lBarred != null) lBarred = Arrays.copyOf(lBarred, next);
		}

		private static int mixCoords(int x, int y, int z) {
			int h = x * 0x9E3779B9 ^ y * 0x85EBCA6B ^ z * 0xC2B2AE35;
			h ^= h >>> 16;
			return h;
		}

		private int findCell(int x, int y, int z) {
			int[] table = cellTable;
			int mask = table.length - 1;
			int slot = mixCoords(x, y, z) & mask;
			while (true) {
				int entry = table[slot];
				if (entry == 0) return -1;
				int cell = entry - 1;
				int rep = cellRep[cell];
				if (lx[rep] == x && ly[rep] == y && lz[rep] == z) return cell;
				slot = (slot + 1) & mask;
			}
		}

		private void insertNewCell(int x, int y, int z, int labelIdx) {
			int cell = cellCount;
			if (cell == cellHead.length) {
				int next = cellHead.length + (cellHead.length >>> 1);
				cellHead = Arrays.copyOf(cellHead, next);
				cellRep = Arrays.copyOf(cellRep, next);
				cellFlags = Arrays.copyOf(cellFlags, next);
			}
			if ((cell + 1) * 4 >= cellTable.length * 3) rehashCells();
			cellHead[cell] = labelIdx;
			cellRep[cell] = labelIdx;
			cellFlags[cell] = 0;
			int[] table = cellTable;
			int mask = table.length - 1;
			int slot = mixCoords(x, y, z) & mask;
			while (table[slot] != 0) slot = (slot + 1) & mask;
			table[slot] = cell + 1;
			cellCount = cell + 1;
		}

		private void rehashCells() {
			int[] nextTable = new int[cellTable.length << 1];
			int mask = nextTable.length - 1;
			for (int cell = 0; cell < cellCount; cell++) {
				int rep = cellRep[cell];
				int slot = mixCoords(lx[rep], ly[rep], lz[rep]) & mask;
				while (nextTable[slot] != 0) slot = (slot + 1) & mask;
				nextTable[slot] = cell + 1;
			}
			cellTable = nextTable;
		}

		private void heapPush(int labelIdx) {
			int size = heapSize;
			if (size == heap.length) heap = Arrays.copyOf(heap, heap.length << 1);
			int pos = size;
			while (pos > 0) {
				int parentPos = (pos - 1) >>> 1;
				int parentIdx = heap[parentPos];
				if (compareLabels(labelIdx, parentIdx) >= 0) break;
				heap[pos] = parentIdx;
				pos = parentPos;
			}
			heap[pos] = labelIdx;
			heapSize = size + 1;
		}

		private void heapPop() {
			int newSize = --heapSize;
			if (newSize == 0) return;
			int moved = heap[newSize];
			int pos = 0;
			int half = newSize >>> 1;
			while (pos < half) {
				int childPos = (pos << 1) + 1;
				int childIdx = heap[childPos];
				int rightPos = childPos + 1;
				if (rightPos < newSize && compareLabels(heap[rightPos], childIdx) < 0) {
					childPos = rightPos;
					childIdx = heap[rightPos];
				}
				if (compareLabels(moved, childIdx) <= 0) break;
				heap[pos] = childIdx;
				pos = childPos;
			}
			heap[pos] = moved;
		}

		private int compareLabels(int a, int b) {
			int cmp = Long.compare(saturatedAdd(lg[a], lh[a]), saturatedAdd(lg[b], lh[b]));
			if (cmp != 0) return cmp;
			cmp = Long.compare(lh[a], lh[b]);
			if (cmp != 0) return cmp;
			cmp = Long.compare(lg[a], lg[b]);
			if (cmp != 0) return cmp;
			return Integer.compare(a, b);
		}

		private boolean coveredIgnoringHistory(int cell, long cost, int breath) {
			for (int id = cellHead[cell]; id >= 0; id = lNextInCell[id]) {
				if (lBreath[id] >= breath && ((lFlags[id] & LABEL_CLOSED) != 0 || lg[id] <= cost)) return true;
			}
			return false;
		}

		private boolean freesCommonlyBarredCell(int cell, int parentIdx, int px, int py, int pz) {
			if (lBarred == null) return false;
			int first = cellHead[cell];
			if (first < 0) return false;
			for (Deficit cursor = lBarred[first]; cursor != null; cursor = cursor.next) {
				int dx = cursor.x, dy = cursor.y, dz = cursor.z;
				boolean barredForAll = !(dx == px && dy == py && dz == pz);
				for (int id = lNextInCell[first]; id >= 0 && barredForAll; id = lNextInCell[id]) {
					barredForAll = containsDeficit(lBarred[id], dx, dy, dz);
				}
				if (barredForAll && !onChain(parentIdx, dx, dy, dz)) return true;
			}
			return false;
		}

		private int unlinkDominatedOpenLabels(int cell, long cost, int breath, Deficit arrivalBarred) {
			int discarded = 0;
			int prev = -1;
			int id = cellHead[cell];
			while (id >= 0) {
				int next = lNextInCell[id];
				if ((lFlags[id] & LABEL_CLOSED) == 0 && cost <= lg[id] && breath >= lBreath[id]
						&& (arrivalBarred == null || !freesBarredCell(id, arrivalBarred))) {
					lFlags[id] |= LABEL_DISCARDED;
					if (prev < 0) cellHead[cell] = next;
					else lNextInCell[prev] = next;
					discarded++;
				} else {
					prev = id;
				}
				id = next;
			}
			return discarded;
		}

		private boolean freesBarredCell(int labelIdx, Deficit arrivalBarred) {
			for (Deficit cursor = arrivalBarred; cursor != null; cursor = cursor.next) {
				if (!onChain(labelIdx, cursor.x, cursor.y, cursor.z)) return true;
			}
			return false;
		}

		private long cheapestOpenCost(int cell) {
			long cheapest = Long.MAX_VALUE;
			for (int id = cellHead[cell]; id >= 0; id = lNextInCell[id]) {
				if ((lFlags[id] & LABEL_CLOSED) == 0 && lg[id] < cheapest) cheapest = lg[id];
			}
			return cheapest;
		}

		int discardAllLabelsInCell(int cell) {
			int discarded = 0;
			for (int id = cellHead[cell]; id >= 0; id = lNextInCell[id]) {
				lFlags[id] |= LABEL_DISCARDED;
				discarded++;
			}
			cellHead[cell] = -1;
			return discarded;
		}

		private boolean onChain(int labelIdx, int x, int y, int z) {
			for (int cursor = labelIdx; cursor >= 0; cursor = lParent[cursor]) {
				if (lx[cursor] == x && ly[cursor] == y && lz[cursor] == z) return true;
			}
			return false;
		}

		private int collectNeighbors(WalkabilityView view, int cx, int cy, int cz) {
			int count = 0;
			WalkabilityView.Cell curCell = view.cellAt(cx, cy, cz);
			if (curCell == WalkabilityView.Cell.CLIMBABLE) {
				if (cy < Integer.MAX_VALUE && view.isTraversable(cx, cy + 1, cz)) {
					count = addNeighbor(count, cx, cy + 1, cz, TraversalType.CLIMB, 16);
				}
				if (cy > Integer.MIN_VALUE && view.isTraversable(cx, cy - 1, cz)) {
					count = addNeighbor(count, cx, cy - 1, cz, TraversalType.CLIMB, 16);
				}
			} else if (curCell == WalkabilityView.Cell.WATER) {
				// Swim straight up or down a flooded column, as a player does with jump held or released.
				if (cy < Integer.MAX_VALUE && view.traversalAt(cx, cy + 1, cz) == TraversalType.SWIM) {
					count = addNeighbor(count, cx, cy + 1, cz, TraversalType.SWIM, swimCost(view, cx, cy + 1, cz));
				}
				if (cy > Integer.MIN_VALUE && view.traversalAt(cx, cy - 1, cz) == TraversalType.SWIM) {
					count = addNeighbor(count, cx, cy - 1, cz, TraversalType.SWIM, swimCost(view, cx, cy - 1, cz));
				}
			}
			int above2Checked = -1; // -1 unknown, 0 false, 1 true
			int canJumpFromChecked = -1;
			boolean hasPortals = !view.portalEntries().isEmpty();
			for (int d = 0; d < 4; d++) {
				int dx = CARDINAL_DX[d], dz = CARDINAL_DZ[d];
				if ((dx > 0 && cx == Integer.MAX_VALUE) || (dx < 0 && cx == Integer.MIN_VALUE)
						|| (dz > 0 && cz == Integer.MAX_VALUE) || (dz < 0 && cz == Integer.MIN_VALUE)) continue;
				int nx = cx + dx, nz = cz + dz;
				TraversalType traversal = view.traversalAt(nx, cy, nz);
				if (traversal != null) {
					if (traversal == TraversalType.WALK && view.requiresJump(cx, cy, cz, nx, cy, nz)) {
						if (above2Checked < 0) {
							above2Checked = (cy <= Integer.MAX_VALUE - 2 && isClear(view, cx, cy + 2, cz)) ? 1 : 0;
						}
						if (above2Checked == 1 && view.canJumpUp(cx, cy, cz, nx, cy, nz)) {
							count = addNeighbor(count, nx, cy, nz, TraversalType.JUMP_UP, JUMP_UP_COST);
						}
					} else {
						int baseCost = traversal == TraversalType.WALK ? WALK_COST
								: traversal == TraversalType.SWIM ? swimCost(view, nx, cy, nz)
								: traversal == TraversalType.CROUCH ? 33 : 16;
						count = addNeighbor(count, nx, cy, nz, traversal, baseCost);
					}
					continue;
				}
				WalkabilityView.Cell sideCell = view.cellAt(nx, cy, nz);
				if ((sideCell == WalkabilityView.Cell.SAFE_SUPPORT || hasPortals)
						&& cy < Integer.MAX_VALUE && view.traversalAt(nx, cy + 1, nz) == TraversalType.WALK) {
					if (above2Checked < 0) {
						above2Checked = (cy <= Integer.MAX_VALUE - 2 && isClear(view, cx, cy + 2, cz)) ? 1 : 0;
					}
					if (above2Checked == 1 && view.canJumpUp(cx, cy, cz, nx, cy + 1, nz)) {
						count = addNeighbor(count, nx, cy + 1, nz, TraversalType.JUMP_UP, JUMP_UP_COST);
						continue;
					}
				}
				if (sideCell == WalkabilityView.Cell.SAFE_SUPPORT || sideCell == WalkabilityView.Cell.BLOCKED || sideCell == WalkabilityView.Cell.UNLOADED) {
					continue;
				}
				boolean gapAdded = false;
				if (!((dx > 0 && nx == Integer.MAX_VALUE) || (dx < 0 && nx == Integer.MIN_VALUE)
						|| (dz > 0 && nz == Integer.MAX_VALUE) || (dz < 0 && nz == Integer.MIN_VALUE))) {
					if (canJumpFromChecked < 0) canJumpFromChecked = view.canJumpFrom(cx, cy, cz) ? 1 : 0;
					if (canJumpFromChecked == 1 && view.isGapClear(nx, cy, nz)
							&& cy < Integer.MAX_VALUE && isClear(view, nx, cy + 1, nz)) {
						if (above2Checked < 0) {
							above2Checked = (cy <= Integer.MAX_VALUE - 2 && isClear(view, cx, cy + 2, cz)) ? 1 : 0;
						}
						int gx = nx + dx, gz = nz + dz;
						if (above2Checked == 1 && view.traversalAt(gx, cy, gz) == TraversalType.WALK
								&& view.canJumpGap(cx, cy, cz, gx, cy, gz)) {
							count = addNeighbor(count, gx, cy, gz, TraversalType.JUMP_GAP, JUMP_GAP_COST);
							gapAdded = true;
						}
					}
				}
				// A jump over a trench and a drop into it are independent legal edges.
				if (sideCell != WalkabilityView.Cell.HAZARD) {
					count = resolveDrop(view, count, nx, cy, nz);
				}
				if (gapAdded) continue;
			}
			return count;
		}

		private int resolveDrop(WalkabilityView view, int count, int nx, int cy, int nz) {
			if (!isClear(view, nx, cy, nz) || cy == Integer.MAX_VALUE || !isClear(view, nx, cy + 1, nz)) return count;
			for (int drop = 1; drop <= MAX_WATER_DROP_BLOCKS; drop++) {
				if (cy < Integer.MIN_VALUE + drop) return count;
				int ly = cy - drop;
				if (!isClear(view, nx, ly, nz)) return count;
				TraversalType landingTraversal = view.traversalAt(nx, ly, nz);
				if (landingTraversal == null) continue;
				// Past the dry drop limit only deep water breaks the fall.
				if (drop > MAX_DROP_BLOCKS && !deepWater(view, nx, ly, nz, landingTraversal)) return count;
				TraversalType resolved = (landingTraversal == TraversalType.SWIM || landingTraversal == TraversalType.CLIMB)
						? landingTraversal : TraversalType.DROP_DOWN;
				return addNeighbor(count, nx, ly, nz, resolved, DROP_BASE_COST + DROP_PER_BLOCK_COST * drop);
			}
			return count;
		}

		private int addNeighbor(int count, int x, int y, int z, TraversalType traversal, int cost) {
			nbX[count] = x;
			nbY[count] = y;
			nbZ[count] = z;
			nbTrav[count] = (byte) traversal.ordinal();
			nbCost[count] = cost;
			return count + 1;
		}

		private int distanceFromStart(int x, int y, int z) {
			long dx = Math.abs((long) startX - x);
			long dy = Math.abs((long) startY - y);
			long dz = Math.abs((long) startZ - z);
			long m = dx >= dy ? dx : dy;
			if (dz > m) m = dz;
			return m >= Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) m;
		}

		private boolean isFrontier(WalkabilityView view, int labelIdx, int px, int py, int pz) {
			int distance = distanceFromStart(px, py, pz);
			if (distance == 0 ? !allowStartFrontier
					: (!view.allowsShortFrontiers() && distance < Math.min(8, radius))
					|| (hasPreviousFrontiers && previousFrontierSet.contains(px, py, pz))) return false;
			// A partial route never ends with the eyes under water; the next segment would start out of breath.
			if (view.isSubmerged(px, py, pz)) return false;
			// Nor beside lava: the body waits there for the next decision (d14-iron-e stopped in a pit under a lava fall).
			if (distance > 0 && view.exposureCost(px, py, pz) > 0) return false;
			if (distance != radius && !bordersUnknown(view, px, py, pz)) return false;
			if (distance == 0 || view.cellAt(px, py, pz) != WalkabilityView.Cell.WATER
					|| view.cellAt(startX, startY, startZ) == WalkabilityView.Cell.WATER
					|| hasBank(view, px, py, pz)) return true;
			int entry = swimEntry(view, labelIdx);
			return hasBank(view, lx[entry], ly[entry], lz[entry]);
		}

		/** The first cell of the swim a route ends in: where it came off land into the water, or dropped into it. */
		private int swimEntry(WalkabilityView view, int labelIdx) {
			int entry = labelIdx;
			while (lParent[entry] >= 0 && lTraversal[entry] != TraversalType.DROP_DOWN.ordinal()) {
				int p = lParent[entry];
				if (view.cellAt(lx[p], ly[p], lz[p]) != WalkabilityView.Cell.WATER) break;
				entry = p;
			}
			return entry;
		}

		private PathPlan reconstruct(int destinationIdx, int expandedNodes) {
			int length = 1;
			for (int cursor = destinationIdx; !(lx[cursor] == startX && ly[cursor] == startY && lz[cursor] == startZ); cursor = lParent[cursor]) {
				if (lParent[cursor] < 0 || length > labelCount) {
					return PathPlan.failed(PathOutcome.INVALID, expandedNodes);
				}
				length++;
			}
			PathNode[] path = new PathNode[length];
			int pos = length - 1;
			for (int cursor = destinationIdx; pos > 0; cursor = lParent[cursor], pos--) {
				path[pos] = new PathNode(new GridPosition(lx[cursor], ly[cursor], lz[cursor]), TRAVERSALS[lTraversal[cursor]]);
			}
			path[0] = new PathNode(start, TraversalType.START);
			return new PathPlan(List.of(path), PathOutcome.FOUND, expandedNodes);
		}

		private PathPlan frontierPlan(PathOutcome failure, int expanded) {
			return frontierLabel < 0 ? PathPlan.failed(failure, expanded) : reconstruct(frontierLabel, expanded);
		}

		private PathPlan finish(PathPlan result) {
			finished = true;
			return result;
		}
	}

	private static boolean containsDeficit(Deficit deficits, int x, int y, int z) {
		for (Deficit cursor = deficits; cursor != null; cursor = cursor.next) {
			if (cursor.x == x && cursor.y == y && cursor.z == z) return true;
		}
		return false;
	}

	/**
	 * Submerged cells a route crossed short of air (breath below a fresh breath's first step). After refilling in an
	 * air pocket a route may need to swim back through one of them with more air, which its own chain bars (routes
	 * never repeat a cell). Other chain cells never need a revisit: the earlier arrival had as much air for less.
	 */
	private static final class Deficit {
		final int x, y, z;
		final Deficit next;

		Deficit(int x, int y, int z, Deficit next) {
			this.x = x;
			this.y = y;
			this.z = z;
			this.next = next;
		}
	}

	private static boolean bordersUnknown(WalkabilityView view, int x, int y, int z) {
		boolean shortFrontiers = view.allowsShortFrontiers();
		for (int d = 0; d < 4; d++) {
			int dx = CARDINAL_DX[d], dz = CARDINAL_DZ[d];
			if ((dx > 0 && x == Integer.MAX_VALUE) || (dx < 0 && x == Integer.MIN_VALUE)
					|| (dz > 0 && z == Integer.MAX_VALUE) || (dz < 0 && z == Integer.MIN_VALUE)) continue;
			int nx = x + dx, nz = z + dz;
			if (view.cellAt(nx, y, nz) == WalkabilityView.Cell.UNLOADED) return true;
			if (shortFrontiers && ((y < Integer.MAX_VALUE && view.cellAt(nx, y + 1, nz) == WalkabilityView.Cell.UNLOADED)
					|| dropMeetsUnknown(view, nx, y, nz))) return true;
		}
		return false;
	}

	/**
	 * Open air past an edge, seen down to a cell that is not: the landing of a drop is hidden under the lip (a ledge two
	 * blocks down seen from back on the deck shows its air but not its floor). Walking to the edge and looking down is
	 * the way on, as at an unseen cell beside it.
	 */
	private static boolean dropMeetsUnknown(WalkabilityView view, int nx, int y, int nz) {
		if (y > Integer.MIN_VALUE && view.cellAt(nx, y - 1, nz) == WalkabilityView.Cell.UNLOADED) return true;
		// Only past an open edge: under a wall or overhang the air is no way on from here.
		if (view.cellAt(nx, y, nz) != WalkabilityView.Cell.CLEAR) return false;
		for (int drop = 1; drop <= MAX_DROP_BLOCKS + 1; drop++) {
			if (y < Integer.MIN_VALUE + drop) return false;
			WalkabilityView.Cell cell = view.cellAt(nx, y - drop, nz);
			if (cell == WalkabilityView.Cell.UNLOADED) return true;
			if (cell != WalkabilityView.Cell.CLEAR) return false;
		}
		return false;
	}

	/** A water cell a swimmer can leave onto land from: a walk or a one-block climb onto a standing spot beside it. */
	private static boolean hasBank(WalkabilityView view, int wx, int wy, int wz) {
		for (int d = 0; d < 4; d++) {
			int dx = CARDINAL_DX[d], dz = CARDINAL_DZ[d];
			if ((dx > 0 && wx == Integer.MAX_VALUE) || (dx < 0 && wx == Integer.MIN_VALUE)
					|| (dz > 0 && wz == Integer.MAX_VALUE) || (dz < 0 && wz == Integer.MIN_VALUE)) continue;
			int nx = wx + dx, nz = wz + dz;
			TraversalType traversal = view.traversalAt(nx, wy, nz);
			if (traversal != null) {
				if (traversal == TraversalType.WALK) {
					if (!view.requiresJump(wx, wy, wz, nx, wy, nz)
							|| (wy <= Integer.MAX_VALUE - 2 && isClear(view, wx, wy + 2, wz) && view.canJumpUp(wx, wy, wz, nx, wy, nz))) {
						return true;
					}
				}
				continue;
			}
			if (wy < Integer.MAX_VALUE && view.traversalAt(nx, wy + 1, nz) == TraversalType.WALK
					&& wy <= Integer.MAX_VALUE - 2 && isClear(view, wx, wy + 2, wz)
					&& view.canJumpUp(wx, wy, wz, nx, wy + 1, nz)) {
				return true;
			}
		}
		return false;
	}

	/** A water cell with water under it too: a landing pool two or more blocks deep. */
	static boolean deepWater(WalkabilityView view, GridPosition landing) {
		return deepWater(view, landing.x(), landing.y(), landing.z(), view.traversalAt(landing));
	}

	private static boolean deepWater(WalkabilityView view, int x, int y, int z, TraversalType landingTraversal) {
		if (landingTraversal != TraversalType.SWIM || view.cellAt(x, y, z) != WalkabilityView.Cell.WATER) return false;
		return y > Integer.MIN_VALUE && view.cellAt(x, y - 1, z) == WalkabilityView.Cell.WATER;
	}

	private static boolean isClearDropShaft(WalkabilityView view, int x, int landingY, int z, int sourceFeetY) {
		int top = sourceFeetY + 1;
		for (int y = landingY; y <= top; y++) {
			if (!isClear(view, x, y, z)) return false;
		}
		return true;
	}

	private static int swimCost(WalkabilityView view, int x, int y, int z) {
		return view.isSubmerged(x, y, z) ? SUBMERGED_SWIM_COST : SURFACE_SWIM_COST;
	}

	private static boolean isClear(WalkabilityView view, int x, int y, int z) {
		return view.isBodyClear(x, y, z) || view.cellAt(x, y, z) == WalkabilityView.Cell.WATER;
	}

	private static long heuristic(WalkabilityView view, GridPosition current, GridPosition destination) {
		return heuristic(view, current.x(), current.y(), current.z(), destination.x(), destination.y(), destination.z(),
				view.movementSpeedMultiplier(current.x(), current.y(), current.z()));
	}

	private static long heuristic(WalkabilityView view, int x, int y, int z, int dx, int dy, int dz, double speedMultiplier) {
		long horizontalDistance = Math.abs((long) x - dx) + Math.abs((long) z - dz);
		long heightDistance = Math.abs((long) y - dy);
		// Intentional weighted A*: own-ground cost avoids flooding uniform soul sand. It can
		// overestimate when leaving slow ground; cap the horizontal weight at 1.8 (18 / 10).
		// This bounds the heuristic relative to the ordinary heuristic, not path suboptimality.
		long horizontalCost = speedMultiplier == 1.0D ? WALK_COST
				: Math.min(18L, Math.max(WALK_COST, (long) Math.ceil(WALK_COST / speedMultiplier)));
		return saturatedAdd(
				saturatedMultiply(horizontalDistance, horizontalCost),
				saturatedMultiply(heightDistance, HEIGHT_HEURISTIC_COST)
		);
	}

	private static long saturatedAdd(long first, long second) {
		long r = first + second;
		if (((first ^ r) & (second ^ r)) < 0L) return Long.MAX_VALUE;
		return r;
	}

	private static long saturatedMultiply(long value, long multiplier) {
		if (value == 0L || multiplier == 0L) return 0L;
		if (value > 0L && multiplier > 0L && value > Long.MAX_VALUE / multiplier) return Long.MAX_VALUE;
		return value * multiplier;
	}

	/** Mutable limits shared by all path requests admitted during one server tick. */
	public static final class SearchBudget {
		private final int maximumExpandedNodes;
		private final long timeBudgetNanos;
		private final LongSupplier monotonicClock;
		private final long startedAtNanos;
		private int expandedNodes;
		private int preparationWork;
		private boolean exhausted;
		private PathOutcome exhaustionOutcome;

		public SearchBudget(int maximumExpandedNodes, long timeBudgetNanos, LongSupplier monotonicClock) {
			if (maximumExpandedNodes <= 0 || timeBudgetNanos <= 0L || monotonicClock == null) {
				throw new IllegalArgumentException("path search budget must be positive");
			}
			this.maximumExpandedNodes = maximumExpandedNodes;
			this.timeBudgetNanos = timeBudgetNanos;
			this.monotonicClock = monotonicClock;
			this.startedAtNanos = monotonicClock.getAsLong();
		}

		public int maximumExpandedNodes() {
			return maximumExpandedNodes;
		}

		public long timeBudgetNanos() {
			return timeBudgetNanos;
		}

		public int expandedNodes() {
			return expandedNodes;
		}

		public boolean exhausted() {
			return exhausted;
		}

		/** Claims one preparation candidate against the same aggregate limits as expansion. */
		public boolean tryPrepare() {
			if (!tryClaimWork()) return false;
			preparationWork++;
			return true;
		}

		public int preparationWork() { return preparationWork; }

		public PathOutcome exhaustionOutcome() {
			if (!exhausted || exhaustionOutcome == null) {
				throw new IllegalStateException("path search budget is not exhausted");
			}
			return exhaustionOutcome;
		}

		private boolean timeExceeded() {
			if (exhausted) return exhaustionOutcome == PathOutcome.TIME_LIMIT;
			if (monotonicClock.getAsLong() - startedAtNanos < timeBudgetNanos) return false;
			exhausted = true;
			exhaustionOutcome = PathOutcome.TIME_LIMIT;
			return true;
		}

		private boolean tryExpand() {
			if (!tryClaimWork()) return false;
			expandedNodes++;
			return true;
		}

		private boolean tryClaimWork() {
			if (exhausted || timeExceeded()) return false;
			if ((long) expandedNodes + preparationWork >= maximumExpandedNodes) {
				exhausted = true;
				exhaustionOutcome = PathOutcome.NODE_LIMIT;
				return false;
			}
			return true;
		}
	}

	/** Allocation-free primitive set of 3D coordinates with AABB fast-reject for multi-goal and frontier checks. */
	private static final class CoordSet {
		private final int minX, maxX, minY, maxY, minZ, maxZ;
		private final int[] xs, ys, zs;
		private final boolean[] used;
		private final int mask;

		private CoordSet(int minX, int maxX, int minY, int maxY, int minZ, int maxZ,
				int[] xs, int[] ys, int[] zs, boolean[] used) {
			this.minX = minX; this.maxX = maxX;
			this.minY = minY; this.maxY = maxY;
			this.minZ = minZ; this.maxZ = maxZ;
			this.xs = xs; this.ys = ys; this.zs = zs;
			this.used = used;
			this.mask = used == null ? 0 : used.length - 1;
		}

		static CoordSet of(Set<GridPosition> positions) {
			int n = positions.size();
			int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
			int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
			int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
			if (n <= 4) {
				int[] xs = new int[n], ys = new int[n], zs = new int[n];
				int i = 0;
				for (GridPosition p : positions) {
					int x = p.x(), y = p.y(), z = p.z();
					xs[i] = x; ys[i] = y; zs[i] = z;
					i++;
					if (x < minX) minX = x; if (x > maxX) maxX = x;
					if (y < minY) minY = y; if (y > maxY) maxY = y;
					if (z < minZ) minZ = z; if (z > maxZ) maxZ = z;
				}
				return new CoordSet(minX, maxX, minY, maxY, minZ, maxZ, xs, ys, zs, null);
			}
			int cap = 8;
			while (cap < n * 2) cap <<= 1;
			int[] xs = new int[cap], ys = new int[cap], zs = new int[cap];
			boolean[] used = new boolean[cap];
			int mask = cap - 1;
			for (GridPosition p : positions) {
				int x = p.x(), y = p.y(), z = p.z();
				if (x < minX) minX = x; if (x > maxX) maxX = x;
				if (y < minY) minY = y; if (y > maxY) maxY = y;
				if (z < minZ) minZ = z; if (z > maxZ) maxZ = z;
				int slot = Search.mixCoords(x, y, z) & mask;
				while (used[slot] && !(xs[slot] == x && ys[slot] == y && zs[slot] == z)) slot = (slot + 1) & mask;
				used[slot] = true;
				xs[slot] = x; ys[slot] = y; zs[slot] = z;
			}
			return new CoordSet(minX, maxX, minY, maxY, minZ, maxZ, xs, ys, zs, used);
		}

		boolean contains(int x, int y, int z) {
			if (x < minX || x > maxX || y < minY || y > maxY || z < minZ || z > maxZ) return false;
			if (used == null) {
				for (int i = 0; i < xs.length; i++) {
					if (xs[i] == x && ys[i] == y && zs[i] == z) return true;
				}
				return false;
			}
			int slot = Search.mixCoords(x, y, z) & mask;
			while (used[slot]) {
				if (xs[slot] == x && ys[slot] == y && zs[slot] == z) return true;
				slot = (slot + 1) & mask;
			}
			return false;
		}
	}
}
