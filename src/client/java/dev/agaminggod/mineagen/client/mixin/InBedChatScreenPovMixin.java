package dev.agaminggod.mineagen.client.mixin;

import dev.agaminggod.mineagen.client.pov.PovClient;
import dev.agaminggod.mineagen.client.pov.input.OperatorInputSender;
import dev.agaminggod.mineagen.pov.OperatorAction;
import net.minecraft.client.gui.screens.InBedChatScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** During a takeover Leave Bed (and Escape) go to the server as an operator action that wakes the agent instead. */
@Mixin(InBedChatScreen.class)
abstract class InBedChatScreenPovMixin {
	@Inject(method = "sendWakeUp", at = @At("HEAD"), cancellable = true)
	private void mineagen$wakeAgent(CallbackInfo callback) {
		if (!PovClient.isTakeover()) return;
		OperatorInputSender.sendAction(OperatorAction.LEAVE_BED, 0, 0, 0);
		callback.cancel();
	}
}
