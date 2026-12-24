package dev.agaminggod.mineagen.compat.mixin;

import dev.agaminggod.mineagen.server.audit.InterventionAuditHook;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.ParseBox;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Console, RCON, player and command-block commands all dispatch here; both methods are static since 26.4. */
@Mixin(Commands.class)
abstract class CommandsInterventionAuditMixin {
	@Inject(method = "performCommand", at = @At("HEAD"))
	private static void mineagen$auditIntervention(CommandSourceStack source, ParseBox.Result parse, String command, CallbackInfo callback) {
		InterventionAuditHook.beforeCommand(source, ((ParseBoxResultAccessor) parse).mineagen$parseResults(), command);
	}

	@Inject(method = "performCommand", at = @At("RETURN"))
	private static void mineagen$observeGoals(CommandSourceStack source, ParseBox.Result parse, String command, CallbackInfo callback) {
		InterventionAuditHook.afterCommand(source);
	}
}
