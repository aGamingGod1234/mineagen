package dev.agaminggod.mineagen.compat.mixin;

import carpet.patches.EntityPlayerMPFake;
import com.mojang.authlib.GameProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Carpet 26.1's fake player checkFallDamage and Entity.doCheckFallDamage call each other until a StackOverflowError,
 * once FakePlayerFallAuthorityMixin runs the check; this uses vanilla's ServerPlayer handling, as 26.2+ does.
 */
@Mixin(EntityPlayerMPFake.class)
abstract class FakePlayerFallDamageMixin extends ServerPlayer {
	private FakePlayerFallDamageMixin(MinecraftServer server, ServerLevel level, GameProfile profile, ClientInformation information) {
		super(server, level, profile, information);
	}

	@Inject(method = "checkFallDamage", at = @At("HEAD"), cancellable = true)
	private void mineagen$vanillaFallDamage(double y, boolean onGround, BlockState state, BlockPos pos, CallbackInfo ci) {
		super.checkFallDamage(y, onGround, state, pos);
		ci.cancel();
	}
}
