package dev.agaminggod.mineagen.client.compat.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.agaminggod.mineagen.client.pov.PovHudProxy;
import net.minecraft.client.gui.contextualbar.ExperienceBarRenderer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.player.RemotePlayer;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** During an agent view the XP bar reads the stand-in instead of the operator. */
@Mixin(ExperienceBarRenderer.class)
abstract class ExperienceBarRendererPovMixin {
	@WrapOperation(method = "extractBackground", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/player/LocalPlayer;getXpNeededForNextLevel()I"))
	private int mineagen$povXpNeeded(LocalPlayer player, Operation<Integer> original) {
		RemotePlayer proxy = PovHudProxy.current();
		return proxy == null ? original.call(player) : proxy.getXpNeededForNextLevel();
	}

	@ModifyExpressionValue(method = "extractBackground", at = @At(value = "FIELD",
			target = "Lnet/minecraft/client/player/LocalPlayer;experienceProgress:F", opcode = Opcodes.GETFIELD))
	private float mineagen$povXpProgress(float original) {
		RemotePlayer proxy = PovHudProxy.current();
		return proxy == null ? original : proxy.experienceProgress;
	}
}
