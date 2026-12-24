package dev.agaminggod.mineagen.compat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.timeline.Timeline;

/** With Minecraft's own biomes, the kinds left out really have no spawn cost anywhere, and nearly every kind is left out. */
final class SpawnCostsVerification {
	private static final Set<EntityType<?>> COSTLY = Set.of(EntityTypes.ENDERMAN, EntityTypes.GHAST, EntityTypes.SKELETON, EntityTypes.STRIDER);

	private SpawnCostsVerification() {
	}

	static int verify() {
		HolderLookup.Provider world = TestCompat.vanillaWorldLookup();
		List<Holder<Timeline>> timelines = new ArrayList<>(world.lookupOrThrow(Registries.TIMELINE).listElements().toList());
		List<Biome> biomes = new ArrayList<>();
		world.lookupOrThrow(Registries.BIOME).listElements().forEach(biome -> biomes.add(biome.value()));
		for (DimensionType dimension : world.lookupOrThrow(Registries.DIMENSION_TYPE).listElements().map(Holder::value).toList()) {
			Set<EntityType<?>> kinds = SpawnCosts.kinds(dimension.attributes(), timelines, biomes);
			require(kinds != null, "Minecraft's own spawn lists are understood");
			require(kinds.equals(COSTLY), "only the four kinds of the two nether biomes have a cost, not " + kinds);
		}
		for (Biome biome : biomes) {
			MobSpawnSettings settings = biome.getAttributes().applyModifier(EnvironmentAttributes.NATURAL_MOB_SPAWNS, MobSpawnSettings.EMPTY);
			require(COSTLY.containsAll(settings.allSpawnCosts().keySet()), "no biome gives a cost to a kind that is left out");
		}
		return 3;
	}

	private static void require(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
	}
}
