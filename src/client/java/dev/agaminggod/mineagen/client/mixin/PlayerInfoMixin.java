package dev.agaminggod.mineagen.client.mixin;

import dev.agaminggod.mineagen.client.control.AgentClientRoster;
import dev.agaminggod.mineagen.client.render.AgentPlayerSkins;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.PlayerSkin;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(PlayerInfo.class)
abstract class PlayerInfoMixin {
	@Inject(method = "getTabListDisplayName", at = @At("HEAD"), cancellable = true)
	private void mineagen$tabLabel(CallbackInfoReturnable<Component> callback) {
		PlayerInfo info = (PlayerInfo) (Object) this;
		AgentClientRoster.displayName(info.getProfile())
				.ifPresent(name -> callback.setReturnValue(Component.literal(name)));
	}

	/** PlayerInfo builds its skin lookup once, so an agent that joined before the roster would keep the default face. */
	@Inject(method = "getSkin", at = @At("HEAD"), cancellable = true)
	private void mineagen$agentTabSkin(CallbackInfoReturnable<PlayerSkin> callback) {
		AgentPlayerSkins.forProfile(((PlayerInfo) (Object) this).getProfile()).ifPresent(callback::setReturnValue);
	}
}
