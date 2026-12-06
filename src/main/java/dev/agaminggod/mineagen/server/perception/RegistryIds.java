package dev.agaminggod.mineagen.server.perception;

import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.Fluid;

/**
 * Caches canonical registry ID strings so hot perception and reflex loops avoid concatenating
 * {@code Identifier.toString()} on every block, item, entity or fluid read.
 */
public final class RegistryIds {
	private static final ConcurrentHashMap<Block, String> BLOCKS = new ConcurrentHashMap<>(256);
	private static final ConcurrentHashMap<Item, String> ITEMS = new ConcurrentHashMap<>(256);
	private static final ConcurrentHashMap<EntityType<?>, String> ENTITIES = new ConcurrentHashMap<>(128);
	private static final ConcurrentHashMap<Fluid, String> FLUIDS = new ConcurrentHashMap<>(16);

	private RegistryIds() {}

	public static String blockId(Block block) {
		String id = BLOCKS.get(block);
		if (id != null) return id;
		id = BuiltInRegistries.BLOCK.getKey(block).toString();
		BLOCKS.putIfAbsent(block, id);
		return id;
	}

	public static String itemId(Item item) {
		String id = ITEMS.get(item);
		if (id != null) return id;
		id = BuiltInRegistries.ITEM.getKey(item).toString();
		ITEMS.putIfAbsent(item, id);
		return id;
	}

	public static String entityTypeId(EntityType<?> type) {
		String id = ENTITIES.get(type);
		if (id != null) return id;
		id = BuiltInRegistries.ENTITY_TYPE.getKey(type).toString();
		ENTITIES.putIfAbsent(type, id);
		return id;
	}

	public static String fluidId(Fluid fluid) {
		String id = FLUIDS.get(fluid);
		if (id != null) return id;
		id = BuiltInRegistries.FLUID.getKey(fluid).toString();
		FLUIDS.putIfAbsent(fluid, id);
		return id;
	}
}
