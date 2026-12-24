package dev.agaminggod.mineagen.compat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.dimension.DimensionType;

/** With Minecraft's own biomes, the kinds left out really have no spawn cost anywhere, and nearly every kind is left out. */
final class SpawnCostsVerification {
	private SpawnCostsVerification() {
	}

	static int verify() {
		HolderLookup.Provider world = TestCompat.vanillaWorldLookup();
		DimensionType overworld = world.lookupOrThrow(Registries.DIMENSION_TYPE).getOrThrow(BuiltinDimensionTypes.OVERWORLD).value();
		List<Biome> biomes = new ArrayList<>();
		world.lookupOrThrow(Registries.BIOME).listElements().forEach(biome -> biomes.add(biome.value()));
		Set<EntityType<?>> kinds = SpawnCosts.kinds(overworld, biomes);
		require(kinds != null, "Minecraft's own spawn lists are understood");
		require(kinds.equals(Set.of(EntityTypes.ENDERMAN, EntityTypes.GHAST, EntityTypes.SKELETON, EntityTypes.STRIDER)), "only the four kinds of the two nether biomes have a cost, not " + kinds);
		for (Biome biome : biomes) {
			MobSpawnSettings settings = biome.getAttributes().applyModifier(EnvironmentAttributes.NATURAL_MOB_SPAWNS, MobSpawnSettings.EMPTY);
			require(kinds.containsAll(settings.allSpawnCosts().keySet()), "no biome gives a cost to a kind that is left out");
		}
		return 3;
	}

	private static void require(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
	}
}
