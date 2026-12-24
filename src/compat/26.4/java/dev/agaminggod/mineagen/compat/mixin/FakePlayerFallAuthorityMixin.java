package dev.agaminggod.mineagen.compat.mixin;

import carpet.patches.EntityPlayerMPFake;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Gives Carpet fake players server-side fall damage. Since 26.4 the entity adds up its fall and checks the landing after
 * the tick's movement, in applyEffectsFromBlocks, and only where it is authoritative; a player is client-authoritative,
 * and a fake player has no client, so this one gate opens for it.
 */
@Mixin(Entity.class)
abstract class FakePlayerFallAuthorityMixin {
	@WrapOperation(
			method = "applyEffectsFromBlocks(Ljava/util/List;Z)V",
			at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;isLocalInstanceAuthoritative()Z")
	)
	private boolean mineagen$serverOwnsFakePlayerFalls(Entity entity, Operation<Boolean> original) {
		return original.call(entity) || entity instanceof EntityPlayerMPFake && !entity.level().isClientSide();
	}
}
