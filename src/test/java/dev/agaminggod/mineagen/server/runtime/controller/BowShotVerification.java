package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;

import java.util.Random;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Whether a bow shot reaches its target or meets a block first, for a few hundred shots past random walls: the answer
 * must be the one an arrow flown in small steps gives. On {@link EndermanHuntTickVerification}'s level and body.
 */
public final class BowShotVerification {
	private static final int SUBSTEPS = 40;
	/** How far a flight is moved to tell a clear answer from a graze, which rounding decides. */
	private static final double GRAZE = 0.09D;
	private static int assertions;

	private BowShotVerification() {
	}

	public static int verify() throws Exception {
		assertions = 0;
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		var bare = SpawnerHoldTickVerification.bindBareItems();
		try (var world = EndermanHuntTickVerification.Fixture.create()) {
			verifyShots(world);
			verifyShotStraightUp(world);
		} finally {
			SpawnerHoldTickVerification.unbind(bare);
		}
		return assertions;
	}

	/** What an arrow meets first: the target, a block (and where), or nothing. */
	private record End(boolean target, BlockPos block, Vec3 at) {
		boolean same(End other) {
			return target == other.target && java.util.Objects.equals(block, other.block);
		}
	}

	private static End fly(EndermanHuntTickVerification.Fixture world, Vec3 eye, Vec3 direction, Vec3 shift, AABB body) {
		Vec3 at = eye.add(0.0D, -0.1D, 0.0D).add(shift), velocity = direction.normalize().scale(3.0D);
		for (int tick = 0; tick < 60; tick++) {
			for (int part = 0; part < SUBSTEPS; part++) {
				Vec3 point = at.add(velocity.scale((double) part / SUBSTEPS));
				if (body.contains(point)) return new End(true, null, point);
				BlockPos cell = BlockPos.containing(point);
				if (!world.level.getBlockState(cell).isAir()) return new End(false, cell, point);
			}
			at = at.add(velocity);
			velocity = new Vec3(velocity.x * 0.99D, velocity.y * 0.99D - 0.05D, velocity.z * 0.99D);
		}
		return new End(false, null, null);
	}

	/** The one answer of the flight and its neighbours a little to every side, or null for a graze. */
	private static End clearly(EndermanHuntTickVerification.Fixture world, Vec3 eye, Vec3 direction, AABB body) {
		End end = fly(world, eye, direction, Vec3.ZERO, body);
		for (int side = 0; side < 6; side++) {
			double step = side % 2 == 0 ? GRAZE : -GRAZE;
			Vec3 shift = side < 2 ? new Vec3(step, 0.0D, 0.0D) : side < 4 ? new Vec3(0.0D, step, 0.0D) : new Vec3(0.0D, 0.0D, step);
			if (!end.same(fly(world, eye, direction, shift, body))) return null;
		}
		return end;
	}

	private static double flat(Vec3 a, Vec3 b) {
		return Math.hypot(a.x - b.x, a.z - b.z);
	}

	private static void verifyShots(EndermanHuntTickVerification.Fixture world) throws Exception {
		Random random = new Random(24L);
		int reached = 0, stopped = 0, past = 0, scattered = 0;
		for (int shot = 0; shot < 400; shot++) {
			// Away from 0,0, where a wrong sign would not show.
			Vec3 feet = new Vec3(random.nextInt(300) - 150 + 0.4D, 64.0D + random.nextInt(8), random.nextInt(300) - 150 + 0.7D);
			world.move(feet);
			double angle = random.nextDouble() * Math.PI * 2.0D, range = 5.0D + random.nextDouble() * 30.0D;
			Vec3 there = new Vec3(feet.x + Math.cos(angle) * range, 64.0D + random.nextInt(14), feet.z + Math.sin(angle) * range);
			Entity target = world.enderman(there, null);
			Vec3 eye = world.player.getEyePosition(), point = target.getBoundingBox().getCenter();
			Vec3 lead = shot % 3 == 0 ? null : point.add(random.nextGaussian() * 2.0D, random.nextGaussian(), random.nextGaussian() * 2.0D);
			Vec3 meant = lead == null ? point : lead;
			// Most aims are near the mark; every fifth is a poor one, so that enough arrows pass by.
			double off = shot % 5 == 0 ? 2.0D : 0.4D;
			Vec3 aim = BowBallistics.aimPoint(eye, meant.add(random.nextGaussian() * off, random.nextGaussian() * off * 2.0D, random.nextGaussian() * off), 3.0D);
			world.level.blocks.clear();
			// A wall somewhere on the way, now and then behind the target.
			double part = 0.15D + random.nextDouble() * 1.1D;
			BlockPos middle = BlockPos.containing(eye.lerp(meant, part).add(0.0D, random.nextInt(5) - 2, 0.0D));
			int wide = random.nextInt(3), high = random.nextInt(3);
			boolean alongX = random.nextBoolean();
			for (int w = -wide; w <= wide; w++) for (int h = 0; h <= high; h++) {
				BlockPos cell = middle.offset(alongX ? w : 0, h, alongX ? 0 : w);
				if (!cell.equals(BlockPos.containing(eye))) world.level.blocks.put(cell, Blocks.STONE.defaultBlockState());
			}
			AABB body = target.getBoundingBox().move(meant.subtract(point)).inflate(0.3D);
			String told = "shot " + shot + " from " + eye + " to " + meant + " through " + aim;
			End end = clearly(world, eye, aim.subtract(eye), body);
			if (end != null) {
				check(RangedShotCheck.arcHits(world.player, target, point, lead, aim, 3.0D) == end.target(), "reaches the target: " + end + ", " + told);
				BlockHitResult block = RangedShotCheck.blockBefore(world.player, target, point, lead, aim, 3.0D);
				// Only a block nearer than the target's near side is in the way; its box is 1.2 wide with the margin.
				double shortBy = end.block() == null ? -1.0D : flat(meant, eye) - 0.6D - flat(end.at(), eye);
				if (end.block() == null || shortBy < -0.2D) {
					check(block == null, "nothing is in the way: " + block + ", " + told);
					if (end.target()) reached++;
					else past++;
				} else if (shortBy > 0.2D) {
					check(block != null && block.getBlockPos().equals(end.block()), "the block in the way is " + end.block() + ", not "
							+ (block == null ? null : block.getBlockPos()) + ", " + told);
					stopped++;
				}
				assertions += 2;
			}
			if (shot % 4 == 0) {
				Vec3 line = aim.subtract(eye);
				double yaw = Math.atan2(-line.x, line.z), pitch = Math.atan2(line.y, Math.hypot(line.x, line.z)), spread = 0.0172275D;
				Vec3 ahead = line.normalize(), side = new Vec3(Math.cos(yaw), 0.0D, Math.sin(yaw));
				double tilt = Math.atan(spread);
				Vec3[] arrows = {ahead, ahead.add(side.scale(spread)), ahead.add(side.scale(-spread)), pointing(yaw, pitch + tilt), pointing(yaw, pitch - tilt)};
				int hits = 0;
				for (Vec3 arrow : arrows) {
					End one = clearly(world, eye, arrow, body);
					if (one == null) hits = -100;
					else if (one.target()) hits++;
				}
				if (hits >= 0) {
					int counted = RangedShotCheck.scatterHits(world.player, target, point, lead, aim, 3.0D);
					check(counted == hits, hits + " of the five scattered arrows hit, not " + counted + ", " + told);
					if (hits > 0 && hits < 5) scattered++;
					assertions++;
				}
			}
		}
		check(reached > 60 && stopped > 60 && past > 10 && scattered > 0,
				"shots of every kind: " + reached + " reach, " + stopped + " meet a block, " + past + " pass by, " + scattered + " in part");
		assertions++;
	}

	private static Vec3 pointing(double yaw, double pitch) {
		return new Vec3(-Math.sin(yaw) * Math.cos(pitch), Math.sin(pitch), Math.cos(yaw) * Math.cos(pitch));
	}

	private static void verifyShotStraightUp(EndermanHuntTickVerification.Fixture world) throws Exception {
		world.level.blocks.clear();
		world.move(new Vec3(10.5D, 64.0D, -7.5D));
		Entity target = world.enderman(new Vec3(10.5D, 80.0D, -7.5D), null);
		Vec3 eye = world.player.getEyePosition(), point = target.getBoundingBox().getCenter(), aim = BowBallistics.aimPoint(eye, point, 3.0D);
		check(RangedShotCheck.scatterHits(world.player, target, point, null, aim, 3.0D) == 5, "every arrow shot straight up hits the mob overhead");
		world.level.blocks.put(new BlockPos(10, 70, -8), Blocks.STONE.defaultBlockState());
		check(RangedShotCheck.scatterHits(world.player, target, point, null, aim, 3.0D) == 0, "none pass the block between");
		check(RangedShotCheck.scatterHits(world.player, target, point, null, eye, 3.0D) == 0, "an aim at its own eye is no shot");
		assertions += 3;
	}
}
