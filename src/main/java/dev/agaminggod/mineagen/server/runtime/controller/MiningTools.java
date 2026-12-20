package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

/**
 * The tool a player reaches for before swinging: break_block and mine_vein take the fastest sound harvesting item;
 * route digging spends a {@link #worn} tool first so nearly broken tools do not pile up.
 */
public final class MiningTools {
	private MiningTools() {
	}

	/** A tool with this many uses left or fewer is worn: route digging spends it before any sound one. */
	public static final int WORN_USES = 2;

	/** Keep whatever is held: no carried item beats the hand on this block. */
	public static final int KEEP = -1;
	/** The block needs a tool for its drop and no carried item harvests it. */
	public static final int NONE = -2;
	/** The only items that harvest it have {@link #WORN_USES} uses left or fewer. */
	public static final int WORN = -3;

	/**
	 * {@code preferred} wins ties so a held tool stays in hand. A worn tool is allowed only when nothing else harvests:
	 * vanilla rolls the drop before the tool takes damage.
	 */
	static int slot(Inventory inventory, BlockState state, int slots, int preferred, boolean allowWorn) {
		int best = KEEP, worn = KEEP;
		float bestSpeed = 1.0F, wornSpeed = 1.0F;
		for (int index = -1; index < slots; index++) {
			int slot = index < 0 ? preferred : index;
			if (slot < 0 || slot >= slots || index >= 0 && slot == preferred) continue;
			ItemStack stack = inventory.getItem(slot);
			if (stack.isEmpty()) continue;
			float speed = stack.getDestroySpeed(state);
			boolean harvests = !state.requiresCorrectToolForDrops() || stack.isCorrectToolForDrops(state);
			if (!harvests || speed <= 1.0F) continue;
			if (worn(stack)) {
				if (speed > wornSpeed) {
					wornSpeed = speed;
					worn = slot;
				}
				continue;
			}
			if (speed > bestSpeed) {
				bestSpeed = speed;
				best = slot;
			}
		}
		if (best >= 0) return best;
		if (allowWorn && worn >= 0) return worn;
		// Snow and the like break by hand in a moment with no drop: a player digging through does not stop for a shovel.
		if (state.requiresCorrectToolForDrops() && state.getBlock().defaultDestroyTime() > ServerDigController.HAND_BREAKS) {
			return worn >= 0 ? WORN : NONE;
		}
		return KEEP;
	}

	/**
	 * A tool held that would spend a use for no gain (a pickaxe on gravel): an empty slot, else one with no damageable
	 * item, else {@code selected}.
	 */
	static int sparingSlot(Inventory inventory, BlockState state, int selected) {
		ItemStack held = inventory.getItem(selected);
		if (held.isEmpty() || !held.isDamageableItem() || held.getDestroySpeed(state) > 1.0F) return selected;
		if (state.requiresCorrectToolForDrops()) return selected;
		int plain = -1;
		for (int slot = 0; slot < 9; slot++) {
			ItemStack stack = inventory.getItem(slot);
			if (stack.isEmpty()) return slot;
			if (plain < 0 && !stack.isDamageableItem()) plain = slot;
		}
		return plain >= 0 ? plain : selected;
	}

	/**
	 * The fastest {@link #worn} harvesting tool, so it breaks on the route instead of riding in a slot; else
	 * {@link #slot}'s choice.
	 */
	static int routeSlot(Inventory inventory, BlockState state, int slots) {
		int worn = -1;
		float wornSpeed = 1.0F;
		for (int slot = 0; slot < slots; slot++) {
			ItemStack stack = inventory.getItem(slot);
			if (!spendsFirst(stack, state)) continue;
			float speed = stack.getDestroySpeed(state);
			if (speed > wornSpeed) {
				wornSpeed = speed;
				worn = slot;
			}
		}
		return worn >= 0 ? worn : slot(inventory, state, slots, -1, false);
	}

	/**
	 * {@code {source, hotbar}} to swap a tool in from slots 9-35, or null; the hotbar slot is an empty one, else the held
	 * one.
	 */
	static int[] routeSwap(Inventory inventory, BlockState state) {
		int source = routeSlot(inventory, state, Inventory.INVENTORY_SIZE);
		if (source < 9) return null;
		int hotbar = routeSlot(inventory, state, 9);
		if (hotbar == KEEP || hotbar >= 0 && (!worn(inventory.getItem(source)) || worn(inventory.getItem(hotbar)))) return null;
		int target = -1;
		for (int index = 0; target < 0 && index < 9; index++) if (inventory.getItem(index).isEmpty()) target = index;
		return new int[] {source, target < 0 ? inventory.getSelectedSlot() : target};
	}

	public static boolean worn(ItemStack stack) {
		return !stack.isEmpty() && stack.isDamageableItem() && stack.getMaxDamage() - stack.getDamageValue() <= WORN_USES;
	}

	/** A worn tool that harvests {@code state} faster than the hand: route digging swings it before any sound tool. */
	public static boolean spendsFirst(ItemStack stack, BlockState state) {
		return worn(stack) && stack.getDestroySpeed(state) > 1.0F && (!state.requiresCorrectToolForDrops() || stack.isCorrectToolForDrops(state));
	}

	/**
	 * Whole inventory; a held enchanted item that harvests the block stays in hand (silk touch or fortune is the model's
	 * choice).
	 */
	public static Choice forBreak(Inventory inventory, BlockState state) {
		int held = inventory.getSelectedSlot();
		ItemStack heldStack = inventory.getItem(held);
		if (!heldStack.isEmpty() && heldStack.isEnchanted() && heldStack.getDestroySpeed(state) > 1.0F
				&& (!state.requiresCorrectToolForDrops() || heldStack.isCorrectToolForDrops(state))) {
			return new Choice(held, false);
		}
		int slot = slot(inventory, state, Inventory.INVENTORY_SIZE, held, true);
		return new Choice(slot, slot >= 0 && worn(inventory.getItem(slot)));
	}

	/** An ore whose drop needs a tool tier no carried item has: swinging would destroy it for nothing. */
	public static boolean wastesOre(Inventory inventory, BlockState state) {
		return ServerDigController.isOre(state) && forBreak(inventory, state).slot() == NONE;
	}

	/** {@code slot} 0-35, or {@link #KEEP} / {@link #NONE}; {@code worn} when the chosen tool is nearly broken. */
	public record Choice(int slot, boolean worn) {
		public boolean changes(Inventory inventory) {
			return slot >= 0 && slot != inventory.getSelectedSlot();
		}

		public String itemName(Inventory inventory) {
			if (slot < 0) return "hand";
			ItemStack stack = inventory.getItem(slot);
			String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
			return id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
		}
	}
}
