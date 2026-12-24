package dev.agaminggod.mineagen.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.agaminggod.mineagen.client.pov.screen.PovScreens;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The mirrored inventory follows the agent's game mode (InventoryBodyPovMixin shows the agent's body). */
@Mixin(InventoryScreen.class)
abstract class InventoryScreenPovMixin {
	@WrapOperation(method = {"init", "containerTick"}, at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/player/LocalPlayer;hasInfiniteMaterials()Z"))
	private boolean mineagen$keepMirrorSurvivalLayout(LocalPlayer player, Operation<Boolean> original) {
		// A spectator's read-only mirror keeps the survival layout; in a takeover the player mixin answers
		// with the agent's own mode.
		if (PovScreens.isPovScreen((Screen) (Object) this) && !dev.agaminggod.mineagen.client.pov.PovClient.isTakeover()) {
			return false;
		}
		return original.call(player);
	}
}
