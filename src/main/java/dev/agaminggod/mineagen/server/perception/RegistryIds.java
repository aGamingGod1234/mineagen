package dev.agaminggod.mineagen.server.perception;

import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;

/** Caches registry id strings so hot perception and reflex loops don't rebuild them on every read. */
public final class RegistryIds {
	private static final ConcurrentHashMap<Block, String> BLOCKS = new ConcurrentHashMap<>(256);
	private static final ConcurrentHashMap<Item, String> ITEMS = new ConcurrentHashMap<>(256);
	private static final ConcurrentHashMap<EntityType<?>, String> ENTITIES = new ConcurrentHashMap<>(128);
	private static final ConcurrentHashMap<Fluid, String> SOURCES = new ConcurrentHashMap<>(16);
	private static final ConcurrentHashMap<Fluid, String> FLOWS = new ConcurrentHashMap<>(16);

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

	/** A flow is named flowing_water or flowing_lava on every version: since 26.4 the game itself gives a flow its source's id. */
	public static String fluidId(FluidState fluid) {
		var ids = fluid.isSource() ? SOURCES : FLOWS;
		String id = ids.get(fluid.getType());
		if (id != null) return id;
		var key = BuiltInRegistries.FLUID.getKey(fluid.getType());
		id = fluid.isSource() || key.getPath().startsWith("flowing_") ? key.toString() : key.getNamespace() + ":flowing_" + key.getPath();
		ids.putIfAbsent(fluid.getType(), id);
		return id;
	}
}
