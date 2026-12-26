package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.Set;

/**
 * A full bag ends no dig while it can go on: spare stone beyond two stacks goes for the drop, however many stacks that takes,
 * and a drop that is worth nothing to the order stays on the ground. Only what the order collects, or an ore worth a trip, stops it.
 */
final class DigFullBag {
	/** Plain blocks of all kinds that stay in the bag for bridges, plugs and shelters. */
	static final int KEEP = 128;
	/** Ore drops no player walks away from for want of room. */
	private static final Set<String> WORTH = Set.of("minecraft:diamond", "minecraft:raw_iron", "minecraft:raw_gold", "minecraft:ancient_debris",
			"minecraft:gold_nugget", "minecraft:obsidian", "minecraft:emerald");

	private DigFullBag() {
	}

	/** Off unless -Dmineagen.dig.fullBag=true. */
	static boolean enabled() {
		return dev.agaminggod.mineagen.server.Switches.get("dig.fullBag");
	}

	/** For a drop the usual rule stops for: the slot of a spare stack to throw, else {@code LEAVE_DROP} or {@code STOP_FULL}. */
	static int slot(String dropId, Set<String> keep, String[] ids, int[] counts) {
		boolean wanted = keep.contains(dropId);
		if (!KillDropCollector.JUNK.contains(dropId) || wanted) {
			int plain = 0;
			for (int slot = 0; slot < Math.min(36, ids.length); slot++) if (ids[slot] != null && KillDropCollector.JUNK.contains(ids[slot])) plain += counts[slot];
			int slot = KillDropCollector.junkSlot(ids, counts, dropId, KillDropCollector.junkBut(dropId, keep), KillDropCollector.JUNK, true);
			if (slot >= 0 && plain - counts[slot] >= KEEP) return slot;
		}
		return wanted || WORTH.contains(dropId) || dropId.endsWith("_ore") ? ServerDigController.STOP_FULL : ServerDigController.LEAVE_DROP;
	}
}
