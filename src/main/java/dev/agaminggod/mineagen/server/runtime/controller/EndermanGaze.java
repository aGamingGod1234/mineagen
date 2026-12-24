package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.compat.McCompat;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;

import dev.agaminggod.mineagen.world.LoadedKinds;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Monster;
import net.minecraft.world.phys.Vec3;

public final class EndermanGaze {
	/** Twice vanilla's stare tolerance, matching the gaze reflex, so a turning view never brushes the edge. */
	static final double GUARD_TOLERANCE = 0.05D;
	static final double RANGE = 64.0D;
	private static final float STEP = 5.0F;

	private EndermanGaze() {
	}

	/** {@code pitch}, or the nearest pitch below (else above) it whose view along {@code yaw} meets no calm enderman's eyes. */
	public static float clearPitch(ServerPlayer player, float yaw, float pitch) {
		return clearPitch(player, yaw, pitch, -60.0F, 60.0F);
	}

	/** Check the view the body will actually use this tick. Search inside the turn budget so that a
	 * later clamp cannot move a clear view back onto the same eyes. The inputs are already eased. */
	public static float clearStepPitch(ServerPlayer player, float yaw, float pitch) {
		float limit = AgentInputStates.MAX_TURN_STEP_DEGREES;
		return clearPitch(player, yaw, pitch, Math.max(-90.0F, player.getXRot() - limit), Math.min(90.0F, player.getXRot() + limit));
	}

	private static float clearPitch(ServerPlayer player, float yaw, float pitch, float min, float max) {
		if (!LivingEntity.PLAYER_NOT_WEARING_DISGUISE_ITEM.test(player)) return pitch;
		var endermen = LoadedKinds.near(player.level(), McCompat.ENDERMAN, player.getBoundingBox().inflate(RANGE),
				enderman -> enderman.isAlive() && enderman.getTarget() != player && !enderman.isInvisibleTo(player));
		if (endermen.isEmpty()) return pitch;
		Vec3 eye = player.getEyePosition();
		if (clear(player, eye, endermen, yaw, pitch)) return pitch;
		for (int step = 1; step <= 12; step++) {
			float down = pitch + STEP * step;
			if (down <= max && clear(player, eye, endermen, yaw, down)) return down;
			float up = pitch - STEP * step;
			if (up >= min && clear(player, eye, endermen, yaw, up)) return up;
		}
		return pitch;
	}

	/** The nearest calm enderman whose eyes this view meets in sight, skipping one the view is on by choice; or null. */
	public static Monster staredAt(ServerPlayer player, float yaw, float pitch, Vec3 onPurpose) {
		return staredAt(player, Vec3.directionFromRotation(pitch, yaw), onPurpose);
	}

	public static Monster staredAt(ServerPlayer player, Vec3 view, Vec3 onPurpose) {
		var endermen = calm(player, onPurpose);
		if (endermen.isEmpty()) return null;
		Vec3 eye = player.getEyePosition();
		Monster nearest = null;
		for (Monster enderman : endermen) {
			if (!staring(eye, view, new Vec3(enderman.getX(), enderman.getEyeY(), enderman.getZ())) || !player.hasLineOfSight(enderman)) continue;
			if (nearest == null || player.distanceToSqr(enderman) < player.distanceToSqr(nearest)) nearest = enderman;
		}
		return nearest;
	}

	/** The nearest pitch (lower first, within {@link #NEAR_LIMIT}) clear of calm endermen's eyes, else {@code pitch}. */
	public static float nearClearPitch(ServerPlayer player, float yaw, float pitch, Vec3 onPurpose) {
		var endermen = calm(player, onPurpose);
		if (endermen.isEmpty()) return pitch;
		Vec3 eye = player.getEyePosition();
		if (clear(player, eye, endermen, yaw, pitch)) return pitch;
		for (int step = 1; step <= NEAR_LIMIT; step++) {
			if (pitch + step <= 90.0F && clear(player, eye, endermen, yaw, pitch + step)) return pitch + step;
			if (pitch - step >= -90.0F && clear(player, eye, endermen, yaw, pitch - step)) return pitch - step;
		}
		return pitch;
	}

	static final int NEAR_LIMIT = 20;

	private static java.util.List<? extends Monster> calm(ServerPlayer player, Vec3 onPurpose) {
		var endermen = LoadedKinds.near(player.level(), McCompat.ENDERMAN, player.getBoundingBox().inflate(RANGE),
				enderman -> enderman.isAlive() && enderman.getTarget() != player && !enderman.isInvisibleTo(player)
						&& (onPurpose == null || !enderman.getBoundingBox().inflate(0.3D).contains(onPurpose)));
		return endermen.isEmpty() || LivingEntity.PLAYER_NOT_WEARING_DISGUISE_ITEM.test(player) ? endermen : java.util.Collections.emptyList();
	}

	private static boolean clear(ServerPlayer player, Vec3 eye, java.util.List<? extends Monster> endermen, float yaw, float pitch) {
		Vec3 view = Vec3.directionFromRotation(pitch, yaw);
		for (Monster enderman : endermen) {
			if (staring(eye, view, new Vec3(enderman.getX(), enderman.getEyeY(), enderman.getZ())) && player.hasLineOfSight(enderman)) return false;
		}
		return true;
	}

	/** LivingEntity.isLookingAtMe with distance scaling, at the guard tolerance. */
	static boolean staring(Vec3 eye, Vec3 view, Vec3 enderEye) {
		Vec3 toward = enderEye.subtract(eye);
		double distance = toward.length();
		if (distance < 1.0E-6D || distance > RANGE) return false;
		return view.normalize().dot(toward.scale(1.0D / distance)) > 1.0D - GUARD_TOLERANCE / distance;
	}
}
