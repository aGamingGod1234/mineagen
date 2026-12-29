package dev.agaminggod.mineagen.mixin;

import dev.agaminggod.mineagen.server.perception.FarSight;
import dev.agaminggod.mineagen.world.ChunkDemotionHook;
import dev.agaminggod.mineagen.world.ReadyChunks;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelHeightAccessor;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tells far sight and ReadyChunks which chunk dropped below full status. This runs inside runDistanceManagerUpdates
 * before getChunkNow's cache is cleared, and no look runs in there, so both always hear of it first.
 */
@Mixin(ChunkHolder.class)
abstract class ChunkHolderDemotionMixin implements ChunkDemotionHook {
	@Shadow @Final private LevelHeightAccessor levelHeightAccessor;

	@Inject(method = "demoteFullChunk", at = @At("HEAD"))
	private void mineagen$reportDemotion(ChunkMap chunkMap, FullChunkStatus status, CallbackInfo callback) {
		if (!(levelHeightAccessor instanceof ServerLevel level)) return;
		long key = ((ChunkHolder) (Object) this).getPos().pack();
		ReadyChunks.demoted(level, key);
		FarSight.chunkDemoted(level, key);
	}
}
