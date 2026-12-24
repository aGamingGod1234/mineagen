package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView.Cell;
import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** A short, witnessed descent for an explicit rod pickup. A fight's loot walk stays on its deck. */
final class RodPickupStep {
	private static final int MAX_ROUTE_BLOCKS = 8;
	private final Vec3 rod;
	private final int deck;
	private final AABB reach;
	private Vec3 lookout;

	RodPickupStep(Vec3 start, Vec3 rod, MinecraftNavigationWorld world, AABB reach) {
		this.rod = rod;
		this.deck = Mth.floor(start.y + 0.2D);
		GridPosition from = cell(start, deck);
		GridPosition to = cell(rod, deck);
		// Stay in the same row or column when its center is already within pickup reach.
		if (reach.contains(from.x() + 0.5D, rod.y, rod.z)) to = new GridPosition(from.x(), deck, to.z());
		else if (reach.contains(rod.x, rod.y, from.z() + 0.5D)) to = new GridPosition(to.x(), deck, from.z());
		this.lookout = lookout(world, from, to);
		this.reach = alignedReach(lookout == null ? from : cell(lookout, deck), rod, reach);
	}

	/** Keep the planner from selecting a sideways walk on the lip when a straight descent can collect the rod. */
	private static AABB alignedReach(GridPosition lip, Vec3 rod, AABB reach) {
		boolean sameX = reach.contains(lip.x() + 0.5D, rod.y, rod.z);
		boolean sameZ = reach.contains(rod.x, rod.y, lip.z() + 0.5D);
		if (sameX == sameZ || lip.x() == Mth.floor(rod.x) || lip.z() == Mth.floor(rod.z)) return reach;
		return reach.intersect(sameX
				? new AABB(lip.x(), reach.minY, reach.minZ, lip.x() + 1, reach.maxY, reach.maxZ)
				: new AABB(reach.minX, reach.minY, lip.z(), reach.maxX, reach.maxY, lip.z() + 1));
	}

	static boolean inRange(Vec3 start, Vec3 rod) {
		return Math.abs(start.y - Math.rint(start.y)) < 1.0E-4D && Math.abs(start.y - rod.y - 1.0D) < 1.0E-4D
				&& Math.hypot(rod.x - start.x, rod.z - start.z) <= MAX_ROUTE_BLOCKS;
	}

	/** Walk only on the starting deck until the lip no longer hides the landing. */
	static Vec3 lookout(MinecraftNavigationWorld world, GridPosition from, GridPosition to) {
		int dx = to.x() - from.x(), dz = to.z() - from.z();
		int steps = Math.max(Math.abs(dx), Math.abs(dz));
		Vec3 last = null;
		for (int i = 1; i < steps; i++) {
			GridPosition next = from.offset(Math.round((float) dx * i / steps), 0, Math.round((float) dz * i / steps));
			if (!safe(world, next)) break;
			last = new Vec3(next.x() + 0.5D, next.y(), next.z() + 0.5D);
		}
		return last;
	}

	boolean approaching() { return lookout != null; }
	void reachedLookout() { lookout = null; }
	AABB pickupRegion() { return approaching() ? null : reach; }
	Vec3 target() { return approaching() ? lookout : rod; }

	boolean stillSafe(ServerPlayer player, ItemEntity item, MinecraftNavigationWorld world) {
		if (!ObservationVisibility.canSeeEntity(player, item) || !item.onGround() || item.isInWater() || item.isInLava()
				|| !rod.equals(item.position()) || player.isOnFire() || player.isInWater() || player.isInLava()
				|| player.getY() < deck - 1.0001D || player.getY() > deck + 0.0001D || player.hurtTime > 0) return false;
		if (CombatMoveText.knockbackMargin(player).active() || !player.level().getEntitiesOfClass(LivingEntity.class,
				player.getBoundingBox().minmax(item.getBoundingBox()).inflate(CombatPlanning.Margin.KNOCKBACK_RANGE),
				entity -> ThreatPerception.isSensedThreat(player, entity)).isEmpty()) return false;
		return approaching() || safe(world, cell(rod, deck - 1));
	}

	boolean permits(ServerPlayer player, MinecraftNavigationWorld world, List<GridPosition> route) {
		var seen = SeenTerrain.of(player);
		return safeRoute(world, cell(player.position(), Mth.floor(player.getY() + 0.0001D)), route, approaching() ? deck : deck - 1,
				landing -> seen.seesNow(landing.x(), landing.y() - 1, landing.z()));
	}

	/** Check the actual remaining plan, including replacements, before keeping this tick's movement keys. */
	static boolean safeRoute(MinecraftNavigationWorld world, GridPosition from, List<GridPosition> route,
			int floorY, Predicate<GridPosition> seesFloor) {
		// The second leg starts with the drop. Never sidestep along a brink to bypass a bad landing.
		boolean descending = from.y() == floorY + 1;
		if (route.size() > MAX_ROUTE_BLOCKS || (!descending && from.y() != floorY)) return false;
		for (GridPosition next : route) {
			int dx = next.x() - from.x(), dz = next.z() - from.z();
			if (next.y() != floorY || Math.abs(dx) > 1 || Math.abs(dz) > 1 || !safe(world, next)) return false;
			if (dx != 0 && dz != 0 && (next.y() != from.y() || !safe(world, from.offset(dx, 0, 0))
					|| !safe(world, from.offset(0, 0, dz)))) return false;
			if (descending && !seesFloor.test(next)) return false;
			if (next.y() < from.y() && world.cellAt(next.above(2)) != Cell.CLEAR) return false;
			from = next;
		}
		return true;
	}

	private static GridPosition cell(Vec3 at, int y) {
		return new GridPosition(Mth.floor(at.x), y, Mth.floor(at.z));
	}

	private static boolean safe(MinecraftNavigationWorld world, GridPosition feet) {
		return world.isStandable(feet) && world.cellAt(feet) == Cell.CLEAR && world.cellAt(feet.above()) == Cell.CLEAR
				&& !world.teleportsOnContact(feet) && !world.isShallowWater(feet) && world.supportHeight(feet, feet.x() + 0.5D, feet.z() + 0.5D) == feet.y()
				&& world.exposureCost(feet) == 0 && world.edgeDropCost(feet) == 0 && !world.lavaFillsNext(feet);
	}
}
