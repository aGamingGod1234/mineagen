package dev.agaminggod.mineagen.server.runtime.controller;

/**
 * A dig that meets an ore no carried tool can harvest leaves it in the wall and digs round it, as a player with only a
 * wooden pickaxe does at copper. The ore stays in the dig's own list of ores seen; one the order looks for still ends it.
 */
final class DigRoundOre {
	private DigRoundOre() {
	}

	/** Off unless -Dmineagen.dig.roundOre=true. */
	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("dig.roundOre");
	}
}
