package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.KEPT;
import static dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.OTHER;
import static dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget.TOOL;

import dev.agaminggod.mineagen.server.runtime.HotbarSwapTarget;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Travel gives back what it took to dig or build, unless something else changed it, keeps build blocks on the hotbar, and forgets its own choice. */
public final class DigSlotVerification {
	private static final int SWORD = 0, BOW = 1, PLAIN = 2, PICKAXE = 3, COBBLESTONE = 5, BACKPACK_PICK = 20, SPARE_PICK = 27;
	private static int assertions;

	private DigSlotVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " dig slot assertions");
	}

	public static int verify() {
		assertions = 0;
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		Inventory inventory = inventory();
		Map<Holder.Reference<Item>, DataComponentMap> bindings = new LinkedHashMap<>();
		try {
			for (Item item : List.of(Items.IRON_SWORD, Items.IRON_PICKAXE, Items.STONE_PICKAXE, Items.NETHERRACK)) bind(item, 1, bindings);
			bind(Items.COBBLESTONE, 64, bindings);
			bind(Items.DIRT, 64, bindings);
			verifySelection(inventory);
			verifyBackpackPickaxe(inventory);
			verifyPlacing(inventory);
		} finally {
			for (var entry : bindings.entrySet()) {
				try {
					var field = Holder.Reference.class.getDeclaredField("components");
					field.setAccessible(true);
					field.set(entry.getKey(), entry.getValue());
				} catch (ReflectiveOperationException failure) { throw new AssertionError("restore dig slot item fixture", failure); }
			}
		}
		return assertions;
	}

	private static void verifySelection(Inventory inventory) {
		DigSlot.Swap none = (source, hotbar) -> { throw new AssertionError("no stacks to swap back"); };

		// Pickaxe path: sword held, travel switches to the hotbar pickaxe, the input applies it, the dig run ends.
		DigSlot dig = new DigSlot();
		dig(inventory, dig, SWORD, PICKAXE);
		check(dig.inputSlot(inventory) == PICKAXE, "travel's input holds its dig choice while it has the controls");
		check(dig.restore(inventory, none) && inventory.getSelectedSlot() == SWORD, "the pickaxe dig gives the sword back");
		check(!dig.restore(inventory, none) && inventory.getSelectedSlot() == SWORD, "the put-back happens once");

		// Hand path: a sword in hand cannot dig by hand, so a plain hotbar item was picked; the sword comes back.
		dig(inventory, dig, SWORD, COBBLESTONE);
		check(dig.restore(inventory, none) && inventory.getSelectedSlot() == SWORD, "the hand dig gives the sword back");

		// Hand path with a plain item already held: no switch was needed, nothing to put back.
		inventory.setSelectedSlot(PLAIN);
		dig.chose(PLAIN);
		check(!dig.restore(inventory, none) && inventory.getSelectedSlot() == PLAIN, "a dig with the held plain item changes nothing");

		// Another controller changed the selection in between (a fight took the bow): its pick stands, and travel's
		// remembered choice is cleared so its next input does not select the pickaxe again.
		dig(inventory, dig, SWORD, PICKAXE);
		inventory.setSelectedSlot(BOW);
		check(!dig.restore(inventory, none) && inventory.getSelectedSlot() == BOW, "a fight's slot is kept");
		check(dig.inputSlot(inventory) == BOW, "after a refused put-back travel's next input keeps the fight's slot");
		inventory.setSelectedSlot(SWORD);
		check(!dig.restore(inventory, none), "the dig is forgotten after a refused put-back");

		// The model or a reflex put the sword back itself: nothing is changed.
		dig(inventory, dig, SWORD, PICKAXE);
		inventory.setSelectedSlot(SWORD);
		check(!dig.restore(inventory, none) && inventory.getSelectedSlot() == SWORD, "a slot already put back stays");

		// The switch never reached the hand before travel let go.
		inventory.setSelectedSlot(SWORD);
		dig.switching(inventory);
		dig.chose(PICKAXE);
		check(!dig.restore(inventory, none) && inventory.getSelectedSlot() == SWORD, "an unapplied switch leaves the held slot");
		check(dig.inputSlot(inventory) == SWORD, "an unapplied choice is forgotten too");

		// Travel's own later moves count as travel's choice: a dig, then a block placed from another slot.
		dig(inventory, dig, SWORD, PICKAXE);
		dig.chose(COBBLESTONE);
		inventory.setSelectedSlot(COBBLESTONE);
		check(dig.restore(inventory, none) && inventory.getSelectedSlot() == SWORD, "the sword comes back after a dig then a build move");

		// Two digs in one run: the first switch remembers the sword, the second does not overwrite it with the pickaxe.
		dig(inventory, dig, SWORD, PICKAXE);
		dig.switching(inventory);
		dig.chose(COBBLESTONE);
		inventory.setSelectedSlot(COBBLESTONE);
		check(dig.restore(inventory, none) && inventory.getSelectedSlot() == SWORD, "the first held slot is the one put back");

		// Build moves without a dig still drop travel's choice when it lets go.
		dig.chose(COBBLESTONE);
		inventory.setSelectedSlot(BOW);
		check(!dig.restore(inventory, none) && dig.inputSlot(inventory) == BOW, "a build-only choice is forgotten on letting go");
	}

	/** Gap 1: a pickaxe from the main inventory swapped into the held slot pushes the sword out; it goes back. */
	private static void verifyBackpackPickaxe(Inventory inventory) {
		DigSlot dig = new DigSlot();
		DigSlot.Swap swap = (source, hotbar) -> {
			ItemStack moving = inventory.getItem(source);
			inventory.setItem(source, inventory.getItem(hotbar));
			inventory.setItem(hotbar, moving);
			return true;
		};
		DigSlot.Swap untouched = (source, hotbar) -> { throw new AssertionError("a slot that must stay was swapped"); };

		backpackDig(inventory, dig, swap);
		check(inventory.getItem(BACKPACK_PICK).is(Items.IRON_SWORD), "the swap left the sword in the main inventory");
		check(dig.restore(inventory, swap), "letting go gives back the swapped sword");
		check(inventory.getItem(SWORD).is(Items.IRON_SWORD) && inventory.getItem(BACKPACK_PICK).is(Items.IRON_PICKAXE)
				&& inventory.getSelectedSlot() == SWORD, "the sword is back in its hotbar slot and selected; the pickaxe is back in the main inventory");

		// The pickaxe broke while digging: the empty hotbar slot still takes the sword back.
		backpackDig(inventory, dig, swap);
		inventory.setItem(SWORD, ItemStack.EMPTY);
		check(dig.restore(inventory, swap) && inventory.getItem(SWORD).is(Items.IRON_SWORD) && inventory.getItem(BACKPACK_PICK).isEmpty(),
				"after the pickaxe broke the sword still comes back");

		// A spare pickaxe swapped into the same slot after the first broke: the sword still comes back.
		backpackDig(inventory, dig, swap);
		inventory.setItem(SWORD, ItemStack.EMPTY);
		inventory.setItem(SPARE_PICK, new ItemStack(Items.STONE_PICKAXE));
		dig.switching(inventory);
		swap.swap(SPARE_PICK, SWORD);
		dig.swapped(inventory, SPARE_PICK, SWORD);
		dig.chose(SWORD);
		check(dig.restore(inventory, swap) && inventory.getItem(SWORD).is(Items.IRON_SWORD) && inventory.getItem(BACKPACK_PICK).is(Items.STONE_PICKAXE),
				"after a spare pickaxe took over the slot the sword still comes back");
		inventory.setItem(BACKPACK_PICK, ItemStack.EMPTY);
		inventory.setItem(SPARE_PICK, ItemStack.EMPTY);

		// The pickaxe broke and the emptied slot filled with a block the bot then picked up while digging on by hand: the
		// sword still comes back, and the picked-up block moves to the sword's old main-inventory slot.
		backpackDig(inventory, dig, swap);
		inventory.setItem(SWORD, new ItemStack(Items.NETHERRACK));
		check(dig.restore(inventory, swap) && inventory.getItem(SWORD).is(Items.IRON_SWORD) && inventory.getItem(BACKPACK_PICK).is(Items.NETHERRACK)
				&& inventory.getSelectedSlot() == SWORD, "after the pickaxe broke a block picked up into its slot moves out and the sword comes back");

		// The pickaxe broke, but the block now in the slot was carried before the dig (the model moved it there): it stays.
		inventory.clearContent();
		inventory.setItem(SWORD, new ItemStack(Items.IRON_SWORD));
		inventory.setItem(BACKPACK_PICK, new ItemStack(Items.IRON_PICKAXE));
		inventory.setItem(SPARE_PICK, new ItemStack(Items.NETHERRACK));
		inventory.setSelectedSlot(SWORD);
		dig.switching(inventory);
		swap.swap(BACKPACK_PICK, SWORD);
		dig.swapped(inventory, BACKPACK_PICK, SWORD);
		dig.chose(SWORD);
		inventory.setItem(SWORD, inventory.getItem(SPARE_PICK));
		inventory.setItem(SPARE_PICK, ItemStack.EMPTY);
		check(!dig.restore(inventory, untouched) && inventory.getItem(SWORD).is(Items.NETHERRACK) && inventory.getItem(BACKPACK_PICK).is(Items.IRON_SWORD),
				"a block carried before the dig and moved into the slot stays");

		// A new block in the slot while the brought pickaxe is still in the inventory (the model moved it): nothing is swapped.
		backpackDig(inventory, dig, swap);
		inventory.setItem(SPARE_PICK, inventory.getItem(SWORD));
		inventory.setItem(SWORD, new ItemStack(Items.NETHERRACK));
		check(!dig.restore(inventory, untouched) && inventory.getItem(SWORD).is(Items.NETHERRACK) && inventory.getItem(BACKPACK_PICK).is(Items.IRON_SWORD),
				"a new block beside a pickaxe that did not break stays");
		inventory.clearContent();

		// Something else moved the brought pickaxe out and put a different item into that hotbar slot: it stays, and the
		// sword stays where it is. (A new stack in the slot once the brought pickaxe is gone counts as picked up: see above.)
		backpackDig(inventory, dig, swap);
		inventory.setItem(SPARE_PICK, inventory.getItem(SWORD));
		inventory.setItem(SWORD, new ItemStack(Items.STONE_PICKAXE));
		check(!dig.restore(inventory, untouched) && inventory.getItem(BACKPACK_PICK).is(Items.IRON_SWORD)
				&& inventory.getItem(SWORD).is(Items.STONE_PICKAXE), "a slot something else changed is left alone");
		inventory.clearContent();

		// The model moved the sword itself: nothing to swap.
		backpackDig(inventory, dig, swap);
		inventory.setItem(BACKPACK_PICK, ItemStack.EMPTY);
		check(!dig.restore(inventory, (source, hotbar) -> { throw new AssertionError("no sword to swap back"); }), "a sword moved elsewhere is not searched for by type");
		inventory.clearContent();
	}

	/**
	 * A build move (bridge, fill, pillar) whose blocks come from the main inventory swaps them into a spare hotbar slot,
	 * not over the held sword, and they stay there for the lava plug and seal. A swap the put-back must not make fails the test.
	 */
	private static void verifyPlacing(Inventory inventory) {
		DigSlot dig = new DigSlot();
		DigSlot.Swap swap = (source, hotbar) -> {
			ItemStack moving = inventory.getItem(source);
			inventory.setItem(source, inventory.getItem(hotbar));
			inventory.setItem(hotbar, moving);
			return true;
		};
		DigSlot.Swap untouched = (source, hotbar) -> { throw new AssertionError("a slot that must stay was swapped"); };

		// Blocks from the pack go to an empty hotbar slot and some are placed: the sword never moved, the selection
		// returns to it, and the blocks stay on the hotbar.
		packBlocks(inventory, dig, swap);
		check(inventory.getItem(SWORD).is(Items.IRON_SWORD) && inventory.getItem(PLAIN).is(Items.COBBLESTONE), "build blocks went to the empty slot, not over the sword");
		inventory.getItem(PLAIN).shrink(3);
		check(dig.restore(inventory, untouched) && inventory.getSelectedSlot() == SWORD && inventory.getItem(PLAIN).getCount() == 29
				&& inventory.getItem(BACKPACK_PICK).isEmpty(), "after a bridge the selection returns to the sword and the blocks stay on the hotbar");

		// The first stack ran out and a second pack stack took the emptied slot: it stays on the hotbar too.
		packBlocks(inventory, dig, swap);
		inventory.setItem(PLAIN, ItemStack.EMPTY);
		inventory.setItem(SPARE_PICK, new ItemStack(Items.DIRT, 2));
		build(inventory, dig, swap, SPARE_PICK, PLAIN);
		inventory.getItem(PLAIN).shrink(1);
		check(dig.restore(inventory, untouched) && inventory.getSelectedSlot() == SWORD && inventory.getItem(PLAIN).is(Items.DIRT)
				&& inventory.getItem(SWORD).is(Items.IRON_SWORD), "after a second stack took over the slot it stays on the hotbar");

		// No empty slot, so the blocks pushed out a plain item: the blocks stay, the plain item stays in the pack.
		inventory.clearContent();
		inventory.setItem(SWORD, new ItemStack(Items.IRON_SWORD));
		inventory.setItem(PLAIN, new ItemStack(Items.NETHERRACK));
		inventory.setItem(BACKPACK_PICK, new ItemStack(Items.COBBLESTONE, 32));
		inventory.setSelectedSlot(SWORD);
		build(inventory, dig, swap, BACKPACK_PICK, PLAIN);
		check(dig.restore(inventory, untouched) && inventory.getItem(PLAIN).is(Items.COBBLESTONE) && inventory.getItem(BACKPACK_PICK).is(Items.NETHERRACK)
				&& inventory.getSelectedSlot() == SWORD, "blocks over a plain item stay on the hotbar");

		// A full hotbar of gear (the unit fixture cannot tell gear from plain items, so the kinds are given): the picker
		// sends the blocks over the held sword, which is given back once the blocks are done.
		inventory.clearContent();
		for (int slot = 0; slot < 9; slot++) inventory.setItem(slot, new ItemStack(Items.IRON_SWORD));
		inventory.setItem(BACKPACK_PICK, new ItemStack(Items.COBBLESTONE, 32));
		inventory.setSelectedSlot(SWORD);
		int[] gear = {TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL};
		pick(inventory, dig, swap, gear, SWORD);
		inventory.getItem(SWORD).shrink(3);
		check(dig.restore(inventory, swap) && inventory.getItem(SWORD).is(Items.IRON_SWORD) && inventory.getItem(BACKPACK_PICK).getCount() == 29,
				"blocks that had to go over the sword give it back");

		// A held plain item (an empty bucket, here netherrack) with another plain item on slot 8: the blocks take slot 8,
		// the held item never moves, and the slot-8 item stays in the main inventory.
		inventory.clearContent();
		inventory.setItem(SWORD, new ItemStack(Items.NETHERRACK));
		for (int slot = 1; slot < 8; slot++) inventory.setItem(slot, new ItemStack(Items.IRON_SWORD));
		inventory.setItem(8, new ItemStack(Items.DIRT, 1));
		inventory.setItem(BACKPACK_PICK, new ItemStack(Items.COBBLESTONE, 32));
		inventory.setSelectedSlot(SWORD);
		pick(inventory, dig, swap, new int[] {OTHER, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, OTHER}, 8);
		check(dig.restore(inventory, untouched) && inventory.getItem(SWORD).is(Items.NETHERRACK) && inventory.getItem(8).is(Items.COBBLESTONE)
				&& inventory.getItem(BACKPACK_PICK).is(Items.DIRT) && inventory.getSelectedSlot() == SWORD, "a held plain item is skipped for another plain slot");

		// A held plain item (bread) and gear everywhere else: the blocks go over the held item, which comes back.
		inventory.setItem(8, new ItemStack(Items.IRON_SWORD));
		inventory.setItem(BACKPACK_PICK, new ItemStack(Items.COBBLESTONE, 32));
		pick(inventory, dig, swap, new int[] {KEPT, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL, TOOL}, SWORD);
		inventory.getItem(SWORD).shrink(3);
		check(dig.restore(inventory, swap) && inventory.getItem(SWORD).is(Items.NETHERRACK) && inventory.getItem(BACKPACK_PICK).getCount() == 29
				&& inventory.getSelectedSlot() == SWORD, "a held plain item the blocks had to cover comes back");

		// A dig's pickaxe from the pack broke, and the build then filled that emptied slot with blocks: the sword comes back.
		backpackDig(inventory, dig, swap);
		inventory.setItem(SWORD, ItemStack.EMPTY);
		inventory.setItem(SPARE_PICK, new ItemStack(Items.COBBLESTONE, 32));
		build(inventory, dig, swap, SPARE_PICK, SWORD);
		check(dig.restore(inventory, swap) && inventory.getItem(SWORD).is(Items.IRON_SWORD) && inventory.getItem(BACKPACK_PICK).is(Items.COBBLESTONE),
				"blocks in a slot a broken pickaxe emptied give the sword back");
		inventory.clearContent();
	}

	/** Sword held in hotbar slot 0, cobblestone only in the main inventory: a build move swaps it into an empty hotbar slot. */
	private static void packBlocks(Inventory inventory, DigSlot dig, DigSlot.Swap swap) {
		inventory.clearContent();
		inventory.setItem(SWORD, new ItemStack(Items.IRON_SWORD));
		inventory.setItem(BACKPACK_PICK, new ItemStack(Items.COBBLESTONE, 32));
		inventory.setSelectedSlot(SWORD);
		build(inventory, dig, swap, BACKPACK_PICK, PLAIN);
	}

	/** Travel's build move swaps main-inventory slot {@code source} into hotbar slot {@code hotbar} and selects it. */
	private static void build(Inventory inventory, DigSlot dig, DigSlot.Swap swap, int source, int hotbar) {
		build(inventory, dig, swap, source, hotbar, false);
	}

	/** As above; {@code giveBack}: what the swap pushes out of the hotbar slot is given back afterwards. */
	private static void build(Inventory inventory, DigSlot dig, DigSlot.Swap swap, int source, int hotbar, boolean giveBack) {
		dig.switching(inventory);
		swap.swap(source, hotbar);
		dig.placing(inventory, source, hotbar, giveBack);
		dig.chose(hotbar);
		inventory.setSelectedSlot(hotbar);
	}

	/**
	 * Travel's build move with the real slot choice: {@code kinds} stand in for the hotbar's items, the picked slot must be
	 * {@code expected}, and the give-back flag comes from {@link HotbarSwapTarget#givesBack}.
	 */
	private static void pick(Inventory inventory, DigSlot dig, DigSlot.Swap swap, int[] kinds, int expected) {
		dig.switching(inventory);
		int hotbar = HotbarSwapTarget.blocks(dig.held(), kinds);
		check(hotbar == expected, "the build picker chose slot " + hotbar + ", expected " + expected);
		build(inventory, dig, swap, BACKPACK_PICK, hotbar, HotbarSwapTarget.givesBack(kinds[hotbar], hotbar, dig.held()));
	}

	/** Sword held in hotbar slot 0, a pickaxe in the main inventory: travel swaps it in and selects it. */
	private static void backpackDig(Inventory inventory, DigSlot dig, DigSlot.Swap swap) {
		inventory.clearContent();
		inventory.setItem(SWORD, new ItemStack(Items.IRON_SWORD));
		inventory.setItem(BACKPACK_PICK, new ItemStack(Items.IRON_PICKAXE));
		inventory.setSelectedSlot(SWORD);
		dig.switching(inventory);
		swap.swap(BACKPACK_PICK, SWORD);
		dig.swapped(inventory, BACKPACK_PICK, SWORD);
		dig.chose(SWORD);
	}

	private static void dig(Inventory inventory, DigSlot dig, int held, int chosen) {
		inventory.setSelectedSlot(held);
		dig.switching(inventory);
		dig.chose(chosen);
		inventory.setSelectedSlot(chosen);
	}

	/** Unit bootstrap leaves item components unbound; bind a stack size so stacks of these items can exist. */
	private static void bind(Item item, int stackSize, Map<Holder.Reference<Item>, DataComponentMap> bindings) {
		var holder = item.builtInRegistryHolder();
		if (!bindings.containsKey(holder)) bindings.put(holder, holder.areComponentsBound() ? holder.components() : null);
		holder.bindComponents(DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, stackSize).build());
	}

	private static Inventory inventory() {
		try {
			var access = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			access.setAccessible(true);
			var unsafe = (sun.misc.Unsafe) access.get(null);
			var player = (net.minecraft.server.level.ServerPlayer) unsafe.allocateInstance(net.minecraft.server.level.ServerPlayer.class);
			player.setId(1017);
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
