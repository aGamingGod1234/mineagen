package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.world.phys.Vec3;

/**
 * fight_until passes over mobs a sword approach found out of reach until either moves {@link #MOVED} blocks or the mob
 * hurts the body. Bow volleys and blaze fights are never marked: out of sword reach is normal there.
 */
final class UnreachableTargets {
	/** How far the mob or the body moves (blocks) before the mob is tried again. */
	static final double MOVED = 3.0D;
	private static final Set<String> CODES = Set.of("TARGET_UNREACHABLE", "NO_SEEN_ROUTE");

	private record Mark(Vec3 mob, Vec3 body, int tick) {}

	private final Map<UUID, Mark> marks = new HashMap<>();
	private int failed;
	private int readmitted;

	/** An engagement ended; marks a sword approach's mob (not a blaze) whose search found no spot in reach. */
	boolean failed(UUID id, String code, boolean melee, boolean blaze, Vec3 mob, Vec3 body, int tick) {
		if (!melee || blaze || id == null || !CODES.contains(code)) return false;
		marks.put(id, new Mark(mob, body, tick));
		failed++;
		return true;
	}

	/** Whether the mob is still passed over; the mark drops once either moved {@link #MOVED} or the mob hurt the body. */
	boolean passedOver(UUID id, Vec3 mob, Vec3 body, int hurtTick) {
		Mark mark = marks.get(id);
		if (mark == null) return false;
		if (hurtTick > mark.tick() || mob.distanceTo(mark.mob()) >= MOVED || body.distanceTo(mark.body()) >= MOVED) {
			marks.remove(id);
			readmitted++;
			return false;
		}
		return true;
	}

	/** Whether a remembered sighting is skipped: the mob is out of view, so only the body's move is checked. */
	boolean skipsSighting(UUID id, Vec3 body) {
		Mark mark = marks.get(id);
		if (mark == null) return false;
		if (body.distanceTo(mark.body()) >= MOVED) {
			marks.remove(id);
			readmitted++;
			return false;
		}
		return true;
	}

	/** Whether a mark stands (no position check). */
	boolean marked(UUID id) {
		return marks.containsKey(id);
	}

	int failures() {
		return failed;
	}

	int readmitted() {
		return readmitted;
	}
}
