package dev.agaminggod.mineagen.client.compat.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.agaminggod.mineagen.client.gui.ground.RealGroundSpecks;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.server.level.ParticleStatus;
import org.spongepowered.asm.mixin.Mixin;

/** Rain that lands round the player is the player's; the control center's window makes its own round the bot. */
@Mixin(WeatherEffectRenderer.class)
abstract class WeatherSpecksMixin {
	@WrapMethod(method = "tickRainParticles")
	private void mineagen$roundThePlayer(ClientLevel level, Camera camera, int ticks, ParticleStatus particles, int radius, Operation<Void> game) {
		RealGroundSpecks.roundPlayer(() -> game.call(level, camera, ticks, particles, radius));
	}
}
