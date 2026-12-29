package dev.agaminggod.mineagen.compat.mixin;

import carpet.patches.EntityPlayerMPFake;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Slice;

/**
 * Gives Carpet fake players server-side fall damage. Entity.move checks falls only where the entity is authoritative,
 * and a player is client-authoritative; a fake player has no client, so this one gate opens for it.
 */
@Mixin(Entity.class)
abstract class FakePlayerFallAuthorityMixin {
	@WrapOperation(
			method = "move",
			slice = @Slice(
					from = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;getOnPosLegacy()Lnet/minecraft/core/BlockPos;"),
					to = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;checkFallDamage(DZLnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/core/BlockPos;)V")
			),
			at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;isLocalInstanceAuthoritative()Z")
	)
	private boolean mineagen$serverOwnsFakePlayerFalls(Entity entity, Operation<Boolean> original) {
		return original.call(entity) || entity instanceof EntityPlayerMPFake && !entity.level().isClientSide();
	}
}
