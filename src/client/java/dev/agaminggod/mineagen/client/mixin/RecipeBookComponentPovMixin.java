package dev.agaminggod.mineagen.client.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.agaminggod.mineagen.client.pov.screen.PovScreens;
import net.minecraft.client.gui.screens.recipebook.RecipeBookComponent;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Inventory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** In a mirrored takeover screen the recipe book counts the agent's items, held by the mirror's stand-in inventory. */
@Mixin(RecipeBookComponent.class)
abstract class RecipeBookComponentPovMixin {
	@WrapOperation(method = "*", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/player/LocalPlayer;getInventory()Lnet/minecraft/world/entity/player/Inventory;"))
	private Inventory mineagen$countAgentItems(LocalPlayer player, Operation<Inventory> original) {
		return PovScreens.recipeInventory(original.call(player));
	}
}
