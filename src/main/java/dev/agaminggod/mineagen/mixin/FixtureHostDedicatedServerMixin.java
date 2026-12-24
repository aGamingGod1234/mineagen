package dev.agaminggod.mineagen.mixin;

import dev.agaminggod.mineagen.server.fixture.FixtureServerHost;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.util.Util;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keeps shared Minecraft worker executors alive across in-JVM fixture server lifecycles. */
@Mixin(DedicatedServer.class)
public abstract class FixtureHostDedicatedServerMixin {
	@Redirect(
			method = "stopServer()V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/util/Util;shutdownExecutors()V")
	)
	private void mineagen$keepExecutorsInFixtureHost() {
		if (!FixtureServerHost.isActive()) {
			Util.shutdownExecutors();
		}
	}

	@Inject(method = "onServerExit()V", at = @At("TAIL"))
	private void mineagen$notifyFixtureHostExit(CallbackInfo ci) {
		if (FixtureServerHost.isActive()) {
			FixtureServerHost.onServerExited((DedicatedServer) (Object) this);
		}
	}
}
