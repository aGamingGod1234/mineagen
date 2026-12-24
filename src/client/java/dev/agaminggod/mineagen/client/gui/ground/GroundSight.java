package dev.agaminggod.mineagen.client.gui.ground;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * The one rule for what the window may show besides plain blocks, however it is drawn. Mobs, players and items: only
 * while the bot has a clear line to them, the same line as for ore, to the middle, head or feet; the dragon by any of its
 * parts. Chests, beds and signs: where the block itself shows. Client thread only; one instance per window.
 */
final class GroundSight {
	/** Points just inside the box, or a mob's head against a ceiling would count as inside the ceiling. */
	private static final double INSET = .08;
	/** More than this in view is a farm; the nearest are kept. */
	private static final int MOST = 96;

	/** The land far below lies within this many blocks to each side and below. */
	private static final int FAR = 100;

	private final List<Entity> seen = new ArrayList<>();
	private GroundCells lookedIn;
	private long lookedAt;

	/**
	 * The mobs, players, items and other entities the bot sees now, itself left out. Looked up once a tick for the same
	 * copy of the blocks; {@code cells} must be the copy the picture on the screen was made from, open space found, and
	 * {@code far} the land far below in it, null for none.
	 */
	List<Entity> seen(LivingEntity bot, GroundCells cells, GroundFar far) {
		long now = cells.level.getGameTime();
		if (cells != lookedIn || now != lookedAt) {
			lookedIn = cells;
			lookedAt = now;
			seen.clear();
			if (bot.level() == cells.level) look(bot, cells, far);
		}
		seen.removeIf(Entity::isRemoved);
		return seen;
	}

	private void look(LivingEntity bot, GroundCells cells, GroundFar far) {
		Vec3 eye = bot.getEyePosition().subtract(cells.x, cells.y, cells.z);
		AABB copied = new AABB(cells.x - GroundCells.REACH, cells.y + GroundCells.LOW, cells.z - GroundCells.REACH,
				cells.x + GroundCells.REACH + 1, cells.y + GroundCells.HIGH + 1, cells.z + GroundCells.REACH + 1);
		for (Entity entity : cells.level.getEntities(bot, copied, GroundSight::shows)) {
			if (sees(cells::passable, eye, boxes(entity, cells))) seen.add(entity);
		}
		if (far != null) {
			GroundCells.Sightline land = far.sightline();
			AABB near = copied.move(-cells.x, -cells.y, -cells.z);
			for (Entity entity : cells.level.getEntities(bot, copied.inflate(FAR - GroundCells.REACH, 0, FAR - GroundCells.REACH).expandTowards(0, -FAR, 0), GroundSight::shows)) {
				if (entity instanceof EnderDragon && seen.contains(entity)) continue;
				List<AABB> boxes = boxes(entity, cells);
				boxes.removeIf(box -> near.intersects(box) || !far.holds((box.minX + box.maxX) / 2, box.minY, (box.minZ + box.maxZ) / 2));
				if (sees(land, eye, boxes)) seen.add(entity);
			}
		}
		if (seen.size() <= MOST) return;
		seen.sort(Comparator.comparingDouble(entity -> entity.distanceToSqr(bot)));
		seen.subList(MOST, seen.size()).clear();
	}

	/** What the bot can see of it: the whole, or each part of the dragon, 16 blocks wide, whose middle is often out of the picture. */
	private static List<AABB> boxes(Entity entity, GroundCells cells) {
		List<AABB> boxes = new ArrayList<>();
		for (Entity part : entity instanceof EnderDragon dragon ? dragon.getSubEntities() : new Entity[] {entity}) boxes.add(part.getBoundingBox().move(-cells.x, -cells.y, -cells.z));
		return boxes;
	}

	/** One part in sight is enough. */
	static boolean sees(GroundCells.Sightline blocks, Vec3 eye, List<AABB> boxes) {
		for (AABB box : boxes) if (sees(blocks, eye, box)) return true;
		return false;
	}

	/** A spectator is seen by nobody; the dragon's parts are drawn with the dragon. */
	private static boolean shows(Entity entity) {
		return !entity.isSpectator() && !(entity instanceof EnderDragonPart);
	}

	/** Lets go of the world. */
	void forget() {
		seen.clear();
		lookedIn = null;
	}

	static boolean sees(GroundCells cells, Vec3 eye, AABB box) {
		return sees(cells::passable, eye, box);
	}

	/** {@code eye} and {@code box} in the blocks' own coordinates. Nothing is remembered: what walks out of sight is gone. */
	static boolean sees(GroundCells.Sightline blocks, Vec3 eye, AABB box) {
		double x = (box.minX + box.maxX) / 2, z = (box.minZ + box.maxZ) / 2, inset = Math.min(INSET, box.getYsize() / 2);
		return sees(blocks, eye, x, (box.minY + box.maxY) / 2, z) || sees(blocks, eye, x, box.maxY - inset, z) || sees(blocks, eye, x, box.minY + inset, z);
	}

	private static boolean sees(GroundCells.Sightline blocks, Vec3 eye, double x, double y, double z) {
		// A line may end in leaves, since the leaves themselves show; what stands inside them does not.
		return !GroundCells.blocksView(blocks.passable((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z)))
				&& GroundCells.inView(blocks, eye.x, eye.y, eye.z, x, y, z);
	}

	/** Whether this cell of the copy holds a chest, bed, sign, banner, head or the like that shows; the game draws those apart from blocks. */
	static boolean thing(GroundCells cells, int dx, int dy, int dz) {
		if (!cells.open(dx, dy, dz)) return false;
		BlockState state = cells.state(dx, dy, dz);
		return state != null && state.hasBlockEntity();
	}
}
