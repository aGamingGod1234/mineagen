package dev.agaminggod.mineagen.compat;

import dev.agaminggod.mineagen.server.WorldMemory;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.attribute.EnvironmentAttributeMap;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.attribute.modifier.AttributeModifier;
import net.minecraft.world.attribute.modifier.MobSpawnSettingsModifier;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.timeline.Timeline;

/**
 * The kinds of mobs that have a spawn cost in any biome of this world (in Minecraft's own data four kinds, in two nether
 * biomes). For every other kind the cost is "none" wherever it stands, so its biome need not be looked up.
 */
public final class SpawnCosts {
	/** Null for a world whose data packs compute spawn lists in a way not covered here: always ask Minecraft. */
	private static final Map<ServerLevel, Set<EntityType<?>>> KINDS = WorldMemory.perWorld(new WeakHashMap<>());

	private SpawnCosts() {
	}

	/** Server thread only. Biomes and dimensions are fixed while a world is open. */
	public static boolean never(ServerLevel level, EntityType<?> kind) {
		Set<EntityType<?>> kinds = KINDS.get(level);
		if (kinds == null && !KINDS.containsKey(level)) KINDS.put(level, kinds = kinds(level));
		return kinds != null && !kinds.contains(kind);
	}

	private static Set<EntityType<?>> kinds(ServerLevel level) {
		return kinds(level.dimensionType().attributes(), level.registryAccess().lookupOrThrow(Registries.TIMELINE), level.registryAccess().lookupOrThrow(Registries.BIOME));
	}

	/** Every timeline of the game counts, not only this dimension's: a reload can change that list, and Minecraft keeps the old one. */
	static Set<EntityType<?>> kinds(EnvironmentAttributeMap dimension, Iterable<Timeline> timelines, Iterable<Biome> biomes) {
		for (Timeline timeline : timelines) {
			if (timeline.attributes().contains(EnvironmentAttributes.NATURAL_MOB_SPAWNS)) return null;
		}
		Set<EntityType<?>> kinds = new HashSet<>(EnvironmentAttributes.NATURAL_MOB_SPAWNS.defaultValue().allSpawnCosts().keySet());
		if (!add(dimension, kinds)) return null;
		for (Biome biome : biomes) if (!add(biome.getAttributes(), kinds)) return null;
		return kinds;
	}

	/** A biome's list replaces the one below it or is laid over it; both can only give costs that one of the two lists has. */
	private static boolean add(EnvironmentAttributeMap attributes, Set<EntityType<?>> kinds) {
		EnvironmentAttributeMap.Entry<MobSpawnSettings, ?> entry = attributes.get(EnvironmentAttributes.NATURAL_MOB_SPAWNS);
		if (entry == null) return true;
		boolean known = entry.modifier() == AttributeModifier.<MobSpawnSettings>override() || entry.modifier() == MobSpawnSettingsModifier.overlay();
		if (!known || !(entry.argument() instanceof MobSpawnSettings settings)) return false;
		kinds.addAll(settings.allSpawnCosts().keySet());
		return true;
	}
}
