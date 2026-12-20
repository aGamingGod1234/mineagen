package dev.agaminggod.mineagen.client.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.agaminggod.mineagen.client.pov.PovClient;
import dev.agaminggod.mineagen.client.pov.PovHudProxy;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.GameType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** During a takeover infinite-materials checks get the agent's answer, so the inventory follows the agent's mode. */
@Mixin(Player.class)
abstract class PlayerInfiniteMaterialsPovMixin {
	@ModifyReturnValue(method = "hasInfiniteMaterials", at = @At("RETURN"))
	private boolean mineagen$agentMaterials(boolean original) {
		if (!PovClient.isTakeover() || (Object) this != Minecraft.getInstance().player) return original;
		GameType agentMode = PovHudProxy.gameMode();
		return agentMode == null ? original : agentMode == GameType.CREATIVE;
	}
}
