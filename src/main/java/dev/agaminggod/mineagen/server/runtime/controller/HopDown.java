package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.LocalPathfinder;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * travel.hopDown (off): a trip that finds no way on without a harmless drop does what a player does at such a brink. It sneaks
 * to the edge, looks down, and takes a drop of four or five blocks onto firm seen ground: half a heart or a heart.
 */
final class HopDown {
	/** Deepest drop taken; vanilla costs a point of health for each block past the third. */
	static final int MAX_DROP = 5;
	static final int MAX_HOPS = 4;
	static final int MAX_PEEKS = 6;
	/** Steps to an edge worth looking over. */
	static final int EDGE_STEPS = 6;
	/** Standing cells in reach of the landing that show it is no pit. */
	static final int ROOM = 16;
	/** Crouched ticks at an edge: over the lip, then a look at the bottom. */
	static final int PEEK_TICKS = 20;
	/** The trip must come this much closer before it asks again. */
	static final double GAIN = 2.0D;

	enum Step { SEARCH, WALK, PEEK }

	/** A standing cell, and the way off it whose bottom has not been seen. */
	record Edge(GridPosition from, int dx, int dz) {
		float yaw() { return (float) Math.toDegrees(Math.atan2(-dx, dz)); }
	}

	private final Set<Edge> peeked = new HashSet<>();
	private int hops, peeks;
	private float lost;
	private double spentLeft = Double.NaN;
	private boolean falling, fell;
	Step step = Step.SEARCH;
	Edge edge;
	int ticks;
	TravelCheckpoints.WalkingSearch search;
	ServerNavigationController walk;

	static boolean enabled() {
		return Boolean.TRUE.equals(dev.agaminggod.mineagen.server.Switches.get("travel.hopDown"));
	}

	/** Whether the body can afford the deepest hop, and the trip has not already asked from about here. */
	boolean mayStart(float health, double left) {
		return hops < MAX_HOPS && health - damage(MAX_DROP) >= ThreatPerception.HOP_HEALTH_LEFT && lost + damage(MAX_DROP) <= ThreatPerception.HOP_HEALTH_SPENT
				&& !(left > spentLeft - GAIN);
	}

	void start() {
		step = Step.SEARCH;
		search = null;
		edge = null;
	}

	void cancel(net.minecraft.server.level.ServerPlayer player) {
		if (walk != null) walk.cancel(player);
		walk = null;
		step = Step.SEARCH;
		search = null;
	}

	/** Nothing down there helps: not asked again until the trip is closer. */
	void spent(double left) { spentLeft = Double.isNaN(spentLeft) ? left : Math.min(spentLeft, left); }

	void hops() {
		hops++;
		falling = true;
		fell = false;
	}

	/** Another leg began: from now on a fall is an accident again. */
	void landed() { falling = false; }

	/** Whether this loss is the fall the hop was taken for. One a leg: the next needs {@link #mayStart} again. */
	boolean takes(String source, boolean fromEntity, float loss) {
		if (!falling || fromEntity || !"fall".equals(source) || loss > damage(MAX_DROP) + 0.01F || lost + loss > ThreatPerception.HOP_HEALTH_SPENT + 0.01F) return false;
		lost += loss;
		falling = false;
		fell = true;
		return true;
	}

	/** True once after a hop that hurt: its leg ends there, so health is asked before another drop. */
	boolean fell() {
		boolean was = fell;
		fell = false;
		return was;
	}

	String report() {
		return hops == 0 ? "" : String.format(java.util.Locale.ROOT, "; hopped down %d time(s), %.1f health", hops, lost);
	}

	static float damage(int drop) { return Math.max(0, drop - LocalPathfinder.MAX_DROP_BLOCKS); }

	/** The next edge to look over, marked as looked over, or null. */
	Edge nextEdge(WalkabilityView world, GridPosition feet, double targetX, double targetY, double targetZ) {
		if (peeks >= MAX_PEEKS) return null;
		Edge next = pickEdge(world, feet, targetX, targetY, targetZ, peeked::contains);
		if (next == null) return null;
		peeks++;
		peeked.add(next);
		return next;
	}

	/** Nearest walkable edge whose bottom is unseen, those toward the target first; away from it only when the target is below. */
	static Edge pickEdge(WalkabilityView world, GridPosition feet, double targetX, double targetY, double targetZ, Predicate<Edge> skip) {
		Edge best = null;
		double bestScore = Double.POSITIVE_INFINITY;
		boolean below = Double.isFinite(targetY) && targetY < feet.y() - LocalPathfinder.MAX_DROP_BLOCKS;
		double bearing = Math.atan2(targetZ - feet.z() - 0.5D, targetX - feet.x() - 0.5D);
		for (GridPosition from : SafeStep.reachable(world, feet, EDGE_STEPS, 80, 1).keySet()) {
			double walked = Math.abs(from.x() - feet.x()) + Math.abs(from.z() - feet.z());
			for (int[] way : new int[][] {{1, 0}, {-1, 0}, {0, 1}, {0, -1}}) {
				Edge edge = new Edge(from, way[0], way[1]);
				if (skip.test(edge) || !bottomUnseen(world, edge)) continue;
				double off = Math.abs(Math.toDegrees(Math.atan2(way[1], way[0]) - bearing)) % 360.0D;
				if (off > 180.0D) off = 360.0D - off;
				if (off > 100.0D && !below) continue;
				double score = walked + off / 30.0D;
				if (score < bestScore) {
					bestScore = score;
					best = edge;
				}
			}
		}
		return best;
	}

	/** Open ahead at body height, and nothing but seen air down to a cell the eye has not reached. */
	static boolean bottomUnseen(WalkabilityView world, Edge edge) {
		GridPosition ahead = edge.from().offset(edge.dx(), 0, edge.dz());
		if (world.cellAt(ahead) != WalkabilityView.Cell.CLEAR || world.cellAt(ahead.above()) != WalkabilityView.Cell.CLEAR) return false;
		for (int depth = 1; depth <= MAX_DROP + 1; depth++) {
			WalkabilityView.Cell cell = world.cellAt(ahead.below(depth));
			if (cell == WalkabilityView.Cell.UNLOADED) return true;
			if (cell != WalkabilityView.Cell.CLEAR) return false;
		}
		return false;
	}

	/** Not a pit: enough ground to stand on in reach of where the leg ends, or the leg ends at the target. */
	static boolean leadsOn(WalkabilityView world, TravelCheckpoints.Checkpoint next) {
		if (next.finalApproach()) return true;
		Map<GridPosition, GridPosition> around = SafeStep.reachable(world, next.feet(), 8, ROOM, LocalPathfinder.MAX_DROP_BLOCKS);
		return around.size() >= ROOM;
	}
}
