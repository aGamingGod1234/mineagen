package dev.agaminggod.mineagen.client.mixin;

import dev.agaminggod.mineagen.client.gui.ground.RealGroundSpecks;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The control center's window shows the particles near its bot; those made for it alone stay out of the player's world. */
@Mixin(ParticleEngine.class)
abstract class ParticleEngineSpecksMixin {
	@Inject(method = "add", at = @At("HEAD"), cancellable = true)
	private void mineagen$toTheWindow(Particle particle, CallbackInfo info) {
		if (RealGroundSpecks.takes(particle)) info.cancel();
	}

	/** Not one the game turns away because there are too many of its kind. */
	@Inject(method = "add", at = @At(value = "INVOKE", target = "Ljava/util/Queue;add(Ljava/lang/Object;)Z"))
	private void mineagen$alsoToTheWindow(Particle particle, CallbackInfo info) {
		RealGroundSpecks.shares(particle);
	}

	@Inject(method = "clearParticles", at = @At("HEAD"))
	private void mineagen$gone(CallbackInfo info) {
		RealGroundSpecks.gone();
	}
}
