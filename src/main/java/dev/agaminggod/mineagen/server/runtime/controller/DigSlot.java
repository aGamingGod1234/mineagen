package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

/**
 * Travel's hotbar choices and what it gives back. While travel holds the controls its input carries the slot it chose.
 * When it lets go (the dig run ends, a walk or fight starts, or the trip ends) it forgets that choice, and after a dig or
 * a build move (bridge, fill, pillar) the player gets back what it held, the way a player swaps back to the sword after
 * mining through or bridging across:
 * <ul>
 * <li>an item that a pickaxe from the main inventory pushed out of its hotbar slot is swapped back into that slot,
 * while the slot still holds what travel brought there, or nothing if that pickaxe broke, or, once it broke, only
 * items the dig picked up since (they move to the item's old main-inventory slot);</li>
 * <li>a build move's blocks from the main inventory go to a spare hotbar slot and stay there, since the lava plug and
 * seal take blocks only from the hotbar; what they had to push out when no empty or unneeded plain slot was left (the
 * held item, gear, food, a bucket) is given back, as above, and blocks swapped into a slot a dig emptied count as what travel brought;</li>
 * <li>the selection returns to the slot held before travel's first switch, while it is still travel's own choice.</li>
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
	/** Item counts across the whole inventory at travel's first switch: what the player carried before travel dug or built. */
	private Map<Item, Integer> before = Map.of();

	/** Travel is about to switch slots to dig or place; the first switch since the last put-back remembers the held slot. */
	void switching(Inventory inventory) {
		if (held < 0) {
			held = inventory.getSelectedSlot();
			before = counts(inventory);
		}
	}

	/**
	 * Travel swapped main-inventory slot {@code source} into hotbar slot {@code hotbar} to dig. The first swap remembers
	 * the item it pushed out (now at {@code source}); every swap into that hotbar slot remembers what it brought.
	 */
	void swapped(Inventory inventory, int source, int hotbar) {
		if (held < 0) return;
		if (home < 0) {
			home = hotbar;
			displaced = inventory.getItem(source).copy();
		}
		if (hotbar == home) brought = inventory.getItem(hotbar).getItem();
	}

	/**
	 * Travel swapped a block stack from main-inventory slot {@code source} into spare hotbar slot {@code hotbar} to build.
	 * The blocks stay on the hotbar: an empty slot or an unneeded plain item pushed out is not given back. An item to
	 * {@code giveBack} (the held item, gear, food, a bucket: when no empty or unneeded plain slot was left) is remembered
	 * as a dig's swap is, and a swap into the slot an earlier swap emptied (its pickaxe broke) records the blocks as what
	 * travel brought there.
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

	/** Travel lets go: forgets its choice and gives back what a dig or build move took, where nothing else changed it. True if it gave anything back. */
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

	/**
	 * The slot holds a stack only travel's dig can have put there: the pickaxe it brought is gone from the whole inventory
	 * (it broke), and every item of that stack is new since the first dig switch (picked up while digging). A stack the
	 * model or a fight moved there from elsewhere in the inventory was already counted, so it stays.
	 */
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
