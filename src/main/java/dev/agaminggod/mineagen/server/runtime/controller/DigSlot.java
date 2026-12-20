package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * Travel's hotbar choices and what it gives back. While travel holds the controls its input carries the slot it chose.
 * When it lets go (the dig run ends, a walk or fight starts, or the trip ends) it forgets that choice, and after a dig the
 * player gets back what it held, the way a player swaps back to the sword after mining through:
 * <ul>
 * <li>an item that a pickaxe from the main inventory pushed out of its hotbar slot is swapped back into that slot,
 * while the slot still holds what travel brought there (or nothing, if that pickaxe broke);</li>
 * <li>the selection returns to the slot held before the first dig switch, while it is still travel's own choice.</li>
 * </ul>
 * A fight, a reflex or the model that changed either in between keeps its change.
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

	/** Travel is about to switch slots to dig; the first switch since the last put-back remembers the held slot. */
	void switching(Inventory inventory) {
		if (held < 0) held = inventory.getSelectedSlot();
	}

	/**
	 * Travel swapped main-inventory slot {@code source} into hotbar slot {@code hotbar} during a dig. The first swap
	 * remembers the item it pushed out (now at {@code source}); every swap into that hotbar slot remembers what it brought.
	 */
	void swapped(Inventory inventory, int source, int hotbar) {
		if (held < 0) return;
		if (home < 0) {
			home = hotbar;
			displaced = inventory.getItem(source).copy();
		}
		if (hotbar == home) brought = inventory.getItem(hotbar).getItem();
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

	/** Travel lets go: forgets its choice and gives back what a dig took, where nothing else changed it. True if it gave anything back. */
	boolean restore(Inventory inventory, Swap swap) {
		boolean gave = false;
		if (home >= 0 && !displaced.isEmpty()) {
			ItemStack now = inventory.getItem(home);
			if ((now.isEmpty() || now.getItem() == brought) && !ItemStack.matches(now, displaced)) {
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
		return gave;
	}
}
