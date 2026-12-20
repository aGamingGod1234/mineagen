package dev.agaminggod.mineagen.client.compat.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.agaminggod.mineagen.client.pov.PovClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** In a takeover the in-bed screen follows the agent's sleep; Leave Bed is relayed by InBedChatScreenPovMixin. */
@Mixin(Minecraft.class)
abstract class GuiInBedPovMixin {
	@WrapOperation(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/player/LocalPlayer;isSleeping()Z"))
	private boolean mineagen$agentInBed(LocalPlayer player, Operation<Boolean> original) {
		return PovClient.isTakeover() ? PovClient.agentSleeping() : original.call(player);
	}
}
