package dev.agaminggod.mineagen.server.runtime.input;

import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.item.component.UseEffects;

/**
 * The movement-key scaling a vanilla client applies (LocalPlayer.modifyInput), for Carpet bodies: Carpet alone scales
 * only sneaking, so a fake player would keep full speed while using an item or crawling. Analog values under one keep
 * their length.
 */
public final class VanillaMoveInput {
	/**
	 * LivingEntity.applyInput multiplies by this after the input is set, but a real player's LocalPlayer skips that, so it
	 * moves with modifyInput's single 0.98. Pre-dividing gives the Carpet body the same single 0.98 (4.317 m/s walking).
	 */
	static final float INPUT_FRICTION = 0.98F;

	private VanillaMoveInput() {
	}

	/** Writes the body's strafe/forward impulse from Carpet's raw axes, pre-divided by the server's own 0.98. */
	public static void apply(ServerPlayer player, float forward, float strafing) {
		boolean usingItem = player.isUsingItem() && !player.isPassenger();
		float itemUse = usingItem
				? player.getUseItem().getOrDefault(DataComponents.USE_EFFECTS, UseEffects.DEFAULT).speedMultiplier()
				: 1.0F;
		boolean slowly = player.isCrouching() || player.isVisuallyCrawling();
		float sneaking = slowly ? (float) player.getAttributeValue(Attributes.SNEAKING_SPEED) : 1.0F;
		float[] modified = modify(strafing, forward, itemUse, sneaking,
				ModelPlayerInputBridge.movementBasis(player, forward, strafing), player.getYRot());
		player.xxa = modified[0] / INPUT_FRICTION;
		player.zza = modified[1] / INPUT_FRICTION;
	}

	/** Scale in the authored frame first: vanilla's diagonal correction depends on the original key direction. */
	static float[] modify(float strafe, float forward, float itemUseMultiplier, float sneakingMultiplier,
			AgentInputState.MovementBasis basis, float yaw) {
		if (basis == null) return modify(strafe, forward, itemUseMultiplier, sneakingMultiplier);
		float[] original = modify(basis.strafe(), basis.forward(), itemUseMultiplier, sneakingMultiplier);
		double turn = Math.toRadians((double) basis.yaw() - yaw);
		return new float[]{(float) (original[0] * Math.cos(turn) - original[1] * Math.sin(turn)),
				(float) (original[1] * Math.cos(turn) + original[0] * Math.sin(turn))};
	}

	/** LocalPlayer.modifyInput on {x = strafe, y = forward}; returns the same order. */
	static float[] modify(float strafe, float forward, float itemUseMultiplier, float sneakingMultiplier) {
		float lengthSquared = strafe * strafe + forward * forward;
		if (!(lengthSquared > 0.0F) || !Float.isFinite(lengthSquared)) return new float[]{0.0F, 0.0F};
		float length = (float) Math.sqrt(lengthSquared);
		float scale = length > 1.0F ? 1.0F / length : 1.0F;
		float x = strafe * scale * INPUT_FRICTION * itemUseMultiplier * sneakingMultiplier;
		float y = forward * scale * INPUT_FRICTION * itemUseMultiplier * sneakingMultiplier;
		// modifyInputSpeedForSquareMovement: diagonals reach the unit square's edge, capped at one.
		float scaled = (float) Math.sqrt(x * x + y * y);
		if (scaled <= 0.0F) return new float[]{0.0F, 0.0F};
		float directionX = x / scaled;
		float directionY = y / scaled;
		float absX = Math.abs(directionX);
		float absY = Math.abs(directionY);
		float tan = absY > absX ? absX / absY : absY / absX;
		float modifiedLength = Math.min(scaled * (float) Math.sqrt(1.0F + tan * tan), 1.0F);
		return new float[]{directionX * modifiedLength, directionY * modifiedLength};
	}
}
