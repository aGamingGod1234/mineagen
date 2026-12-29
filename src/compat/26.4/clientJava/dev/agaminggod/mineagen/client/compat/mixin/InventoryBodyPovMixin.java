package dev.agaminggod.mineagen.client.compat.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.agaminggod.mineagen.client.pov.screen.PovScreens;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The mirrored inventory shows the agent's body. */
@Mixin(InventoryScreen.class)
abstract class InventoryBodyPovMixin {
	@WrapOperation(method = "extractBackground", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/gui/screens/social/EntityPortraitWidget;extractEntityInInventoryFollowsMouse(Lnet/minecraft/client/gui/GuiGraphicsExtractor;IIIIFFLnet/minecraft/world/entity/Entity;)V"))
	private void mineagen$showAgentBody(GuiGraphicsExtractor graphics, int x0, int y0, int x1, int y1,
			float size, float yOffset, Entity entity, Operation<Void> original) {
		Entity shown = entity instanceof LivingEntity living ? PovScreens.displayEntity((Screen) (Object) this, living) : entity;
		if (shown != null) original.call(graphics, x0, y0, x1, y1, size, yOffset, shown);
	}
}
