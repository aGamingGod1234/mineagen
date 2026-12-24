package dev.agaminggod.mineagen.client.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.agaminggod.mineagen.client.gui.ground.RealGroundSpecks;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Lets the control center's window have the game's own particles round its bot, however far the player is, and without their sounds. */
@Mixin(ClientLevel.class)
abstract class ClientLevelSpecksMixin {
	@Inject(method = "doAddParticle", at = @At("HEAD"))
	private void mineagen$nearTheBot(ParticleOptions particle, boolean anyway, boolean always, double x, double y, double z, double dx, double dy, double dz, CallbackInfo info) {
		RealGroundSpecks.before(anyway, x, y, z);
	}

	@Inject(method = "doAddParticle", at = @At("RETURN"))
	private void mineagen$made(CallbackInfo info) {
		RealGroundSpecks.after();
	}

	@ModifyExpressionValue(method = "doAddParticle", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;position()Lnet/minecraft/world/phys/Vec3;"))
	private Vec3 mineagen$fromTheWindow(Vec3 player) {
		return RealGroundSpecks.viewer(player);
	}

	@Inject(method = "animateTick", at = @At("HEAD"))
	private void mineagen$roundThePlayer(CallbackInfo info) {
		RealGroundSpecks.roundPlayer(true);
	}

	@Inject(method = "animateTick", at = @At("RETURN"))
	private void mineagen$doneRoundThePlayer(CallbackInfo info) {
		RealGroundSpecks.roundPlayer(false);
	}

	@Inject(method = {"playSound", "playPlayerSound", "playLocalSound(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/sounds/SoundEvent;Lnet/minecraft/sounds/SoundSource;FF)V"},
			at = @At("HEAD"), cancellable = true)
	private void mineagen$quietly(CallbackInfo info) {
		if (RealGroundSpecks.silent()) info.cancel();
	}
}
