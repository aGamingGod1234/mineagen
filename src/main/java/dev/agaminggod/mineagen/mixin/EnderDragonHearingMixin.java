package dev.agaminggod.mineagen.mixin;

import dev.agaminggod.mineagen.server.perception.HearingPerception;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.phases.EnderDragonPhase;
import net.minecraft.world.entity.boss.enderdragon.phases.EnderDragonPhaseManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * The dragon's wing flaps and growls are client-only sounds with no packet; their timing rules also run on the
 * server, so each is raised to hearing at the server tick where a client plays it.
 */
@Mixin(EnderDragon.class)
abstract class EnderDragonHearingMixin {
	@Shadow private int growlTime;
	@Shadow @Final private EnderDragonPhaseManager phaseManager;
	/** Growl timing draws from its own source so the server dragon's random sequence stays vanilla. */
	@Unique private final RandomSource mineagen$growlRandom = RandomSource.create();

	/** Runs on both sides when flapTime's cosine crosses -0.3 upward. */
	@Inject(method = "onFlap", at = @At("HEAD"))
	private void mineagen$hearFlap(CallbackInfo callback) {
		EnderDragon dragon = (EnderDragon) (Object) this;
		if (!dragon.level().isClientSide() && !dragon.isSilent()) HearingPerception.clientLocalSound(dragon, SoundEvents.ENDER_DRAGON_FLAP, 5.0F);
	}

	/**
	 * aiStep's client branch: unless silent or sitting, a growl every 200-399 ticks (the server's growlTime is unused, so
	 * it counts here). A live dragon in the sitting-attacking phase also growls every tick.
	 */
	@Inject(method = "aiStep", at = @At("HEAD"))
	private void mineagen$hearGrowl(CallbackInfo callback) {
		EnderDragon dragon = (EnderDragon) (Object) this;
		if (dragon.level().isClientSide()) return;
		if (!dragon.isSilent() && !phaseManager.getCurrentPhase().isSitting() && --growlTime < 0) {
			HearingPerception.clientLocalSound(dragon, SoundEvents.ENDER_DRAGON_GROWL, 2.5F);
			growlTime = 200 + mineagen$growlRandom.nextInt(200);
		}
		if (!dragon.isNoAi() && !dragon.isDeadOrDying() && phaseManager.getCurrentPhase().getPhase() == EnderDragonPhase.SITTING_ATTACKING) {
			HearingPerception.clientLocalSound(dragon, SoundEvents.ENDER_DRAGON_GROWL, 2.5F);
		}
	}
}
