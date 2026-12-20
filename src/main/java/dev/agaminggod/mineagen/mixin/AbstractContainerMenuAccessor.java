package dev.agaminggod.mineagen.mixin;

import java.util.List;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.DataSlot;
import net.minecraft.world.inventory.MenuType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(AbstractContainerMenu.class)
public interface AbstractContainerMenuAccessor {
	@Accessor("dataSlots")
	List<DataSlot> mineagen$getDataSlots();

	/** Null for menus vanilla never opens by type, such as the player inventory (getType() throws for them). */
	@Accessor("menuType")
	MenuType<?> mineagen$getMenuType();
}
