package dev.agaminggod.mineagen.server.perception;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.*;

/** A graph of actual footsteps, never a map of unseen terrain. Disconnected lives do not invent an edge. */
public final class WalkedRoute {
	static final String CLIMBABLE = "climbable route: no construction needed while ladder/vine is intact";
	private static final String SHAFT_HAZARD = "shaft: existing ladder/water if intact; blocks to pillar up; water bucket and pickaxe to reopen downward";
	private static final String JUMP_HAZARD = "jump or gap: blocks may be needed on return";
	private static final String VERTICAL_HAZARD = "vertical step: blocks may be needed on return";
	private static final String PORTAL_HAZARD = "portal transition";
	private static final String[] KNOWN_HAZARDS = { CLIMBABLE, SHAFT_HAZARD, JUMP_HAZARD, VERTICAL_HAZARD, PORTAL_HAZARD };

	public record Point(String dimension, int x, int y, int z) {
		public double distance(Point b) {
			if (!dimension.equals(b.dimension)) return Double.POSITIVE_INFINITY;
			double dx = x - b.x, dy = y - b.y, dz = z - b.z;
			return Math.sqrt(dx * dx + dy * dy + dz * dz);
		}
	}

	/** join: how far the body stood off the remembered route where it joined it (0 when it stood on it). */
	public record Path(List<Point> points, double length, Set<String> hazards, double join) {}

	/**
	 * Off the route, how far the body may stand from a remembered footstep it joins: a short seen-terrain leg, a few blocks
	 * across and up to three floors up or down (a respawn bed beside the old tunnel, a drop, a cave floor below it).
	 */
	public static final double JOIN_REACH = 8.0D;
	public static final int JOIN_FLOORS = 3;
	/** A join leg costs far more than walking the same length of remembered route: its footing is unseen and the rock
	 * between may have no way through, while the nearest footstep is the one most likely joined by an opening. A room test
	 * (a bed pocket joined to its corridor by a step) found a 1.5 weight aimed the leg at a footstep further along, behind
	 * rock; each floor is a climb or drop. */
	static final double JOIN_WEIGHT = 4.0D, JOIN_FLOOR_COST = 3.0D;

	private static final int INITIAL_NODES = 32;
	private static final int INITIAL_EDGES = 64;

	private final List<String> dims = new ArrayList<>(4);
	private final List<Long2IntOpenHashMap> spatialBuckets = new ArrayList<>(4);

	// Compact Structure-of-Arrays for all walked graph nodes.
	private int[] nx = new int[INITIAL_NODES];
	private int[] ny = new int[INITIAL_NODES];
	private int[] nz = new int[INITIAL_NODES];
	private byte[] nDim = new byte[INITIAL_NODES];
	private int[] nFirstEdge = new int[INITIAL_NODES];
	private int[] nNextSpatial = new int[INITIAL_NODES];
	private int[] nLruPrev = new int[INITIAL_NODES];
	private int[] nLruNext = new int[INITIAL_NODES];
	private byte[] nHazardMask = new byte[INITIAL_NODES];
	private Int2ObjectOpenHashMap<LinkedHashSet<String>> extraHazards;
	private int nodeCount;
	private int lruHead = -1;
	private int lruTail = -1;
	private boolean hasCrossDimEdge;

	// Compact linked edge pool (typically 2-3 edges per node).
	private int[] eTarget = new int[INITIAL_EDGES];
	private int[] eNext = new int[INITIAL_EDGES];
	private int edgeCount;

	// Reusable Dijkstra/A* scratch buffers (generation-stamped: O(visited) reset, zero allocation per path call).
	private double[] scratchCosts;
	private int[] scratchParent;
	private int[] scratchGen;
	private int searchGen;
	private int[] scratchHeapNodes;
	private double[] scratchHeapPriorities;
	private double[] scratchHeapG;
	private int[] scratchPathBuf;

	private int prevId = -1;
	private boolean portal;
	private int version;
	/** The last footstep of the last save-point walk, so a walk given in several commands stays one route. */
	private Point walkTail;

	/** Changes whenever a footstep or link is added, so a search over the route can be cached until it does. */
	public int version() { return version; }

	public void disconnect() { prevId = -1; portal = false; }

	/**
	 * Save-point setup: footsteps walked in order, linked as if walked now. A walk too long for one command arrives in
	 * chunks; a chunk that starts within a step of the last one's end continues it instead of starting a separate piece.
	 */
	public void appendWalk(List<Point> walk) {
		disconnect();
		if (walk.isEmpty()) return;
		if (walkTail != null && contains(walkTail) && walkTail.dimension.equals(walk.getFirst().dimension)
				&& walkTail.distance(walk.getFirst()) <= 5) {
			prevId = findNode(dimId(walkTail.dimension, false), walkTail.x, walkTail.y, walkTail.z);
		}
		for (Point at : walk) step(at, false);
		walkTail = walk.getLast();
		disconnect();
	}

	private int dimId(String dimension, boolean create) {
		for (int i = 0; i < dims.size(); i++) if (dims.get(i).equals(dimension)) return i;
		if (!create) return -1;
		int id = dims.size();
		dims.add(dimension);
		Long2IntOpenHashMap bucket = new Long2IntOpenHashMap(32);
		bucket.defaultReturnValue(-1);
		spatialBuckets.add(bucket);
		return id;
	}

	private static long packPos(int x, int y, int z) {
		return (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
	}

	private static long packBucket(int x, int y, int z) {
		return packPos(x >> 2, y >> 2, z >> 2);
	}

	private int findNode(int dId, int x, int y, int z) {
		if (dId < 0) return -1;
		int head = spatialBuckets.get(dId).get(packBucket(x, y, z));
		for (int cur = head; cur >= 0; cur = nNextSpatial[cur]) {
			if (nx[cur] == x && ny[cur] == y && nz[cur] == z) return cur;
		}
		return -1;
	}

	private int addNode(int dId, int x, int y, int z) {
		int id = nodeCount;
		if (id == nx.length) growNodes();
		nx[id] = x;
		ny[id] = y;
		nz[id] = z;
		nDim[id] = (byte) dId;
		nFirstEdge[id] = -1;
		nHazardMask[id] = 0;
		nLruPrev[id] = lruTail;
		nLruNext[id] = -1;
		if (lruTail >= 0) nLruNext[lruTail] = id;
		else lruHead = id;
		lruTail = id;
		long bKey = packBucket(x, y, z);
		Long2IntOpenHashMap buckets = spatialBuckets.get(dId);
		nNextSpatial[id] = buckets.put(bKey, id);
		nodeCount = id + 1;
		return id;
	}

	private void touchLru(int id) {
		if (id == lruTail) return;
		int p = nLruPrev[id], n = nLruNext[id];
		if (p >= 0) nLruNext[p] = n;
		else lruHead = n;
		if (n >= 0) nLruPrev[n] = p;
		nLruPrev[id] = lruTail;
		nLruNext[id] = -1;
		if (lruTail >= 0) nLruNext[lruTail] = id;
		else lruHead = id;
		lruTail = id;
	}

	private void growNodes() {
		int next = nx.length << 1;
		nx = Arrays.copyOf(nx, next);
		ny = Arrays.copyOf(ny, next);
		nz = Arrays.copyOf(nz, next);
		nDim = Arrays.copyOf(nDim, next);
		nFirstEdge = Arrays.copyOf(nFirstEdge, next);
		nNextSpatial = Arrays.copyOf(nNextSpatial, next);
		nLruPrev = Arrays.copyOf(nLruPrev, next);
		nLruNext = Arrays.copyOf(nLruNext, next);
		nHazardMask = Arrays.copyOf(nHazardMask, next);
	}

	private boolean addDirectedEdge(int from, int to) {
		if (nDim[from] != nDim[to]) hasCrossDimEdge = true;
		for (int e = nFirstEdge[from]; e >= 0; e = eNext[e]) {
			if (eTarget[e] == to) return false;
		}
		int idx = edgeCount;
		if (idx == eTarget.length) {
			int next = eTarget.length << 1;
			eTarget = Arrays.copyOf(eTarget, next);
			eNext = Arrays.copyOf(eNext, next);
		}
		eTarget[idx] = to;
		eNext[idx] = nFirstEdge[from];
		nFirstEdge[from] = idx;
		edgeCount = idx + 1;
		return true;
	}

	private static double distSq(int ax, int ay, int az, int bx, int by, int bz) {
		double dx = ax - bx, dy = ay - by, dz = az - bz;
		return dx * dx + dy * dy + dz * dz;
	}

	public void step(Point at, boolean atPortal) {
		int dId = dimId(at.dimension, true);
		int id = findNode(dId, at.x, at.y, at.z);
		if (id < 0) {
			id = addNode(dId, at.x, at.y, at.z);
			version++;
		} else if (id != prevId) {
			// Walked again: it moves to the newest end, so the save cap never drops it as old. The route itself is unchanged.
			touchLru(id);
		}
		if (prevId >= 0 && prevId != id) {
			int prevDim = nDim[prevId];
			if (prevDim == dId) {
				double d2 = distSq(nx[prevId], ny[prevId], nz[prevId], at.x, at.y, at.z);
				if (d2 <= 25.0D) connect(prevId, id, true, !atPortal && !portal, d2);
			} else if (portal) {
				String prevDimName = dims.get(prevDim);
				boolean rev = !at.dimension.equals("minecraft:the_end") && !prevDimName.equals("minecraft:the_end");
				connect(prevId, id, rev, false, 64.0D);
				markId(prevId, PORTAL_HAZARD);
				markId(id, PORTAL_HAZARD);
			}
		}
		prevId = id;
		portal = atPortal;
	}

	private void connect(int a, int b, boolean reverse, boolean walked, double d2) {
		if (addDirectedEdge(a, b)) version++;
		if (reverse && addDirectedEdge(b, a)) version++;
		if (!walked || nDim[a] != nDim[b]) return;
		if (nx[a] == nx[b] && nz[a] == nz[b] && ny[a] != ny[b]) {
			markId(a, SHAFT_HAZARD);
			markId(b, SHAFT_HAZARD);
		}
		if (d2 > 1.75D * 1.75D) {
			markId(a, JUMP_HAZARD);
			markId(b, JUMP_HAZARD);
		}
		if (Math.abs(ny[a] - ny[b]) > 1) {
			markId(a, VERTICAL_HAZARD);
			markId(b, VERTICAL_HAZARD);
		}
	}

	private boolean markId(int id, String hazard) {
		for (int i = 0; i < KNOWN_HAZARDS.length; i++) {
			if (KNOWN_HAZARDS[i].equals(hazard)) {
				int bit = 1 << i;
				if ((nHazardMask[id] & bit) != 0) return false;
				nHazardMask[id] |= (byte) bit;
				return true;
			}
		}
		if (extraHazards == null) extraHazards = new Int2ObjectOpenHashMap<>(8);
		return extraHazards.computeIfAbsent(id, k -> new LinkedHashSet<>()).add(hazard);
	}

	/** True when the hazard is new at this footstep. */
	public boolean mark(Point at, String hazard) {
		int dId = dimId(at.dimension, true);
		int id = findNode(dId, at.x, at.y, at.z);
		if (id < 0) id = addNode(dId, at.x, at.y, at.z);
		return markId(id, hazard);
	}

	public int size() { return nodeCount; }

	public boolean climbable(Point at) {
		int dId = dimId(at.dimension, false);
		int id = findNode(dId, at.x, at.y, at.z);
		return id >= 0 && (nHazardMask[id] & 1) != 0;
	}

	/** Whether the body stood (or swam or climbed) in this cell at some point this life or an earlier one. */
	public boolean contains(Point at) {
		return findNode(dimId(at.dimension, false), at.x, at.y, at.z) >= 0;
	}

	/** Cells a stretch of route proves: see {@link #provenAround}. */
	public record Proven(Set<Point> floors, Set<Point> open) {}

	/**
	 * What the body's own steps within radius of at prove about the ground there: each footstep's floor held and its feet
	 * and head cells were open, and a step between two footsteps side by side and one block apart in height passed the
	 * lower one's column at the upper one's height (the headroom a dug staircase's way back up jumps through). A climbed
	 * footstep proves no floor.
	 */
	public Proven provenAround(Point at, double radius) {
		Set<Point> floors = new HashSet<>(), open = new HashSet<>();
		int dId = dimId(at.dimension, false);
		if (dId < 0) return new Proven(floors, open);
		double r2 = radius * radius;
		Long2IntOpenHashMap buckets = spatialBuckets.get(dId);
		int bx0 = (int) Math.floor(at.x - radius) >> 2, bx1 = (int) Math.floor(at.x + radius) >> 2;
		int by0 = (int) Math.floor(at.y - radius) >> 2, by1 = (int) Math.floor(at.y + radius) >> 2;
		int bz0 = (int) Math.floor(at.z - radius) >> 2, bz1 = (int) Math.floor(at.z + radius) >> 2;
		for (int bx = bx0; bx <= bx1; bx++) for (int by = by0; by <= by1; by++) for (int bz = bz0; bz <= bz1; bz++) {
			for (int a = buckets.get(packPos(bx, by, bz)); a >= 0; a = nNextSpatial[a]) {
				if (distSq(nx[a], ny[a], nz[a], at.x, at.y, at.z) > r2) continue;
				if ((nHazardMask[a] & 1) == 0) floors.add(new Point(at.dimension, nx[a], ny[a] - 1, nz[a]));
				open.add(new Point(at.dimension, nx[a], ny[a], nz[a]));
				open.add(new Point(at.dimension, nx[a], ny[a] + 1, nz[a]));
				for (int e = nFirstEdge[a]; e >= 0; e = eNext[e]) {
					int b = eTarget[e];
					if (nDim[b] != nDim[a] || Math.abs(nx[a] - nx[b]) + Math.abs(nz[a] - nz[b]) != 1 || ny[a] - ny[b] != 1) continue;
					open.add(new Point(at.dimension, nx[b], ny[a], nz[b]));
					open.add(new Point(at.dimension, nx[b], ny[a] + 1, nz[b]));
				}
			}
		}
		return new Proven(floors, open);
	}

	/** Remembered footsteps within radius of at: the stretch of route around a waypoint a leg could not reach. */
	public Set<Point> around(Point at, double radius) {
		int dId = dimId(at.dimension, false);
		if (dId < 0) return Set.of();
		Set<Point> out = new HashSet<>();
		double r2 = radius * radius;
		Long2IntOpenHashMap buckets = spatialBuckets.get(dId);
		int bx0 = (int) Math.floor(at.x - radius) >> 2, bx1 = (int) Math.floor(at.x + radius) >> 2;
		int by0 = (int) Math.floor(at.y - radius) >> 2, by1 = (int) Math.floor(at.y + radius) >> 2;
		int bz0 = (int) Math.floor(at.z - radius) >> 2, bz1 = (int) Math.floor(at.z + radius) >> 2;
		for (int bx = bx0; bx <= bx1; bx++) {
			for (int by = by0; by <= by1; by++) {
				for (int bz = bz0; bz <= bz1; bz++) {
					int head = buckets.get(packPos(bx, by, bz));
					for (int cur = head; cur >= 0; cur = nNextSpatial[cur]) {
						if (distSq(nx[cur], ny[cur], nz[cur], at.x, at.y, at.z) <= r2) {
							out.add(new Point(at.dimension, nx[cur], ny[cur], nz[cur]));
						}
					}
				}
			}
		}
		return out;
	}

	public Path path(Point from, Point target) { return path(from, target, Set.of()); }

	/** The walked way from the body to the remembered footstep nearest the target, leaving out the footsteps in avoid. */
	public Path path(Point from, Point target, Set<Point> avoid) {
		boolean[] avoided = buildMask(avoid);
		int targetDim = dimId(target.dimension, false);
		int end = nearestId(targetDim, target.x, target.y, target.z, 2.5D, avoided);
		if (end < 0) return null;
		return search(from, end, null, target, avoided);
	}

	/** The walked way from the body to the nearest (by walked length) of the goal footsteps, or null when none connects. */
	public Path nearestOf(Point from, Set<Point> goals) {
		if (goals.isEmpty()) return null;
		boolean[] goalMask = buildMask(goals);
		if (goalMask == null) return null;
		return search(from, -1, goalMask, null, null);
	}

	private boolean[] buildMask(Set<Point> points) {
		if (points == null || points.isEmpty()) return null;
		boolean[] mask = null;
		for (Point p : points) {
			int id = findNode(dimId(p.dimension, false), p.x, p.y, p.z);
			if (id >= 0) {
				if (mask == null) mask = new boolean[nodeCount];
				mask[id] = true;
			}
		}
		return mask;
	}

	private Path search(Point from, int singleGoalId, boolean[] goalMask, Point target, boolean[] avoided) {
		Path walked = search(from, singleGoalId, goalMask, target, avoided, false);
		return walked != null ? walked : search(from, singleGoalId, goalMask, target, avoided, true);
	}

	private Path search(Point from, int singleGoalId, boolean[] goalMask, Point target, boolean[] avoided, boolean join) {
		int fromDim = dimId(from.dimension, false);
		if (fromDim < 0) return null;
		int n = nodeCount;
		if (scratchCosts == null || scratchCosts.length < n) {
			int cap = Math.max(64, Integer.highestOneBit(n) << 1);
			scratchCosts = new double[cap];
			scratchParent = new int[cap];
			scratchGen = new int[cap];
			searchGen = 0;
		}
		int gen = ++searchGen;
		if (gen == Integer.MAX_VALUE) {
			Arrays.fill(scratchGen, 0);
			gen = searchGen = 1;
		}
		double[] costs = scratchCosts;
		int[] parent = scratchParent;
		int[] seenGen = scratchGen;

		if (scratchHeapNodes == null) {
			scratchHeapNodes = new int[64];
			scratchHeapPriorities = new double[64];
			scratchHeapG = new double[64];
		}
		int[] heapNodes = scratchHeapNodes;
		double[] heapPrio = scratchHeapPriorities;
		double[] heapG = scratchHeapG;
		int heapSize = 0;

		boolean useAStar = singleGoalId >= 0 && !hasCrossDimEdge && nDim[singleGoalId] == fromDim;
		int gx = useAStar ? nx[singleGoalId] : 0;
		int gy = useAStar ? ny[singleGoalId] : 0;
		int gz = useAStar ? nz[singleGoalId] : 0;

		Long2IntOpenHashMap buckets = spatialBuckets.get(fromDim);
		int reach = join ? (int) Math.ceil(JOIN_REACH) : 2;
		int dyRange = join ? JOIN_FLOORS : 0;
		int bx0 = (from.x - reach) >> 2, bx1 = (from.x + reach) >> 2;
		int by0 = (from.y - dyRange) >> 2, by1 = (from.y + dyRange) >> 2;
		int bz0 = (from.z - reach) >> 2, bz1 = (from.z + reach) >> 2;
		for (int bx = bx0; bx <= bx1; bx++) {
			for (int by = by0; by <= by1; by++) {
				for (int bz = bz0; bz <= bz1; bz++) {
					int head = buckets.get(packPos(bx, by, bz));
					for (int cur = head; cur >= 0; cur = nNextSpatial[cur]) {
						if (avoided != null && avoided[cur]) continue;
						double cost = joinCost(from.x, from.y, from.z, nx[cur], ny[cur], nz[cur], join);
						if (!Double.isFinite(cost)) continue;
						seenGen[cur] = gen;
						costs[cur] = cost;
						parent[cur] = -1;
						if (heapSize == heapNodes.length) {
							int next = heapNodes.length << 1;
							heapNodes = scratchHeapNodes = Arrays.copyOf(heapNodes, next);
							heapPrio = scratchHeapPriorities = Arrays.copyOf(heapPrio, next);
							heapG = scratchHeapG = Arrays.copyOf(heapG, next);
						}
						double prio = useAStar ? cost + Math.sqrt(distSq(nx[cur], ny[cur], nz[cur], gx, gy, gz)) : cost;
						heapPush3(heapNodes, heapPrio, heapG, heapSize++, cur, prio, cost);
					}
				}
			}
		}
		if (heapSize == 0) return null;

		int end = -1;
		while (heapSize > 0) {
			int at = heapNodes[0];
			double costAt = heapG[0];
			heapSize = heapPop3(heapNodes, heapPrio, heapG, heapSize);
			if (costAt > costs[at]) continue;
			if (singleGoalId >= 0 ? at == singleGoalId : goalMask[at]) {
				end = at;
				break;
			}
			int atDim = nDim[at], ax = nx[at], ay = ny[at], az = nz[at];
			for (int e = nFirstEdge[at]; e >= 0; e = eNext[e]) {
				int next = eTarget[e];
				if (avoided != null && avoided[next]) continue;
				double step = nDim[next] == atDim ? Math.sqrt(distSq(ax, ay, az, nx[next], ny[next], nz[next])) : 8.0D;
				double nextCost = costAt + step;
				if (seenGen[next] == gen && nextCost >= costs[next]) continue;
				seenGen[next] = gen;
				costs[next] = nextCost;
				parent[next] = at;
				if (heapSize == heapNodes.length) {
					int nextCap = heapNodes.length << 1;
					heapNodes = scratchHeapNodes = Arrays.copyOf(heapNodes, nextCap);
					heapPrio = scratchHeapPriorities = Arrays.copyOf(heapPrio, nextCap);
					heapG = scratchHeapG = Arrays.copyOf(heapG, nextCap);
				}
				double prio = useAStar ? nextCost + Math.sqrt(distSq(nx[next], ny[next], nz[next], gx, gy, gz)) : nextCost;
				heapPush3(heapNodes, heapPrio, heapG, heapSize++, next, prio, nextCost);
			}
		}
		if (end < 0) return null;

		int fullCount = 0;
		for (int cur = end; cur >= 0; cur = parent[cur]) fullCount++;
		if (scratchPathBuf == null || scratchPathBuf.length < fullCount) {
			scratchPathBuf = new int[Math.max(64, fullCount)];
		}
		int[] fullIds = scratchPathBuf;
		int hazardUnion = 0;
		Set<String> extraRisks = null;
		int write = fullCount - 1;
		for (int cur = end; cur >= 0; cur = parent[cur]) {
			fullIds[write--] = cur;
			hazardUnion |= (nHazardMask[cur] & 0xFF);
			if (extraHazards != null) {
				LinkedHashSet<String> extra = extraHazards.get(cur);
				if (extra != null) {
					if (extraRisks == null) extraRisks = new LinkedHashSet<>();
					extraRisks.addAll(extra);
				}
			}
		}

		int first = fullIds[0];
		double joined = Math.sqrt(distSq(from.x, from.y, from.z, nx[first], ny[first], nz[first]));
		double walked = joined + (target == null ? 0.0D : Math.sqrt(distSq(nx[end], ny[end], nz[end], target.x, target.y, target.z)));
		for (int i = 1; i < fullCount; i++) {
			int a = fullIds[i - 1], b = fullIds[i];
			if (nDim[a] == nDim[b]) walked += Math.sqrt(distSq(nx[a], ny[a], nz[a], nx[b], ny[b], nz[b]));
		}

		// In-place stair-corner elimination followed by collinear compaction inside scratchPathBuf.
		int walkCount = 0;
		for (int i = 0; i < fullCount; i++) {
			int p = fullIds[i];
			if (walkCount >= 2 && stairCorner(fullIds[walkCount - 2], fullIds[walkCount - 1], p)
					&& (nHazardMask[fullIds[walkCount - 1]] & 1) == 0) {
				walkCount--;
			}
			fullIds[walkCount++] = p;
		}
		int compactCount = 0;
		for (int i = 0; i < walkCount; i++) {
			int p = fullIds[i];
			if (compactCount >= 2) {
				int a = fullIds[compactCount - 2], b = fullIds[compactCount - 1];
				if (nDim[a] == nDim[p] && nDim[b] == nDim[p]
						&& distSq(nx[a], ny[a], nz[a], nx[p], ny[p], nz[p]) <= 16.0D) {
					int bax = nx[b] - nx[a], bay = ny[b] - ny[a], baz = nz[b] - nz[a];
					int pbx = nx[p] - nx[b], pby = ny[p] - ny[b], pbz = nz[p] - nz[b];
					if (bax * pbz == baz * pbx && bay * pbx == bax * pby && bay * pbz == baz * pby
							&& bax * pbx + bay * pby + baz * pbz > 0) {
						compactCount--;
					}
				}
			}
			fullIds[compactCount++] = p;
		}

		Point[] outPoints = new Point[compactCount];
		for (int i = 0; i < compactCount; i++) {
			int id = fullIds[i];
			outPoints[i] = new Point(dims.get(nDim[id]), nx[id], ny[id], nz[id]);
		}
		Set<String> risks;
		if (hazardUnion == 0 && extraRisks == null) {
			risks = Set.of();
		} else {
			Set<String> set = new LinkedHashSet<>();
			for (int i = 0; i < KNOWN_HAZARDS.length; i++) {
				if ((hazardUnion & (1 << i)) != 0) set.add(KNOWN_HAZARDS[i]);
			}
			if (extraRisks != null) set.addAll(extraRisks);
			risks = Set.copyOf(set);
		}
		return new Path(List.of(outPoints), walked, risks, join ? joined : 0.0D);
	}

	private static void heapPush3(int[] nodes, double[] prios, double[] gs, int pos, int node, double prio, double g) {
		while (pos > 0) {
			int parent = (pos - 1) >>> 1;
			if (prio >= prios[parent]) break;
			nodes[pos] = nodes[parent];
			prios[pos] = prios[parent];
			gs[pos] = gs[parent];
			pos = parent;
		}
		nodes[pos] = node;
		prios[pos] = prio;
		gs[pos] = g;
	}

	private static int heapPop3(int[] nodes, double[] prios, double[] gs, int size) {
		int newSize = size - 1;
		if (newSize == 0) return 0;
		int movedNode = nodes[newSize];
		double movedPrio = prios[newSize];
		double movedG = gs[newSize];
		int pos = 0;
		int half = newSize >>> 1;
		while (pos < half) {
			int child = (pos << 1) + 1;
			int right = child + 1;
			if (right < newSize && prios[right] < prios[child]) child = right;
			if (movedPrio <= prios[child]) break;
			nodes[pos] = nodes[child];
			prios[pos] = prios[child];
			gs[pos] = gs[child];
			pos = child;
		}
		nodes[pos] = movedNode;
		prios[pos] = movedPrio;
		gs[pos] = movedG;
		return newSize;
	}

	private boolean stairCorner(int a, int b, int p) {
		if (nDim[a] != nDim[b] || nDim[b] != nDim[p]) return false;
		boolean up = nx[a] == nx[b] && nz[a] == nz[b] && ny[b] == ny[a] + 1 && ny[p] == ny[b]
				&& Math.abs(nx[p] - nx[b]) + Math.abs(nz[p] - nz[b]) == 1;
		boolean down = ny[a] == ny[b] && Math.abs(nx[a] - nx[b]) + Math.abs(nz[a] - nz[b]) == 1
				&& nx[p] == nx[b] && nz[p] == nz[b] && ny[p] == ny[b] - 1;
		return up || down;
	}

	static boolean stairCorner(Point a, Point b, Point p) {
		if (!a.dimension.equals(b.dimension) || !b.dimension.equals(p.dimension)) return false;
		boolean up = a.x == b.x && a.z == b.z && b.y == a.y + 1 && p.y == b.y && Math.abs(p.x - b.x) + Math.abs(p.z - b.z) == 1;
		boolean down = a.y == b.y && Math.abs(a.x - b.x) + Math.abs(a.z - b.z) == 1 && p.x == b.x && p.z == b.z && p.y == b.y - 1;
		return up || down;
	}

	private static double joinCost(int fx, int fy, int fz, int ex, int ey, int ez, boolean join) {
		if (!join) {
			if (ey != fy) return Double.POSITIVE_INFINITY;
			double d2 = distSq(fx, fy, fz, ex, ey, ez);
			return d2 <= 4.0D ? Math.sqrt(d2) : Double.POSITIVE_INFINITY;
		}
		double across = Math.hypot(ex - fx, ez - fz);
		int floors = Math.abs(ey - fy);
		if (across > JOIN_REACH || floors > JOIN_FLOORS) return Double.POSITIVE_INFINITY;
		return JOIN_WEIGHT * across + JOIN_FLOOR_COST * floors;
	}

	/** The cost of starting the route at entry: on it (within 2, same floor) or, for a join, a weighted short leg to it. */
	static double joinCost(Point from, Point entry, boolean join) {
		if (!from.dimension.equals(entry.dimension)) return Double.POSITIVE_INFINITY;
		return joinCost(from.x, from.y, from.z, entry.x, entry.y, entry.z, join);
	}

	/**
	 * The route as saved with the world: the newest maxFootsteps footsteps (oldest first) as flat [dimension, x, y, z]
	 * rows, the links between kept footsteps as index pairs, and their hazards. dims collects the dimension names.
	 */
	JsonObject write(int maxFootsteps, List<String> dimsOut) {
		StringBuilder text = new StringBuilder("{");
		writeTo(text, maxFootsteps, dimsOut);
		return com.google.gson.JsonParser.parseString(text.append('}').toString()).getAsJsonObject();
	}

	/**
	 * Appends the saved route (see write) as the "footsteps", "links" and "hazards" members of an open JSON object. A
	 * full route is about 300,000 numbers; appended as text they cost no boxed tree on the server thread.
	 */
	void writeTo(StringBuilder out, int maxFootsteps, List<String> dimsOut) {
		int keptCount = Math.min(nodeCount, maxFootsteps);
		int[] keptIds = new int[keptCount];
		int skip = nodeCount - keptCount;
		int cur = lruHead;
		for (int i = 0; i < skip && cur >= 0; i++) cur = nLruNext[cur];
		int[] idToSlot = new int[nodeCount];
		Arrays.fill(idToSlot, -1);
		int kept = 0;
		out.append("\"footsteps\":[");
		for (; kept < keptCount && cur >= 0; kept++, cur = nLruNext[cur]) {
			keptIds[kept] = cur;
			idToSlot[cur] = kept;
			String dName = dims.get(nDim[cur]);
			int d = dimsOut.indexOf(dName);
			if (d < 0) { d = dimsOut.size(); dimsOut.add(dName); }
			if (kept > 0) out.append(',');
			out.append(d).append(',').append(nx[cur]).append(',').append(ny[cur]).append(',').append(nz[cur]);
		}
		out.append("],\"links\":[");
		boolean first = true;
		for (int i = 0; i < kept; i++) {
			for (int e = nFirstEdge[keptIds[i]]; e >= 0; e = eNext[e]) {
				int toSlot = idToSlot[eTarget[e]];
				if (toSlot < 0) continue;
				if (!first) out.append(',');
				out.append(i).append(',').append(toSlot);
				first = false;
			}
		}
		out.append("],\"hazards\":[");
		first = true;
		for (int i = 0; i < kept; i++) {
			int id = keptIds[i];
			int mask = nHazardMask[id] & 0xFF;
			if (mask != 0) {
				for (int h = 0; h < KNOWN_HAZARDS.length; h++) {
					if ((mask & (1 << h)) == 0) continue;
					if (!first) out.append(',');
					jsonString(out.append('[').append(i).append(','), KNOWN_HAZARDS[h]).append(']');
					first = false;
				}
			}
			if (extraHazards != null) {
				LinkedHashSet<String> extra = extraHazards.get(id);
				if (extra != null) for (String h : extra) {
					if (!first) out.append(',');
					jsonString(out.append('[').append(i).append(','), h).append(']');
					first = false;
				}
			}
		}
		out.append(']');
	}

	/** A JSON string exactly as Gson's JsonWriter writes it (not HTML-safe), so saved files keep the same bytes. */
	static StringBuilder jsonString(StringBuilder out, String value) {
		out.append('"');
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			switch (c) {
				case '"' -> out.append("\\\"");
				case '\\' -> out.append("\\\\");
				case '\t' -> out.append("\\t");
				case '\b' -> out.append("\\b");
				case '\n' -> out.append("\\n");
				case '\r' -> out.append("\\r");
				case '\f' -> out.append("\\f");
				case '\u2028' -> out.append("\\u2028");
				case '\u2029' -> out.append("\\u2029");
				default -> {
					if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
					else out.append(c);
				}
			}
		}
		return out.append('"');
	}

	/** Adds a saved route (see write); the next footstep starts a new walk, never a link from the last saved one. */
	void read(JsonObject in, List<String> dimsIn) {
		List<Point> steps = readPoints(in.getAsJsonArray("footsteps"), dimsIn);
		int[] ids = new int[steps.size()];
		for (int i = 0; i < steps.size(); i++) {
			Point p = steps.get(i);
			int dId = dimId(p.dimension, true);
			int id = findNode(dId, p.x, p.y, p.z);
			if (id < 0) id = addNode(dId, p.x, p.y, p.z);
			ids[i] = id;
		}
		JsonArray links = in.getAsJsonArray("links");
		for (int i = 0; i + 1 < links.size(); i += 2) {
			addDirectedEdge(ids[links.get(i).getAsInt()], ids[links.get(i + 1).getAsInt()]);
		}
		for (var e : in.getAsJsonArray("hazards")) {
			JsonArray m = e.getAsJsonArray();
			markId(ids[m.get(0).getAsInt()], m.get(1).getAsString());
		}
		disconnect();
		version++;
	}

	/** Appends a point as its 4 numbers [dimension, x, y, z], without brackets; dims collects the dimension names. */
	static StringBuilder writePoint(StringBuilder out, Point p, List<String> dims) {
		int d = dims.indexOf(p.dimension);
		if (d < 0) { d = dims.size(); dims.add(p.dimension); }
		return out.append(d).append(',').append(p.x).append(',').append(p.y).append(',').append(p.z);
	}

	static List<Point> readPoints(JsonArray flat, List<String> dims) {
		if (flat.size() % 4 != 0) throw new IllegalArgumentException("footsteps are not [dimension, x, y, z] rows");
		List<Point> out = new ArrayList<>(flat.size() / 4);
		for (int i = 0; i < flat.size(); i += 4) {
			out.add(new Point(dims.get(flat.get(i).getAsInt()), flat.get(i + 1).getAsInt(), flat.get(i + 2).getAsInt(), flat.get(i + 3).getAsInt()));
		}
		return out;
	}

	/**
	 * Remembered footsteps straight above from (same column, at most maxRise higher) whose walked way on to the target is
	 * shorter than from's by more than the climb to them plus margin: the stair seen overhead through a gap a later tunnel
	 * opened, reached by pillaring instead of walking the loop round to it. Best saving first; skip lists points to leave out.
	 */
	public List<Point> columnShortcuts(Point from, Point target, int maxRise, double margin, Set<Point> skip) {
		int fromDim = dimId(from.dimension, false);
		if (fromDim < 0) return List.of();
		int[] aboveIds = new int[Math.max(1, maxRise)];
		int aboveCount = 0;
		for (int dy = 1; dy <= maxRise; dy++) {
			int id = findNode(fromDim, from.x, from.y + dy, from.z);
			if (id >= 0 && (skip == null || skip.isEmpty() || !skip.contains(new Point(from.dimension, from.x, from.y + dy, from.z)))) {
				if (aboveCount == aboveIds.length) aboveIds = Arrays.copyOf(aboveIds, aboveIds.length << 1);
				aboveIds[aboveCount++] = id;
			}
		}
		if (aboveCount == 0) return List.of();
		int targetDim = dimId(target.dimension, false);
		int end = nearestId(targetDim, target.x, target.y, target.z, 2.5D, null);
		if (end < 0) return List.of();

		int n = nodeCount;
		int[] inFirst = new int[n];
		Arrays.fill(inFirst, -1);
		int[] inSource = new int[edgeCount];
		int[] inNext = new int[edgeCount];
		int inCount = 0;
		for (int u = 0; u < n; u++) {
			for (int e = nFirstEdge[u]; e >= 0; e = eNext[e]) {
				int v = eTarget[e];
				inSource[inCount] = u;
				inNext[inCount] = inFirst[v];
				inFirst[v] = inCount++;
			}
		}

		double[] toEnd = new double[n];
		Arrays.fill(toEnd, Double.POSITIVE_INFINITY);
		int[] heapNodes = new int[Math.min(Math.max(16, n), 64)];
		double[] heapCosts = new double[heapNodes.length];
		int heapSize = 0;
		toEnd[end] = 0.0D;
		heapPush(heapNodes, heapCosts, heapSize++, end, 0.0D);
		while (heapSize > 0) {
			int at = heapNodes[0];
			double costAt = heapCosts[0];
			heapSize = heapPop(heapNodes, heapCosts, heapSize);
			if (costAt > toEnd[at]) continue;
			int atDim = nDim[at], ax = nx[at], ay = ny[at], az = nz[at];
			for (int e = inFirst[at]; e >= 0; e = inNext[e]) {
				int prev = inSource[e];
				double step = nDim[prev] == atDim ? Math.sqrt(distSq(nx[prev], ny[prev], nz[prev], ax, ay, az)) : 8.0D;
				double cost = costAt + step;
				if (cost >= toEnd[prev]) continue;
				toEnd[prev] = cost;
				if (heapSize == heapNodes.length) {
					heapNodes = Arrays.copyOf(heapNodes, heapNodes.length << 1);
					heapCosts = Arrays.copyOf(heapCosts, heapCosts.length << 1);
				}
				heapPush(heapNodes, heapCosts, heapSize++, prev, cost);
			}
		}

		double here = walkedFrom(fromDim, from.x, from.y, from.z, toEnd);
		if (!Double.isFinite(here)) return List.of();
		record Saving(Point at, double saved) {}
		List<Saving> found = new ArrayList<>();
		for (int i = 0; i < aboveCount; i++) {
			int id = aboveIds[i];
			double saved = here - walkedFrom(fromDim, nx[id], ny[id], nz[id], toEnd) - (ny[id] - from.y);
			if (saved > margin) found.add(new Saving(new Point(from.dimension, nx[id], ny[id], nz[id]), saved));
		}
		found.sort(Comparator.comparingDouble(Saving::saved).reversed());
		List<Point> out = new ArrayList<>(found.size());
		for (Saving s : found) out.add(s.at());
		return out;
	}

	/** The walked cost from a standing point to the search's end, joining the route as path() does (same height, within 2). */
	private double walkedFrom(int dId, int fx, int fy, int fz, double[] toEnd) {
		double best = Double.POSITIVE_INFINITY;
		Long2IntOpenHashMap buckets = spatialBuckets.get(dId);
		int bx0 = (fx - 2) >> 2, bx1 = (fx + 2) >> 2;
		int by = fy >> 2;
		int bz0 = (fz - 2) >> 2, bz1 = (fz + 2) >> 2;
		for (int bx = bx0; bx <= bx1; bx++) {
			for (int bz = bz0; bz <= bz1; bz++) {
				int head = buckets.get(packPos(bx, by, bz));
				for (int cur = head; cur >= 0; cur = nNextSpatial[cur]) {
					if (ny[cur] != fy) continue;
					double rest = toEnd[cur];
					if (!Double.isFinite(rest)) continue;
					double d2 = distSq(fx, fy, fz, nx[cur], ny[cur], nz[cur]);
					if (d2 <= 4.0D) {
						double total = Math.sqrt(d2) + rest;
						if (total < best) best = total;
					}
				}
			}
		}
		return best;
	}

	private int nearestId(int dId, int x, int y, int z, double limit, boolean[] avoided) {
		int exact = findNode(dId, x, y, z);
		if (exact >= 0 && (avoided == null || !avoided[exact])) return exact;
		if (dId < 0) return -1;
		Long2IntOpenHashMap buckets = spatialBuckets.get(dId);
		double bestSq = limit * limit;
		int best = -1;
		int bx0 = (int) Math.floor(x - limit) >> 2, bx1 = (int) Math.floor(x + limit) >> 2;
		int by0 = (int) Math.floor(y - limit) >> 2, by1 = (int) Math.floor(y + limit) >> 2;
		int bz0 = (int) Math.floor(z - limit) >> 2, bz1 = (int) Math.floor(z + limit) >> 2;
		for (int bx = bx0; bx <= bx1; bx++) {
			for (int by = by0; by <= by1; by++) {
				for (int bz = bz0; bz <= bz1; bz++) {
					int head = buckets.get(packPos(bx, by, bz));
					for (int cur = head; cur >= 0; cur = nNextSpatial[cur]) {
						if (avoided != null && avoided[cur]) continue;
						double d2 = distSq(nx[cur], ny[cur], nz[cur], x, y, z);
						if (d2 < bestSq) {
							bestSq = d2;
							best = cur;
						}
					}
				}
			}
		}
		return best;
	}

	private static void heapPush(int[] nodes, double[] costs, int pos, int node, double cost) {
		while (pos > 0) {
			int parent = (pos - 1) >>> 1;
			if (cost >= costs[parent]) break;
			nodes[pos] = nodes[parent];
			costs[pos] = costs[parent];
			pos = parent;
		}
		nodes[pos] = node;
		costs[pos] = cost;
	}

	private static int heapPop(int[] nodes, double[] costs, int size) {
		int newSize = size - 1;
		if (newSize == 0) return 0;
		int movedNode = nodes[newSize];
		double movedCost = costs[newSize];
		int pos = 0;
		int half = newSize >>> 1;
		while (pos < half) {
			int child = (pos << 1) + 1;
			int right = child + 1;
			if (right < newSize && costs[right] < costs[child]) child = right;
			if (movedCost <= costs[child]) break;
			nodes[pos] = nodes[child];
			costs[pos] = costs[child];
			pos = child;
		}
		nodes[pos] = movedNode;
		costs[pos] = movedCost;
		return newSize;
	}
}
