package dev.agaminggod.mineagen.mixin;

import dev.agaminggod.mineagen.server.AgentServerRuntime;
import java.util.function.BooleanSupplier;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tells the bridge that a server with nobody on it is pausing (server.properties pause-when-empty-seconds). tickServer
 * itself calls tickConnection only on that path, where it returns before Fabric's tick events and isPaused() stays false.
 */
@Mixin(MinecraftServer.class)
public abstract class MinecraftServerEmptyPauseMixin {
	@Inject(
			method = "tickServer(Ljava/util/function/BooleanSupplier;)V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;tickConnection()V")
	)
	private void mineagen$emptyPauseTick(BooleanSupplier hasTimeLeft, CallbackInfo ci) {
		AgentServerRuntime.emptyPauseTick((MinecraftServer) (Object) this);
	}
}
