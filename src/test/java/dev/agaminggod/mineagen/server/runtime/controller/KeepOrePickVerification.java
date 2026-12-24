package dev.agaminggod.mineagen.server.runtime.controller;

import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.Tool;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

public final class KeepOrePickVerification {
	private static final String PROPERTY = "mineagen.dig.keepOrePick";
	private static int assertions;

	private KeepOrePickVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " kept ore pickaxe assertions");
	}

	public static int verify() {
		assertions = 0;
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		Map<Holder.Reference<Item>, DataComponentMap> bindings = new LinkedHashMap<>();
		try {
			List<Block> picks = List.of(Blocks.STONE, Blocks.COAL_ORE, Blocks.IRON_ORE, Blocks.DIAMOND_ORE, Blocks.GOLD_ORE);
			bind(Items.WOODEN_PICKAXE, 59, bindings, Tool.Rule.deniesDrops(set(Blocks.IRON_ORE, Blocks.DIAMOND_ORE, Blocks.GOLD_ORE)), Tool.Rule.minesAndDrops(set(picks), 2.0F));
			bind(Items.STONE_PICKAXE, 131, bindings, Tool.Rule.deniesDrops(set(Blocks.DIAMOND_ORE, Blocks.GOLD_ORE)), Tool.Rule.minesAndDrops(set(picks), 4.0F));
			bind(Items.IRON_PICKAXE, 250, bindings, Tool.Rule.minesAndDrops(set(picks), 6.0F));
			String before = System.getProperty(PROPERTY);
			try {
				verifySwitch();
				System.setProperty(PROPERTY, "true");
				verifyKept();
			} finally {
				if (before == null) System.clearProperty(PROPERTY); else System.setProperty(PROPERTY, before);
			}
		} catch (ReflectiveOperationException failure) {
			throw new AssertionError("kept ore pickaxe fixture failed", failure);
		} finally {
			for (var entry : bindings.entrySet()) {
				try {
					var field = Holder.Reference.class.getDeclaredField("components");
					field.setAccessible(true);
					field.set(entry.getKey(), entry.getValue());
				} catch (ReflectiveOperationException failure) {
					throw new AssertionError("restore kept ore pickaxe fixture", failure);
				}
			}
		}
		return assertions;
	}

	private static void verifySwitch() {
		System.clearProperty(PROPERTY);
		check(KeepOrePick.ore("minecraft:diamond_ore") == null, "off: no ore is kept for");
		System.setProperty(PROPERTY, "true");
		check(KeepOrePick.ore("minecraft:diamond_ore") == Blocks.DIAMOND_ORE.defaultBlockState(), "on: diamond ore needs more than a stone pickaxe");
		check(KeepOrePick.ore("minecraft:iron_ore") == null, "iron ore: a stone pickaxe gets it, nothing is kept");
		check(KeepOrePick.ore("minecraft:stone") == null && KeepOrePick.ore(null) == null && KeepOrePick.ore("minecraft:no_such_ore") == null, "no ore on the look-out: nothing is kept");
		JsonObject order = new JsonObject();
		check(KeepOrePick.wanted(order) == null && KeepOrePick.wanted(null) == null, "an order without a look-out wants no ore");
		order.addProperty("stopWhenSeen", "minecraft:diamond_ore");
		check("minecraft:diamond_ore".equals(KeepOrePick.wanted(order)), "the order's look-out block");
	}

	private static void verifyKept() throws ReflectiveOperationException {
		BlockState stone = Blocks.STONE.defaultBlockState(), diamond = Blocks.DIAMOND_ORE.defaultBlockState();
		Inventory inventory = inventory();
		inventory.setItem(0, iron(KeepOrePick.KEPT_USES + 1));
		check(!KeepOrePick.keeps(inventory, stone, diamond), "one use above the kept ones still goes into rock");
		inventory.setItem(0, iron(KeepOrePick.KEPT_USES));
		check(KeepOrePick.keeps(inventory, stone, diamond), "the last uses are not for stone");
		check(!KeepOrePick.keeps(inventory, stone, null), "no ore wanted: nothing is kept");
		check(!KeepOrePick.keeps(inventory, diamond, diamond), "the ore itself gets the kept pickaxe");
		check(!KeepOrePick.keeps(inventory, Blocks.GOLD_ORE.defaultBlockState(), diamond), "gold ore in the way: only the iron pickaxe gets it, so it is not kept back");
		check(!KeepOrePick.keeps(inventory, Blocks.DIRT.defaultBlockState(), diamond), "dirt needs no pickaxe");
		inventory.setItem(20, iron(100));
		check(!KeepOrePick.keeps(inventory, stone, diamond), "a second iron pickaxe in the bag counts");
		inventory.setItem(0, ItemStack.EMPTY);
		inventory.setItem(20, ItemStack.EMPTY);
		check(!KeepOrePick.keeps(inventory, stone, diamond), "no pickaxe for the ore: nothing to keep");

		inventory.setItem(0, iron(10));
		check(KeepOrePick.otherSlot(inventory, stone, diamond) == MiningTools.WORN, "only the kept pickaxe is carried");
		inventory.setItem(1, new ItemStack(Items.WOODEN_PICKAXE));
		inventory.setItem(20, new ItemStack(Items.STONE_PICKAXE));
		check(KeepOrePick.otherSlot(inventory, stone, diamond) == 20, "the stone pickaxe in the bag is faster than the wooden one");
		check(KeepOrePick.otherSlot(inventory, Blocks.IRON_ORE.defaultBlockState(), diamond) == 20, "iron ore on the way takes the stone pickaxe");
		ItemStack worn = new ItemStack(Items.WOODEN_PICKAXE);
		worn.setDamageValue(worn.getMaxDamage() - MiningTools.WORN_USES);
		inventory.setItem(1, worn);
		check(KeepOrePick.otherSlot(inventory, stone, diamond) == 1, "a worn lesser pickaxe is spent first");

		check(KeepOrePick.hotbarSlot(inventory, diamond) == 2, "a tool from the bag goes to the first empty hotbar slot");
		for (int slot = 0; slot < 9; slot++) inventory.setItem(slot, new ItemStack(Items.WOODEN_PICKAXE));
		inventory.setSelectedSlot(3);
		check(KeepOrePick.hotbarSlot(inventory, diamond) == 3, "a full hotbar without the kept pickaxe: the held slot");
		inventory.setItem(6, iron(10));
		check(KeepOrePick.hotbarSlot(inventory, diamond) == 6, "a full hotbar: the kept pickaxe's slot");
	}

	private static ItemStack iron(int uses) {
		ItemStack stack = new ItemStack(Items.IRON_PICKAXE);
		stack.setDamageValue(stack.getMaxDamage() - MiningTools.WORN_USES - uses);
		return stack;
	}

	private static Inventory inventory() throws ReflectiveOperationException {
		ServerPlayer player = allocate(ServerPlayer.class);
		player.setId(1017); // 26.3 assigns entity IDs in the constructor, which Unsafe allocation skips.
		Inventory inventory = new Inventory(player, new EntityEquipment());
		var field = Player.class.getDeclaredField("inventory");
		field.setAccessible(true);
		field.set(player, inventory);
		return inventory;
	}

	@SuppressWarnings("unchecked")
	private static <T> T allocate(Class<T> type) throws ReflectiveOperationException {
		var access = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
		access.setAccessible(true);
		return (T) ((sun.misc.Unsafe) access.get(null)).allocateInstance(type);
	}

	private static HolderSet<Block> set(Block... blocks) {
		return set(List.of(blocks));
	}

	private static HolderSet<Block> set(List<Block> blocks) {
		return HolderSet.direct(blocks.stream().map(Block::builtInRegistryHolder).toList());
	}

	private static void bind(Item item, int maxDamage, Map<Holder.Reference<Item>, DataComponentMap> bindings, Tool.Rule... rules) {
		var holder = item.builtInRegistryHolder();
		bindings.putIfAbsent(holder, holder.areComponentsBound() ? holder.components() : null);
		holder.bindComponents(DataComponentMap.builder()
				.set(DataComponents.MAX_STACK_SIZE, 1)
				.set(DataComponents.MAX_DAMAGE, maxDamage)
				.set(DataComponents.DAMAGE, 0)
				.set(DataComponents.TOOL, new Tool(List.of(rules), 1.0F, 1, true)).build());
	}

	private static void check(boolean value, String reason) {
		if (!value) throw new AssertionError(reason);
		assertions++;
	}
}
