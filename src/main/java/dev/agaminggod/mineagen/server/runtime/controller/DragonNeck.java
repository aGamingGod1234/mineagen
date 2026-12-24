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
	/** Breath this far past its edge from the neck still covers ground to hit from. */
	static final double BREATH_BESIDE = 6.0D;
	/** A cloud lies for 10 s after half a second's delay: no wait for a spot is longer than that and a turn of the head. */
	static final int WAIT_TICKS = 260;
	/** After the strike let go, the body stays low under the dragon this long at most. */
	static final int LOW_TICKS = 40;
	/** A strike's own word on where the body stands holds this many ticks. */
	static final int STANDS_TICKS = 3;

	private record Strike(long tick, EnderDragon dragon) { }

	private static final Map<ServerPlayer, Strike> STRIKING = WorldMemory.perBody();
	/** Bodies this class holds the sneak key of. */
	private static final Map<ServerPlayer, Boolean> HELD_LOW = WorldMemory.perBody();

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
	static void striking(ServerPlayer player, EnderDragon dragon) { STRIKING.put(player, new Strike(player.level().getGameTime(), dragon)); }

	/** What keeps the body from a spot goes away by itself: the head is still turning, or breath lies beside the neck. */
	static boolean passes(EnderDragon dragon, Entity strike, DragonPerchSafety.Zones zones, int waited) {
		return waited < WAIT_TICKS && (scanning(dragon) || breathBeside(zones.breath(), strike.getX(), strike.getZ()));
	}

	static boolean breathBeside(List<DragonPerchSafety.Circle> breath, double x, double z) {
		for (DragonPerchSafety.Circle c : breath) if (Math.hypot(x - c.x(), z - c.z()) <= c.radius() + BREATH_BESIDE) return true;
		return false;
	}

	/** Before the brink guard reads the keys: lifts the sneak {@link #staysLow} held last tick, so that it does not stick. */
	public static void liftLow(ServerPlayer player) {
		if (HELD_LOW.remove(player) != null) player.setShiftKeyDown(false);
	}

	/**
	 * Whoever moves the body just after a strike (a retreat, the next action, no action) does not stand it up or jump it
	 * into the head: it stays crouched, and on the ground, until it is out from under it.
	 */
	public static BrinkGuard.Keys staysLow(ServerPlayer player, BrinkGuard.Keys keys) {
		Strike last = STRIKING.get(player);
		if (last == null || !on() || !player.onGround() || last.dragon().isRemoved() || last.dragon().level() != player.level()
				|| player.level().getGameTime() - last.tick() > LOW_TICKS
				|| !DragonPerchSafety.zones(player, last.dragon(), true).crouch(player.getX(), player.getY(), player.getZ(), 0.1D)) return keys;
		if (!keys.sneak()) HELD_LOW.put(player, Boolean.TRUE);
		return new BrinkGuard.Keys(keys.forward(), keys.strafe(), true, keys.braced(), true, keys.lowerShield());
	}

	/** The breath reflex leaves a body be at the dragon's neck that stands clear of the nearest cloud, with none spreading. */
	public static boolean standsClear(ServerPlayer player, AreaEffectCloud cloud) {
		if (!on()) return false;
		Strike last = STRIKING.get(player);
		if (last == null || player.level().getGameTime() - last.tick() > STANDS_TICKS) return false;
		// The nearest by its edge: the others are further off, unless they spread.
		for (AreaEffectCloud other : player.level().getEntitiesOfClass(AreaEffectCloud.class, player.getBoundingBox().inflate(9.0D), AreaEffectCloud::isAlive))
			if (other.getRadiusPerTick() > 0.0F) return false;
		return cloud.getRadiusPerTick() <= 0.0F && clear(Math.hypot(player.getX() - cloud.getX(), player.getZ() - cloud.getZ()), cloud.getRadius());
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

	/** A step on the way no body makes under a dragon: a jump into its boxes, or a drop from where it has to crouch. */
	static boolean blockedStep(List<PathNode> nodes, DragonPerchSafety.Zones zones) {
		for (int i = 1; i < nodes.size(); i++) {
			GridPosition from = nodes.get(i - 1).position(), to = nodes.get(i).position();
			TraversalType how = nodes.get(i).traversal();
			boolean jumps = to.y() > from.y() || how == TraversalType.JUMP_UP || how == TraversalType.JUMP_GAP;
			if (jumps && (zones.risesCell(from) || zones.risesCell(to.offset(0, from.y() - to.y(), 0)))) return true;
			if (to.y() < from.y() && zones.crouch(from.x() + 0.5D, from.y(), from.z() + 0.5D, 0.35D)) return true;
		}
		return false;
	}

	/** Seen ground nearest the neck, to walk up to while no spot to hit from is in sight; empty when it gains nothing. */
	static Set<GridPosition> approach(WalkabilityView view, double x, int floorY, double z, double fromDistance, Predicate<GridPosition> unsafe) {
		// Nearest column first, and none further than what is worth the walk: most calls read a few cells.
		record Column(int x, int z, double distance) { }
		List<Column> columns = new ArrayList<>();
		int cx = (int) Math.floor(x), cz = (int) Math.floor(z);
		for (int dx = -APPROACH_RADIUS; dx <= APPROACH_RADIUS; dx++) for (int dz = -APPROACH_RADIUS; dz <= APPROACH_RADIUS; dz++) {
			double distance = Math.hypot(cx + dx + 0.5D - x, cz + dz + 0.5D - z);
			if (distance <= Math.min(APPROACH_RADIUS, fromDistance - APPROACH_GAIN)) columns.add(new Column(cx + dx, cz + dz, distance));
		}
		columns.sort(Comparator.comparingDouble(Column::distance));
		Set<GridPosition> goals = new LinkedHashSet<>();
		double best = Double.POSITIVE_INFINITY;
		for (Column column : columns) {
			if (column.distance() > best + 1.5D) break;
			for (int y = floorY; y >= floorY - 6; y--) {
				GridPosition cell = new GridPosition(column.x(), y, column.z());
				if (view.traversalAt(cell) != TraversalType.WALK) continue;
				if (!unsafe.test(cell)) {
					goals.add(cell);
					best = Math.min(best, column.distance());
				}
				break;
			}
		}
		return goals;
	}
}
