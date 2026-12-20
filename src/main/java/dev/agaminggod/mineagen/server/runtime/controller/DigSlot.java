package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.world.entity.player.Inventory;

/**
 * The hotbar slot a player held before travel switched to a pickaxe or a bare-hand item to dig. When travel lets go of
 * the controls (the dig run ends, a walk or fight starts, or the trip ends) the player gets that slot back, the way a
 * player swaps back to the sword after mining through, but only while the selection is still travel's own choice: a
 * fight, a reflex or the model that picked another slot in between keeps its pick.
 */
final class DigSlot {
	private int held = -1;
	private int chosen = -1;

	/** Travel is about to switch slots to dig; the first switch since the last put-back remembers the held slot. */
	void switching(Inventory inventory) {
		if (held < 0) held = inventory.getSelectedSlot();
	}

	/** Travel selected this hotbar slot, for digging or for its own later build moves. */
	void chose(int slot) {
		chosen = slot;
	}

	/** Puts the held slot back when the selection is still travel's last choice; forgets the dig either way. */
	boolean restore(Inventory inventory) {
		boolean back = held >= 0 && chosen >= 0 && held != chosen && inventory.getSelectedSlot() == chosen;
		if (back) inventory.setSelectedSlot(held);
		held = -1;
		chosen = -1;
		return back;
	}
}
