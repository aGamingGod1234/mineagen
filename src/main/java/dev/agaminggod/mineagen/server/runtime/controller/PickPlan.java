package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/** farm job pick: the plants that are gathered and grow again, how each is picked, and what sugar cane stands on (vanilla numbers). */
public final class PickPlan {
	private PickPlan() {
	}

	/** Cut above its root so the root grows on; broken whole beside its stem or in the wild; clicked empty. */
	enum Way { STALK, FRUIT, BUSH }

	public enum Plant {
		SUGAR_CANE("sugar_cane", "sugar_cane", Way.STALK, 16.0D * FarmPlan.RANDOM_TICK_SECONDS / 60.0D, "sugarcane", "cane", "reed"),
		BAMBOO("bamboo", "bamboo", Way.STALK, 3.0D * FarmPlan.RANDOM_TICK_SECONDS / 60.0D),
		MELON("melon", "melon_slice", Way.FRUIT, 0.0D),
		PUMPKIN("pumpkin", "pumpkin", Way.FRUIT, 0.0D),
		/** From the empty bush to the first berries. */
		SWEET_BERRIES("sweet_berry_bush", "sweet_berries", Way.BUSH, 5.0D * FarmPlan.RANDOM_TICK_SECONDS / 60.0D, "berry", "berries", "sweet_berry");

		final String block, item;
		final Way way;
		/** Mean minutes until the same plant gives again; 0 where that hangs on more than one plant. */
		final double minutes;
		private final List<String> spoken;

		Plant(String block, String item, Way way, double minutes, String... spoken) {
			this.block = "minecraft:" + block;
			this.item = "minecraft:" + item;
			this.way = way;
			this.minutes = minutes;
			this.spoken = List.of(spoken);
		}

		String label() { return name().toLowerCase(Locale.ROOT).replace('_', ' '); }
	}

	/** The plant a player means by its name, its plural, its block or what it gives; null for anything else. */
	public static Plant plant(String what) {
		if (what == null) return null;
		String name = what.trim().toLowerCase(Locale.ROOT).replace(' ', '_');
		if (name.startsWith("minecraft:")) name = name.substring("minecraft:".length());
		for (Plant plant : Plant.values()) {
			for (String known : java.util.stream.Stream.concat(java.util.stream.Stream.of(plant.block.substring(10), plant.item.substring(10)), plant.spoken.stream()).toList()) {
				if (name.equals(known) || name.equals(known + "s") || name.equals(known + "es")) return plant;
			}
		}
		return null;
	}

	/** Ground a wild or planted melon or pumpkin lies on; one set on planks or stone is somebody's decoration. */
	static final Set<String> GROUND = Set.of("minecraft:grass_block", "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:rooted_dirt",
			"minecraft:podzol", "minecraft:mycelium", "minecraft:moss_block", "minecraft:mud", "minecraft:farmland");

	/** What sugar cane is planted on, with water beside it. */
	static final Set<String> CANE_SOIL = Set.of("minecraft:grass_block", "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:rooted_dirt",
			"minecraft:podzol", "minecraft:mycelium", "minecraft:moss_block", "minecraft:mud", "minecraft:sand", "minecraft:red_sand");
}
