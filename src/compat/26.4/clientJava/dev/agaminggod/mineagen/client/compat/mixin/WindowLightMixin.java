package dev.agaminggod.mineagen.client.compat.mixin;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.agaminggod.mineagen.client.compat.RealGroundRenderer;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Screens are drawn with a table of light that is always full; the control center's window needs the world's. */
@Mixin(GameRenderer.class)
abstract class WindowLightMixin {
	@Inject(method = "lightmap", at = @At("HEAD"), cancellable = true)
	private void mineagen$windowLight(CallbackInfoReturnable<GpuTextureView> light) {
		if (RealGroundRenderer.light() != null) light.setReturnValue(RealGroundRenderer.light());
	}
}
