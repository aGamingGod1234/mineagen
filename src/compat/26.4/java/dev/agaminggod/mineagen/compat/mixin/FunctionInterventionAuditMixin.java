package dev.agaminggod.mineagen.compat.mixin;

import dev.agaminggod.mineagen.server.audit.InterventionAuditHook;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.server.ServerFunctionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Functions bypass performCommand and the audit cannot see what they change, so each run marks coverage partial. Static since 26.4. */
@Mixin(ServerFunctionManager.class)
abstract class FunctionInterventionAuditMixin {
	@Inject(method = "execute", at = @At("HEAD"))
	private static void mineagen$auditFunctionStart(CommandFunction<CommandSourceStack> function, CommandSourceStack source, CallbackInfo callback) {
		InterventionAuditHook.functionExecuted(source.getServer(), function.id().toString());
	}
}
