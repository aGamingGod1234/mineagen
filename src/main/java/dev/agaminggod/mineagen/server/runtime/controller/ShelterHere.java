package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.Switches;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;

/**
 * A shelter the AI ordered goes up where the body can stand. When the asked cell cannot be stood in or reached and the body is
 * a step or two from it, the walls go round the nearest cell with a whole block for a floor, mostly the one it stands in. Where
 * a wall has no ground under it, the floor is laid out from the block underfoot first. Switch build.shelterHere.
 */
final class ShelterHere {
	/** Farther than this from the asked cell it is another place, and the order ends as before. */
	static final double OFF_ASKED = 3.0D;
	/** Looks at a wall cell before its missing floor is laid. */
	static final int LAY_AFTER = 20;
	static final long LAY_MS = 20_000L;

	/** How a walk ends that finds no way, as against one stopped by a hit, the time or lava. */
	private static final Set<String> NO_WAY = Set.of("NO_STANDABLE_PATH", "NO_SEEN_ROUTE", "REACHED_FRONTIER", "NO_PATH", "PATH_LIMIT_REACHED", "PATH_BLOCKED");

	/** The cell the AI asked for, once the walls go up somewhere else. */
	BlockPos asked;
	/** Wall cells whose floor was tried, each once. */
	final Set<BlockPos> tried = new HashSet<>();
	/** The floor being laid. */
	ServerController laying;
	/** Why a floor could not be laid, for the answer. */
	String unlaid = "";

	private ShelterHere() {
	}

	/** Null with build.shelterHere off. */
	static ShelterHere of() {
		return Switches.get("build.shelterHere") ? new ShelterHere() : null;
	}

	static boolean noWay(String reasonCode) {
		return NO_WAY.contains(reasonCode);
	}

	/** Where to stand instead of {@code asked}: the nearest cell to the body with a whole floor and room for it, or null. */
	static BlockPos cell(BlockPos asked, double x, double y, double z, Predicate<BlockPos> floor, Predicate<BlockPos> free) {
		double dx = x - asked.getX() - 0.5D, dy = y - asked.getY(), dz = z - asked.getZ() - 0.5D;
		if (dx * dx + dy * dy + dz * dz > OFF_ASKED * OFF_ASKED) return null;
		BlockPos feet = BlockPos.containing(x, y + 0.2D, z), best = null;
		double nearest = Double.MAX_VALUE;
		for (BlockPos at : BlockPos.betweenClosed(feet.offset(-1, -1, -1), feet.offset(1, 1, 1))) {
			if (at.equals(asked) || !floor.test(at.below()) || !free.test(at) || !free.test(at.above())) continue;
			double away = Math.hypot(at.getX() + 0.5D - x, at.getZ() + 0.5D - z) + 2.0D * Math.abs(at.getY() - y);
			if (away >= nearest) continue;
			nearest = away;
			best = at.immutable();
		}
		return best;
	}
}
