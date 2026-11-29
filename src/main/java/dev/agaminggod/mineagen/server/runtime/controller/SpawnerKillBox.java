package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.perception.ObservationVisibility;
import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.compat.McEntityTypes;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.runtime.ArmSwing;
import dev.agaminggod.mineagen.server.runtime.InventoryRoom;
import dev.agaminggod.mineagen.server.runtime.ServerProtectionPolicy;
import dev.agaminggod.mineagen.server.runtime.TargetSightline;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.reflex.ReflexSensors;
import java.util.Comparator;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/** Moves between the back of the cell and the covered threshold. Distance to a blaze never drives movement. */
final class SpawnerKillBox {
	private static final long HIDE_TICKS = 12, PEEK_TICKS = 5, PEEK_WALK_TICKS = 48, PICKUP_TICKS = 150;
	private static final double CLOSE_ENOUGH = 0.17D;
	static final double SHIELDED_PICKUP_RANGE = 7.0D;
	/**
	 * fight.boxStepPickup: a rod pickup and the walk back may take a one-block step up (a jump) or a drop of up to
	 * {@link #STEP_DROP} over seen footing, and a shielded pickup blocks a volley where it stands. Off, every pickup walk
	 * stays on the cell's own level and turns back for any volley. Real games (#320, three failed fortress starts): the
	 * hold killed 22 blazes for 2 rods, because its cell stood a block or two above the deck where the rods landed (G7, G8)
	 * or every walk out met a volley (G7 deck); rods lay 2 to 4 blocks away until they despawned, and the model gave up the
	 * cover and died in the open.
	 */
	static final boolean STEP_PICKUP = dev.agaminggod.mineagen.server.Switches.get("fight.boxStepPickup");
	static final int STEP_DROP = 2;
	/**
	 * Each blaze kill saves where the blaze died; in a lull (no blaze within six blocks, shield on, health up) the body walks to
	 * the floor under each saved spot, picking up the rods that fell there, and comes back. Fortress rooms with a roofed
	 * cell: 16 to 20 kills banked 5 rods, and the rods left were mostly never seen (179 to 412 of the rod samples in a
	 * room), landing round the doorway corner after the body tucked back behind the wall. Drops last five minutes.
	 */
	static final boolean WATCH_LOOT = dev.agaminggod.mineagen.server.Switches.get("fight.boxWatchLoot");
	private static final long SPOT_KEEP_TICKS = 5_400L, SWEEP_TICKS = 120L;
	// A spawner keeps blazes about: a lull is none within six blocks, none charged and no shot in the air.
	private static final double SWEEP_BLAZE_CLEAR = 6.0D, SPOT_ARRIVED = 0.8D;
	private record DeathSpot(Vec3 at, long tick) { }
	private final ArrayDeque<DeathSpot> deathSpots = new ArrayDeque<>();
	private Vec3 sweepTo;
	private long sweepDeadline;
	private int sweeps, spotsWalked, spotsSkipped;
	private final CombatInputLease input = new CombatInputLease();
	private ItemEntity pickup;
	private final ArrayDeque<Vec3> pickupPath = new ArrayDeque<>();
	private boolean returning;
	private long pickupDeadline, nextPickup;
	private long peekStarted = -1L, peekUntil, nextPeek;
	private boolean tucking, hadShield;
	private int weapon = -1;
	private int peeks, swings, kills, pickups, retreats;
	private final java.util.TreeMap<String, Integer> refusals = new java.util.TreeMap<>();

	boolean tick(ServerPlayer player, BlockPos cell, Direction door, Direction mouth, BlockPos spawner, LivingEntity named,
			Item item, boolean mayCollect, ServerProtectionPolicy protection, Map<UUID, Long> chargedSince) {
		long now = player.level().getGameTime();
		Vec3 middle = Vec3.atBottomCenterOf(cell);
		Vec3 forward = new Vec3(door.getStepX(), 0.0D, door.getStepZ());
		Vec3 corner = Vec3.atBottomCenterOf(cell.relative(door));
		Vec3 hide = hidePosition(cell, door);
		Direction out = mouth == null ? door : mouth;
		Vec3 outward = new Vec3(out.getStepX(), 0.0D, out.getStepZ());
		Vec3 threshold = corner.add(outward.scale(0.29D));
		Vec3 doorView = corner.add(outward.scale(3.0D)).add(0.0D, 1.4D, 0.0D);
		Vec3 spawnerView = Vec3.atCenterOf(spawner).add(0.0D, 0.8D, 0.0D);
		Projectile shot = ReflexSensors.blockableShot(player, 1.0D);
		LivingEntity charged = player.level().getEntitiesOfClass(Blaze.class, player.getBoundingBox().inflate(16),
				blaze -> blaze.isAlive() && blaze.isOnFire() && blaze.getTarget() == player && blaze.hasLineOfSight(player))
				.stream().min(Comparator.<Blaze>comparingLong(blaze -> chargedSince.getOrDefault(blaze.getUUID(), now))
						.thenComparingDouble(player::distanceToSqr)).orElse(null);
		boolean volleyDue = charged != null && now - chargedSince.getOrDefault(charged.getUUID(), now)
				>= SpawnerHold.CHARGE_TICKS - SpawnerHold.SHIELD_READY_TICKS;
		boolean chargeClosing = charged != null && now - chargedSince.getOrDefault(charged.getUUID(), now) >= SpawnerHold.CHARGE_TICKS - 22;
		Blaze attacker = meleeThreat(player, player.position());
		Vec3 guard = shot != null ? ReflexSensors.shieldFacing(shot) : attacker != null ? attacker.getEyePosition()
				: charged != null ? charged.getEyePosition() : doorView;
		boolean underRoof = cell.equals(player.blockPosition()) || cell.relative(door).equals(player.blockPosition());
		boolean hasShield = player.getOffhandItem().is(Items.SHIELD);
		boolean justLostShield = hadShield && !hasShield;
		hadShield = hasShield;
		if (sweepTo != null) {
			// Rods come into sight on the walk: head for a seen one close by instead of the saved spot.
			for (ItemEntity rod : player.level().getEntitiesOfClass(ItemEntity.class, player.getBoundingBox().inflate(4.0D, 2.0D, 4.0D),
					r -> r.isAlive() && r.getItem().is(item) && r.onGround())) {
				Vec3 seenAt = dev.agaminggod.mineagen.server.perception.ObservedDrops.position(player, rod);
				if (seenAt != null && !seenAt.equals(sweepTo) && Math.abs(seenAt.y - player.getY()) < 0.6D
						&& protection.mayTakeEntity(player, rod) && planPickupPath(player, seenAt, false)) { sweepTo = seenAt; break; }
			}
			boolean lull = shot == null && charged == null && attacker == null && !justLostShield && hasShield && now < sweepDeadline
					&& !blazeWithin(player, SWEEP_BLAZE_CLEAR);
			if (lull && player.position().distanceToSqr(sweepTo) > SPOT_ARRIVED * SPOT_ARRIVED
					&& followPickupPath(player, sweepTo, sweepTo.add(0.0D, 0.3D, 0.0D), false)) return true;
			if (player.position().distanceToSqr(sweepTo) <= SPOT_ARRIVED * SPOT_ARRIVED) spotsWalked++;
			sweepTo = null;
			pickupPath.clear();
			if (!lull || !startSweep(player, middle, now)) {
				returning = true;
				nextPickup = now + HIDE_TICKS;
			} else return true;
		}

		if (pickup != null) {
			boolean almostThere = player.position().distanceToSqr(pickup.position()) <= 1.21D;
			boolean volley = shot != null || volleyDue;
			if (!justLostShield && mayCollect && pickup.isAlive() && now < pickupDeadline && attacker == null && !rodGuarded(player, pickup.position(), hasShield, volley)
					&& (!volley || almostThere && player.isBlocking() || STEP_PICKUP && hasShield) && witherClear(player, pickup.position())) {
				if (STEP_PICKUP && hasShield && volley && !almostThere && player.onGround()) {
					// Shield up toward the shooter where the body stands; the walk goes on once the volley has passed.
					drive(player, null, guard, true, false);
					return true;
				}
				if (followPickupPath(player, pickup.position(), guard, true)) return true;
			}
			pickup = null;
			pickupPath.clear();
			returning = true;
			nextPickup = now + HIDE_TICKS;
		}
		if (returning || !underRoof) {
			if (player.blockPosition().equals(cell)) {
				returning = false;
				pickupPath.clear();
			} else {
				if (pickupPath.isEmpty() && !planPickupPath(player, middle, false)) return false;
				returning = true;
				return followPickupPath(player, middle, guard, false);
			}
		}
		if (justLostShield || !tucking && !cell.equals(player.blockPosition()) && attacker == null
				&& !SpawnerHold.boxPeekAllowed(shot != null, chargeClosing, hasShield, charged != null)) {
			tucking = true;
			retreats++;
			peekStarted = -1L;
		}
		if (tucking) {
			if (attacker == null && player.position().distanceToSqr(hide) > CLOSE_ENOUGH * CLOSE_ENOUGH) {
				Vec3 to = mouth == null ? hide : tuckedBehindCorner(player, hide, corner, outward);
				// A held shield slows down the step behind the wall. Block only when a shot is already close.
				drive(player, to, guard, shot != null && ReflexSensors.blockableShot(player, 0.25D) != null);
				return true;
			}
			tucking = false;
			nextPeek = now + HIDE_TICKS;
		}

		Vec3 strike = null;
		LivingEntity victim = null;
		if (HotbarWeapons.needsReselection(weapon, weapon < 0 ? 0 : HotbarWeapons.rank(player.getInventory().getItem(weapon)))) {
			weapon = CombatPlanning.bestWeaponSlot(HotbarWeapons.candidates(player), player.getInventory().getSelectedSlot());
		}
		var range = player.getAttackRangeWith(player.getMainHandItem());
		double reach = Math.min(4.0D, range.effectiveMaxRange(player));
		Vec3 eye = player.getEyePosition();
		for (Blaze blaze : player.level().getEntitiesOfClass(Blaze.class, player.getBoundingBox().inflate(reach),
				b -> b.isAlive() && !b.isDeadOrDying() && (named == null || named == b || b.getTarget() == player))) {
			if (victim != null && blaze.distanceToSqr(player) >= victim.distanceToSqr(player)
					|| !protection.mayInteractWithEntity(player, blaze) || !ObservationVisibility.canSeeEntity(player, blaze)
					|| !range.isInRange(player, blaze.getBoundingBox(), 0.0D)) continue;
			Vec3 point = TargetSightline.entity(player.level(), CollisionContext.of(player), eye, blaze.getBoundingBox(), reach);
			if (point != null) { victim = blaze; strike = point; }
		}
		if (now % 10L == 0L && pickup == null) countRefusals(player, middle, item, hasShield, !mayCollect ? "noCollect" : now < nextPickup ? "cooldown" : shot != null || volleyDue ? "volley" : attacker != null ? "melee" : null);
		if (mayCollect && now >= nextPickup && shot == null && !volleyDue && attacker == null) {
			double pickupRange = hasShield ? SHIELDED_PICKUP_RANGE : SpawnerHold.STEP_OUT;
			List<ItemEntity> rods = player.level().getEntitiesOfClass(ItemEntity.class, player.getBoundingBox().inflate(pickupRange),
					rod -> {
						if (!rod.isAlive() || !rod.getItem().is(item) || !rod.onGround()) return false;
						Vec3 seenAt = dev.agaminggod.mineagen.server.perception.ObservedDrops.position(player, rod);
						return seenAt != null && middle.distanceTo(seenAt) <= pickupRange
								&& protection.mayTakeEntity(player, rod)
								&& InventoryRoom.canTake(player, rod.getItem()) && witherClear(player, seenAt);
					})
				.stream().sorted(Comparator.comparingDouble(player::distanceToSqr)).toList();
			for (ItemEntity rod : rods) {
				Vec3 seenAt = dev.agaminggod.mineagen.server.perception.ObservedDrops.position(player, rod);
				if (seenAt == null || rodGuarded(player, seenAt, hasShield, false) || !planPickupPath(player, seenAt, true)) continue;
				pickup = rod;
				// Shield use slows the walk. A trip across the full seven blocks needs two more seconds.
				pickupDeadline = now + PICKUP_TICKS + (middle.distanceTo(seenAt) > SpawnerHold.STEP_OUT ? 40L : 0L);
				pickups++;
				return followPickupPath(player, seenAt, guard, true);
			}
			if (WATCH_LOOT && victim == null && charged == null && hasShield && player.getHealth() >= GUARDED_ROD_HEALTH
					&& !blazeWithin(player, SWEEP_BLAZE_CLEAR) && startSweep(player, middle, now)) {
				sweeps++;
				return true;
			}
		}
		if (victim != null) {
			// Within two blocks vanilla switches to melee. The previous ranged charge can still be set then.
			boolean volley = volleyDue && (charged != victim || charged.distanceToSqr(player) >= 4.0D);
			boolean swing = shot == null && !volley && weapon == player.getInventory().getSelectedSlot()
					&& player.getAttackStrengthScale(0.5F) >= CombatPlanning.READY_ATTACK_STRENGTH;
			drive(player, null, shot != null || volley ? guard : strike, !swing);
			if (swing && !player.isUsingItem() && !ServerFightController.operatorControlled(player)
					&& ServerFightController.clearSwing(player, player.getEyePosition(), player.getYRot(), player.getXRot(), victim.getBoundingBox(), reach)) {
				player.attack(victim);
				ArmSwing.attack(player, InteractionHand.MAIN_HAND);
				swings++;
				if (victim.isDeadOrDying()) {
					kills++;
					if (WATCH_LOOT) deathSpots.add(new DeathSpot(victim.position(), now));
				}
			}
			return true;
		}

		boolean peekSafe = SpawnerHold.boxPeekAllowed(shot != null, chargeClosing, hasShield, charged != null);
		if (peekStarted >= 0L) {
			if (peekUntil == 0L && player.position().distanceToSqr(threshold) <= CLOSE_ENOUGH * CLOSE_ENOUGH) {
				peekUntil = now + PEEK_TICKS;
				peeks++;
			}
			if (!peekSafe || now >= peekStarted + PEEK_WALK_TICKS || peekUntil != 0L && now >= peekUntil) {
				peekStarted = -1L;
				nextPeek = now + HIDE_TICKS;
			}
		} else if (now >= nextPeek && peekSafe) {
			peekStarted = now;
			peekUntil = 0L;
		}
		boolean shield = shot != null;
		if (peekStarted >= 0L) {
			Vec3 to = mouth != null && Math.abs(player.position().subtract(corner).dot(forward)) > CLOSE_ENOUGH ? corner : threshold;
			drive(player, to, shot == null && charged == null ? spawnerView : guard, shield);
		} else {
			Vec3 to = mouth == null ? hide : tuckedBehindCorner(player, hide, corner, outward);
			drive(player, to, guard, shield);
		}
		return true;
	}

	/** Why each rod near the cell is not being fetched this tick (sampled every 10 ticks), for the hand-back text. */
	private void countRefusals(ServerPlayer player, Vec3 middle, Item item, boolean hasShield, String gate) {
		double range = hasShield ? SHIELDED_PICKUP_RANGE : SpawnerHold.STEP_OUT;
		for (ItemEntity rod : player.level().getEntitiesOfClass(ItemEntity.class, new net.minecraft.world.phys.AABB(middle, middle).inflate(SpawnerHold.COLLECT_RANGE),
				r -> r.isAlive() && r.getItem().is(item))) {
			Vec3 seenAt = dev.agaminggod.mineagen.server.perception.ObservedDrops.position(player, rod);
			String why;
			if (!rod.onGround()) why = "air";
			else if (seenAt == null) why = "unseen";
			else if (middle.distanceTo(seenAt) > range) why = Math.abs(seenAt.y - middle.y) >= 0.6D ? "farOffLevel" : "far";
			else if (gate != null) why = gate;
			else if (!witherClear(player, seenAt)) why = "wither";
			else if (rodGuarded(player, seenAt, hasShield, false)) why = "meleeAtRod";
			else if (planPickupPath(player, seenAt, true)) why = "pathOk";
			else if (planPickupPath(player, seenAt, false)) why = "margin";
			else why = Math.abs(seenAt.y - middle.y) >= 0.6D ? "noPathOffLevel" : "noPath";
			pickupPath.clear();
			refusals.merge(why, 1, Integer::sum);
		}
	}

	/** The next saved death spot with seen floor under it and a planned walk there; spots that have none are dropped. */
	private boolean startSweep(ServerPlayer player, Vec3 middle, long now) {
		var seen = dev.agaminggod.mineagen.server.perception.SeenTerrain.of(player);
		while (!deathSpots.isEmpty()) {
			DeathSpot spot = deathSpots.poll();
			if (now - spot.tick() > SPOT_KEEP_TICKS) { spotsSkipped++; continue; }
			BlockPos at = BlockPos.containing(spot.at());
			Vec3 floor = null;
			for (int down = 0; down <= 10 && floor == null; down++) {
				BlockPos feet = at.below(down);
				if (!ServerSpawnerHoldController.solid(player, seen, feet) && ServerSpawnerHoldController.solid(player, seen, feet.below()))
					floor = Vec3.atBottomCenterOf(feet);
				else if (ServerSpawnerHoldController.solid(player, seen, feet)) break;
			}
			// No blaze within the sweep's clearance can knock the body, so the walk keeps seen footing without the hit margin.
			if (floor == null || middle.distanceTo(floor) > SpawnerHold.COLLECT_RANGE || !witherClear(player, floor)
					|| !planPickupPath(player, floor, false)) { spotsSkipped++; continue; }
			sweepTo = floor;
			sweepDeadline = now + SWEEP_TICKS;
			if (followPickupPath(player, floor, floor.add(0.0D, 0.3D, 0.0D), false)) return true;
			sweepTo = null;
			spotsSkipped++;
		}
		return false;
	}

	private static boolean blazeWithin(ServerPlayer player, double range) {
		return !player.level().getEntitiesOfClass(Blaze.class, player.getBoundingBox().inflate(range), b -> b.isAlive() && !b.isDeadOrDying()).isEmpty();
	}

	private static Vec3 tuckedBehindCorner(ServerPlayer player, Vec3 hide, Vec3 corner, Vec3 outward) {
		return Math.abs(player.position().subtract(corner).dot(outward)) > CLOSE_ENOUGH ? corner : hide;
	}

	static Vec3 hidePosition(BlockPos cell, Direction door) {
		return Vec3.atBottomCenterOf(cell).add(-0.27D * door.getStepX(), 0.0D, -0.27D * door.getStepZ());
	}

	boolean retreat(ServerPlayer player, BlockPos cell, Direction door, Direction mouth) {
		Vec3 to = Vec3.atBottomCenterOf(cell);
		if (pickupPath.isEmpty() && !planPickupPath(player, to, false)) {
			release();
			return false;
		}
		Projectile shot = ReflexSensors.blockableShot(player, 1.0D);
		Blaze attacker = meleeThreat(player, player.position());
		Vec3 guard = shot != null ? ReflexSensors.shieldFacing(shot) : attacker != null ? attacker.getEyePosition()
				: Vec3.atCenterOf(cell.relative(door).relative(mouth == null ? door : mouth, 3)).add(0.0D, 1.0D, 0.0D);
		if (followPickupPath(player, to, guard, false)) return true;
		pickupPath.clear();
		release();
		return false;
	}

	private boolean planPickupPath(ServerPlayer player, Vec3 to, boolean margin) {
		pickupPath.clear();
		if (clearWalk(player, player.position(), to, margin)) return true;
		BlockPos goal = BlockPos.containing(to.x, to.y + 0.05D, to.z);
		var terrain = ObservedTerrain.of(player);
		GridPosition feet = SafeStep.feet(player), target = new GridPosition(goal.getX(), goal.getY(), goal.getZ());
		var parents = SafeStep.reachable(terrain, feet, 8, 96, STEP_PICKUP ? STEP_DROP : 0);
		List<GridPosition> path = SafeStep.pathTo(parents, target);
		if (path == null) return false;
		// Off the cell's level, only a rod with a seen way back up to where the walk starts.
		if (STEP_PICKUP && margin && target.y() != feet.y() && SafeStep.pathTo(SafeStep.reachable(terrain, target, 8, 96, STEP_DROP), feet) == null) return false;
		Vec3 from = player.position();
		for (GridPosition step : path) {
			Vec3 next = new Vec3(step.x() + 0.5D, step.y(), step.z() + 0.5D);
			if (!stepClear(player, from, next, margin)) { pickupPath.clear(); return false; }
			pickupPath.add(next);
			from = next;
		}
		if (clearWalk(player, from, to, margin)) return true;
		pickupPath.clear();
		return false;
	}

	private boolean followPickupPath(ServerPlayer player, Vec3 to, Vec3 guard, boolean margin) {
		while (!pickupPath.isEmpty() && player.position().distanceToSqr(pickupPath.peek()) <= CLOSE_ENOUGH * CLOSE_ENOUGH) pickupPath.remove();
		Vec3 next = pickupPath.isEmpty() ? to : pickupPath.peek();
		// A step up or down (planned over seen footing) has no level line to check: mid-hop the feet are between levels.
		boolean stepping = STEP_PICKUP && (!player.onGround() || Math.abs(player.getY() - next.y) >= 0.6D);
		if (stepping ? meleeThreat(player, next) != null : !clearWalk(player, player.position(), next, margin)) return false;
		boolean jump = stepping && player.onGround() && next.y > player.getY() + 0.5D
				&& player.position().subtract(next).horizontalDistanceSqr() <= 1.6D * 1.6D;
		drive(player, next, guard, true, jump);
		return true;
	}

	/** A planned step: level steps keep the level walk's checks; a step up or down only needs no blaze in reach at its end. */
	private static boolean stepClear(ServerPlayer player, Vec3 from, Vec3 next, boolean margin) {
		if (!STEP_PICKUP || Math.abs(from.y - next.y) < 0.6D) return clearWalk(player, from, next, margin);
		return meleeThreat(player, next) == null;
	}

	/**
	 * A blaze in melee reach of the rod holds the pickup back, except (fight.boxStepPickup) for a shielded body at
	 * {@link #GUARDED_ROD_HEALTH} or more with no volley due: blazes hover by the doorway where the rods fall, and a blaze
	 * that closes on the body stops the walk and is fought where the body stands. Fortress rooms with a roofed cell: 17 to
	 * 18 kills banked 3 to 6 rods, most rods left lying with a blaze by them (107 to 347 samples a room).
	 */
	private static boolean rodGuarded(ServerPlayer player, Vec3 at, boolean hasShield, boolean volley) {
		return meleeThreat(player, at) != null && !(STEP_PICKUP && hasShield && !volley && player.getHealth() >= GUARDED_ROD_HEALTH);
	}

	static final float GUARDED_ROD_HEALTH = 16.0F;

	private static Blaze meleeThreat(ServerPlayer player, Vec3 position) {
		double reach = SpawnerHold.MELEE_BLAZE;
		Vec3 eyes = position.add(0.0D, player.getEyeY() - player.getY(), 0.0D);
		return player.level().getEntitiesOfClass(Blaze.class, new net.minecraft.world.phys.AABB(position, position).inflate(reach),
				blaze -> blaze.isAlive() && !blaze.isDeadOrDying() && blaze.getTarget() == player && blaze.position().distanceToSqr(position) < reach * reach
						&& player.level().clip(new ClipContext(blaze.getEyePosition(), eyes, ClipContext.Block.COLLIDER,
								ClipContext.Fluid.NONE, blaze)).getType() == HitResult.Type.MISS)
				.stream().min(Comparator.comparingDouble(player::distanceToSqr)).orElse(null);
	}

	private static boolean witherClear(ServerPlayer player, Vec3 at) {
		return player.level().getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(SpawnerHold.WITHER_CLEAR + SpawnerHold.STEP_OUT),
				mob -> mob.getType() == McEntityTypes.WITHER_SKELETON && mob.isAlive()
						&& (mob.distanceToSqr(player) <= SpawnerHold.WITHER_CLEAR * SpawnerHold.WITHER_CLEAR
								|| mob.position().distanceToSqr(at) <= SpawnerHold.WITHER_CLEAR * SpawnerHold.WITHER_CLEAR)).isEmpty();
	}

	/** A short rod trip must stay on known, level footing with room to take a hit on either side. */
	private static boolean clearWalk(ServerPlayer player, Vec3 from, Vec3 to, boolean margin) {
		if (Math.abs(from.y - to.y) >= 0.6D) return false;
		Vec3 delta = to.subtract(from);
		if (delta.horizontalDistanceSqr() <= CLOSE_ENOUGH * CLOSE_ENOUGH) return true;
		Direction direction = SpawnerHold.facing(delta.x, delta.z);
		var seen = SeenTerrain.of(player);
		for (int step = 1, steps = Math.max(1, (int) Math.ceil(delta.horizontalDistance() * 4)); step <= steps; step++) {
			Vec3 point = from.add(delta.scale((double) step / steps));
			BlockPos feet = BlockPos.containing(point.x, from.y + 0.05D, point.z);
			if (!ServerSpawnerHoldController.standable(player, seen, feet) && !feet.equals(player.blockPosition())) return false;
			if (margin && (!ServerSpawnerHoldController.broadFooting(player, seen, feet, direction)
					|| meleeThreat(player, point) != null)) return false;
		}
		return true;
	}

	private void drive(ServerPlayer player, Vec3 to, Vec3 aim, boolean shield) {
		drive(player, to, aim, shield, false);
	}

	private void drive(ServerPlayer player, Vec3 to, Vec3 aim, boolean shield, boolean jump) {
		float[] look = TravelBuilder.lookAt(player.getEyePosition(), aim);
		Vec3 move = to == null ? Vec3.ZERO : new Vec3(to.x - player.getX(), 0.0D, to.z - player.getZ());
		if (move.lengthSqr() <= CLOSE_ENOUGH * CLOSE_ENOUGH) move = Vec3.ZERO;
		else move = move.normalize();
		double yaw = Math.toRadians(look[0]);
		float forward = (float) (-move.x * Math.sin(yaw) + move.z * Math.cos(yaw));
		float strafe = (float) (move.x * Math.cos(yaw) + move.z * Math.sin(yaw));
		boolean block = shield && player.getOffhandItem().is(Items.SHIELD);
		AgentInputState keys = new AgentInputState(forward, strafe, jump, false, false, false, block, look[0], look[1],
				weapon < 0 ? player.getInventory().getSelectedSlot() : weapon, block ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND);
		input.apply(player, keys);
	}

	boolean pickingUp() { return pickup != null || returning || sweepTo != null; }

	int swings() { return swings; }

	String facts() { return peeks + " doorway peeks, " + swings + " sword swings, " + kills + " blaze kills, "
			+ pickups + " short rod pickup attempts, " + retreats + " retreats behind the doorway wall, " + sweeps + " death-spot sweeps (" + spotsWalked + " spots walked, " + spotsSkipped + " skipped), rod samples " + refusals; }

	void release() { input.release(); }

	void pause() {
		release();
		pickup = null;
		sweepTo = null;
		pickupPath.clear();
		returning = false;
		tucking = false;
		peekStarted = -1L;
	}
}
