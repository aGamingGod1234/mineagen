package dev.agaminggod.mineagen.client.compat.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.agaminggod.mineagen.client.gui.ground.RealGroundSpecks;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;

/** Rain that lands round the player is the player's; the control center's window makes its own round the bot. */
@Mixin(ClientLevel.class)
abstract class WeatherSpecksMixin {
	@WrapMethod(method = "tickWeatherEffects")
	private void mineagen$roundThePlayer(Operation<Void> game) {
		RealGroundSpecks.roundPlayer(game::call);
	}
}
