package dev.agaminggod.mineagen.compat.mixin;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** The furnace's own burn duration, which smokers and blast furnaces adjust. */
@Mixin(AbstractFurnaceBlockEntity.class)
public interface FurnaceBurnDurationInvoker {
	@Invoker("getBurnDuration")
	int mineagen$burnDuration(ServerLevel level, ItemStack stack);
}
