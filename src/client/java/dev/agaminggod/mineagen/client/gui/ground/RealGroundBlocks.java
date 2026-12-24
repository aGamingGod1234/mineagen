package dev.agaminggod.mineagen.client.gui.ground;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * What the game's own block drawing may read for the window: cells cut away are air, cells the bot has not seen are what
 * {@link GroundBuilder#shown} gives for them, and light comes from open cells alone. There it is the world's own: lava round
 * a bend lights the floor the bot sees as it does in the game, and one sealed in rock lights nothing. Built on a worker.
 */
final class RealGroundBlocks {
	static final int REACH = GroundBuilder.SPAN;
	static final int LOW = GroundBuilder.BOTTOM;
	static final int HIGH = GroundBuilder.TOP;
	private static final int SIDE = 2 * REACH + 1;
	private static final BlockState AIR = Blocks.AIR.defaultBlockState();
	/** A cave mouth the bot has not looked into. */
	static final BlockState MOUTH = BuiltInRegistries.BLOCK.getOptional(Identifier.withDefaultNamespace("black_concrete")).orElse(Blocks.COAL_BLOCK).defaultBlockState();
	/** Sky light on what the cut lays bare outdoors, at least; the game has none there. Under the ground none is needed. */
	private static final int CUT_LIGHT = 6;

	private static final byte GONE = 0;
	private static final byte OPEN = 1;
	private static final byte ROCK = 2;

	final GroundCells cells;
	private final GroundCamera camera;
	/** The land far below a high place, null when these cells hold all there is to see. */
	final GroundFar far;
	private final BlockState[] states = new BlockState[SIDE * SIDE * (HIGH - LOW + 1)];
	/** Where a hollow goes on past the picture, down or away from the viewer: closed there with darkness, one block outside the others. */
	private final LongSet ends = new LongOpenHashSet();
	private final byte[] kinds = new byte[states.length];
	private final byte[] sky = new byte[states.length];
	private final byte[] block = new byte[states.length];
	/** Chests, beds, signs and the like that show: the game draws these apart from the blocks. */
	final List<BlockPos> things = new ArrayList<>();
	/** Where smoke, flames and sparks rise. */
	final List<RealGroundSmoke.Source> smoke;

	RealGroundBlocks(GroundBuilder builder, GroundCells cells, GroundCamera camera, GroundFar far) {
		this.cells = cells;
		this.camera = camera;
		this.far = far;
		Arrays.fill(states, AIR);
		List<RealGroundSmoke.Source> smoking = new ArrayList<>();
		for (int dy = LOW; dy <= HIGH; dy++) for (int a = -REACH; a <= REACH; a++) for (int b = -REACH; b <= REACH; b++) {
			int dx = camera.x(a, b), dz = camera.z(a, b), at = index(dx, dy, dz);
			boolean open = cells.open(dx, dy, dz);
			if (open) kinds[at] = OPEN;
			if (!builder.keep(a, b, dy)) continue;
			BlockState real = cells.state(dx, dy, dz);
			states[at] = open ? real : !cells.indoors && builder.hole(dx, dy, dz) ? MOUTH : builder.shown(real, dx, dy, dz);
			if (!open) kinds[at] = ROCK;
			if (GroundSight.thing(cells, dx, dy, dz)) things.add(new BlockPos(cells.x + dx, cells.y + dy, cells.z + dz));
			if (states[at] == real && !real.isAir()) RealGroundSmoke.sources(smoking, cells, real, dx, dy, dz);
		}
		smoke = RealGroundSmoke.nearest(smoking);
		for (int a = -REACH; a <= REACH; a++) for (int b = -REACH; b <= REACH; b++) {
			end(a, b, LOW, a, b, LOW - 1);
			if (a > -REACH && b > -REACH) continue;
			for (int dy = LOW; dy <= HIGH; dy++) {
				if (a == -REACH) end(a, b, dy, a - 1, b, dy);
				if (b == -REACH) end(a, b, dy, a, b - 1, dy);
			}
		}
		for (int at = 0; at < states.length; at++) {
			if (kinds[at] == OPEN) {
				int dx = at % SIDE - REACH, dy = at / (SIDE * SIDE) + LOW, dz = at / SIDE % SIDE - REACH;
				sky[at] = (byte) cells.sky(dx, dy, dz);
				block[at] = (byte) cells.block(dx, dy, dz);
			} else if (kinds[at] == GONE) {
				sky[at] = (byte) (cells.indoors ? 0 : CUT_LIGHT);
			}
		}
		spread(sky);
		spread(block);
	}

	/** Closes the last cell of a hollow towards the place next to it, unless the land has its open surface there. */
	private void end(int a, int b, int dy, int toA, int toB, int toY) {
		if (far != null && far.roofed || !GroundBuilder.onScreen(toA + toB, toY, toY) || !cells.hollow(camera.x(a, b), dy, camera.z(a, b))) return;
		if (toY == dy && far != null && far.ground(toA, toB) < toY) return;
		ends.add(BlockPos.asLong(camera.x(toA, toB), toY, camera.z(toA, toB)));
	}

	/** Light runs on from the open cells into what was cut away, one less a block; never out of a hidden cell. */
	private void spread(byte[] light) {
		for (int level = 15; level > 1; level--) for (int at = 0; at < light.length; at++) {
			if (light[at] != level) continue;
			int dx = at % SIDE - REACH, dy = at / (SIDE * SIDE) + LOW, dz = at / SIDE % SIDE - REACH;
			for (Direction side : Direction.values()) {
				int to = index(dx + side.getStepX(), dy + side.getStepY(), dz + side.getStepZ());
				if (to >= 0 && kinds[to] != OPEN && light[to] < level - 1 && !(kinds[to] == ROCK && states[to].isSolidRender())) light[to] = (byte) (level - 1);
			}
		}
	}

	private static int index(int dx, int dy, int dz) {
		return dx < -REACH || dx > REACH || dz < -REACH || dz > REACH || dy < LOW || dy > HIGH ? -1 : ((dy - LOW) * SIDE + dz + REACH) * SIDE + dx + REACH;
	}

	/** The world's 16 block cubes with anything to draw. */
	LongSet sections() {
		LongSet sections = far == null ? new LongOpenHashSet() : far.sections();
		for (int sy = cells.y + LOW >> 4; sy <= cells.y + HIGH >> 4; sy++) for (int sz = cells.z - REACH >> 4; sz <= cells.z + REACH >> 4; sz++) {
			for (int sx = cells.x - REACH >> 4; sx <= cells.x + REACH >> 4; sx++) if (!empty(sx, sy, sz)) sections.add(SectionPos.asLong(sx, sy, sz));
		}
		for (long at : ends) sections.add(SectionPos.asLong(cells.x + BlockPos.getX(at) >> 4, cells.y + BlockPos.getY(at) >> 4, cells.z + BlockPos.getZ(at) >> 4));
		return sections;
	}

	private boolean empty(int sectionX, int sectionY, int sectionZ) {
		int x0 = Math.max((sectionX << 4) - cells.x, -REACH), x1 = Math.min((sectionX << 4) + 15 - cells.x, REACH);
		int y0 = Math.max((sectionY << 4) - cells.y, LOW), y1 = Math.min((sectionY << 4) + 15 - cells.y, HIGH);
		int z0 = Math.max((sectionZ << 4) - cells.z, -REACH), z1 = Math.min((sectionZ << 4) + 15 - cells.z, REACH);
		for (int dy = y0; dy <= y1; dy++) for (int dz = z0; dz <= z1; dz++) for (int dx = x0; dx <= x1; dx++) if (!states[index(dx, dy, dz)].isAir()) return false;
		return true;
	}

	private boolean isFar(int dx, int dy, int dz) {
		return far != null && !GroundBuilder.inBox(dx * camera.ax + dz * camera.az, dx * camera.bx + dz * camera.bz, dy);
	}

	BlockState state(int dx, int dy, int dz) {
		int at = index(dx, dy, dz);
		if (at < 0 && !ends.isEmpty() && ends.contains(BlockPos.asLong(dx, dy, dz))) return MOUTH;
		if (isFar(dx, dy, dz)) return far.state(dx, dy, dz);
		return at < 0 ? AIR : states[at];
	}

	int sky(int dx, int dy, int dz) {
		if (isFar(dx, dy, dz)) return far.getBrightness(LightLayer.SKY, new BlockPos(cells.x + dx, cells.y + dy, cells.z + dz));
		int at = index(dx, dy, dz);
		return at < 0 ? 0 : sky[at];
	}

	int block(int dx, int dy, int dz) {
		if (isFar(dx, dy, dz)) return far.getBrightness(LightLayer.BLOCK, new BlockPos(cells.x + dx, cells.y + dy, cells.z + dz));
		int at = index(dx, dy, dz);
		return at < 0 ? 0 : block[at];
	}
}
