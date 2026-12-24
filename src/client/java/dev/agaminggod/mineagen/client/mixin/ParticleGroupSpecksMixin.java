package dev.agaminggod.mineagen.client.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.agaminggod.mineagen.client.gui.ground.RealGroundSpecks;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleGroup;
import org.spongepowered.asm.mixin.Mixin;

/** What a particle gives off belongs where that particle does: a drop's splash to the drop, an ember's smoke to the ember. */
@Mixin(ParticleGroup.class)
abstract class ParticleGroupSpecksMixin {
	@WrapMethod(method = "tickParticle")
	private void mineagen$with(Particle particle, Operation<Void> game) {
		if (RealGroundSpecks.isRoundPlayer(particle)) RealGroundSpecks.roundPlayer(() -> game.call(particle));
		else game.call(particle);
	}
}
