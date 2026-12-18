package dev.agaminggod.mineagen.mixin;

import dev.agaminggod.mineagen.server.fixture.FixtureServerHost;
import net.minecraft.server.Main;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts server startup right after Bootstrap and Fabric mod initialization when
 * {@code -Dmineagen.fixtureHostPort} is set, handing the JVM to {@link FixtureServerHost}.
 */
@Mixin(Main.class)
public abstract class FixtureHostMainMixin {
	@Inject(
			method = "main([Ljava/lang/String;)V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/server/dedicated/DedicatedServerSettings;forceSave()V"),
			cancellable = true
	)
	private static void mineagen$enterFixtureHost(String[] args, CallbackInfo ci) {
		if (FixtureServerHost.runIfConfigured()) {
			ci.cancel();
		}
	}
}
