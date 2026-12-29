package dev.agaminggod.mineagen.client.compat.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.agaminggod.mineagen.client.pov.PovClient;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.extract.LevelExtractor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Constant;

/** Vanilla draws the local player only with the camera on it; during an agent view the operator's body is in the world. */
@Mixin(LevelExtractor.class)
abstract class LevelRendererPovMixin {
	@WrapOperation(method = "extractVisibleEntities", constant = @Constant(classValue = LocalPlayer.class))
	private boolean mineagen$drawOperatorBody(Object entity, Operation<Boolean> original) {
		return original.call(entity) && !PovClient.showsOperatorBody(entity);
	}
}
