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
 * It provokes the next one only at HEAL_FIRST health or more, and walks off ground near lava or a fortress before it provokes.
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

	/**
	 * Below this health it provokes no enderman, near or far: it lets health come back first (eating or resting), as a
	 * player does between one-on-one fights. A body that provoked the next one hurt lost those fights.
	 */
	static final float HEAL_FIRST = 18.0F;
	/** Hunting ground keeps this far (blocks, flat) from seen lava, at most 6 below the feet. */
	static final int LAVA_CLEAR = 5;
	static final int LAVA_DOWN = 6;
	/** And this far from seen fortress brick: wither skeletons and blazes come off it. */
	static final int FORTRESS_CLEAR = 20;

	/**
	 * The nearest seen lava within LAVA_CLEAR or fortress brick within FORTRESS_CLEAR of the feet, else null. The hunt
	 * walks off such ground before it provokes an enderman, and its walks keep away from the hazard.
	 */
	static net.minecraft.world.phys.Vec3 hazard(dev.agaminggod.mineagen.server.perception.SeenTerrain.Reader<net.minecraft.world.level.block.state.BlockState> seen, net.minecraft.core.BlockPos feet) {
		for (int r = 0; r <= LAVA_CLEAR; r++)
			for (int dx = -r; dx <= r; dx++)
				for (int dz = -r; dz <= r; dz++) {
					if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
					for (int dy = -LAVA_DOWN; dy <= 2; dy++) {
						var cell = seen.known(feet.getX() + dx, feet.getY() + dy, feet.getZ() + dz);
						if (cell != null && TravelBuilder.lava(cell))
							return new net.minecraft.world.phys.Vec3(feet.getX() + dx + 0.5D, feet.getY() + dy, feet.getZ() + dz + 0.5D);
					}
				}
		for (int dx = -FORTRESS_CLEAR; dx <= FORTRESS_CLEAR; dx += 2)
			for (int dz = -FORTRESS_CLEAR; dz <= FORTRESS_CLEAR; dz += 2)
				for (int dy = -10; dy <= 10; dy += 2) {
					var state = seen.known(feet.getX() + dx, feet.getY() + dy, feet.getZ() + dz);
					if (state != null && state.is(net.minecraft.world.level.block.Blocks.NETHER_BRICKS))
						return new net.minecraft.world.phys.Vec3(feet.getX() + dx + 0.5D, feet.getY() + dy, feet.getZ() + dz + 0.5D);
				}
		return null;
	}

	static boolean applies(boolean enderman, boolean pearls, boolean mayMove, boolean sneak, String biomeAtFeet, boolean armoured) {
		return enabled && enderman && pearls && mayMove && !sneak && armoured && WarpedForestHunt.BIOME.equals(biomeAtFeet);
	}
}
