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
	/** {@link #blocks} only: a plain item a reflex or a later step needs from the hotbar (food, a bucket, a totem, a pearl, an eye). */
	public static final int KEPT = 4;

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

	/**
	 * Where travel's build blocks from the main inventory go. They stay on the hotbar (the lava plug and seal take blocks
	 * only from there), so the slot is not given back unless {@link #givesBack} says so; {@code held} is the slot held
	 * before travel's first switch.
	 */
	public static int blocks(Inventory inventory, int held) {
		int[] kinds = new int[9];
		for (int slot = 0; slot < 9; slot++) kinds[slot] = buildKind(inventory.getItem(slot));
		return blocks(held >= 0 && held < 9 ? held : inventory.getSelectedSlot(), kinds);
	}

	/** {@link #kind}, with a plain item that reflexes eat, place or throw from the hotbar marked {@link #KEPT}. */
	public static int buildKind(ItemStack stack) {
		int kind = kind(stack);
		if (kind != OTHER) return kind;
		if (stack.get(DataComponents.FOOD) != null || stack.is(Items.TOTEM_OF_UNDYING) || stack.is(Items.ENDER_PEARL) || stack.is(Items.ENDER_EYE)
				|| net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath().endsWith("bucket")) return KEPT;
		return kind;
	}

	/**
	 * An empty slot; then a plain item other than the held one; then the held slot; then a tool; then a kept item (food,
	 * a bucket, a totem, a pearl, an eye); the water bucket only when every slot holds one.
	 */
	public static int blocks(int held, int[] kinds) {
		for (int slot = 0; slot < 9; slot++) if (kinds[slot] == EMPTY) return slot;
		for (int slot = 0; slot < 9; slot++) if (kinds[slot] == OTHER && slot != held) return slot;
		if (kinds[held] != WATER_BUCKET) return held;
		for (int want : new int[] {TOOL, KEPT}) for (int slot = 0; slot < 9; slot++) if (kinds[slot] == want) return slot;
		return held;
	}

	/** Whether the item a build move's blocks pushed out of a {@link #blocks} slot ({@code kind}, at {@code slot}) goes back afterwards: anything but nothing or an unneeded plain item, and always the held item. */
	public static boolean givesBack(int kind, int slot, int held) {
		return kind != EMPTY && (kind != OTHER || slot == held);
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
