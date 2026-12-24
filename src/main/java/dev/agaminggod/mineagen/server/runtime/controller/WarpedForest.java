package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

/** Whether a cell is in a warped forest, where one stare from afar provokes several endermen at once. */
final class WarpedForest {
	private static final String BIOME = "minecraft:warped_forest";

	/** Test seam: the biome id at a cell. */
	interface Probe { String biome(ServerPlayer player, BlockPos at); }

	static Probe probe = (player, at) -> player.level().getBiome(at).unwrapKey().map(key -> key.identifier().toString()).orElse(null);

	private WarpedForest() {
	}

	static boolean contains(ServerPlayer player, BlockPos at) {
		return BIOME.equals(probe.biome(player, at));
	}
}
