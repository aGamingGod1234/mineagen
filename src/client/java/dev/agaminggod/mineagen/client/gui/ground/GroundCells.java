package dev.agaminggod.mineagen.client.gui.ground;

import java.util.Arrays;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * The blocks round one block, copied on the client thread and read on a worker. Only space the bot could reach from
 * where it stands (or that lies under the sky, when it is outdoors) counts as open; every other hollow is rock, so a
 * hidden cave never shows.
 */
final class GroundCells {
	static final int REACH = 26;
	static final int LOW = -8;
	static final int HIGH = 10;
	private static final int SIDE = 2 * REACH + 1;
	private static final int LAYER = SIDE * SIDE;
	private static final int SIZE = LAYER * (HIGH - LOW + 1);
	/** How far the search for open space goes, one short of the copied box on every side. */
	private static final int FLOOD = REACH - 1;
	private static final Direction[] DIRECTIONS = Direction.values();
	private static final BlockState AIR = Blocks.AIR.defaultBlockState();

	final ClientLevel level;
	final int x;
	final int y;
	final int z;
	private final int firstChunkX;
	private final int firstChunkZ;
	private final int chunksWide;
	private final int firstSectionY;
	private final int sectionsHigh;
	private final Object[] sections;
	private static final Object MISSING = new Object();
	/** Null where the client has no blocks. */
	private final BlockState[] states = new BlockState[SIZE];
	private final boolean[] open = new boolean[SIZE];
	private final byte[] blockLight = new byte[SIZE];
	private final byte[] skyLight = new byte[SIZE];
	boolean indoors;

	/** Client thread: copies the sections that hold blocks, nothing else. */
	GroundCells(ClientLevel level, BlockPos centre) {
		this.level = level;
		x = centre.getX();
		y = centre.getY();
		z = centre.getZ();
		firstChunkX = x - REACH >> 4;
		firstChunkZ = z - REACH >> 4;
		chunksWide = Math.max((x + REACH >> 4) - firstChunkX, (z + REACH >> 4) - firstChunkZ) + 1;
		firstSectionY = y + LOW >> 4;
		sectionsHigh = (y + HIGH >> 4) - firstSectionY + 1;
		sections = new Object[chunksWide * chunksWide * sectionsHigh];
		for (int cz = 0; cz < chunksWide; cz++) for (int cx = 0; cx < chunksWide; cx++) {
			LevelChunk chunk = level.getChunkSource().getChunk(firstChunkX + cx, firstChunkZ + cz, ChunkStatus.FULL, false);
			for (int cy = 0; cy < sectionsHigh; cy++) {
				int slot = (cy * chunksWide + cz) * chunksWide + cx;
				int index = chunk == null ? -1 : chunk.getSectionIndexFromSectionY(firstSectionY + cy);
				if (chunk == null || index < 0) sections[slot] = MISSING;
				else if (index < chunk.getSections().length) {
					LevelChunkSection section = chunk.getSections()[index];
					if (!section.hasOnlyAir()) sections[slot] = section.getStates().copy();
				}
			}
		}
	}

	private static int index(int dx, int dy, int dz) {
		return ((dy - LOW) * SIDE + dz + REACH) * SIDE + dx + REACH;
	}

	private static boolean inside(int dx, int dy, int dz) {
		return dx >= -REACH && dx <= REACH && dz >= -REACH && dz <= REACH && dy >= LOW && dy <= HIGH;
	}

	/** Worker: unpacks the copy. True when a block differs from {@code before}, or the light at a cell it used does. */
	@SuppressWarnings("unchecked")
	boolean unpack(GroundCells before) {
		int at = 0;
		for (int dy = LOW; dy <= HIGH; dy++) for (int dz = -REACH; dz <= REACH; dz++) for (int dx = -REACH; dx <= REACH; dx++, at++) {
			int wx = x + dx, wy = y + dy, wz = z + dz;
			Object section = sections[(((wy >> 4) - firstSectionY) * chunksWide + (wz >> 4) - firstChunkZ) * chunksWide + (wx >> 4) - firstChunkX];
			states[at] = section == null ? AIR : section == MISSING ? null
					: ((PalettedContainer<BlockState>) section).get(wx & 15, wy & 15, wz & 15);
		}
		Arrays.fill(sections, null);
		Arrays.fill(blockLight, (byte) -1);
		if (before == null || before.level != level || before.x != x || before.y != y || before.z != z) return true;
		if (!Arrays.equals(states, before.states)) return true;
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		for (int i = 0; i < SIZE; i++) {
			if (before.blockLight[i] < 0) continue;
			pos.set(x + i % SIDE - REACH, y + i / LAYER + LOW, z + i / SIDE % SIDE - REACH);
			if (level.getBrightness(LightLayer.BLOCK, pos) != before.blockLight[i]
					|| level.getBrightness(LightLayer.SKY, pos) != before.skyLight[i]) return true;
		}
		return false;
	}

	/** Worker: finds the open space, starting where the bot stands. */
	void findOpenSpace() {
		indoors = sky(0, 1, 0) < 6;
		int[] queue = new int[SIZE];
		int head = 0, tail = 0;
		int start = index(0, 0, 0);
		open[start] = true;
		queue[tail++] = start;
		while (head < tail) {
			int from = queue[head++];
			int dx = from % SIDE - REACH, dz = from / SIDE % SIDE - REACH, dy = from / LAYER + LOW;
			for (Direction way : DIRECTIONS) {
				int nx = dx + way.getStepX(), ny = dy + way.getStepY(), nz = dz + way.getStepZ();
				if (Math.abs(nx) > FLOOD || Math.abs(nz) > FLOOD || ny <= LOW || ny >= HIGH) continue;
				int to = index(nx, ny, nz);
				if (open[to] || states[to] == null || states[to].isSolidRender()) continue;
				if (walled(states[from], way) || walled(states[to], way.getOpposite())) continue;
				open[to] = true;
				queue[tail++] = to;
			}
		}
		if (indoors) return;
		for (int dy = LOW + 1; dy < HIGH; dy++) for (int dz = -FLOOD; dz <= FLOOD; dz++) for (int dx = -FLOOD; dx <= FLOOD; dx++) {
			int at = index(dx, dy, dz);
			if (!open[at] && states[at] != null && !states[at].isSolidRender() && sky(dx, dy, dz) > 0) open[at] = true;
		}
	}

	/** A side that hides everything behind it although the block itself isn't full, such as the bottom of a path block. */
	private static boolean walled(BlockState state, Direction side) {
		return state != null && !state.isAir() && state.canOcclude() && Block.isShapeFullBlock(state.getFaceOcclusionShape(side));
	}

	BlockState state(int dx, int dy, int dz) {
		return inside(dx, dy, dz) ? states[index(dx, dy, dz)] : null;
	}

	boolean open(int dx, int dy, int dz) {
		return inside(dx, dy, dz) && open[index(dx, dy, dz)];
	}

	int sky(int dx, int dy, int dz) {
		return light(dx, dy, dz) & 15;
	}

	int block(int dx, int dy, int dz) {
		return light(dx, dy, dz) >> 4;
	}

	private int light(int dx, int dy, int dz) {
		if (!inside(dx, dy, dz)) return 0;
		int at = index(dx, dy, dz);
		if (blockLight[at] < 0) {
			BlockPos pos = new BlockPos(x + dx, y + dy, z + dz);
			skyLight[at] = (byte) level.getBrightness(LightLayer.SKY, pos);
			blockLight[at] = (byte) level.getBrightness(LightLayer.BLOCK, pos);
		}
		return blockLight[at] << 4 | skyLight[at];
	}
}
