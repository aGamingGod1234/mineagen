package dev.agaminggod.mineagen.mixin;

import dev.agaminggod.mineagen.server.AgentManager;
import dev.agaminggod.mineagen.server.NightSleepers;
import java.util.List;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.SleepStatus;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** A bot is a player to Minecraft; who must sleep for the night to pass is counted without it. */
@Mixin(SleepStatus.class)
abstract class SleepStatusMixin {
	@ModifyVariable(method = {"update", "areEnoughDeepSleeping"}, at = @At("HEAD"), argsOnly = true)
	private List<ServerPlayer> mineagen$peopleOnly(List<ServerPlayer> players) {
		return !NightSleepers.on() ? players : NightSleepers.people(players, player -> AgentManager.playerDisplayName(player).isPresent(), ServerPlayer::isSpectator);
	}
}
