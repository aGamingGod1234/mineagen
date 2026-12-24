package dev.agaminggod.mineagen.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.AgentCommands;
import dev.agaminggod.mineagen.server.AgentManager;
import dev.agaminggod.mineagen.server.AgentServerRuntime;
import dev.agaminggod.mineagen.server.conversation.MinecraftWhisperDelivery;
import dev.agaminggod.mineagen.server.conversation.NativeAgentWhisperTargets;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ChatType;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.OutgoingChatMessage;
import net.minecraft.network.chat.PlayerChatMessage;
import net.minecraft.server.commands.MsgCommand;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(MsgCommand.class)
public abstract class MsgCommandMixin {
	// Wraps the send instead of redirecting it: chat mods (Styled Chat) redirect this same call, and only one redirect fits.
	@WrapOperation(
			method = "sendMessage",
			at = @At(
					value = "INVOKE",
					target = "Lnet/minecraft/server/level/ServerPlayer;sendChatMessage(Lnet/minecraft/network/chat/OutgoingChatMessage;ZLnet/minecraft/network/chat/ChatType$Bound;)V"
			)
	)
	private static void mineagen$routeAgentWhisper(
			ServerPlayer recipient,
			OutgoingChatMessage outgoing,
			boolean filtered,
			ChatType.Bound bound,
			Operation<Void> original,
			@Local(argsOnly = true) CommandSourceStack source,
			@Local(argsOnly = true) PlayerChatMessage message
	) {
		if (!(source.getEntity() instanceof ServerPlayer sender)) {
			original.call(recipient, outgoing, filtered, bound);
			return;
		}
		AgentManager manager = AgentManager.get(source.getServer());
		var agentId = NativeAgentWhisperTargets.fromRecords(manager.records()).resolve(recipient.getUUID());
		if (agentId.isEmpty()) {
			original.call(recipient, outgoing, filtered, bound);
			return;
		}
		try {
			AgentServerRuntime.sendNativeDirectMessage(
					source.getServer(), sender, agentId.orElseThrow(),
					MinecraftWhisperDelivery.nativeText(message, filtered)
			);
		} catch (AgentDomainException exception) {
			source.sendFailure(Component.literal(AgentCommands.whisperRefusal(
					source, manager.registry().require(agentId.orElseThrow()), exception)));
		}
	}
}
