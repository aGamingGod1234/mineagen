package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

public final class HotbarWeapons {
	private HotbarWeapons() {
	}

	public static int rank(ItemStack stack) {
		if (stack.isEmpty()) return 0;
		return CombatPlanning.weaponRank(
				stack.is(ItemTags.SWORDS),
				stack.is(ItemTags.AXES) || stack.is(ItemTags.SPEARS),
				stack.is(ItemTags.PICKAXES) || stack.is(ItemTags.SHOVELS) || stack.is(ItemTags.HOES)
						|| stack.is(Items.MACE) || stack.is(Items.TRIDENT));
	}

	public static List<CombatPlanning.WeaponCandidate> candidates(ServerPlayer player) {
		List<CombatPlanning.WeaponCandidate> hotbar = new ArrayList<>(9);
		for (int slot = 0; slot < 9; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			hotbar.add(new CombatPlanning.WeaponCandidate(slot, rank(stack), stack.getMaxDamage()));
		}
		return hotbar;
	}

	/** A fight re-picks its weapon when none is chosen yet or the chosen slot no longer holds one (broke or moved). */
	public static boolean needsReselection(int cachedSlot, int liveRank) {
		return cachedSlot < 0 || liveRank == 0;
	}

	/** With fight.bagSword, a sword or axe that lies deeper in the bag comes to a hotbar that holds neither, as a player takes it before a fight. */
	public static void takeFromBag(ServerPlayer player) {
		if (!dev.agaminggod.mineagen.server.Switches.get("fight.bagSword") || player.containerMenu != player.inventoryMenu) return;
		for (int slot = 0; slot < 9; slot++) if (rank(player.getInventory().getItem(slot)) >= ARMED) return;
		int from = -1;
		for (int slot = 9; slot < 36; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			if (rank(stack) < ARMED) continue;
			ItemStack best = from < 0 ? ItemStack.EMPTY : player.getInventory().getItem(from);
			if (rank(stack) > rank(best) || rank(stack) == rank(best) && stack.getMaxDamage() > best.getMaxDamage()) from = slot;
		}
		int to = from < 0 ? -1 : room(player);
		if (to >= 0) dev.agaminggod.mineagen.server.runtime.AdvancedInteractionService.swapIntoHotbar(player, from, to);
	}

	/** A sword, an axe or a spear: the ranks a fight wants in hand. */
	private static final int ARMED = 2;

	/** The hotbar slot a weapon may take: an empty one, else plain material (torches and sand too), else a spare stack of full blocks. Never the only one, which a wall or a plug needs, nor food, tools, buckets or pearls. */
	static int room(ServerPlayer player) {
		List<Room> hotbar = new ArrayList<>(9);
		boolean busy = player.isUsingItem() && player.getUsedItemHand() == net.minecraft.world.InteractionHand.MAIN_HAND;
		for (int slot = 0; slot < 9; slot++) {
			ItemStack stack = player.getInventory().getItem(slot);
			hotbar.add(busy && slot == player.getInventory().getSelectedSlot() ? Room.KEEP : stack.isEmpty() ? Room.EMPTY
					: stack.getItem() instanceof net.minecraft.world.item.BlockItem block ? walls(player, block) ? Room.BLOCKS : Room.MATERIAL
					: stack.getMaxStackSize() == 64 && !stack.has(net.minecraft.core.component.DataComponents.FOOD) && !stack.is(ItemTags.ARROWS) ? Room.MATERIAL : Room.KEEP);
		}
		return room(hotbar);
	}

	/** Blocks the body builds a wall or a plug with. */
	private static boolean walls(ServerPlayer player, net.minecraft.world.item.BlockItem item) {
		return item.getBlock().defaultBlockState().isCollisionShapeFullBlock(player.level(), player.blockPosition())
				&& !(item.getBlock() instanceof net.minecraft.world.level.block.FallingBlock) && !(item.getBlock() instanceof net.minecraft.world.level.block.EntityBlock);
	}

	enum Room { EMPTY, MATERIAL, BLOCKS, KEEP }

	static int room(List<Room> hotbar) {
		for (Room kind : new Room[] {Room.EMPTY, Room.MATERIAL, Room.BLOCKS}) {
			int slot = hotbar.lastIndexOf(kind);
			if (slot >= 0 && (kind != Room.BLOCKS || hotbar.indexOf(kind) != slot)) return slot;
		}
		return -1;
	}

	/** Best hotbar weapon slot, or -1 when the hotbar holds no weapon at all. */
	public static int bestSlotOrNone(ServerPlayer player) {
		List<CombatPlanning.WeaponCandidate> hotbar = candidates(player);
		int current = player.getInventory().getSelectedSlot();
		int best = CombatPlanning.bestWeaponSlot(hotbar, current);
		return hotbar.get(best).rank() > 0 ? best : -1;
	}
}
