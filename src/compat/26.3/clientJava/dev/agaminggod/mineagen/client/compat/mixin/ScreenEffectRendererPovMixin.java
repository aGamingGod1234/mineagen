package dev.agaminggod.mineagen.client.compat.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.agaminggod.mineagen.client.compat.PovAvatarState;
import dev.agaminggod.mineagen.client.pov.PovClient;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * During an agent view the in-block, underwater and fire overlays read the agent and draw nothing without one.
 * Since 26.3 they draw from the player state LevelExtractor fills; the extracted avatar is the agent's, so it also drives
 * the spectator overlay gate and the first-person arm. The body comes straight from the entity render dispatcher, since a
 * culling mod hooking extractEntity can return a plain state and vanilla's avatar check then crashes.
 */
@Mixin(LevelExtractor.class)
abstract class ScreenEffectRendererPovMixin {
	@Shadow
	@Final
	private LevelRenderer levelRenderer;

	@WrapOperation(method = "extractPlayerState", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;extractEntity(Lnet/minecraft/world/entity/Entity;F)Lnet/minecraft/client/renderer/entity/state/EntityRenderState;"))
	private EntityRenderState mineagen$povAvatar(LevelExtractor extractor, Entity player, float partialTick, Operation<EntityRenderState> original) {
		AbstractClientPlayer agent = PovClient.isActive() ? PovClient.agentPlayer() : null;
		return PovAvatarState.agentOrLocal(agent, body -> levelRenderer.entityRenderDispatcher().extractEntity(body, partialTick),
				() -> original.call(extractor, player, partialTick));
	}

	@WrapOperation(method = "extractPlayerState", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;getViewBlockingState(Lnet/minecraft/client/player/LocalPlayer;Lnet/minecraft/client/renderer/culling/Frustum;)Lnet/minecraft/world/level/block/state/BlockState;"))
	private static BlockState mineagen$povViewBlockingState(LocalPlayer player, Frustum frustum, Operation<BlockState> original) {
		if (!PovClient.isActive()) return original.call(player, frustum);
		AbstractClientPlayer agent = PovClient.agentPlayer();
		return agent == null ? null : mineagen$viewBlockingState(agent, frustum);
	}

	// LevelExtractor.getViewBlockingState, which only takes the local player, run on the agent's body.
	private static BlockState mineagen$viewBlockingState(AbstractClientPlayer player, Frustum frustum) {
		if (player.noPhysics) return null;
		AABB nearPlane = frustum.getNearPlaneBounds().move(player.getEyePosition());
		BlockPos.MutableBlockPos test = new BlockPos.MutableBlockPos();
		for (int i = 0; i < 8; i++) {
			test.set(player.getX() + ((i >> 0) % 2 - 0.5F) * player.getBbWidth() * 0.8F,
					player.getEyeY() + ((i >> 1) % 2 - 0.5F) * 0.1F * player.getScale(),
					player.getZ() + ((i >> 2) % 2 - 0.5F) * player.getBbWidth() * 0.8F);
			BlockState state = player.level().getBlockState(test);
			if (state.getRenderShape() != RenderShape.INVISIBLE && state.isViewBlocking(player.level(), test, nearPlane)) return state;
		}
		return null;
	}

	@WrapOperation(method = "extractPlayerState", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/player/LocalPlayer;isEyeInFluid(Lnet/minecraft/tags/TagKey;)Z"))
	private boolean mineagen$povEyeInFluid(LocalPlayer player, TagKey<Fluid> fluid, Operation<Boolean> original) {
		if (!PovClient.isActive()) return original.call(player, fluid);
		AbstractClientPlayer agent = PovClient.agentPlayer();
		return agent != null && agent.isEyeInFluid(fluid);
	}

	@WrapOperation(method = "extractPlayerState", at = @At(value = "INVOKE",
			target = "Lnet/minecraft/client/player/LocalPlayer;isOnFire()Z"))
	private boolean mineagen$povOnFire(LocalPlayer player, Operation<Boolean> original) {
		if (!PovClient.isActive()) return original.call(player);
		AbstractClientPlayer agent = PovClient.agentPlayer();
		return agent != null && agent.isOnFire();
	}
}
