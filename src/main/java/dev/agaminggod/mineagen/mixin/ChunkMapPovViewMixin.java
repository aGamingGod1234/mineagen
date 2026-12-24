package dev.agaminggod.mineagen.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import dev.agaminggod.mineagen.server.pov.PovViewRedirect;
import java.util.ArrayList;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Centres an operator's chunk view on its POV agent. Only the view moves: the body's ticket stays on its real section,
 * and tick() re-runs updateChunkTracking each tick, so the view follows the agent and vanilla sends the diff.
 *
 * Mods that send chunks their own way (VMP) empty both methods. require = 0 then leaves the view on the body instead of
 * stopping the server; {@link PovViewRedirect#chunkViewFollows()} tells the operator. verifyMixinTargets still fails the
 * build when Minecraft itself moves a target.
 */
@Mixin(ChunkMap.class)
abstract class ChunkMapPovViewMixin {
	@Shadow
	@Final
	private ServerLevel level;

	@ModifyExpressionValue(method = "updateChunkTracking(Lnet/minecraft/server/level/ServerPlayer;)V", require = 0, at = @At(
			value = "INVOKE", target = "Lnet/minecraft/server/level/ServerPlayer;chunkPosition()Lnet/minecraft/world/level/ChunkPos;"))
	private ChunkPos mineagen$trackAroundPovAnchor(ChunkPos bodyChunk, @Local(argsOnly = true) ServerPlayer player) {
		return PovViewRedirect.chunkViewAnchor(player, bodyChunk);
	}

	// The list tick() fills with players that changed section; every tracked entity is then re-checked against it.
	@ModifyExpressionValue(method = "tick()V", require = 0, at = @At(
			value = "INVOKE", target = "Lcom/google/common/collect/Lists;newArrayList()Ljava/util/ArrayList;"))
	private ArrayList<ServerPlayer> mineagen$recheckPovViewers(ArrayList<ServerPlayer> movedPlayers) {
		PovViewRedirect.addAnchoredViewers(level.players(), movedPlayers);
		return movedPlayers;
	}
}
