package dev.agaminggod.mineagen.client.gui.ground;

import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.Arrays;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

/**
 * The land far below a bot in a high place, past the copied box: the surface under the open sky and nothing else. A
 * hollow behind a cliff's face, an ore in it and a chest under a ledge are all plain rock here, and lava, a torch or their
 * glow shows only where nothing stands between it and the bot's eyes. Under the Nether's roof no surface is under the open
 * sky: there only what the bot's eyes have a free line to is drawn, and the rest is darkness.
 */
final class GroundFar extends GroundView {
	/** The rows of the picture this can fill: nearer ones lie in the box, further ones past what a bot could stand above. */
	private static final int LAST_ROW = -14;
	private static final int FIRST_ROW = -170;
	/** The far end of the first row, in blocks; a row is half a block's diagonal. */
	static final float FURTHEST = -FIRST_ROW * .70711F;
	private static final int HALF_WIDTH = 23;
	private static final int WIDE = 2 * HALF_WIDTH + 1;
	static final int NONE = Integer.MIN_VALUE;
	/** The tallest piece of one cliff's face, and of the plants on top, that is drawn. */
	private static final int FACE = 48;
	private static final int PLANTS = 24;
	/** How deep the water goes that still shows its floor. */
	private static final int WATER = 32;
	private static final Vec3 EYES = new Vec3(.5, 1.62, .5);

	/** The land's surface, seen from the middle of the box: the highest block without leaves, the highest of all, and the blocks. */
	interface Land {
		/** {@link Integer#MIN_VALUE} where the client has no land. */
		int ground(int dx, int dz);

		int top(int dx, int dz);

		/** Whether the client has this column, be it only the void. */
		default boolean known(int dx, int dz) {
			return ground(dx, dz) != NONE;
		}

		BlockState state(int dx, int dy, int dz);

		/** Sky light and lamp light together, 0 to 30. New land comes without its light, which follows a little later. */
		int light(int dx, int dy, int dz);

		/** Lamp light alone, 0 to 15. */
		int lamp(int dx, int dy, int dz);
	}

	final GroundCamera camera;
	/** Whether this lies under a roof, as all of the Nether does. */
	final boolean roofed;
	/** Two far grounds with the same number look alike. */
	final long key;
	/** What is drawn, from the far end to the near one, by place in the box's own coordinates. */
	final Long2ObjectLinkedOpenHashMap<BlockState> blocks = new Long2ObjectLinkedOpenHashMap<>();
	private final int[] ground = new int[WIDE * (LAST_ROW - FIRST_ROW + 1)];
	private final ClientLevel level;
	private final BlockPos centre;
	private final Land land;
	private final GroundCells.Sightline path;
	private final Vec3 eyes;
	/** The glowing and lit places asked about so far: whether the bot's eyes have a free line to them. */
	private final Long2BooleanOpenHashMap seen = new Long2BooleanOpenHashMap();

	private GroundFar(ClientLevel level, BlockPos centre, GroundCamera camera, Land land, int end, Vec3 eyes, boolean roofed) {
		super(level);
		this.level = level;
		this.centre = centre;
		this.land = land;
		this.camera = camera;
		this.eyes = eyes;
		this.path = sightline(land);
		this.roofed = roofed;
		Arrays.fill(ground, NONE);
		key = roofed ? underRoof(end) : surface(end);
	}

	private long surface(int end) {
		for (int row = end; row <= LAST_ROW; row++) for (int side = first(row); side <= HALF_WIDTH; side += 2) {
			int a = (row + side) / 2, b = (row - side) / 2;
			ground[column(row, side)] = land.ground(camera.x(a, b), camera.z(a, b));
		}
		long mixed = 7;
		for (int row = end; row <= LAST_ROW; row++) for (int side = first(row); side <= HALF_WIDTH; side += 2) {
			int at = ground[column(row, side)];
			if (at == NONE) continue;
			int a = (row + side) / 2, b = (row - side) / 2, x = camera.x(a, b), z = camera.z(a, b);
			int low = Math.max(at - FACE, Math.min(at, Math.min(groundOr(a + 1, b, at), groundOr(a, b + 1, at)) + 1));
			if (!GroundBuilder.onScreen(row, low - WATER, at + PLANTS)) continue;
			mixed = mixed * 31 + land.light(x, at + 1, z);
			for (int y = low; y <= at; y++) mixed = mixed * 31 + add(a, b, y, below(land.state(x, y, z), x, y, z));
			for (int y = low - 1; y > low - WATER && !land.state(x, y + 1, z).getFluidState().isEmpty(); y--) mixed = mixed * 31 + add(a, b, y, below(land.state(x, y, z), x, y, z));
			for (int y = at + 1, top = Math.min(land.top(x, z), at + PLANTS); y <= top; y++) {
				BlockState state = land.state(x, y, z);
				if (!state.isAir() && !(state.getBlock() instanceof EntityBlock) && (state.getLightEmission() == 0 || seen(x, y, z))) mixed = mixed * 31 + add(a, b, y, state);
			}
		}
		return blocks.isEmpty() ? 0 : mixed | 1;
	}

	/** Under a roof: every block between the picture's edges with a side towards the viewer, if the bot sees what is before that side. */
	private long underRoof(int end) {
		Direction[] faces = { Direction.UP, Direction.getApproximateNearest(camera.ax, 0, camera.az),
				Direction.getApproximateNearest(camera.bx, 0, camera.bz) };
		long mixed = 7;
		boolean any = false;
		for (int row = end; row <= LAST_ROW; row++) {
			// A line to the viewer climbs half as much for a step along one of the two alone.
			int low = Math.round(row * GroundBuilder.CLIMB / 2), high = low;
			while (GroundBuilder.onScreen(row, low - 1, low - 1)) low--;
			while (GroundBuilder.onScreen(row, high + 1, high + 1)) high++;
			for (int side = first(row); side <= HALF_WIDTH; side += 2) {
				int a = (row + side) / 2, b = (row - side) / 2, x = camera.x(a, b), z = camera.z(a, b);
				if (!land.known(x, z)) continue;
				for (int y = high; y >= low; y--) {
					if (GroundBuilder.inBox(a, b, y)) continue;
					BlockState state = land.state(x, y, z);
					if (state.isAir() || state.getBlock() instanceof EntityBlock) continue;
					Face face = facing(x, y, z, state, faces);
					if (face == Face.COVERED) continue;
					boolean visible = face == Face.VISIBLE;
					if (visible) {
						any = true;
						ground[column(row, side)] = y;
					}
					mixed = mixed * 31 + add(a, b, y, visible ? state : RealGroundBlocks.MOUTH);
					if (visible) mixed += land.lamp(x, y + 1, z);
				}
			}
		}
		return any ? mixed | 1 : 0;
	}

	private enum Face { COVERED, HIDDEN, VISIBLE }

	/** As for nearby ore, look just outside the exposed face. A slab can hide what touches its flat side. */
	private Face facing(int x, int y, int z, BlockState state, Direction[] faces) {
		boolean full = state.isSolidRender() || state.getBlock() instanceof LiquidBlock;
		if (!full && seen(x, y, z)) return Face.VISIBLE;
		Face result = Face.COVERED;
		for (Direction side : faces) {
			if (!full && !GroundCells.walled(state, side)) continue;
			int dx = side.getStepX(), dy = side.getStepY(), dz = side.getStepZ();
			BlockState beside = path.passable(x + dx, y + dy, z + dz);
			if (beside == null || GroundCells.walled(beside, side.getOpposite())
					|| state.getBlock() instanceof LiquidBlock && beside.is(state.getBlock())) continue;
			if (!GroundCells.blocksView(beside) && GroundCells.inView(path, eyes.x, eyes.y, eyes.z,
					x + .5 + .52 * dx, y + .5 + .52 * dy, z + .5 + .52 * dz)) return Face.VISIBLE;
			result = Face.HIDDEN;
		}
		return result;
	}

	/** Under a roof: null when the bot sees nothing past the box. */
	static GroundFar under(ClientLevel level, BlockPos centre, GroundCamera camera, Land land, float away, Vec3 eyes) {
		GroundFar far = new GroundFar(level, centre, camera, land, end(away), eyes, true);
		return far.key == 0 ? null : far;
	}

	/** Null when the box holds all the ground the window shows, as it does nearly everywhere. Land past {@code away} blocks is left out: the sky begins there. */
	static GroundFar of(ClientLevel level, BlockPos centre, GroundCamera camera, Land land, float away) {
		return of(level, centre, camera, land, away, EYES);
	}

	private static GroundFar of(ClientLevel level, BlockPos centre, GroundCamera camera, Land land, float away, Vec3 eyes) {
		int end = end(away);
		for (int row = end; row <= LAST_ROW; row += 3) for (int side = first(row) + 1; side < HALF_WIDTH; side += 6) {
			int even = side + (row + side & 1), a = (row + even) / 2, b = (row - even) / 2, at = land.ground(camera.x(a, b), camera.z(a, b));
			if (at == NONE) continue;
			// Past the box, or in it but a sea that goes deeper than it.
			int low = GroundBuilder.inBox(a, b, at) ? GroundBuilder.BOTTOM - 1 : at;
			boolean deep = low < at && !land.state(camera.x(a, b), low, camera.z(a, b)).getFluidState().isEmpty();
			if ((low == at || deep) && GroundBuilder.onScreen(row, low, low)) {
				GroundFar far = new GroundFar(level, centre, camera, land, end, eyes, false);
				return far.key == 0 ? null : far;
			}
		}
		return null;
	}

	/** Worker: the land past these cells; none in a cave. */
	static GroundFar of(GroundCells cells, GroundCamera camera, GroundLight light, boolean real) {
		BlockPos centre = new BlockPos(cells.x, cells.y, cells.z);
		if (cells.level.dimensionType().hasCeiling()) {
			if (!real) return null;
			return under(cells.level, centre, camera, land(cells.level, centre), Math.min(light.landEnd(), light.hazeEnd), cells.eyes());
		}
		if (cells.indoors) return null;
		return of(cells.level, centre, camera, land(cells.level, centre), light.landEnd(), cells.eyes());
	}

	/** Worker: how high the land lies where it ends under the open sky, seen from the middle of the box; not a number where no such sky is. */
	static float horizon(GroundCells cells, GroundCamera camera, GroundLight light) {
		if (cells.indoors || cells.level.dimensionType().skybox() != DimensionType.Skybox.OVERWORLD) return Float.NaN;
		return heightAt(land(cells.level, new BlockPos(cells.x, cells.y, cells.z)), camera, light.landEnd());
	}

	/** How high the land lies this many blocks away, or at its end where the client has less. */
	static float heightAt(Land land, GroundCamera camera, float away) {
		for (int row = end(away); row <= LAST_ROW; row++) {
			int columns = 0, sum = 0;
			for (int side = first(row); side <= HALF_WIDTH; side += 2) {
				int a = (row + side) / 2, b = (row - side) / 2, at = land.ground(camera.x(a, b), camera.z(a, b));
				if (at == NONE) continue;
				columns++;
				sum += at + 1;
			}
			if (columns > 0) return (float) sum / columns;
		}
		return Float.NaN;
	}

	/** Worker: whether the land far below has changed since this picture. */
	static boolean changed(GroundMesh before) {
		GroundFar now = of(before.cells, before.camera, before.light, before.real != null);
		return (now == null ? 0 : now.key) != before.far;
	}

	/** The land round the bot as the client knows it now. */
	private static Land land(ClientLevel level, BlockPos centre) {
		return new Land() {
			private LevelChunk last;

			private LevelChunk chunk(int x, int z) {
				if (last == null || last.getPos().x() != x >> 4 || last.getPos().z() != z >> 4) last = level.getChunkSource().getChunk(x >> 4, z >> 4, ChunkStatus.FULL, false);
				return last;
			}

			private int height(Heightmap.Types kind, int dx, int dz) {
				int x = centre.getX() + dx, z = centre.getZ() + dz;
				LevelChunk chunk = chunk(x, z);
				int y = chunk == null ? NONE : chunk.getHeight(kind, x & 15, z & 15);
				return chunk == null || y < level.getMinY() ? NONE : y - centre.getY();
			}

			@Override
			public int ground(int dx, int dz) {
				return height(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, dx, dz);
			}

			@Override
			public int top(int dx, int dz) {
				return height(Heightmap.Types.WORLD_SURFACE, dx, dz);
			}

			@Override
			public boolean known(int dx, int dz) {
				return chunk(centre.getX() + dx, centre.getZ() + dz) != null;
			}

			@Override
			public BlockState state(int dx, int dy, int dz) {
				BlockPos pos = centre.offset(dx, dy, dz);
				LevelChunk chunk = chunk(pos.getX(), pos.getZ());
				return chunk == null ? AIR : chunk.getBlockState(pos);
			}

			@Override
			public int light(int dx, int dy, int dz) {
				BlockPos pos = centre.offset(dx, dy, dz);
				return level.getBrightness(LightLayer.SKY, pos) + level.getBrightness(LightLayer.BLOCK, pos);
			}

			@Override
			public int lamp(int dx, int dy, int dz) {
				return level.getBrightness(LightLayer.BLOCK, centre.offset(dx, dy, dz));
			}
		};
	}

	/** The last row this many blocks away. */
	private static int end(float away) {
		return Math.max(FIRST_ROW, -Math.round(away / .70711F));
	}

	/** Rows and sides are both odd or both even. */
	private static int first(int row) {
		return -HALF_WIDTH + (row + HALF_WIDTH & 1);
	}

	private static int column(int row, int side) {
		return (row - FIRST_ROW) * WIDE + side + HALF_WIDTH;
	}

	int ground(int a, int b) {
		int row = a + b, side = a - b;
		return row < FIRST_ROW || row > LAST_ROW || Math.abs(side) > HALF_WIDTH ? NONE : ground[column(row, side)];
	}

	private int groundOr(int a, int b, int other) {
		int at = ground(a, b);
		return at == NONE ? other : at;
	}

	/** A block of the surface or below it: only what makes up a cliff's face, never what somebody could look for; null for plain rock. */
	private BlockState below(BlockState state, int dx, int dy, int dz) {
		if (state.isAir() || state.getBlock() instanceof EntityBlock || GroundBuilder.ore(state) || GroundBuilder.brushed(state)) return null;
		// A line to the middle of a lake's block would end in the liquid before it.
		return state.getLightEmission() == 0 || seen(dx, state.getBlock() instanceof LiquidBlock && land.state(dx, dy + 1, dz).isAir() ? dy + 1 : dy, dz) ? state : null;
	}

	/** Whether nothing stands between the bot's eyes and this place. */
	private boolean seen(int dx, int dy, int dz) {
		return seen.computeIfAbsent(BlockPos.asLong(dx, dy, dz), at -> {
			if (!land.known(dx, dz)) return false;
			// A solid lamp can be the destination of a surface ray, never an intermediate cell.
			GroundCells.Sightline line = !roofed && land.state(dx, dy, dz).isSolidRender()
					? (x, y, z) -> x == dx && y == dy && z == dz ? AIR : path.passable(x, y, z)
					: path;
			return GroundCells.inView(line, eyes.x, eyes.y, eyes.z, dx + .5, dy + .5, dz + .5);
		});
	}

	private int add(int a, int b, int y, BlockState state) {
		if (GroundBuilder.inBox(a, b, y) || !GroundBuilder.onScreen(a + b, y, y)) return 0;
		int x = camera.x(a, b), z = camera.z(a, b);
		blocks.put(BlockPos.asLong(x, y, z), state == null ? GroundBuilder.rock(level, centre.getY() + y) : state);
		return (x * 31 + y) * 31 + z ^ System.identityHashCode(state);
	}

	/** Whether something standing here, in blocks from the centre, stands on or over the land this draws, in the picture. */
	boolean holds(double x, double y, double z) {
		int dx = (int) Math.floor(x), dy = (int) Math.floor(y), dz = (int) Math.floor(z);
		int a = dx * camera.ax + dz * camera.az, b = dx * camera.bx + dz * camera.bz, at = ground(a, b);
		return at != NONE && dy >= at && !GroundBuilder.inBox(a, b, dy) && GroundBuilder.onScreen(a + b, dy, dy + 1);
	}

	/** The blocks of the client's own land, for the bot's line of sight past the copied box. */
	static GroundCells.Sightline sightline(GroundCells cells) {
		return sightline(land(cells.level, new BlockPos(cells.x, cells.y, cells.z)));
	}

	static GroundCells.Sightline sightline(Land land) {
		return (dx, dy, dz) -> {
			if (!land.known(dx, dz)) return null;
			BlockState state = land.state(dx, dy, dz);
			return state.isSolidRender() ? null : state;
		};
	}

	/** What is drawn at a place past the box: the surface, plain rock under it, air over it and where the client has no land. */
	BlockState state(int dx, int dy, int dz) {
		return at(dx * camera.ax + dz * camera.az, dx * camera.bx + dz * camera.bz, dy);
	}

	/** The world's 16 block cubes that hold anything of this land that is drawn, as the game numbers them. */
	LongSet sections() {
		LongSet sections = new LongOpenHashSet();
		for (long at : blocks.keySet()) sections.add(SectionPos.asLong(centre.getX() + BlockPos.getX(at) >> 4, centre.getY() + BlockPos.getY(at) >> 4, centre.getZ() + BlockPos.getZ(at) >> 4));
		return sections;
	}

	BlockState at(int a, int b, int y) {
		BlockState state = blocks.get(BlockPos.asLong(camera.x(a, b), y, camera.z(a, b)));
		if (state != null) return state;
		// The section compiler can draw any cell it reads, including buried lava omitted from the face list.
		if (roofed) return AIR;
		int at = ground(a, b);
		return at != NONE && y <= at ? GroundBuilder.rock(level, centre.getY() + y) : AIR;
	}

	private BlockState at(BlockPos pos) {
		return state(pos.getX() - centre.getX(), pos.getY() - centre.getY(), pos.getZ() - centre.getZ());
	}

	@Override
	public BlockState getBlockState(BlockPos pos) {
		return at(pos);
	}

	@Override
	public int getBrightness(LightLayer layer, BlockPos pos) {
		if (at(pos).isSolidRender()) return 0;
		if (layer == LightLayer.SKY) return roofed ? 0 : level == null ? 15 : level.getBrightness(layer, pos);
		int dx = pos.getX() - centre.getX(), dy = pos.getY() - centre.getY(), dz = pos.getZ() - centre.getZ();
		if (!land.known(dx, dz)) return 0;
		int lamp = land.lamp(dx, dy, dz);
		return lamp > 0 && seen(dx, dy, dz) ? lamp : 0;
	}
}
