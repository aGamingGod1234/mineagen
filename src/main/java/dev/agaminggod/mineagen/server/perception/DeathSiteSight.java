package dev.agaminggod.mineagen.server.perception;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

/**
 * Ground round the last death spot that the eye cannot see from where it stands, whichever way it turns: the cells a
 * dropped item could lie on (open, on a sturdy floor) within {@link #RADIUS} blocks of the death cell, and of those the
 * ones behind a block from here, each with the block in the way. A player back at their death spot knows their gear
 * scattered round it and that some of it may lie behind cover; drops are shown only in sight, so without this the body
 * stood at the spot, saw nothing more, and called a shield in a nook behind a stone block 4 blocks away gone
 * (issue 334: in no valid failure of 40 practice games did the body walk round the block or see the shield).
 */
public final class DeathSiteSight {
	private DeathSiteSight() {
	}

	/** Death drops fly up to about this far from the death cell. */
	static final int RADIUS = 4;
	/** Shown only while the body stands this close (horizontally) to the death cell. */
	static final int NEAR = 12;
	/** Hidden cells named, nearest the death cell first; the rest are counted. */
	static final int NAMED = 4;

	/** A cell a drop could rest on and is out of sight from here, with the block in the way. */
	record Hidden(BlockPos cell, String cover) {
	}

	/** The fact for routeMemory.death, or null when the body is elsewhere or the spot is not loaded. */
	public static JsonObject facts(ServerPlayer player, String dimension, int dx, int dy, int dz) {
		if (!player.level().dimension().identifier().toString().equals(dimension)) return null;
		if (Math.max(Math.abs(player.getBlockX() - dx), Math.abs(player.getBlockZ() - dz)) > NEAR) return null;
		ServerLevel level = (ServerLevel) player.level();
		Vec3 eye = player.getEyePosition();
		CollisionContext context = CollisionContext.of(player);
		BlockPos death = new BlockPos(dx, dy, dz);
		int floors = 0;
		List<Hidden> hidden = new ArrayList<>();
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		for (int x = dx - RADIUS; x <= dx + RADIUS; x++) {
			for (int z = dz - RADIUS; z <= dz + RADIUS; z++) {
				for (int y = dy - 2; y <= dy + 1; y++) {
					cursor.set(x, y, z);
					if (!level.hasChunkAt(cursor)) return null;
					if (!restingCell(level, cursor)) continue;
					floors++;
					BlockPos cell = cursor.immutable();
					Vec3 center = Vec3.atCenterOf(cell);
					// Whichever way the body turns: the cone check looks straight at the cell.
					if (ObservationVisibility.seesCell(level, context, eye, center.subtract(eye).normalize(), cell)) continue;
					hidden.add(new Hidden(cell, cover(level, context, eye, center, cell)));
				}
			}
		}
		if (floors == 0) return null;
		hidden.sort(Comparator.comparingDouble((Hidden h) -> h.cell().distSqr(death)).thenComparingInt(h -> h.cell().getY()));
		JsonObject out = new JsonObject();
		out.addProperty("radius", RADIUS);
		out.addProperty("floorCells", floors);
		out.addProperty("outOfSight", hidden.size());
		JsonArray named = new JsonArray();
		for (Hidden h : hidden.subList(0, Math.min(NAMED, hidden.size()))) {
			JsonObject row = new JsonObject();
			row.addProperty("x", h.cell().getX());
			row.addProperty("y", h.cell().getY());
			row.addProperty("z", h.cell().getZ());
			if (h.cover() != null) row.addProperty("cover", h.cover());
			named.add(row);
		}
		out.add("nearest", named);
		return out;
	}

	/** Open (nothing to collide with, no fluid) above a floor whose top is sturdy: where a dropped item comes to rest. */
	static boolean restingCell(ServerLevel level, BlockPos cell) {
		BlockState state = level.getBlockState(cell);
		if (!state.getCollisionShape(level, cell).isEmpty() || !state.getFluidState().isEmpty()) return false;
		BlockPos below = cell.below();
		return level.getBlockState(below).isFaceSturdy(level, below, Direction.UP);
	}

	/** The first block the straight look at the cell meets, as its registry id; null when the look meets none. */
	private static String cover(ServerLevel level, CollisionContext context, Vec3 eye, Vec3 center, BlockPos cell) {
		BlockHitResult hit = level.clip(EntityHitboxSight.visualClip(eye, center, context));
		if (hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(cell)) return null;
		return BuiltInRegistries.BLOCK.getKey(level.getBlockState(hit.getBlockPos()).getBlock()).toString();
	}
}
