package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.PathNode;
import dev.agaminggod.mineagen.client.navigation.TraversalType;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.compat.McCompat;
import dev.agaminggod.mineagen.server.Switches;
import dev.agaminggod.mineagen.server.WorldMemory;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.entity.boss.enderdragon.phases.EnderDragonPhase;

/**
 * Hitting a landed dragon as a good player does (switch {@code end.neckStrike}): at its neck where that takes the full
 * sword hit too (26.3; it holds the head's box and is three times as wide), crouched where there is no room to stand under
 * it, and beside the neck before the breath comes down in front of the head. Off, the fight plays as it did.
 */
public final class DragonNeck {
	/** Eyes of a crouching player above its feet. */
	static final double CROUCH_EYE = 1.27D;
	/** Cells round the neck looked through for ground to walk up to while no spot to hit from is seen. */
	static final int APPROACH_RADIUS = 9;
	/** Ground gained has to be worth a walk. */
	static final double APPROACH_GAIN = 2.0D;
	/** A route may start in a contact or breath zone and leave it, no more. */
	static final int LEAVING_NODES = 3;
	/** A strike's own word on where the body stands holds this many ticks. */
	static final int STANDS_TICKS = 3;

	private static final Map<ServerPlayer, Long> STRIKING = WorldMemory.perBody();

	private DragonNeck() { }

	static boolean on() { return Switches.get("end.neckStrike"); }

	/** What to swing at on a perched dragon: its neck where that takes the full hit, else the part asked for. */
	static Entity part(Entity strike) {
		EnderDragon dragon = DragonPerchSafety.perched(strike);
		if (dragon == null || !McCompat.dragonNeckTakesFullHit()) return strike;
		for (EnderDragonPart part : dragon.getSubEntities()) if ("neck".equals(part.name)) return part;
		return strike;
	}

	/** It roars for 2 s before it breathes, its head held where it is: the time to step beside its neck. */
	static boolean roaring(EnderDragon dragon) {
		return dragon.getPhaseManager().getCurrentPhase().getPhase() == EnderDragonPhase.SITTING_ATTACKING;
	}

	/** It turns to face the player. */
	static boolean scanning(EnderDragon dragon) {
		return dragon.getPhaseManager().getCurrentPhase().getPhase() == EnderDragonPhase.SITTING_SCANNING;
	}

	/** The strike has the body and knows where the breath is. */
	static void striking(ServerPlayer player) { STRIKING.put(player, player.level().getGameTime()); }

	/** The breath reflex leaves a body be that stands clear of a cloud which does not grow, at the dragon's neck. */
	public static boolean standsClear(ServerPlayer player, AreaEffectCloud cloud) {
		if (!on()) return false;
		Long at = STRIKING.get(player);
		return at != null && player.level().getGameTime() - at <= STANDS_TICKS && cloud.getRadiusPerTick() <= 0.0F
				&& clear(Math.hypot(player.getX() - cloud.getX(), player.getZ() - cloud.getZ()), cloud.getRadius());
	}

	/** Vanilla measures the body's centre against the radius; the rest is a step's drift. */
	static boolean clear(double centreDistance, double radius) {
		return centreDistance > radius + DragonPerchSafety.LOW_CLOUD_MARGIN * 0.5D;
	}

	/** A route that goes into contact or breath on its way (leaving the one it starts in is fine). */
	static boolean crosses(List<PathNode> nodes, Predicate<GridPosition> unsafe) {
		int inside = 0;
		boolean out = false;
		for (PathNode node : nodes) {
			boolean bad = unsafe.test(node.position());
			if (bad && (out || ++inside > LEAVING_NODES)) return true;
			if (!bad) out = true;
		}
		return false;
	}

	/** Seen ground nearest the neck, to walk up to while no spot to hit from is in sight; empty when it gains nothing. */
	static Set<GridPosition> approach(WalkabilityView view, double x, int floorY, double z, double fromDistance, Predicate<GridPosition> unsafe) {
		List<GridPosition> seen = new ArrayList<>();
		int cx = (int) Math.floor(x), cz = (int) Math.floor(z);
		for (int dx = -APPROACH_RADIUS; dx <= APPROACH_RADIUS; dx++) for (int dz = -APPROACH_RADIUS; dz <= APPROACH_RADIUS; dz++) {
			if (dx * dx + dz * dz > APPROACH_RADIUS * APPROACH_RADIUS) continue;
			for (int y = floorY; y >= floorY - 6; y--) {
				GridPosition cell = new GridPosition(cx + dx, y, cz + dz);
				if (view.traversalAt(cell) != TraversalType.WALK) continue;
				if (!unsafe.test(cell)) seen.add(cell);
				break;
			}
		}
		if (seen.isEmpty()) return Set.of();
		Comparator<GridPosition> near = Comparator.comparingDouble(cell -> Math.hypot(cell.x() + 0.5D - x, cell.z() + 0.5D - z));
		seen.sort(near);
		double best = Math.hypot(seen.getFirst().x() + 0.5D - x, seen.getFirst().z() + 0.5D - z);
		if (best > fromDistance - APPROACH_GAIN) return Set.of();
		Set<GridPosition> goals = new LinkedHashSet<>();
		for (GridPosition cell : seen) if (Math.hypot(cell.x() + 0.5D - x, cell.z() + 0.5D - z) <= best + 1.5D) goals.add(cell);
		return goals;
	}
}
