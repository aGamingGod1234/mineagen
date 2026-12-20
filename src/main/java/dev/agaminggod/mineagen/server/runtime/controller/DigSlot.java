package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * Travel's hotbar choices and what it gives back when it lets go, as a player swaps back to the sword after mining or
 * bridging. Build blocks stay on the hotbar (the lava plug and seal take blocks only from there); a fight, a reflex or
 * the model that changed a slot in between keeps its change.
 */
final class DigSlot {
	/** Swaps a main-inventory slot with a hotbar slot; true when the stacks were exchanged. */
	interface Swap {
		boolean swap(int source, int hotbar);
	}

	private int held = -1;
	private int chosen = -1;
	private int input = -1;
	private int home = -1;
	private ItemStack displaced = ItemStack.EMPTY;
	private Item brought;
	/** Item counts across the whole inventory at travel's first switch: what the player carried before travel dug or built. */
	private Map<Item, Integer> before = Map.of();

	/** Travel is about to switch slots to dig or place; the first switch since the last put-back remembers the held slot. */
	void switching(Inventory inventory) {
		if (held < 0) {
			held = inventory.getSelectedSlot();
			before = counts(inventory);
		}
	}

	/** Travel swapped {@code source} into hotbar {@code hotbar} to dig; the first swap remembers the item it pushed out. */
	void swapped(Inventory inventory, int source, int hotbar) {
		if (held < 0) return;
		if (home < 0) {
			home = hotbar;
			displaced = inventory.getItem(source).copy();
		}
		if (hotbar == home) brought = inventory.getItem(hotbar).getItem();
	}

	/**
	 * Travel swapped blocks from {@code source} into hotbar {@code hotbar} to build. A pushed-out item to
	 * {@code giveBack} is remembered as a dig's swap is; a swap into a dig's slot records the blocks as travel's.
	 */
	void placing(Inventory inventory, int source, int hotbar, boolean giveBack) {
		if (held < 0) return;
		if (hotbar == home || home < 0 && giveBack) swapped(inventory, source, hotbar);
	}

	/** The slot held before travel's first switch since the last put-back, or -1. */
	int held() {
		return held;
	}

	/** Travel selected this hotbar slot, for digging or for its own later build moves. */
	void chose(int slot) {
		chosen = slot;
		input = slot;
	}

	/** The slot travel's input selects: its own choice while it holds the controls, otherwise the current one. */
	int inputSlot(Inventory inventory) {
		return input >= 0 ? input : inventory.getSelectedSlot();
	}

	/** Travel lets go: gives back what a dig or build took where nothing else changed it; true if it gave anything back. */
	boolean restore(Inventory inventory, Swap swap) {
		boolean gave = false;
		if (home >= 0 && !displaced.isEmpty()) {
			ItemStack now = inventory.getItem(home);
			if ((now.isEmpty() || now.getItem() == brought || pickedUpAfterBreak(inventory, now)) && !ItemStack.matches(now, displaced)) {
				for (int slot = 9; slot < 36; slot++) {
					if (ItemStack.matches(inventory.getItem(slot), displaced)) {
						gave = swap.swap(slot, home);
						break;
					}
				}
			}
		}
		if (held >= 0 && chosen >= 0 && held != chosen && inventory.getSelectedSlot() == chosen) {
			inventory.setSelectedSlot(held);
			gave = true;
		}
		held = -1;
		chosen = -1;
		input = -1;
		home = -1;
		displaced = ItemStack.EMPTY;
		brought = null;
		before = Map.of();
		return gave;
	}

	/** The pickaxe travel brought broke and every item in the slot is new since the first dig switch. */
	private boolean pickedUpAfterBreak(Inventory inventory, ItemStack now) {
		if (brought == null) return false;
		Map<Item, Integer> current = counts(inventory);
		if (current.getOrDefault(brought, 0) > 0) return false;
		return current.getOrDefault(now.getItem(), 0) - before.getOrDefault(now.getItem(), 0) >= now.getCount();
	}

	private static Map<Item, Integer> counts(Inventory inventory) {
		Map<Item, Integer> counts = new HashMap<>();
		for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
			ItemStack stack = inventory.getItem(slot);
			if (!stack.isEmpty()) counts.merge(stack.getItem(), stack.getCount(), Integer::sum);
		}
		return counts;
	}
}
