package dev.agaminggod.mineagen.client.pov;

import java.util.ArrayDeque;

/**
 * Where the takeover camera puts the agent's body, fed by the per-tick pose stream, not vanilla's lagged tracking.
 * One position is consumed per client tick; one may stay buffered so bunched arrivals don't stall and double-step.
 */
public final class PovBodyPosition {
	/** A burst beyond this (a server hiccup) is skipped rather than replayed late. */
	static final int MAX_PENDING = 4;

	public record Position(double x, double y, double z) {
	}

	private final ArrayDeque<Position> pending = new ArrayDeque<>();

	public void accept(double x, double y, double z) {
		if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) return;
		pending.addLast(new Position(x, y, z));
		while (pending.size() > MAX_PENDING) pending.pollFirst();
	}

	/** Null keeps the current position (nothing new arrived). */
	public Position next() {
		Position next = pending.pollFirst();
		// Keep at most one in reserve: more means the view fell behind, so catch up now.
		while (pending.size() > 1) next = pending.pollFirst();
		return next;
	}

	public int pending() {
		return pending.size();
	}

	public void reset() {
		pending.clear();
	}
}
