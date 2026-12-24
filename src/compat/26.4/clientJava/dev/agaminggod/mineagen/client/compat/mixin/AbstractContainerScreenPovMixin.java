package dev.agaminggod.mineagen.client.compat.mixin;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import dev.agaminggod.mineagen.client.pov.screen.PovScreens;
import net.minecraft.client.gui.components.inventory.SlotWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.ContainerInput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Bundle slot actions send ServerboundSelectBundleItemPacket for the operator's own menu; mirrors skip them. */
@Mixin(AbstractContainerScreen.class)
abstract class AbstractContainerScreenPovMixin {
	@WrapWithCondition(method = "slotClicked(Lnet/minecraft/client/gui/components/inventory/SlotWidget;IILnet/minecraft/world/inventory/ContainerInput;)V", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/gui/components/inventory/SlotWidget;clickSlot(Lnet/minecraft/world/inventory/ContainerInput;)V"))
	private boolean mineagen$skipMirroredSlotActions(SlotWidget slot, ContainerInput input) {
		return !PovScreens.isPovScreen((Screen) (Object) this);
	}
}
