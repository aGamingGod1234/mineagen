package dev.agaminggod.mineagen.mixin;

import carpet.helpers.EntityPlayerActionPack;
import carpet.patches.EntityPlayerMPFake;
import dev.agaminggod.mineagen.server.runtime.controller.BrinkGuard;
import dev.agaminggod.mineagen.server.runtime.input.CarpetActionArbitration;
import dev.agaminggod.mineagen.server.runtime.input.CarpetInputStateSink;
import dev.agaminggod.mineagen.server.runtime.input.DigPause;
import dev.agaminggod.mineagen.server.runtime.input.HeldDigKey;
import dev.agaminggod.mineagen.server.runtime.input.ModelPlayerInputBridge;
import dev.agaminggod.mineagen.server.runtime.input.VanillaMoveInput;
import dev.agaminggod.mineagen.server.runtime.input.VanillaSprint;
import java.util.function.Supplier;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = EntityPlayerActionPack.class, remap = false)
abstract class EntityPlayerActionPackMixin implements DigPause.Pack {
	@Inject(method = "getTarget", at = @At("HEAD"), cancellable = true)
	private static void mineagen$reuseAttackTarget(ServerPlayer player,
			org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable<net.minecraft.world.phys.HitResult> callback) {
		net.minecraft.world.phys.HitResult target = CarpetInputStateSink.takeAttackTarget(player);
		if (target != null) callback.setReturnValue(target);
	}

	@Shadow
	@Final
	private ServerPlayer player;

	@Shadow
	private float forward;

	@Shadow
	private float strafing;

	@Shadow
	private boolean sprinting;

	@Shadow
	private boolean sneaking;

	@Shadow
	@Final
	private java.util.Map<EntityPlayerActionPack.ActionType, EntityPlayerActionPack.Action> actions;

	@Shadow
	private int blockHitDelay;

	@Unique
	private final HeldDigKey mineagen$heldDigKey = new HeldDigKey();

	/** What is left of the pause after a broken block while a block that breaks at the first touch is hit. */
	@Unique
	private int mineagen$owedPause;

	@Override
	public void mineagen$passPause(boolean owed) {
		mineagen$owedPause = owed ? Math.max(mineagen$owedPause, blockHitDelay) : 0;
		blockHitDelay = 0;
	}

	@Inject(method = "onUpdate", at = @At("TAIL"))
	private void mineagen$applyAuthoredVehicleInputs(CallbackInfo callback) {
		// Replaces Carpet's sneak-only 0.3 with the client's item-use, crouch/crawl and Swift Sneak scaling.
		if (player instanceof EntityPlayerMPFake) {
			// At a lethal brink: crouch at the lip and hold still against shoves.
			BrinkGuard.Keys keys = ModelPlayerInputBridge.guard(player, forward, strafing, sneaking);
			BrinkGuard.applySneak(player, keys);
			// Carpet's held jump set the jump key earlier this tick; a refused jump releases it before the move.
			if (keys.jumpRefused()) player.setJumping(false);
			// An airborne walk-back lowers a raised shield before the move reads the item-use slowdown.
			if (keys.lowerShield() && player.isUsingItem()) player.releaseUsingItem();
			VanillaMoveInput.apply(player, keys.forward(), keys.strafe());
			// Runs before this tick's move, so the collision and movement are last tick's, as on a client.
			boolean keep = VanillaSprint.keeps(sprinting && !keys.sneak(), keys.forward(), player.horizontalCollision,
					VanillaSprint.minorCollision(player.getYRot(), keys.strafe(), keys.forward(), player.getX() - player.xo, player.getZ() - player.zo),
					player.isSwimming(), VanillaSprint.enoughFood(player.isPassenger(), player.getFoodData().getFoodLevel(),
							player.getAbilities().mayfly));
			if (player.isSprinting() != keep) player.setSprinting(keep);
		}
		ModelPlayerInputBridge.tickPlayer(player);
		if (mineagen$owedPause > 0 && actions.containsKey(EntityPlayerActionPack.ActionType.ATTACK)) {
			blockHitDelay = Math.max(blockHitDelay, mineagen$owedPause);
			mineagen$owedPause = 0;
			mineagen$heldDigKey.hitBlock();
		}
		if (player instanceof EntityPlayerMPFake)
			blockHitDelay = mineagen$heldDigKey.tick(player, blockHitDelay, actions.containsKey(EntityPlayerActionPack.ActionType.ATTACK));
	}

	@Redirect(
			method = "onUpdate",
			at = @At(
					value = "INVOKE",
					target = "Lcarpet/helpers/EntityPlayerActionPack$Action;tick(Lcarpet/helpers/EntityPlayerActionPack;Lcarpet/helpers/EntityPlayerActionPack$ActionType;)Ljava/lang/Boolean;"
			)
	)
	private Boolean mineagen$arbitrateExactHandUse(
			EntityPlayerActionPack.Action action,
			EntityPlayerActionPack actionPack,
			EntityPlayerActionPack.ActionType actionType
	) {
		Supplier<Boolean> original = () -> ((EntityPlayerActionInvoker) (Object) action)
				.mineagen$invokeTick(actionPack, actionType);
		if (actionType != EntityPlayerActionPack.ActionType.ATTACK) return original.get();
		// Null is Carpet's skipped-Action.tick result; onUpdate keeps continuous actions until Action.done.
		return CarpetActionArbitration.arbitrate(player,
				() -> CarpetInputStateSink.tickAttack(player, action, original));
	}
}
