package dev.agaminggod.mineagen.client.gui.ground;

import com.mojang.blaze3d.vertex.QuadInstance;
import dev.agaminggod.mineagen.client.compat.McClientCompat;
import dev.agaminggod.mineagen.compat.McCompat;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockModelLighter;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.ARGB;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Turns copied blocks into a cutaway drawing, on a worker thread. One instance per window, used by one job at a time. */
final class GroundBuilder {
	private static final int FIRST_ROW = -36;
	private static final int LAST_ROW = 9;
	private static final int HALF_WIDTH = 22;
	static final int BOTTOM = -10;
	static final int TOP = 8;
	static final int SPAN = 24;
	private static final int WIDE = 2 * SPAN + 1;
	private static final int NO_COLUMN = Integer.MIN_VALUE;
	/** How far above and below the feet the picture reaches, in block edges on the screen, its margin included. */
	private static final float ABOVE = 6.3F;
	private static final float BELOW = 3.6F;
	/** Blocks nearer to the camera for one step along {@code a} or {@code b}. */
	private static final float NEAR = .61237F;
	/** How far a line to the viewer climbs for each step along both {@code a} and {@code b}. */
	static final float CLIMB = 2 * GroundCamera.DOWN / GroundCamera.UP;
	/** A corner must be this much better before the window turns, or it would swing with every glance of the bot. */
	private static final double TURN_MARGIN = 20;

	/** A block's quads and the box they are drawn into: the whole block, or a stand-in's place. */
	private record Model(BakedQuad[] quads, AABB box) {
	}

	private static final AABB WHOLE = new AABB(0, 0, 0, 1, 1, 1);
	private final Map<BlockState, Model> models = new IdentityHashMap<>();
	private BlockStateModelSet modelSet;
	private final LongOpenHashSet seenOres = new LongOpenHashSet();

	private GroundCells cells;
	private GroundCamera camera;
	private GroundMesh mesh;
	private GroundLight light;
	private GroundView view;
	/** The land far below while that is drawn, else null. */
	private GroundFar far;
	private BlockModelLighter lighter;
	private FluidRenderer fluids;
	private boolean cornerShade;
	/** Whether the block being drawn stands for a hollow the bot has not seen. */
	private boolean hole;
	/** Brightness of rock the window cuts through; it follows the sky, or it would shine at night. */
	private float cutLight;
	private final int[] floors = new int[WIDE * WIDE];
	private final int[] ceilings = new int[WIDE * WIDE];
	private final byte[] kept = new byte[WIDE * WIDE * (TOP - BOTTOM + 3)];
	private final RandomSource random = RandomSource.create(42L);
	private final List<BlockStateModelPart> parts = new ArrayList<>();
	private final QuadInstance shade = new QuadInstance();
	private final float[] lit = new float[3];
	private final float[] faceA = new float[4];
	private final float[] faceB = new float[4];
	private final float[] faceY = new float[4];
	private final float[] faceU = new float[4];
	private final float[] faceV = new float[4];
	private final int[] faceColour = new int[4];

	/** {@code before} is the last picture, null for the first; without a {@code compiler} the picture is the plain one. */
	GroundMesh build(GroundCells cells, float edge, GroundLight light, Vec3 eye, float yaw, GroundMesh before, BlockStateModelSet set, boolean mayTurn, SectionCompiler compiler) {
		GroundCamera current = before == null ? null : before.camera;
		if (set != modelSet) {
			modelSet = set;
			models.clear();
		}
		this.light = light;
		findWhatIsSeen(cells, before == null ? null : before.cells, eye);
		camera = current == null || mayTurn ? choose(yaw, current) : current;
		GroundFar below = GroundFar.of(cells, camera, light, compiler != null);
		mesh = new GroundMesh(cells, camera, edge, light, below == null ? 0 : below.key, set);
		cut(camera);
		if (compiler != null) {
			mesh.real = new RealGroundMesh(new RealGroundBlocks(this, cells, camera, below), camera, compiler);
			mesh.horizon = GroundFar.horizon(cells, camera, light);
			return mesh;
		}
		Minecraft minecraft = Minecraft.getInstance();
		lighter = new BlockModelLighter();
		fluids = new FluidRenderer(minecraft.getModelManager().getFluidStateModelSet());
		cornerShade = minecraft.options.ambientOcclusion().get();
		light.read(LightCoordsUtil.FULL_SKY, lit);
		cutLight = cells.indoors ? 1F : Math.max(.3F, Math.max(lit[0], Math.max(lit[1], lit[2])));
		if (below != null) drawFar(below);
		view = GroundView.of(this, cells);
		draw();
		return mesh;
	}

	// ---- What the bot could have seen ----

	static boolean ore(BlockState state) {
		if (state == null || state.isAir()) return false;
		if (state.is(Blocks.ANCIENT_DEBRIS)) return true;
		return BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath().endsWith("_ore");
	}

	private long key(int dx, int dy, int dz) {
		return BlockPos.asLong(cells.x + dx, cells.y + dy, cells.z + dz);
	}

	/** The open space, and every ore with a side in plain view of the bot's eyes now or in an earlier picture. */
	void findWhatIsSeen(GroundCells cells, GroundCells before, Vec3 eye) {
		this.cells = cells;
		double ex = eye.x - cells.x, ey = eye.y - cells.y, ez = eye.z - cells.z;
		cells.findOpenSpace(before, ex, ey, ez);
		for (int dy = BOTTOM; dy <= TOP; dy++) for (int dz = -SPAN; dz <= SPAN; dz++) for (int dx = -SPAN; dx <= SPAN; dx++) {
			if (!ore(cells.state(dx, dy, dz)) || seenOres.contains(key(dx, dy, dz))) continue;
			for (Direction side : Direction.values()) {
				BlockState beside = cells.state(dx + side.getStepX(), dy + side.getStepY(), dz + side.getStepZ());
				if (!GroundCells.blocksView(beside) && !GroundCells.walled(beside, side.getOpposite())
						&& cells.inView(ex, ey, ez, dx + .5 + side.getStepX() * .52, dy + .5 + side.getStepY() * .52, dz + .5 + side.getStepZ() * .52)) {
					seenOres.add(key(dx, dy, dz));
					break;
				}
			}
		}
	}

	/** What to draw for a block no open space touches: common ground stays, anything else is plain rock. */
	BlockState shown(BlockState state, int dx, int dy, int dz) {
		// A block with one flat side, such as a slab in a roof, shows on that side like a full one.
		boolean plain = false;
		for (Direction side : Direction.values()) {
			if (!plain) plain = cells.open(dx + side.getStepX(), dy + side.getStepY(), dz + side.getStepZ())
					&& (state.isSolidRender() || state.is(BlockTags.LEAVES) || GroundCells.walled(state, side));
		}
		if (ore(state)) return seenOres.contains(key(dx, dy, dz)) ? state : rock(dy);
		if (plain) return state;
		if (ground(state)) return state;
		return rock(dy);
	}

	/**
	 * Whether a hollow the bot has not seen opens onto the space it knows. It is drawn as darkness, the same for every
	 * hollow whatever is in it; one that opens onto nothing known is rock like the rest.
	 */
	boolean hole(int dx, int dy, int dz) {
		BlockState state = cells.state(dx, dy, dz);
		if (state == null || cells.open(dx, dy, dz) || state.isSolidRender()) return false;
		for (Direction side : Direction.values()) {
			if (GroundCells.walled(state, side) || state.is(BlockTags.LEAVES)) return false;
		}
		for (Direction side : Direction.values()) if (cells.open(dx + side.getStepX(), dy + side.getStepY(), dz + side.getStepZ())) return true;
		return false;
	}

	private static boolean ground(BlockState state) {
		return state.isSolidRender() && (state.is(BlockTags.BASE_STONE_OVERWORLD) || state.is(BlockTags.BASE_STONE_NETHER)
				|| state.is(BlockTags.DIRT) || state.is(BlockTags.SAND) && !brushed(state) || state.is(BlockTags.TERRACOTTA) || state.is(BlockTags.LOGS)
				|| state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.GRAVEL) || state.is(Blocks.SANDSTONE) || state.is(Blocks.END_STONE)
				|| state.is(Blocks.SOUL_SOIL));
	}

	private BlockState rock(int dy) {
		return rock(cells.level, cells.y + dy);
	}

	/** Sand and gravel with something hidden in it. */
	static boolean brushed(BlockState state) {
		return state.is(Blocks.SUSPICIOUS_SAND) || state.is(Blocks.SUSPICIOUS_GRAVEL);
	}

	static BlockState rock(ClientLevel level, int y) {
		if (level == null) return Blocks.STONE.defaultBlockState();
		if (level.dimension() == Level.NETHER) return Blocks.NETHERRACK.defaultBlockState();
		if (level.dimension() == Level.END) return Blocks.END_STONE.defaultBlockState();
		return (y < 0 ? Blocks.DEEPSLATE : Blocks.STONE).defaultBlockState();
	}

	// ---- Which corner to look from ----

	private GroundCamera choose(float yaw, GroundCamera current) {
		GroundCamera best = null;
		double bestScore = 0, currentScore = Double.NEGATIVE_INFINITY;
		float fx = (float) -Math.sin(Math.toRadians(yaw)), fz = (float) Math.cos(Math.toRadians(yaw));
		for (GroundCamera corner : GroundCamera.values()) {
			cut(corner);
			double open = 0;
			for (int a = -SPAN; a <= SPAN; a++) for (int b = -SPAN; b <= SPAN; b++) {
				if (!inRegion(a, b)) continue;
				int floor = floors[column(a, b)];
				double near = 1 / (1 + Math.sqrt(a * a + b * b) / 5);
				if (floor == NO_COLUMN) {
					if (a + b > -9 && a + b < 0) open += .6 * near;
				} else if (Math.abs(floor) <= 2) open += near * (a + b <= 1 ? 1 : .3);
			}
			double score = open * (cells.indoors ? 1 : .3) + 12 * (corner.a(fx, fz) + corner.b(fx, fz)) + 12 * Math.min(3, oresFacing());
			if (!cells.indoors && (blocked(1, 0) || blocked(0, 1) || blocked(1, 1))) score -= 60;
			if (corner == current) currentScore = score;
			if (best == null || score > bestScore) {
				best = corner;
				bestScore = score;
			}
		}
		return current != null && bestScore < currentScore + TURN_MARGIN ? current : best;
	}

	private boolean blocked(int a, int b) {
		return !openAt(a, b, 0) || !openAt(a, b, 1);
	}

	private int oresFacing() {
		int count = 0;
		for (long ore : seenOres) {
			int dx = BlockPos.getX(ore) - cells.x, dy = BlockPos.getY(ore) - cells.y, dz = BlockPos.getZ(ore) - cells.z;
			if (dx * dx + dz * dz > 100 || dy < -5 || dy > 6) continue;
			if (cells.open(dx + camera.ax, dy, dz + camera.az) || cells.open(dx + camera.bx, dy, dz + camera.bz) || cells.open(dx, dy + 1, dz)) count++;
		}
		return count;
	}

	// ---- What stays and what is cut away ----

	/** Decides what stays, seen from this corner; {@link #findWhatIsSeen} comes first. */
	void cut(GroundCamera corner) {
		camera = corner;
		columns();
	}

	private static boolean inRegion(int a, int b) {
		return a - b >= -HALF_WIDTH && a - b <= HALF_WIDTH && a + b >= FIRST_ROW && a + b <= LAST_ROW;
	}

	private static int column(int a, int b) {
		return (a + SPAN) * WIDE + b + SPAN;
	}

	private boolean openAt(int a, int b, int y) {
		return cells.open(camera.x(a, b), y, camera.z(a, b));
	}

	private BlockState stateAt(int a, int b, int y) {
		return cells.state(camera.x(a, b), y, camera.z(a, b));
	}

	/** Floor and ceiling of the open space in each column that lies nearest to the bot's feet. */
	private void columns() {
		Arrays.fill(kept, (byte) 0);
		for (int a = -SPAN; a <= SPAN; a++) for (int b = -SPAN; b <= SPAN; b++) {
			int at = column(a, b);
			floors[at] = NO_COLUMN;
			if (!inRegion(a, b)) continue;
			int best = Integer.MAX_VALUE;
			for (int y = BOTTOM; y <= TOP; y++) {
				if (!openAt(a, b, y)) continue;
				int end = y;
				while (openAt(a, b, end + 1)) end++;
				int distance = y <= 0 && end >= 0 ? 0 : Math.min(Math.abs(y), Math.abs(end));
				if (distance < best) {
					best = distance;
					floors[at] = y;
					ceilings[at] = end;
				}
				y = end;
			}
		}
	}

	boolean keep(int a, int b, int y) {
		if (a < -SPAN || a > SPAN || b < -SPAN || b > SPAN || y < BOTTOM - 1 || y > TOP + 1 || !inRegion(a, b)) return false;
		int at = column(a, b) * (TOP - BOTTOM + 3) + y - BOTTOM + 1;
		if (kept[at] == 0) kept[at] = (byte) (decide(a, b, y) ? 1 : 2);
		return kept[at] == 1;
	}

	private boolean decide(int a, int b, int y) {
		BlockState state = stateAt(a, b, y);
		boolean open = openAt(a, b, y);
		if (state == null || open && state.isAir()) return false;
		int row = a + b, side = Math.abs(a - b), at = column(a, b);
		boolean front = row > 1 || row == 1 && a != 0 && b != 0;
		boolean wet = open && !state.getFluidState().isEmpty();
		boolean leaves = state.is(BlockTags.LEAVES), tree = leaves || state.is(BlockTags.LOGS);
		if (a == 0 && b == 0 && y >= 0 && !open) return false;
		// Nothing stands before the bot but water, and lava at its feet, which whoever watches must see. What grew on a block that goes, goes too.
		boolean stays = wet && !leaves && (y <= 0 || state.getFluidState().is(FluidTags.WATER));
		if (!stays && (hidesBot(a, b, y) || open && !leaves && hidesBot(a, b, y - 1))) return false;
		if (!cells.indoors && row >= 1) {
			// Above ground the land in front stays, except what would hide the bot.
			boolean clear = tree ? side > 7 : side > 3 || y + 1 <= .4 + (row - 1) * .41 || wet && y <= 0;
			return clear && (!open || leaves || wet || keep(a, b, y - 1));
		}
		if (floors[at] == NO_COLUMN) return y < (row >= 0 ? 0 : cells.indoors ? 2 : TOP);
		if (y < floors[at]) return !front || y < 0;
		if (y <= ceilings[at]) return !front || y <= 1 || !tree;
		// Above ground a hill keeps its top, or the window would open every hollow in it.
		return !cells.indoors && !front;
	}

	/**
	 * Whether this block lies between the viewer and the two blocks the bot's body fills, wherever in its own block it stands:
	 * the line to the viewer climbs {@link #CLIMB} for each step along both {@code a} and {@code b}. What is in the bot's own
	 * two blocks does not count.
	 */
	static boolean hidesBot(int a, int b, int y) {
		if (a == 0 && b == 0 && y < 2) return false;
		float from = Math.max(0, Math.max(Math.max(a, b) - 1, (y - 2) / CLIMB)), to = Math.min(Math.min(a, b) + 1, (y + 1) / CLIMB);
		return from < to;
	}

	/** Whether the window has cut away what is here, so that it shades nothing either. */
	boolean cutAway(int dx, int dy, int dz) {
		if (camera == null) return false;
		int a = dx * camera.ax + dz * camera.az, b = dx * camera.bx + dz * camera.bz;
		return dy >= BOTTOM && dy <= TOP && Math.abs(a) <= SPAN && Math.abs(b) <= SPAN && inRegion(a, b) && !keep(a, b, dy);
	}

	private boolean solid(int a, int b, int y) {
		return !openAt(a, b, y) && keep(a, b, y);
	}

	// ---- Drawing ----

	/** From the far corner to the near one, so that water and glass blend over what lies behind them. */
	private void draw() {
		for (int row = FIRST_ROW; row <= LAST_ROW; row++) for (int y = BOTTOM; y <= TOP; y++) {
			if (!onScreen(row, y, y)) continue;
			for (int a = -SPAN; a <= SPAN; a++) {
				int b = row - a;
				if (b >= -SPAN && b <= SPAN && inRegion(a, b) && keep(a, b, y) && fade(a + .5F, b + .5F, y + .5F) > 0) cell(a, b, y);
			}
		}
	}

	private void drawFar(GroundFar below) {
		far = below;
		hole = false;
		view = below;
		for (var block : below.blocks.long2ObjectEntrySet()) {
			int dx = BlockPos.getX(block.getLongKey()), y = BlockPos.getY(block.getLongKey()), dz = BlockPos.getZ(block.getLongKey());
			int a = dx * camera.ax + dz * camera.az, b = dx * camera.bx + dz * camera.bz;
			BlockState state = block.getValue();
			BlockPos pos = new BlockPos(cells.x + dx, cells.y + y, cells.z + dz);
			if (state.getRenderShape() != RenderShape.INVISIBLE) block(a, b, y, state, true, pos);
			if (!state.getFluidState().isEmpty()) fluid(a, b, y, state, pos);
		}
		far = null;
	}

	/** Whether any block of this row between these heights shows in the window. */
	static boolean onScreen(int row, int low, int high) {
		return down(row, 2, low) >= -ABOVE && down(row, 0, high + 1) <= BELOW;
	}

	/** Whether the copied box holds this height of this column, so that the land far below leaves it alone. */
	static boolean inBox(int a, int b, int y) {
		return a + b >= FIRST_ROW && y >= BOTTOM && Math.abs(a) <= SPAN && Math.abs(b) <= SPAN;
	}

	private static final int HOLE = 0xFF080809;
	private static final int TOP_FACE = 0;
	private static final int A_FACE = 1;
	private static final int B_FACE = 2;
	private static final int LOOSE = 3;

	private void cell(int a, int b, int y) {
		int dx = camera.x(a, b), dz = camera.z(a, b);
		boolean open = cells.open(dx, y, dz);
		// Rock with rock on all three sides that face the window.
		if (!open && solid(a + 1, b, y) && solid(a, b + 1, y) && solid(a, b, y + 1)) return;
		BlockState real = cells.state(dx, y, dz);
		BlockState state = open ? real : shown(real, dx, y, dz);
		hole = !open && !cells.indoors && hole(dx, y, dz);
		BlockPos pos = new BlockPos(cells.x + dx, cells.y + y, cells.z + dz);
		// The game draws the End's portals in a way of their own and marks them invisible.
		if (state.getRenderShape() != RenderShape.INVISIBLE || state.is(Blocks.END_PORTAL) || state.is(Blocks.END_GATEWAY)) block(a, b, y, state, open, pos);
		if (open && !real.getFluidState().isEmpty()) fluid(a, b, y, real, pos);
	}

	private void block(int a, int b, int y, BlockState state, boolean open, BlockPos pos) {
		Model moving = state.getBlock() instanceof EntityBlock ? models.computeIfAbsent(state, this::model) : null;
		if (moving != null && moving.box != WHOLE) {
			for (BakedQuad quad : moving.quads) paint(quad, moving.box, Vec3.ZERO, false, a, b, y, state, open, pos);
			return;
		}
		parts.clear();
		random.setSeed(state.getSeed(pos));
		modelSet.get(state).collectParts(random, parts);
		if (parts.isEmpty()) return;
		Vec3 offset = state.getOffset(pos);
		boolean corners = cornerShade && state.getLightEmission() == 0 && parts.getFirst().useAmbientOcclusion();
		for (BlockStateModelPart part : parts) {
			for (Direction side : Direction.values()) for (BakedQuad quad : part.getQuads(side)) paint(quad, WHOLE, offset, corners, a, b, y, state, open, pos);
			for (BakedQuad quad : part.getQuads(null)) paint(quad, WHOLE, offset, corners, a, b, y, state, open, pos);
		}
	}

	private Model model(BlockState state) {
		BakedQuad[] own = quads(state);
		if (own.length > 0 || !(state.getBlock() instanceof EntityBlock)) return new Model(own, WHOLE);
		// The game draws chests and their like as moving things, not as block models: a plain box of the same stuff stands in.
		var shape = state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
		String stuff = standIn(BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath());
		Block block = BuiltInRegistries.BLOCK.getOptional(Identifier.withDefaultNamespace(stuff)).orElse(Blocks.OAK_PLANKS);
		return shape.isEmpty() ? new Model(own, WHOLE) : new Model(quads(block.defaultBlockState()), shape.bounds());
	}

	/** The full block a chest, bed, sign, banner or head is most like. */
	static String standIn(String block) {
		if (block.equals("ender_chest")) return "obsidian";
		if (block.endsWith("copper_chest")) return "cut_copper";
		if (block.endsWith("chest")) return "spruce_planks";
		if (block.equals("shulker_box")) return "purpur_block";
		if (block.endsWith("_shulker_box")) return block.replace("_shulker_box", "_concrete");
		if (block.endsWith("_bed")) return block.replace("_bed", "_wool");
		if (block.endsWith("_banner")) return block.replace("_wall", "").replace("_banner", "_wool");
		if (block.endsWith("_sign")) return block.replace("_wall", "").replace("_hanging", "").replace("_sign", "_planks");
		if (block.startsWith("end_portal") || block.equals("end_gateway")) return "black_concrete";
		if (block.equals("decorated_pot")) return "terracotta";
		if (block.endsWith("copper_golem_statue")) return "cut_copper";
		if (block.equals("conduit")) return "prismarine";
		return block.endsWith("_skull") || block.endsWith("_head") ? "bone_block" : "oak_planks";
	}

	private BakedQuad[] quads(BlockState state) {
		List<BlockStateModelPart> parts = new ArrayList<>();
		modelSet.get(state).collectParts(RandomSource.create(42L), parts);
		List<BakedQuad> quads = new ArrayList<>();
		for (BlockStateModelPart part : parts) {
			quads.addAll(part.getQuads(null));
			for (Direction side : Direction.values()) quads.addAll(part.getQuads(side));
		}
		return quads.toArray(BakedQuad[]::new);
	}

	private static float within(float value, double low, double high) {
		return (float) (low + value * (high - low));
	}

	private static boolean flat(float[] values) {
		return Math.abs(values[0] - values[1]) < .001F && Math.abs(values[0] - values[2]) < .001F && Math.abs(values[0] - values[3]) < .001F;
	}

	private static float across(float a, float b) {
		return (a - b) * GroundCamera.ACROSS;
	}

	private static float down(float a, float b, float y) {
		return (a + b - 1) * GroundCamera.DOWN - y * GroundCamera.UP;
	}

	/** Negative when the corners run the way the game draws a front side. */
	private static float area(float[] a, float[] b, float[] y) {
		float x0 = across(a[0], b[0]), y0 = down(a[0], b[0], y[0]), x2 = across(a[2], b[2]), y2 = down(a[2], b[2], y[2]);
		float x1 = across(a[1], b[1]), y1 = down(a[1], b[1], y[1]), x3 = across(a[3], b[3]), y3 = down(a[3], b[3], y[3]);
		return (x2 - x0) * (y3 - y1) - (y2 - y0) * (x3 - x1);
	}

	/** Whether the side between these two is not drawn, as between two panes; a low slab leaves one of a high slab bare, and leaves show through each other. */
	static boolean joined(BlockState state, BlockState beside) {
		return !(state.getBlock() instanceof LeavesBlock) && (beside == state || beside.is(state.getBlock()) && state.getBlock() instanceof IronBarsBlock);
	}

	/** One face of a block, if it looks at the window and nothing hides it, in the light the game would give it. */
	private void paint(BakedQuad quad, AABB box, Vec3 offset, boolean corners, int a, int b, int y, BlockState state, boolean open, BlockPos pos) {
		for (int i = 0; i < 4; i++) {
			var place = quad.position(i);
			float px = within(place.x(), box.minX, box.maxX) - .5F + (float) offset.x, pz = within(place.z(), box.minZ, box.maxZ) - .5F + (float) offset.z;
			faceA[i] = camera.a(px, pz) + .5F;
			faceB[i] = camera.b(px, pz) + .5F;
			faceY[i] = within(place.y(), box.minY, box.maxY) + (float) offset.y;
			faceU[i] = UVPair.unpackU(quad.packedUV(i));
			faceV[i] = UVPair.unpackV(quad.packedUV(i));
		}
		if (area(faceA, faceB, faceY) >= -.001F) return;
		int kind = flat(faceY) ? TOP_FACE : flat(faceA) ? A_FACE : flat(faceB) ? B_FACE : LOOSE;
		int tint = -1;
		if (quad.materialInfo().isTinted()) {
			BlockTintSource source = Minecraft.getInstance().getBlockColors().getTintSource(state, quad.materialInfo().tintIndex());
			if (source != null) tint = source.colorInWorld(state, view, pos);
		}
		if (kind != LOOSE && (kind == TOP_FACE ? faceY : kind == A_FACE ? faceA : faceB)[0] > .99F) {
			int na = a + (kind == A_FACE ? 1 : 0), nb = b + (kind == B_FACE ? 1 : 0), ny = y + (kind == TOP_FACE ? 1 : 0);
			if (far != null) {
				BlockState beside = far.at(na, nb, ny);
				if (beside.isSolidRender() || joined(state, beside)) return;
			} else if (solid(na, nb, ny)) return;
			BlockState beside = far == null && open ? stateAt(na, nb, ny) : null;
			if (beside != null && joined(state, beside) && keep(na, nb, ny)) return;
			if (far == null && !openAt(na, nb, ny)) {
				cut(kind, a, b, y, na, nb, ny, tint);
				return;
			}
		}
		if (hole) {
			Arrays.fill(faceColour, HOLE);
			emit(mesh.solid, a, b, y);
			return;
		}
		if (corners) lighter.prepareQuadAmbientOcclusion(view, state, pos, quad, shade);
		else lighter.prepareQuadFlat(view, state, pos, -1, quad, shade);
		for (int i = 0; i < 4; i++) faceColour[i] = lit(McClientCompat.shade(shade, i), tint, shade.getLightCoordsWithEmission(i, quad.materialInfo().lightEmission()), a, b, y);
		emit(quad.materialInfo().layer() == ChunkSectionLayer.TRANSLUCENT ? mesh.clear : mesh.solid, a, b, y);
	}

	/** What {@code shade} and {@code tint} look like in this light. */
	private int lit(int shade, int tint, int packed, int a, int b, int y) {
		light.read(packed, lit);
		float least = cells.lift(Math.sqrt(a * a + b * b + (y - 1) * (y - 1)));
		return GroundLight.pack(ARGB.red(shade) * ARGB.red(tint) / 65025F * Math.max(least, lit[0]),
				ARGB.green(shade) * ARGB.green(tint) / 65025F * Math.max(least, lit[1]), ARGB.blue(shade) * ARGB.blue(tint) / 65025F * Math.max(least, lit[2]));
	}

	/** Rock the window cuts through: dark and a little lighter next to open space. */
	private void cut(int kind, int a, int b, int y, int na, int nb, int ny, int tint) {
		boolean near = false;
		for (int i = -1; i <= 1 && !near; i++) for (int j = -1; j <= 1 && !near; j++) for (int k = -1; k <= 1 && !near; k++) near = openAt(na + i, nb + j, ny + k);
		float dark = (near ? .34F : .15F) * cutLight / 255F;
		Arrays.fill(faceColour, GroundLight.pack(ARGB.red(tint) * dark, ARGB.green(tint) * dark * .97F, ARGB.blue(tint) * dark * 1.08F));
		emit(mesh.solid, a, b, y);
	}

	/** Water and lava as the game shapes them, and a plain side where the window cuts through them. */
	private void fluid(int a, int b, int y, BlockState state, BlockPos pos) {
		FluidState fluid = state.getFluidState();
		GroundMesh.Part[] into = new GroundMesh.Part[1];
		GroundWater faces = new GroundWater((x, height, z, u, v, colour, packed) -> {
			for (int i = 0; i < 4; i++) {
				float px = x[i] - (pos.getX() & 15) - .5F, pz = z[i] - (pos.getZ() & 15) - .5F;
				faceA[i] = camera.a(px, pz) + .5F;
				faceB[i] = camera.b(px, pz) + .5F;
				faceY[i] = height[i] - (pos.getY() & 15);
				faceU[i] = u[i];
				faceV[i] = v[i];
				faceColour[i] = lit(colour[i], -1, packed[i], a, b, y);
			}
			if (area(faceA, faceB, faceY) < -.001F) emit(into[0], a, b, y);
		});
		McClientCompat.fluidFaces(fluids, view, pos, layer -> {
			into[0] = layer == ChunkSectionLayer.TRANSLUCENT ? mesh.clear : mesh.solid;
			return faces;
		}, state, fluid);
		faces.finish();
		if (far != null) return;
		FluidModel model = Minecraft.getInstance().getModelManager().getFluidStateModelSet().get(fluid);
		boolean under = sameFluid(a, b, y + 1, fluid);
		if (under && !keep(a, b, y + 1)) wet(a, b, y, 1F, TOP_FACE, model, state, pos);
		float height = under ? 1F : fluid.getOwnHeight();
		if (cutBeside(a + 1, b, y, fluid)) wet(a, b, y, height, A_FACE, model, state, pos);
		if (cutBeside(a, b + 1, y, fluid)) wet(a, b, y, height, B_FACE, model, state, pos);
	}

	/** Whether the window has cut away what lies there and so bared the side of the fluid beside it. */
	private boolean cutBeside(int a, int b, int y, FluidState fluid) {
		return !keep(a, b, y) && (!openAt(a, b, y) || sameFluid(a, b, y, fluid));
	}

	private boolean sameFluid(int a, int b, int y, FluidState fluid) {
		BlockState state = openAt(a, b, y) ? stateAt(a, b, y) : null;
		return state != null && McCompat.sameFluid(state.getFluidState().getType(), fluid.getType());
	}

	private void wet(int a, int b, int y, float height, int kind, FluidModel model, BlockState state, BlockPos pos) {
		TextureAtlasSprite sprite = model.stillMaterial().sprite();
		int tint = model.tintSource() == null ? -1 : model.tintSource().colorInWorld(state, view, pos);
		int white = ARGB.gray(kind == TOP_FACE ? 1F : kind == A_FACE ? .6F : .8F);
		int colour = lit(white, tint, lighter.getLightCoords(state, view, pos), a, b, y);
		for (int i = 0; i < 4; i++) {
			boolean second = i > 1, low = i == 1 || i == 2;
			faceA[i] = kind == A_FACE || second ? 1F : 0F;
			faceB[i] = kind == B_FACE || (kind == A_FACE ? !second : low) ? 1F : 0F;
			faceY[i] = kind == TOP_FACE || !low ? height : 0F;
			faceU[i] = sprite.getU(second ? 1F : 0F);
			faceV[i] = sprite.getV(kind == TOP_FACE ? faceB[i] : 1F - faceY[i]);
			faceColour[i] = colour;
		}
		emit(model.layer() == ChunkSectionLayer.TRANSLUCENT ? mesh.clear : mesh.solid, a, b, y);
	}

	/** Blocks towards the camera, in screen pixels. */
	private float near(float a, float b, float y) {
		return ((a + b) * NEAR + y * .5F) * mesh.edge;
	}

	/** How much of a place is left: outdoors it goes over into the sky's haze where the game's would, in a cave into the dark. */
	private float fade(float a, float b, float y) {
		float height = Math.max(0F, Math.abs(y) - 2F), away = (float) Math.sqrt((a - .5F) * (a - .5F) + (b - .5F) * (b - .5F) + height * height);
		if (!cells.indoors) return 1F - light.haze(away);
		float lost = Math.clamp((away - 14F) / 9F, 0F, 1F);
		lost = lost * lost * (3F - 2F * lost);
		return 1F - (mesh.dark() ? lost : Math.max(lost, light.haze(away)));
	}

	/** A colour of which only this part is left, multiplied by its own alpha. */
	private static int faded(int colour, float left) {
		int part = Math.round(left * 255F);
		return part << 24 | ARGB.red(colour) * part / 255 << 16 | ARGB.green(colour) * part / 255 << 8 | ARGB.blue(colour) * part / 255;
	}

	private void emit(GroundMesh.Part part, int a, int b, int y) {
		for (int i = 0; i < 4; i++) {
			float pa = a + faceA[i], pb = b + faceB[i], py = y + faceY[i], left = fade(pa, pb, py);
			int colour = part == mesh.solid ? faded(faceColour[i], left) : faceColour[i] & 0xFFFFFF | Math.round(left * 255F) << 24;
			part.corner(across(pa, pb) * mesh.edge, down(pa, pb, py) * mesh.edge, near(pa, pb, py), faceU[i], faceV[i], colour);
		}
	}
}
