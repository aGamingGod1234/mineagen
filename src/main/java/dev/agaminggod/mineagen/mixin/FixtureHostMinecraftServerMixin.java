package dev.agaminggod.mineagen.mixin;

import dev.agaminggod.mineagen.server.fixture.FixtureServerHost;
import java.nio.file.Path;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Routes per-run server directory and skips disk saves on discarded fixture server stops. */
@Mixin(MinecraftServer.class)
public abstract class FixtureHostMinecraftServerMixin {
	@Inject(method = "getServerDirectory()Ljava/nio/file/Path;", at = @At("HEAD"), cancellable = true)
	private void mineagen$fixtureServerDirectory(CallbackInfoReturnable<Path> cir) {
		if (FixtureServerHost.isActive()) {
			Path dir = FixtureServerHost.activeServerDir();
			if (dir != null) {
				cir.setReturnValue(dir);
			}
		}
	}

	@Redirect(
			method = "stopServer()V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/server/players/PlayerList;saveAll()V")
	)
	private void mineagen$skipPlayerSaveWhenDiscarding(PlayerList playerList) {
		if (!FixtureServerHost.isDiscarding()) {
			playerList.saveAll();
		}
	}

	@Redirect(
			method = "stopServer()V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/server/MinecraftServer;saveAllChunks(ZZZ)Z")
	)
	private boolean mineagen$skipChunkSaveWhenDiscarding(MinecraftServer server, boolean suppressLog, boolean flush, boolean forced) {
		if (FixtureServerHost.isDiscarding()) {
			return false;
		}
		return server.saveAllChunks(suppressLog, flush, forced);
	}
}
