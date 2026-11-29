package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EquipmentSlot;

/**
 * An enderman pearl hunt started in a warped forest by a body in iron armour hunts as an armoured player does: in the
 * open, walking on to new forest ground through quiet spells (WarpedForestHunt's relocation, which fight.forestHunt
 * otherwise keeps off for unarmoured bodies), and provoking one calm enderman at a time by looking at it from as far
 * as it can see the body (vanilla: 64 blocks), so it teleports in. Without it the call waited under a roof for one to wander within 24 blocks and handed back after
 * 30 quiet seconds: 26 of 30 such hunts in the 27 Nov armoured model games ended that way, with endermen still in view
 * farther out, and the model left the forest after a few hand-backs (about 1 pearl a game).
 * It provokes only from ground where no hit can shove it off a lethal or unseen drop or into lava: on open ground the
 * first trials lost 5 of 6 armoured hunts to falls and lava after enderman hits.
 * One at a time: its sword's aim keeps off other calm endermen's eyes, and its walks look 6 blocks down for lava beside the
 * way (a pit 4 deep was missed at 2).
 * Off with -Dmineagen.fight.armouredForest=false.
 */
final class ArmouredForest {
	private ArmouredForest() { }

	static boolean enabled = dev.agaminggod.mineagen.server.Switches.get("fight.armouredForest");

	/** An iron-or-better chestplate worn, or two iron-or-better pieces (#305's forest-fit bar). */
	static boolean armoured(ServerPlayer player) {
		int pieces = 0;
		boolean chest = false;
		for (EquipmentSlot slot : new EquipmentSlot[]{EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}) {
			var stack = player.getItemBySlot(slot);
			if (stack.isEmpty()) continue;
			String path = BuiltInRegistries.ITEM.getKey(stack.getItem()).getPath();
			if (!ironOrBetter(path)) continue;
			pieces++;
			if (slot == EquipmentSlot.CHEST) chest = true;
		}
		return fit(chest, pieces);
	}

	static boolean ironOrBetter(String path) {
		return path.matches("(iron|diamond|netherite)_(helmet|chestplate|leggings|boots)");
	}

	static boolean fit(boolean ironChest, int ironPieces) {
		return ironChest || ironPieces >= 2;
	}

	/** How far an enderman's hit and its knockback can carry the body (blocks), checked before provoking one. */
	static final double SHOVE_REACH = 3.0D;

	/** Ground to provoke from: no lethal, lava or unseen drop within {@link #SHOVE_REACH} any way. */
	static boolean safeFooting(BrinkGuard.Fall brink) {
		return brink == null;
	}

	static boolean applies(boolean enderman, boolean pearls, boolean mayMove, boolean sneak, String biomeAtFeet, boolean armoured) {
		return enabled && enderman && pearls && mayMove && !sneak && armoured && WarpedForestHunt.BIOME.equals(biomeAtFeet);
	}
}
