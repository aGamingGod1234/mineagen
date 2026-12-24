package dev.agaminggod.mineagen.client.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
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
	@WrapMethod(method = "doAddParticle")
	private void mineagen$nearTheBot(ParticleOptions particle, boolean anyway, boolean always, double x, double y, double z, double dx, double dy, double dz, Operation<Void> game) {
		RealGroundSpecks.make(anyway, x, y, z, () -> game.call(particle, anyway, always, x, y, z, dx, dy, dz));
	}

	@ModifyExpressionValue(method = "doAddParticle", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Camera;position()Lnet/minecraft/world/phys/Vec3;"))
	private Vec3 mineagen$fromTheWindow(Vec3 player) {
		return RealGroundSpecks.viewer(player);
	}

	@WrapMethod(method = "animateTick")
	private void mineagen$roundThePlayer(int x, int y, int z, Operation<Void> game) {
		RealGroundSpecks.roundPlayer(() -> game.call(x, y, z));
	}

	@Inject(method = {"playSound", "playPlayerSound", "playLocalSound(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/sounds/SoundEvent;Lnet/minecraft/sounds/SoundSource;FF)V"},
			at = @At("HEAD"), cancellable = true)
	private void mineagen$quietly(CallbackInfo info) {
		if (RealGroundSpecks.silent()) info.cancel();
	}
}
