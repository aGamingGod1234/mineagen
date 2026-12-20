package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;

/** Travel puts back the slot it switched away from to dig, by pickaxe or by hand, unless something else changed it. */
public final class DigSlotVerification {
	private static final int SWORD = 0, PLAIN = 2, PICKAXE = 3, COBBLESTONE = 5, BOW = 1;
	private static int assertions;

	private DigSlotVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " dig slot assertions");
	}

	public static int verify() {
		assertions = 0;
		Inventory inventory = inventory();

		// Pickaxe path: sword held, travel switches to the pickaxe, the input applies it, the dig run ends.
		DigSlot dig = new DigSlot();
		dig(inventory, dig, SWORD, PICKAXE);
		check(dig.restore(inventory) && inventory.getSelectedSlot() == SWORD, "the pickaxe dig gives the sword back");
		check(!dig.restore(inventory) && inventory.getSelectedSlot() == SWORD, "the put-back happens once");

		// Hand path: a sword in hand cannot dig by hand, so a plain hotbar item was picked; the sword comes back.
		dig(inventory, dig, SWORD, COBBLESTONE);
		check(dig.restore(inventory) && inventory.getSelectedSlot() == SWORD, "the hand dig gives the sword back");

		// Hand path with a plain item already held: no switch was needed, nothing to put back.
		inventory.setSelectedSlot(PLAIN);
		dig.chose(PLAIN);
		check(!dig.restore(inventory) && inventory.getSelectedSlot() == PLAIN, "a dig with the held plain item changes nothing");

		// Another controller changed the selection in between (a fight took the bow): its pick stands.
		dig(inventory, dig, SWORD, PICKAXE);
		inventory.setSelectedSlot(BOW);
		check(!dig.restore(inventory) && inventory.getSelectedSlot() == BOW, "a fight's slot is kept");
		inventory.setSelectedSlot(SWORD);
		check(!dig.restore(inventory), "the dig is forgotten after a refused put-back");

		// The model or a reflex put the sword back itself: nothing is changed.
		dig(inventory, dig, SWORD, PICKAXE);
		inventory.setSelectedSlot(SWORD);
		check(!dig.restore(inventory) && inventory.getSelectedSlot() == SWORD, "a slot already put back stays");

		// The switch never reached the hand before travel let go.
		inventory.setSelectedSlot(SWORD);
		dig.switching(inventory);
		dig.chose(PICKAXE);
		check(!dig.restore(inventory) && inventory.getSelectedSlot() == SWORD, "an unapplied switch leaves the held slot");

		// Travel's own later moves count as travel's choice: a dig, then a block placed from another slot.
		dig(inventory, dig, SWORD, PICKAXE);
		dig.chose(COBBLESTONE);
		inventory.setSelectedSlot(COBBLESTONE);
		check(dig.restore(inventory) && inventory.getSelectedSlot() == SWORD, "the sword comes back after a dig then a build move");

		// Two digs in one run: the first switch remembers the sword, the second does not overwrite it with the pickaxe.
		dig(inventory, dig, SWORD, PICKAXE);
		dig.switching(inventory);
		dig.chose(COBBLESTONE);
		inventory.setSelectedSlot(COBBLESTONE);
		check(dig.restore(inventory) && inventory.getSelectedSlot() == SWORD, "the first held slot is the one put back");
		return assertions;
	}

	private static void dig(Inventory inventory, DigSlot dig, int held, int chosen) {
		inventory.setSelectedSlot(held);
		dig.switching(inventory);
		dig.chose(chosen);
		inventory.setSelectedSlot(chosen);
	}

	private static Inventory inventory() {
		try {
			var access = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			access.setAccessible(true);
			var unsafe = (sun.misc.Unsafe) access.get(null);
			var player = (net.minecraft.server.level.ServerPlayer) unsafe.allocateInstance(net.minecraft.server.level.ServerPlayer.class);
			return new Inventory(player, new EntityEquipment());
		} catch (ReflectiveOperationException failure) {
			throw new AssertionError("dig slot inventory fixture failed", failure);
		}
	}

	private static void check(boolean condition, String message) {
		assertions++;
		if (!condition) throw new AssertionError("DigSlotVerification: " + message);
	}
}
