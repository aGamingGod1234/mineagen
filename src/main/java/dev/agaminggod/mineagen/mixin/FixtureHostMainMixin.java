package dev.agaminggod.mineagen.mixin;

import dev.agaminggod.mineagen.server.fixture.FixtureServerHost;
import net.minecraft.server.Main;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** With {@code -Dmineagen.fixtureHostPort} set, hands the JVM to {@link FixtureServerHost} after mod init. */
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
