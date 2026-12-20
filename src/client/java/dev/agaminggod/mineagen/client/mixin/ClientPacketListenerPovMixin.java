package dev.agaminggod.mineagen.client.mixin;

import dev.agaminggod.mineagen.client.pov.PovClient;
import dev.agaminggod.mineagen.client.pov.screen.PovScreens;
import net.minecraft.network.protocol.game.ClientboundMerchantOffersPacket;
import net.minecraft.network.protocol.game.ClientboundPlaceGhostRecipePacket;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Rebinds or ends the agent view on respawn, and sends the agent's merchant offers and ghost recipes to the mirror. */
@Mixin(ClientPacketListener.class)
abstract class ClientPacketListenerPovMixin {
	@Inject(method = "handleRespawn", at = @At("TAIL"))
	private void mineagen$keepPovCamera(ClientboundRespawnPacket packet, CallbackInfo callback) {
		PovClient.afterRespawn(Minecraft.getInstance());
	}

	// These name the agent's container, which only the mirrored screen shows.
	@Inject(method = "handleMerchantOffers", at = @At("HEAD"), cancellable = true)
	private void mineagen$mirrorMerchantOffers(ClientboundMerchantOffersPacket packet, CallbackInfo callback) {
		if (Minecraft.getInstance().isSameThread() && PovScreens.acceptMerchantOffers(packet)) callback.cancel();
	}

	@Inject(method = "handlePlaceRecipe", at = @At("HEAD"), cancellable = true)
	private void mineagen$mirrorGhostRecipe(ClientboundPlaceGhostRecipePacket packet, CallbackInfo callback) {
		if (Minecraft.getInstance().isSameThread() && PovScreens.acceptGhostRecipe(packet)) callback.cancel();
	}
}
