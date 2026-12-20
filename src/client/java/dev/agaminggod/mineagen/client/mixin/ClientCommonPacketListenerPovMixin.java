package dev.agaminggod.mineagen.client.mixin;

import dev.agaminggod.mineagen.client.pov.input.PovOutgoingRelay;
import net.minecraft.client.multiplayer.ClientCommonPacketListenerImpl;
import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Vanilla screens send their packets from here; during a takeover those for the agent's body are relayed to it. */
@Mixin(ClientCommonPacketListenerImpl.class)
abstract class ClientCommonPacketListenerPovMixin {
	@Inject(method = "send(Lnet/minecraft/network/protocol/Packet;)V", at = @At("HEAD"), cancellable = true)
	private void mineagen$relayAgentScreenPackets(Packet<?> packet, CallbackInfo callback) {
		if (PovOutgoingRelay.intercept(packet)) callback.cancel();
	}
}
