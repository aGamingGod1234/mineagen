package dev.agaminggod.mineagen.compat.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.agaminggod.mineagen.compat.SpawnCosts;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.attribute.EnvironmentAttribute;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.biome.MobSpawnSettings;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** Every tick Minecraft looks up the biome of every mob, only to read a spawn cost that almost no kind of mob has. */
@Mixin(NaturalSpawner.class)
abstract class NaturalSpawnerCostMixin {
	@WrapOperation(method = "lambda$createState$0", require = 0, at = @At(value = "INVOKE", target = "Lnet/minecraft/world/attribute/EnvironmentAttributeSystem;getValue(Lnet/minecraft/world/attribute/EnvironmentAttribute;Lnet/minecraft/core/BlockPos;)Ljava/lang/Object;"))
	private static Object mineagen$skipCostless(EnvironmentAttributeSystem system, EnvironmentAttribute<?> attribute, BlockPos position, Operation<Object> original, @Local(argsOnly = true) ServerLevel level, @Local(argsOnly = true) Entity entity) {
		return SpawnCosts.never(level, entity.getType()) ? MobSpawnSettings.EMPTY : original.call(system, attribute, position);
	}
}
