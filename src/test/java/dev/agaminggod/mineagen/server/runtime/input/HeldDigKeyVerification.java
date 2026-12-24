package dev.agaminggod.mineagen.server.runtime.input;

import static dev.agaminggod.mineagen.verification.Verify.check;

import net.minecraft.world.item.Items;

/** The pause after a broken block runs out as it does for a client whose attack key stays held, and never sooner. */
public final class HeldDigKeyVerification {
	private HeldDigKeyVerification() { }

	public static int verify() {
		HeldDigKey turning = new HeldDigKey();
		int pause = turning.tick(5, true, true, () -> true);
		check(pause == 5, "the tick that broke the block takes nothing off");
		for (int left = 4; left >= 0; left--) check((pause = turning.tick(pause, false, true, () -> true)) == left, "one tick of pause a tick while the view turns");
		check(turning.tick(0, false, true, () -> true) == 0, "and no further");

		HeldDigKey air = new HeldDigKey();
		air.tick(5, true, true, () -> true);
		check(air.tick(5, false, true, () -> false) == 5, "nothing counts with the crosshair on no block");
		check(air.tick(5, false, true, () -> true) == 4, "the held key counts on at the next block");

		HeldDigKey eats = new HeldDigKey();
		eats.tick(5, true, true, () -> true);
		check(eats.tick(5, false, false, () -> true) == 5, "an item in use lets go of the key");
		check(eats.tick(5, false, true, () -> true) == 5, "a released key does not count again by itself");
		check(eats.tick(4, true, true, () -> true) == 4 && eats.tick(4, false, true, () -> true) == 3, "until it is pressed on a block again");

		HeldDigKey hits = new HeldDigKey();
		hits.tick(5, true, true, () -> true);
		hits.tick(5, true, true, () -> true);
		check(hits.tick(5, false, true, () -> true) == 5, "a press spent on a mob was a new one");
		check(new HeldDigKey().tick(3, false, true, () -> true) == 3, "no press seen, no key held");
		HeldDigKey torch = new HeldDigKey();
		torch.tick(5, true, true, () -> true);
		torch.hitBlock();
		check(torch.tick(5, true, true, () -> true) == 5 && torch.tick(5, false, true, () -> true) == 4, "a torch broken inside the pause was a press on a block");
		HeldDigKey hand = new HeldDigKey();
		hand.sameHand(0, Items.IRON_PICKAXE);
		check(hand.sameHand(0, Items.IRON_PICKAXE) && hand.sameHand(3, Items.IRON_SHOVEL), "the same tool, or another slot by its key, keeps the key held");
		check(!hand.sameHand(3, Items.STONE_SHOVEL), "a tool swapped in from the bag needs the inventory open");
		return 17;
	}
}
