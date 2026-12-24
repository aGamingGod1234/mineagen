package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.RouteMemory;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.perception.WalkedRoute;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * fight.huntHop: where a roof-asked enderman hunt would hand back NO_TARGET_SEEN, hop to known ground toward the last
 * sighting, else the last sound, else unhunted walked ground. Unseen cells are never aimed at: such hops rarely arrive.
 */
final class HuntHop {
	enum Kind { SIGHTING, SOUND, WALKED, SEEN }

	record Goal(Vec3 at, Kind kind) {}

	static final int MAX_HOPS = 6;
	/** fight.huntHopWide: hops that moved under STILL_MOVED blocks do not count against MAX_HOPS; all tries stop here. */
	static final int MAX_TRIES = 12;
	static final double STILL_MOVED = 2.0D;
	static final double ARRIVE = 3.0D;
	static final long WALK_MS = 15_000L;
	/** A cell toward a sighting counts only when it is this much nearer the sighting than the body is. */
	static final double CLOSER_BY = 4.0D;
	static final double SIGHTING_MIN = 4.0D;
	static final double SIGHTING_MAX = 24.0D;
	static final double SOUND_MIN = 8.0D;
	static final double SOUND_MAX = 16.0D;
	/** Within 45 degrees of the heard direction. */
	static final double SOUND_COS = Math.cos(Math.toRadians(45.0D));
	static final double WALKED_MIN = 12.0D;
	static final double WALKED_MAX = 24.0D;
	/** A walked cell this near a spot already hunted from is not new ground. */
	static final double HUNTED_APART = 8.0D;
	/** A failed goal keeps other goals this far off it. */
	static final double FAILED_APART = 3.0D;
	/** Height a hop may climb or drop: further up or down is a ledge or across a drop, and walks to one led into lava. */
	static final double MAX_DY = 4.0D;
	/** Seen lava this close (blocks, each axis) rules a cell out. */
	static final int LAVA_NEAR = 2;
	/** fight.hopShelterReturn: a standing shelter this near is walked back into. */
	static final double REUSE_RANGE = 16.0D;
	/** A heard enderman stays a lead this long after the sound (the hearing itself keeps it 5 s). */
	static final long HEARD_MS = 60_000L;
	private static final int SCAN_UP = 4;
	private static final int SCAN_DOWN = 6;
	private static final int HEADINGS = 32;

	private HuntHop() {
	}

	/** A built shelter is reused when it still stands and is this near. */
	static boolean reuse(boolean intact, double distance) {
		return intact && distance <= REUSE_RANGE;
	}

	/** Seen lava within LAVA_NEAR blocks of the feet, from two below the feet to two above the head's foot. */
	static boolean lavaNear(MinecraftNavigationWorld.StateRead seen, BlockPos feet) {
		for (int dx = -LAVA_NEAR; dx <= LAVA_NEAR; dx++)
			for (int dz = -LAVA_NEAR; dz <= LAVA_NEAR; dz++)
				for (int dy = -LAVA_NEAR; dy <= LAVA_NEAR; dy++)
					if (TravelBuilder.lava(seen.at(feet.getX() + dx, feet.getY() + dy, feet.getZ() + dz))) return true;
		return false;
	}

	/**
	 * The next hop goal, or null: the known cell nearest a sighting, else farthest along a heard sound within 45 degrees,
	 * else a walked (then seen) cell farthest from spots already hunted from. Failed goals are skipped.
	 */
	static Goal pick(Vec3 from, Vec3 sighting, Vec3 heard, List<Vec3> floors, List<Vec3> walked, List<Vec3> huntedFrom, List<Vec3> failed) {
		return pick(from, sighting, heard, floors, walked, huntedFrom, failed, huntedFrom.isEmpty() ? from.y : huntedFrom.get(0).y);
	}

	/** As above, every goal within MAX_DY of {@code baseY} (the first spot hunted from), so chained hops cannot drift. */
	static Goal pick(Vec3 from, Vec3 sighting, Vec3 heard, List<Vec3> floors, List<Vec3> walked, List<Vec3> huntedFrom, List<Vec3> failed, double baseY) {
		List<Vec3> known = new ArrayList<>(walked);
		known.addAll(floors);
		known.removeIf(cell -> Math.abs(cell.y - from.y) > MAX_DY || Math.abs(cell.y - baseY) > MAX_DY || near(cell, failed, FAILED_APART));
		if (sighting != null && flat(from, sighting) > ARRIVE) {
			double toSighting = flat(from, sighting);
			Vec3 best = null;
			double bestScore = Double.MAX_VALUE;
			for (Vec3 cell : known) {
				double away = flat(from, cell), left = flat(cell, sighting);
				if (away < SIGHTING_MIN || away > SIGHTING_MAX || left > toSighting - CLOSER_BY) continue;
				double score = left + away * 1.0E-3D;
				if (score < bestScore) { bestScore = score; best = cell; }
			}
			if (best != null) return new Goal(best, Kind.SIGHTING);
		}
		if (heard != null && flat(from, heard) > 1.0D) {
			double dx = heard.x - from.x, dz = heard.z - from.z, length = Math.hypot(dx, dz);
			Vec3 best = null;
			double bestAlong = -Double.MAX_VALUE;
			for (Vec3 cell : known) {
				double away = flat(from, cell);
				if (away < SOUND_MIN || away > SOUND_MAX) continue;
				double along = ((cell.x - from.x) * dx + (cell.z - from.z) * dz) / length;
				if (along / away < SOUND_COS) continue;
				if (along > bestAlong) { bestAlong = along; best = cell; }
			}
			if (best != null) return new Goal(best, Kind.SOUND);
		}
		Vec3 walkedGoal = newGround(from, walked, huntedFrom, failed, baseY);
		if (walkedGoal != null) return new Goal(walkedGoal, Kind.WALKED);
		Vec3 seenGoal = newGround(from, floors, huntedFrom, failed, baseY);
		return seenGoal == null ? null : new Goal(seenGoal, Kind.SEEN);
	}

	/** Why no new ground was left: cells 12-24 blocks off, then how many height, hunted spots and failed goals removed. */
	static String emptyPool(Vec3 from, List<Vec3> floors, List<Vec3> walked, List<Vec3> huntedFrom, List<Vec3> failed, double baseY) {
		int[] counts = new int[5];
		for (int list = 0; list < 2; list++) {
			for (Vec3 cell : list == 0 ? walked : floors) {
				double away = flat(from, cell);
				if (away < WALKED_MIN || away > WALKED_MAX) continue;
				counts[list]++;
				if (Math.abs(cell.y - from.y) > MAX_DY || Math.abs(cell.y - baseY) > MAX_DY) counts[2]++;
				else if (near(cell, huntedFrom, HUNTED_APART)) counts[3]++;
				else if (near(cell, failed, FAILED_APART)) counts[4]++;
			}
		}
		return String.format(java.util.Locale.ROOT, "walked %d, seen floor %d at 12-24 blocks; %d off in height, %d near spots hunted from, %d near failed goals",
				counts[0], counts[1], counts[2], counts[3], counts[4]);
	}

	private static Vec3 newGround(Vec3 from, List<Vec3> cells, List<Vec3> huntedFrom, List<Vec3> failed, double baseY) {
		Vec3 best = null;
		double bestScore = Double.MAX_VALUE;
		for (Vec3 cell : cells) {
			double away = flat(from, cell);
			if (away < WALKED_MIN || away > WALKED_MAX || Math.abs(cell.y - from.y) > MAX_DY
					|| Math.abs(cell.y - baseY) > MAX_DY || near(cell, failed, FAILED_APART)
					|| near(cell, huntedFrom, HUNTED_APART)) continue;
			double farthest = Double.MAX_VALUE;
			for (Vec3 spot : huntedFrom) farthest = Math.min(farthest, flat(spot, cell));
			double score = -Math.floor(Math.min(farthest, 1_000.0D) / 8.0D) * 1_000.0D + away;
			if (score < bestScore) { bestScore = score; best = cell; }
		}
		return best;
	}

	static boolean near(Vec3 at, List<Vec3> spots, double within) {
		for (Vec3 spot : spots) if (flat(spot, at) < within) return true;
		return false;
	}

	static double flat(Vec3 a, Vec3 b) {
		return Math.hypot(a.x - b.x, a.z - b.z);
	}

	/** Feet positions of the body's own remembered footsteps within SIGHTING_MAX, away from seen lava. */
	static List<Vec3> walked(ServerPlayer player) {
		WalkedRoute.Point here = RouteMemory.point(player);
		var seen = SeenTerrain.of(player);
		List<Vec3> out = new ArrayList<>();
		for (WalkedRoute.Point step : RouteMemory.of(player).around(here, SIGHTING_MAX + 0.5D)) {
			if (lavaNear(seen::known, new BlockPos(step.x(), step.y(), step.z()))) continue;
			out.add(new Vec3(step.x() + 0.5D, step.y(), step.z() + 0.5D));
		}
		return out;
	}

	/** Seen standing points (sturdy top, two free cells above) 4 to 24 blocks out, away from seen lava. */
	static List<Vec3> floors(ServerPlayer player) {
		var seen = SeenTerrain.of(player);
		BlockPos feet = player.blockPosition();
		Set<Long> columns = new HashSet<>();
		List<Vec3> out = new ArrayList<>();
		for (double ring = SIGHTING_MIN; ring <= SIGHTING_MAX; ring += 2.0D) {
			for (int heading = 0; heading < HEADINGS; heading++) {
				double angle = heading * Math.PI * 2.0D / HEADINGS;
				int x = feet.getX() + (int) Math.round(-Math.sin(angle) * ring), z = feet.getZ() + (int) Math.round(Math.cos(angle) * ring);
				if (!columns.add(BlockPos.asLong(x, 0, z))) continue;
				for (int y = feet.getY() + SCAN_UP; y >= feet.getY() - SCAN_DOWN; y--) {
					BlockPos at = new BlockPos(x, y, z);
					BlockState ground = seen.known(x, y, z);
					if (ground == null || ground.getCollisionShape(player.level(), at).isEmpty()) continue;
					BlockState feetCell = seen.known(x, y + 1, z), headCell = seen.known(x, y + 2, z);
					if (feetCell != null && headCell != null && ground.isFaceSturdy(player.level(), at, Direction.UP)
							&& feetCell.getCollisionShape(player.level(), at.above()).isEmpty() && feetCell.getFluidState().isEmpty()
							&& headCell.getCollisionShape(player.level(), at.above(2)).isEmpty() && headCell.getFluidState().isEmpty()
							&& !lavaNear(seen::known, at.above()))
						out.add(new Vec3(x + 0.5D, y + 1, z + 0.5D));
					break;
				}
			}
		}
		return out;
	}
}
