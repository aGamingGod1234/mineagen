package dev.agaminggod.mineagen.client.gui.ground;

import java.util.Arrays;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/**
 * The blocks round one block, copied on the client thread and read on a worker. Open is what the bot's eyes have had a
 * clear line to while the window looked, and when it is outdoors all air under the sky, with three steps round each
 * corner. Every other hollow is rock, so a cave it has not found never shows.
 */
final class GroundCells {
	static final int REACH = 26;
	static final int LOW = -12;
	static final int HIGH = 10;
	private static final int SIDE = 2 * REACH + 1;
	private static final int LAYER = SIDE * SIDE;
	private static final int SIZE = LAYER * (HIGH - LOW + 1);
	/** How far the search for open space goes, one short of the copied box on every side. */
	private static final int FLOOD = REACH - 1;
	/** Steps beyond that which still count as open, or every ledge would leave a lump of rock behind it. */
	private static final int ROUND_CORNER = 3;
	private static final int SKY = 12;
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
	private final boolean[] seen = new boolean[SIZE];
	/** Air to look and walk through, seen or not. */
	private final boolean[] joined = new boolean[SIZE];
	private final byte[] blockLight = new byte[SIZE];
	private final byte[] skyLight = new byte[SIZE];
	/** Per column, the highest block that is neither air nor leaves; none known counts as a roof. */
	private final int[] highest = new int[LAYER];

	{
		Arrays.fill(highest, HIGH);
	}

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
			if (chunk == null) continue;
			int left = firstChunkX + cx << 4, back = firstChunkZ + cz << 4;
			for (int wz = Math.max(back, z - REACH); wz <= Math.min(back + 15, z + REACH); wz++) for (int wx = Math.max(left, x - REACH); wx <= Math.min(left + 15, x + REACH); wx++)
				highest[(wz - z + REACH) * SIDE + wx - x + REACH] = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, wx & 15, wz & 15) - y;
		}
	}

	/** Made-up blocks round the origin, for checks: no world, one sky light everywhere, and lamp light only where a lamp stands. */
	GroundCells(java.util.function.Function<BlockPos, BlockState> blocks, int sky) {
		level = null;
		x = y = z = firstChunkX = firstChunkZ = chunksWide = firstSectionY = sectionsHigh = 0;
		sections = null;
		for (int at = 0; at < SIZE; at++) states[at] = blocks.apply(new BlockPos(at % SIDE - REACH, at / LAYER + LOW, at / SIDE % SIDE - REACH));
		Arrays.fill(skyLight, (byte) sky);
		for (int at = 0; at < SIZE; at++) if (states[at] != null) blockLight[at] = (byte) states[at].getLightEmission();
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

	/** The bot's eyes when the open space was found. */
	private double eyeX, eyeY, eyeZ;

	/** Worker: finds the open space from the bot's eyes, given in this copy's own coordinates; {@code before} is the last copy. */
	void findOpenSpace(GroundCells before, double eyeX, double eyeY, double eyeZ) {
		this.eyeX = eyeX;
		this.eyeY = eyeY;
		this.eyeZ = eyeZ;
		indoors = sky(0, 1, 0) < 6;
		if (!indoors) openSky();
		int[] queue = new int[SIZE];
		join(queue, (int) Math.floor(eyeX), (int) Math.floor(eyeY), (int) Math.floor(eyeZ));
		for (int at = 0; at < SIZE; at++) {
			if (!joined[at] || open[at]) continue;
			int dx = at % SIDE - REACH, dy = at / LAYER + LOW, dz = at / SIDE % SIDE - REACH;
			seen[at] = before != null && before.sawThere(this, dx, dy, dz) || inView(eyeX, eyeY, eyeZ, dx + .5, dy + .5, dz + .5);
			if (seen[at]) open[at] = true;
		}
		open[index(0, 0, 0)] = true;
		roundCorners(queue);
	}

	/** Air with nothing but leaves and glass between it and the sky; a slab, a stair or a closed trapdoor is a roof. */
	private void openSky() {
		for (int dz = -FLOOD; dz <= FLOOD; dz++) for (int dx = -FLOOD; dx <= FLOOD; dx++) {
			if (highest[(dz + REACH) * SIDE + dx + REACH] >= HIGH && sky(dx, HIGH - 1, dz) < SKY) continue;
			for (int dy = HIGH - 1; dy > LOW; dy--) {
				int at = index(dx, dy, dz);
				if (states[at] == null || states[at].isSolidRender() || walled(states[at], Direction.UP)) break;
				open[at] = true;
				if (walled(states[at], Direction.DOWN) || blocksView(states[at]) && !(states[at].getBlock() instanceof LeavesBlock)) break;
			}
		}
	}

	/** Everything the bot's place is joined to by gaps in the blocks, from its feet and its eyes: feet sink into soul sand. */
	private void join(int[] queue, int eyeX, int eyeY, int eyeZ) {
		int head = 0, tail = 0;
		joined[queue[tail++] = index(0, 0, 0)] = true;
		if (inside(eyeX, eyeY, eyeZ)) {
			int eyes = index(eyeX, eyeY, eyeZ);
			if (!joined[eyes] && states[eyes] != null && !states[eyes].isSolidRender()) joined[queue[tail++] = eyes] = true;
		}
		while (head < tail) {
			int from = queue[head++];
			for (Direction way : DIRECTIONS) {
				int to = beside(from, way);
				if (to < 0 || joined[to]) continue;
				joined[to] = true;
				queue[tail++] = to;
			}
		}
	}

	private void roundCorners(int[] queue) {
		int tail = 0;
		for (int at = 0; at < SIZE; at++) if (open[at] && !blocksView(states[at])) queue[tail++] = at;
		int head = 0;
		for (int step = 0; step < ROUND_CORNER; step++) {
			for (int end = tail; head < end; head++) for (Direction way : DIRECTIONS) {
				int to = beside(queue[head], way);
				if (to < 0 || open[to]) continue;
				open[to] = true;
				if (!blocksView(states[to])) queue[tail++] = to;
			}
		}
	}

	/** The cell beside this one when there is a way through, else -1. */
	private int beside(int from, Direction way) {
		int nx = from % SIDE - REACH + way.getStepX(), ny = from / LAYER + LOW + way.getStepY(), nz = from / SIDE % SIDE - REACH + way.getStepZ();
		if (Math.abs(nx) > FLOOD || Math.abs(nz) > FLOOD || ny <= LOW || ny >= HIGH) return -1;
		int to = index(nx, ny, nz);
		return states[to] == null || states[to].isSolidRender() || walled(states[from], way) || walled(states[to], way.getOpposite()) ? -1 : to;
	}

	private boolean sawThere(GroundCells now, int dx, int dy, int dz) {
		int hx = dx + now.x - x, hy = dy + now.y - y, hz = dz + now.z - z;
		return level == now.level && inside(hx, hy, hz) && seen[index(hx, hy, hz)];
	}

	/** Blocks a line of sight runs through, by their place from the centre. */
	interface Sightline {
		/** Null where nobody can look: solid rock, a place nothing leads to, land the client does not have. */
		BlockState passable(int dx, int dy, int dz);
	}

	/** A clear line between two points: through air, water and glass, not through rock, leaves, lava, powder snow, a closed door or a slab's flat side. */
	boolean inView(double x0, double y0, double z0, double x1, double y1, double z1) {
		return inView(this::passable, x0, y0, z0, x1, y1, z1);
	}

	/** Eye position used by this copy, including crouching and offsets within the block. */
	Vec3 eyes() {
		return new Vec3(eyeX, eyeY, eyeZ);
	}

	/** Whether the bot has a clear line to this point now; open space also holds places it saw before or could not see. */
	boolean eyesSee(double x, double y, double z) {
		return inView(eyeX, eyeY, eyeZ, x, y, z);
	}

	BlockState passable(int dx, int dy, int dz) {
		if (!inside(dx, dy, dz)) return null;
		int at = index(dx, dy, dz);
		return joined[at] || open[at] ? states[at] : null;
	}

	static boolean inView(Sightline blocks, double x0, double y0, double z0, double x1, double y1, double z1) {
		int cx = (int) Math.floor(x0), cy = (int) Math.floor(y0), cz = (int) Math.floor(z0);
		int ex = (int) Math.floor(x1), ey = (int) Math.floor(y1), ez = (int) Math.floor(z1);
		BlockState around = blocks.passable(cx, cy, cz);
		if (around == null || blocks.passable(ex, ey, ez) == null) return false;
		// With its head in powder snow or leaves the bot sees only those.
		if (blocksView(around) && !shut(around) && (cx != ex || cy != ey || cz != ez)) return false;
		double dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;
		// From block to block: how far along the line the next side of each kind lies, the whole line being 1.
		double nextX = next(x0, dx), nextY = next(y0, dy), nextZ = next(z0, dz);
		BlockState from = around;
		for (int left = Math.abs(ex - cx) + Math.abs(ey - cy) + Math.abs(ez - cz); left > 0; left--) {
			Direction way;
			if (cx != ex && nextX <= nextY && nextX <= nextZ || cy == ey && cz == ez) {
				cx += dx > 0 ? 1 : -1;
				way = dx > 0 ? Direction.EAST : Direction.WEST;
				nextX = cx == ex ? Double.MAX_VALUE : nextX + Math.abs(1 / dx);
			} else if (cy != ey && nextY <= nextZ || cz == ez) {
				cy += dy > 0 ? 1 : -1;
				way = dy > 0 ? Direction.UP : Direction.DOWN;
				nextY = cy == ey ? Double.MAX_VALUE : nextY + Math.abs(1 / dy);
			} else {
				cz += dz > 0 ? 1 : -1;
				way = dz > 0 ? Direction.SOUTH : Direction.NORTH;
				nextZ = cz == ez ? Double.MAX_VALUE : nextZ + Math.abs(1 / dz);
			}
			BlockState to = blocks.passable(cx, cy, cz);
			if (to == null || left > 1 && blocksView(to) || walled(from, way) || walled(to, way.getOpposite()) || shutAt(from, way)) return false;
			from = to;
		}
		return true;
	}

	private static double next(double from, double by) {
		return Math.abs(by) < 1e-9 ? Double.MAX_VALUE : ((by > 0 ? Math.floor(from) + 1 : Math.floor(from)) - from) / by;
	}

	static boolean blocksView(BlockState state) {
		return state == null || state.is(Blocks.LAVA) || state.is(Blocks.POWDER_SNOW) || state.getBlock() instanceof LeavesBlock || shut(state);
	}

	private static boolean shut(BlockState state) {
		return (state.getBlock() instanceof DoorBlock || state.getBlock() instanceof TrapDoorBlock) && !state.getValue(BlockStateProperties.OPEN);
	}

	/** A closed door or hatch fills only one side of its block, so the bot's eyes can be in the same block, in front of it. */
	private static boolean shutAt(BlockState state, Direction side) {
		if (state == null || !shut(state)) return false;
		return side == (state.getBlock() instanceof DoorBlock ? state.getValue(BlockStateProperties.HORIZONTAL_FACING).getOpposite()
				: state.getValue(BlockStateProperties.HALF) == Half.TOP ? Direction.UP : Direction.DOWN);
	}

	/** A side that hides everything behind it although the block itself isn't full, such as the bottom of a path block. */
	static boolean walled(BlockState state, Direction side) {
		return state != null && !state.isAir() && state.canOcclude() && Block.isShapeFullBlock(state.getFaceOcclusionShape(side));
	}

	BlockState state(int dx, int dy, int dz) {
		return inside(dx, dy, dz) ? states[index(dx, dy, dz)] : null;
	}

	boolean open(int dx, int dy, int dz) {
		return inside(dx, dy, dz) && open[index(dx, dy, dz)];
	}

	/** Whether this is the air of a hollow under a roof, where the picture is not dark behind: what lies past it is no surface of the land. */
	boolean hollow(int dx, int dy, int dz) {
		boolean darkBehind = indoors && (level == null || level.dimensionType().hasSkyLight());
		return !darkBehind && open(dx, dy, dz) && state(dx, dy, dz).getFluidState().isEmpty() && highest[(dz + REACH) * SIDE + dx + REACH] > dy;
	}

	int sky(int dx, int dy, int dz) {
		return light(dx, dy, dz) & 15;
	}

	int block(int dx, int dy, int dz) {
		return light(dx, dy, dz) >> 4;
	}

	/** The game's light coordinates for one cell, with the soft light a cave gets round the bot, to draw a thing standing there. */
	int packedLight(int dx, int dy, int dz, GroundLight light) {
		int lamp = Math.max(block(dx, dy, dz), light.lampFor(lift(Math.sqrt(dx * dx + dy * dy + dz * dz))));
		return lamp << 4 | sky(dx, dy, dz) << 20;
	}

	/** The least light in a cave this many blocks from the bot, or a dark one would be a black window. */
	float lift(double away) {
		return indoors ? .16F + .34F * (float) Math.max(0, 1 - away / 14) : 0F;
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
