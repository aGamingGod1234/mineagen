package dev.agaminggod.mineagen.client.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.sugar.Local;
import dev.agaminggod.mineagen.client.pov.PovView;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * For the POV target getViewXRot/getViewYRot return the server pose (spectating) or the predicted look (takeover).
 * LivingEntityPovRotationMixin covers living yaw; this covers pitch and the signal-lost marker.
 */
@Mixin(Entity.class)
abstract class EntityPovRotationMixin {
	@ModifyReturnValue(method = "getViewXRot", at = @At("RETURN"))
	private float mineagen$povViewPitch(float original, @Local(argsOnly = true) float partialTick) {
		return PovView.pitch(this, partialTick, original);
	}

	@ModifyReturnValue(method = "getViewYRot", at = @At("RETURN"))
	private float mineagen$povViewYaw(float original, @Local(argsOnly = true) float partialTick) {
		return PovView.yaw(this, partialTick, original);
	}
}
