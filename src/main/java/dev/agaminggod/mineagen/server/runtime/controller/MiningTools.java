package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;

/**
 * The tool a player reaches for before swinging at a block, and the one wear rule (issue #348). break_block and
 * mine_vein take the fastest sound item that harvests the block, so a single block no longer costs a select_tool call
 * and an ore is never broken with too weak a pick while the right one is carried. Route digging (dig_to, travel's
 * tunnels and the jobs that clear a cell on the way) spends a {@link #worn} tool first, until it breaks: one long run
 * crafted 118 stone pickaxes while one- and two-use pickaxes rode in the inventory beside a sound one, because dig_to
 * stopped swinging at two uses left and travel at one.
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
	 * The slot in {@code [0, slots)} to mine {@code state} with, or {@link #KEEP}, {@link #NONE} or {@link #WORN}.
	 * {@code preferred} (a slot, or -1) wins ties, so a held tool that is as fast as any other stays in hand. With
	 * {@code allowWorn} a worn tool is chosen when nothing else harvests the block: one more block still breaks with
	 * its last uses, and vanilla rolls the drop before the tool takes its damage.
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
	 * With nothing faster than the hand on this block ({@link #KEEP}) and a tool held that would spend a use on it for no
	 * gain (a pickaxe on gravel, dirt or sand): an empty hotbar slot, else one holding no damageable item, else
	 * {@code selected}. A stair from the surface mined 24 to 30 gravel and dirt blocks with the pickaxe, about a tenth of
	 * the uses the room's two pickaxes have.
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
	 * Route digging's choice in slots {@code [0, slots)}: the fastest {@link #worn} tool that harvests the block, so it is
	 * spent on the route and breaks instead of riding in a slot (vanilla rolls the drop before the tool takes its damage,
	 * so the block's drop is kept on the last swing); else {@link #slot}'s sound choice, {@link #KEEP} or {@link #NONE}.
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
	 * A route dig reaches into the main inventory: {@code {source, hotbar}} to swap a tool from slots 9-35 into, or null.
	 * It reaches when no hotbar tool harvests the block, or for a worn tool while the hotbar's choice is sound (the worn
	 * one is spent first). The hotbar slot is an empty one, else the held one.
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

	/** {@link #WORN_USES} uses left or fewer. */
	public static boolean worn(ItemStack stack) {
		return !stack.isEmpty() && stack.isDamageableItem() && stack.getMaxDamage() - stack.getDamageValue() <= WORN_USES;
	}

	/** A worn tool that harvests {@code state} faster than the hand: route digging swings it before any sound tool. */
	public static boolean spendsFirst(ItemStack stack, BlockState state) {
		return worn(stack) && stack.getDestroySpeed(state) > 1.0F && (!state.requiresCorrectToolForDrops() || stack.isCorrectToolForDrops(state));
	}

	/**
	 * break_block's and mine_vein's choice over the whole inventory (slots 9-35 are swapped into the hotbar first).
	 * A held enchanted item that harvests the block stays in hand: silk touch or fortune is the model's own choice.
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
		/** True when holding this choice needs a hotbar change. */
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
