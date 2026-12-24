package dev.agaminggod.mineagen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.agaminggod.mineagen.server.fixture.FixtureServerHost;
import net.minecraft.server.dedicated.DedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keeps shared Minecraft worker executors alive across in-JVM fixture server lifecycles. */
@Mixin(DedicatedServer.class)
public abstract class FixtureHostDedicatedServerMixin {
	@WrapOperation(
			method = "stopServer()V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Util;shutdownExecutors()V")
	)
	private void mineagen$keepExecutorsInFixtureHost(Operation<Void> original) {
		if (!FixtureServerHost.isActive()) {
			original.call();
		}
	}

	@Inject(method = "onServerExit()V", at = @At("TAIL"))
	private void mineagen$notifyFixtureHostExit(CallbackInfo ci) {
		if (FixtureServerHost.isActive()) {
			FixtureServerHost.onServerExited((DedicatedServer) (Object) this);
		}
	}
}
