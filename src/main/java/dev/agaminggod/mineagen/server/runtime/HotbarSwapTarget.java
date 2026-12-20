package dev.agaminggod.mineagen.server.runtime;

import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * The hotbar slot a stack swapped in from the pack lands in. The fall catch and every other bucket reflex place only
 * from the hotbar or offhand, so a swap over the water bucket sends it to the pack: in a 6 Dec End game a pillar's block
 * swapped in over the held bucket twice, and the next knock-off from that pillar fell 22 blocks with no catch.
 */
public final class HotbarSwapTarget {
	public static final int EMPTY = 0, WATER_BUCKET = 1, TOOL = 2, OTHER = 3;

	private HotbarSwapTarget() {
	}

	/** The selected slot unless it holds the water bucket; then an empty slot, a plain item, any non-bucket slot. */
	public static int slot(Inventory inventory) {
		int[] kinds = new int[9];
		for (int slot = 0; slot < 9; slot++) kinds[slot] = kind(inventory.getItem(slot));
		return slot(inventory.getSelectedSlot(), kinds);
	}

	/** An empty slot, then a plain item (no tool, weapon or damageable gear), then the selected slot, then a tool; never the water bucket while another slot is free of it. */
	public static int spare(Inventory inventory) {
		int[] kinds = new int[9];
		for (int slot = 0; slot < 9; slot++) kinds[slot] = kind(inventory.getItem(slot));
		return spare(inventory.getSelectedSlot(), kinds);
	}

	public static int kind(ItemStack stack) {
		if (stack.isEmpty()) return EMPTY;
		if (stack.is(Items.WATER_BUCKET)) return WATER_BUCKET;
		if (stack.isDamageableItem() || stack.has(DataComponents.TOOL) || stack.has(DataComponents.WEAPON)) return TOOL;
		return OTHER;
	}

	public static int slot(int selected, int[] kinds) {
		return kinds[selected] != WATER_BUCKET ? selected : spare(selected, kinds);
	}

	public static int spare(int selected, int[] kinds) {
		for (int want : new int[] {EMPTY, OTHER}) for (int slot = 0; slot < 9; slot++) if (kinds[slot] == want) return slot;
		if (kinds[selected] != WATER_BUCKET) return selected;
		for (int slot = 0; slot < 9; slot++) if (kinds[slot] == TOOL) return slot;
		return selected;
	}
}
