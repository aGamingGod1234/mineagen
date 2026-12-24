package dev.agaminggod.mineagen.server.runtime.controller;

import com.google.gson.JsonObject;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;

/**
 * A dig on the look-out for an ore that needs an iron pickaxe (diamond, gold, redstone, emerald) keeps the last uses of
 * that pickaxe for the ore, as a player does, and breaks plain rock with a lesser one. Before, the fastest pickaxe broke
 * all the rock: the way down from the surface to diamonds costs about 234 of an iron pickaxe's 250 uses.
 */
final class KeepOrePick {
	/** A vein, the rock round it and a few blocks of the way to it. */
	static final int KEPT_USES = 30;

	private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(KeepOrePick.class);

	private KeepOrePick() {
	}

	/** Off unless -Dmineagen.dig.keepOrePick=true. */
	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("dig.keepOrePick");
	}

	/** The ore a dig looks for when no stone pickaxe gets it; else null. */
	static BlockState ore(String wanted) {
		if (wanted == null || !enabled()) return null;
		Identifier id = Identifier.tryParse(wanted);
		if (id == null || !BuiltInRegistries.BLOCK.containsKey(id)) return null;
		BlockState ore = BuiltInRegistries.BLOCK.getValue(id).defaultBlockState();
		return ServerDigController.isOre(ore) && !new ItemStack(Items.STONE_PICKAXE).isCorrectToolForDrops(ore) ? ore : null;
	}

	/** Whether the pickaxes that get {@code ore} are down to their kept uses, so {@code rock} is not worth one. */
	static boolean keeps(Inventory inventory, BlockState rock, BlockState ore) {
		// The ore itself, and any other block a stone pickaxe does not get (gold or redstone in the way), takes the iron one.
		if (ore == null || !rock.requiresCorrectToolForDrops() || !new ItemStack(Items.STONE_PICKAXE).isCorrectToolForDrops(rock)) return false;
		int uses = 0;
		boolean any = false;
		for (int slot = 0; slot < Inventory.INVENTORY_SIZE; slot++) {
			ItemStack stack = inventory.getItem(slot);
			if (stack.isEmpty() || !stack.isCorrectToolForDrops(ore)) continue;
			if (!stack.isDamageableItem()) return false;
			any = true;
			uses += Math.max(0, stack.getMaxDamage() - stack.getDamageValue() - MiningTools.WORN_USES);
		}
		return any && uses <= KEPT_USES;
	}

	/** The slot of the tool for {@code rock} that does not get {@code ore}: a worn one first, else the fastest; or {@link MiningTools#WORN}. */
	static int otherSlot(Inventory inventory, BlockState rock, BlockState ore) {
		int best = MiningTools.WORN;
		float bestSpeed = 1.0F;
		boolean bestWorn = false;
		for (int slot = 0; slot < Inventory.INVENTORY_SIZE; slot++) {
			ItemStack stack = inventory.getItem(slot);
			if (stack.isEmpty() || stack.isCorrectToolForDrops(ore) || !stack.isCorrectToolForDrops(rock)) continue;
			float speed = stack.getDestroySpeed(rock);
			boolean worn = MiningTools.worn(stack);
			if (speed <= 1.0F || bestWorn && !worn || bestWorn == worn && speed <= bestSpeed) continue;
			best = slot;
			bestSpeed = speed;
			bestWorn = worn;
		}
		return best;
	}

	/** Where a tool from the bag goes: an empty hotbar slot, else the kept pickaxe's, else the held one. */
	static int hotbarSlot(Inventory inventory, BlockState ore) {
		int kept = -1;
		for (int slot = 0; slot < 9; slot++) {
			ItemStack stack = inventory.getItem(slot);
			if (stack.isEmpty()) return slot;
			if (kept < 0 && stack.isCorrectToolForDrops(ore)) kept = slot;
		}
		return kept >= 0 ? kept : inventory.getSelectedSlot();
	}

	/** The block a dig_to or travel_to order is on the look-out for, or null. */
	static String wanted(JsonObject order) {
		return order != null && order.has("stopWhenSeen") && order.get("stopWhenSeen").isJsonPrimitive() ? order.get("stopWhenSeen").getAsString() : null;
	}

	/** {@link ServerDigController#toolSlot}, but not a kept pickaxe: the hotbar slot of the tool to swing. */
	static int slot(ServerPlayer player, BlockState rock, String wanted) {
		BlockState ore = ore(wanted);
		Inventory inventory = player.getInventory();
		if (!keeps(inventory, rock, ore)) return ServerDigController.toolSlot(player, rock);
		int other = otherSlot(inventory, rock, ore);
		if (other < 9) return other;
		int target = hotbarSlot(inventory, ore);
		dev.agaminggod.mineagen.server.runtime.AdvancedInteractionService.swapIntoHotbar(player, other, target);
		LOGGER.info("KEEP_ORE_PICK for {}: {} breaks {}", wanted, inventory.getItem(target).getItem(), ServerDigController.blockId(rock));
		return target;
	}

	/** Why the dig stops for a tool although a sound one is carried, naming the rock first; null when nothing is kept. */
	static String stop(ServerPlayer player, BlockState rock, String wanted) {
		BlockState ore = ore(wanted);
		return keeps(player.getInventory(), rock, ore) ? "No tool is left for " + ServerDigController.blockId(rock) + " but the pickaxe for " + wanted + ": its last uses are kept for the ore" : null;
	}
}
