package dev.agaminggod.mineagen.client.gui.ground;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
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
	private static final int FIRST_ROW = -24;
	private static final int LAST_ROW = 9;
	private static final int HALF_WIDTH = 22;
	private static final int BOTTOM = -6;
	private static final int TOP = 8;
	private static final int SPAN = 24;
	private static final int WIDE = 2 * SPAN + 1;
	private static final int NO_COLUMN = Integer.MIN_VALUE;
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
	private float day;
	private boolean night;
	private final int[] floors = new int[WIDE * WIDE];
	private final int[] ceilings = new int[WIDE * WIDE];
	private final byte[] kept = new byte[WIDE * WIDE * (TOP - BOTTOM + 3)];
	private final float[] shades = new float[4];
	private boolean warm;

	/** {@code before} is the last picture, null for the first; without a {@code compiler} the picture is the plain one. */
	GroundMesh build(GroundCells cells, float edge, int dayStep, Vec3 eye, float yaw, GroundMesh before, BlockStateModelSet set, boolean mayTurn, SectionCompiler compiler) {
		GroundCamera current = before == null ? null : before.camera;
		if (set != modelSet) {
			modelSet = set;
			models.clear();
		}
		day = cells.level.dimensionType().hasSkyLight() ? 1F - .58F * dayStep / 11F : 0F;
		night = day > 0F && dayStep > 5;
		findWhatIsSeen(cells, before == null ? null : before.cells, eye);
		camera = current == null || mayTurn ? choose(yaw, current) : current;
		mesh = new GroundMesh(cells, camera, edge, dayStep, set);
		cut(camera);
		if (compiler == null) draw();
		else mesh.real = new RealGroundMesh(new RealGroundBlocks(this, cells, camera), camera, compiler);
		return mesh;
	}

	// ---- What the bot could have seen ----

	private static boolean ore(BlockState state) {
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
					&& (state.isSolidRender() || GroundCells.walled(state, side));
		}
		if (ore(state)) return seenOres.contains(key(dx, dy, dz)) ? state : rock(dy);
		if (plain) return state;
		boolean ground = state.isSolidRender() && (state.is(BlockTags.BASE_STONE_OVERWORLD) || state.is(BlockTags.BASE_STONE_NETHER)
				|| state.is(BlockTags.DIRT) || state.is(BlockTags.SAND) && !state.is(Blocks.SUSPICIOUS_SAND) || state.is(BlockTags.TERRACOTTA) || state.is(BlockTags.LOGS)
				|| state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.GRAVEL) || state.is(Blocks.SANDSTONE) || state.is(Blocks.END_STONE)
				|| state.is(Blocks.SOUL_SOIL));
		return ground ? state : rock(dy);
	}

	private BlockState rock(int dy) {
		if (cells.level == null) return Blocks.STONE.defaultBlockState();
		if (cells.level.dimension() == Level.NETHER) return Blocks.NETHERRACK.defaultBlockState();
		if (cells.level.dimension() == Level.END) return Blocks.END_STONE.defaultBlockState();
		return (cells.y + dy < 0 ? Blocks.DEEPSLATE : Blocks.STONE).defaultBlockState();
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
		if (!cells.indoors && row >= 1) {
			// Above ground the land in front stays, except what would hide the bot.
			boolean clear = tree ? side > 7 : side > 3 || y + 1 <= .4 + (row - 1) * .41 || wet && y <= 0;
			return clear && (!open || leaves || wet || keep(a, b, y - 1));
		}
		if (floors[at] == NO_COLUMN) return y < (row >= 0 ? 0 : cells.indoors ? 2 : TOP);
		if (y < floors[at]) return !front || y < 0;
		if (y <= ceilings[at]) return !front || y <= 1 || !tree;
		return !cells.indoors && !front && cells.sky(camera.x(a, b), ceilings[at], camera.z(a, b)) > 3;
	}

	private boolean solid(int a, int b, int y) {
		return !openAt(a, b, y) && keep(a, b, y);
	}

	// ---- Drawing ----

	private void draw() {
		for (int row = FIRST_ROW; row <= LAST_ROW; row++) for (int y = BOTTOM; y <= TOP; y++) for (int a = -SPAN; a <= SPAN; a++) {
			int b = row - a;
			if (b < -SPAN || b > SPAN || !inRegion(a, b) || !keep(a, b, y)) continue;
			double height = Math.max(0, Math.abs(y) - 2);
			double away = Math.sqrt(a * a + b * b + height * height);
			float fade = (float) (1 - Math.clamp(cells.indoors ? (away - 10) / 12 : (away - 13) / 10, 0, 1));
			fade = fade * fade * (3 - 2 * fade);
			if (fade > .02F) cell(a, b, y, fade);
		}
	}

	private record Face(float[] a, float[] b, float[] y, long[] uv, int kind, int tint, float order) {
	}

	private static final int TOP_FACE = 0;
	private static final int A_FACE = 1;
	private static final int B_FACE = 2;
	private static final int LOOSE = 3;

	private void cell(int a, int b, int y, float fade) {
		int dx = camera.x(a, b), dz = camera.z(a, b);
		boolean open = cells.open(dx, y, dz);
		BlockState real = cells.state(dx, y, dz);
		BlockState state = open ? real : shown(real, dx, y, dz);
		BlockPos pos = new BlockPos(cells.x + dx, cells.y + y, cells.z + dz);
		// The game draws the End's portals in a way of their own and marks them invisible.
		if (state.getRenderShape() != RenderShape.INVISIBLE || state.is(Blocks.END_PORTAL) || state.is(Blocks.END_GATEWAY)) {
			Model model = models.computeIfAbsent(state, this::model);
			List<Face> faces = new ArrayList<>(model.quads.length);
			for (BakedQuad quad : model.quads) {
				Face face = face(quad, model.box, state, pos);
				if (face != null) faces.add(face);
			}
			// Parts of a many-part block overlap; a full cube's faces don't.
			if (faces.size() > 3) faces.sort((left, right) -> Float.compare(left.order, right.order));
			float glow = state.getLightEmission() > 7 ? .95F : 0F;
			for (Face face : faces) paint(face, a, b, y, state, open, fade, glow);
		}
		if (open && !real.getFluidState().isEmpty()) fluid(a, b, y, real, pos, fade);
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

	/** The quad in the camera's own directions, or null when it faces away. */
	private Face face(BakedQuad quad, AABB box, BlockState state, BlockPos pos) {
		float[] a = new float[4], b = new float[4], y = new float[4];
		long[] uv = new long[4];
		float order = 0;
		for (int i = 0; i < 4; i++) {
			var place = quad.position(i);
			float px = within(place.x(), box.minX, box.maxX) - .5F, pz = within(place.z(), box.minZ, box.maxZ) - .5F;
			a[i] = camera.a(px, pz) + .5F;
			b[i] = camera.b(px, pz) + .5F;
			y[i] = within(place.y(), box.minY, box.maxY);
			uv[i] = quad.packedUV(i);
			order += (a[i] + b[i]) * .612F + y[i] * .5F;
		}
		if (area(a, b, y) >= -.001F) return null;
		int kind = flat(y) ? TOP_FACE : flat(a) ? A_FACE : flat(b) ? B_FACE : LOOSE;
		int tint = 0xFFFFFF;
		if (quad.materialInfo().isTinted()) {
			BlockTintSource source = Minecraft.getInstance().getBlockColors().getTintSource(state, quad.materialInfo().tintIndex());
			if (source != null) tint = source.colorInWorld(state, cells.level, pos);
		}
		return new Face(a, b, y, uv, kind, tint, order);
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
		float x0 = across(a[0], b[0]), y0 = down(a[0], b[0], y[0]);
		return (across(a[1], b[1]) - x0) * (down(a[2], b[2], y[2]) - y0) - (down(a[1], b[1], y[1]) - y0) * (across(a[2], b[2]) - x0);
	}

	/** Whether the side between these two is hidden or, as in leaves and glass panes, not drawn; a low slab leaves one of a high slab bare. */
	static boolean joined(BlockState state, BlockState beside) {
		return beside == state || beside.is(state.getBlock()) && (state.getBlock() instanceof LeavesBlock || state.getBlock() instanceof IronBarsBlock);
	}

	private void paint(Face face, int a, int b, int y, BlockState state, boolean open, float fade, float glow) {
		int kind = face.kind;
		if (kind == LOOSE) {
			float light = Math.max(glow, light(a, b, y)) * fade;
			emit(face, a, b, y, light, light, light, light, face.tint, 1F, 1F, 1.03F);
			return;
		}
		float[] along = kind == TOP_FACE ? face.y : kind == A_FACE ? face.a : face.b;
		boolean edge = along[0] > .99F;
		int na = a + (edge && kind == A_FACE ? 1 : 0), nb = b + (edge && kind == B_FACE ? 1 : 0), ny = y + (edge && kind == TOP_FACE ? 1 : 0);
		if (edge) {
			if (solid(na, nb, ny)) return;
			BlockState beside = open ? stateAt(na, nb, ny) : null;
			if (beside != null && joined(state, beside) && keep(na, nb, ny)) return;
		}
		if (edge && !openAt(na, nb, ny)) {
			cut(face, a, b, y, na, nb, ny, fade);
			return;
		}
		float base = kind == TOP_FACE ? 1F : kind == A_FACE ? .70F : .86F;
		if (!open && ore(state)) base *= 1.35F;
		float[] first = kind == A_FACE ? face.b : face.a, second = kind == TOP_FACE ? face.b : face.y;
		float middle1 = (first[0] + first[2]) / 2, middle2 = (second[0] + second[2]) / 2;
		warm = false;
		for (int i = 0; i < 4; i++) {
			int s1 = first[i] > middle1 ? 1 : -1, s2 = second[i] > middle2 ? 1 : -1;
			int a1 = na + (kind == A_FACE ? 0 : s1), b1 = nb + (kind == A_FACE ? s1 : 0);
			int b2 = nb + (kind == TOP_FACE ? s2 : 0), y2 = ny + (kind == TOP_FACE ? 0 : s2);
			boolean one = openAt(a1, b1, ny), two = openAt(na, b2, y2);
			float sum = light(na, nb, ny);
			int count = 1;
			if (one) { sum += light(a1, b1, ny); count++; }
			if (two) { sum += light(na, b2, y2); count++; }
			int a3 = a1, b3 = kind == TOP_FACE ? b2 : b1;
			if ((one || two) && openAt(a3, b3, y2)) { sum += light(a3, b3, y2); count++; }
			float corner = count == 4 ? 1F : count == 3 ? .80F : count == 2 ? .64F : .50F;
			shades[i] = Math.max(glow, sum / count * corner * base) * fade;
		}
		light(na, nb, ny);
		boolean cold = night && !cells.indoors;
		emit(face, a, b, y, shades[0], shades[1], shades[2], shades[3], face.tint,
				warm ? 1.06F : cold ? .80F : 1F, warm ? .99F : cold ? .88F : 1F, warm ? .86F : cold ? 1.2F : 1.03F);
	}

	/** Rock the window cuts through: dark, a little lighter next to open space, with a pale rim along the cut. */
	private void cut(Face face, int a, int b, int y, int na, int nb, int ny, float fade) {
		boolean near = false;
		for (int i = -1; i <= 1 && !near; i++) for (int j = -1; j <= 1 && !near; j++) for (int k = -1; k <= 1 && !near; k++) near = openAt(na + i, nb + j, ny + k);
		float shade = (near ? .60F : .36F) * fade;
		emit(face, a, b, y, shade, shade, shade, shade, face.tint, 1F, .97F, 1.08F);
		if (!near || face.kind != TOP_FACE) return;
		if (openAt(a + 1, b, y)) rim(a + 1, b, a + 1, b + 1, y + 1, fade);
		if (openAt(a, b + 1, y)) rim(a, b + 1, a + 1, b + 1, y + 1, fade);
		if (openAt(a - 1, b, y)) rim(a, b, a, b + 1, y + 1, fade);
		if (openAt(a, b - 1, y)) rim(a, b, a + 1, b, y + 1, fade);
	}

	private void rim(float a0, float b0, float a1, float b1, float y, float fade) {
		TextureAtlasSprite plain = modelSet.getParticleMaterial(Blocks.SNOW_BLOCK.defaultBlockState()).sprite();
		float u = (plain.getU0() + plain.getU1()) / 2, v = (plain.getV0() + plain.getV1()) / 2;
		float x0 = across(a0, b0) * mesh.edge, y0 = down(a0, b0, y) * mesh.edge, x1 = across(a1, b1) * mesh.edge, y1 = down(a1, b1, y) * mesh.edge;
		if (x0 > x1) { float swap = x0; x0 = x1; x1 = swap; swap = y0; y0 = y1; y1 = swap; }
		int colour = colour(fade, 0xD2C5DA, 1F, 1F, 1F);
		mesh.vertex(x0, y0 - .75F, u, v, colour);
		mesh.vertex(x0, y0 + .75F, u, v, colour);
		mesh.vertex(x1, y1 + .75F, u, v, colour);
		mesh.vertex(x1, y1 - .75F, u, v, colour);
	}

	private void fluid(int a, int b, int y, BlockState state, BlockPos pos, float fade) {
		FluidState fluid = state.getFluidState();
		FluidModel model = Minecraft.getInstance().getModelManager().getFluidStateModelSet().get(fluid);
		TextureAtlasSprite still = model.stillMaterial().sprite();
		int tint = model.tintSource() == null ? 0xFFFFFF : model.tintSource().colorInWorld(state, cells.level, pos);
		boolean lava = state.getLightEmission() > 7;
		boolean under = sameFluid(a, b, y + 1, fluid);
		float height = under ? 1F : fluid.getOwnHeight();
		if (!(under && keep(a, b, y + 1))) wet(a, b, y, height, TOP_FACE, still, tint, lava, fade);
		if (!sameFluid(a + 1, b, y, fluid) && !solid(a + 1, b, y)) wet(a, b, y, height, A_FACE, still, tint, lava, fade);
		if (!sameFluid(a, b + 1, y, fluid) && !solid(a, b + 1, y)) wet(a, b, y, height, B_FACE, still, tint, lava, fade);
	}

	private boolean sameFluid(int a, int b, int y, FluidState fluid) {
		BlockState state = openAt(a, b, y) ? stateAt(a, b, y) : null;
		return state != null && state.getFluidState().getType().isSame(fluid.getType());
	}

	private void wet(int a, int b, int y, float height, int kind, TextureAtlasSprite sprite, int tint, boolean lava, float fade) {
		float[] as = kind == TOP_FACE ? new float[]{0, 0, 1, 1} : kind == A_FACE ? new float[]{1, 1, 1, 1} : new float[]{0, 0, 1, 1};
		float[] bs = kind == TOP_FACE ? new float[]{0, 1, 1, 0} : kind == A_FACE ? new float[]{1, 1, 0, 0} : new float[]{1, 1, 1, 1};
		float[] ys = kind == TOP_FACE ? new float[]{height, height, height, height} : new float[]{height, 0, 0, height};
		float shade = lava ? kind == TOP_FACE ? 1F : .85F : light(a, b, y) * (kind == TOP_FACE ? 1F : kind == A_FACE ? .70F : .86F);
		int colour = colour(shade * fade, tint, 1F, 1F, 1F);
		if (!lava) colour = colour & 0xFFFFFF | 0xD8000000;
		for (int i = 0; i < 4; i++) {
			float u = i < 2 ? 0F : 1F, v = kind == TOP_FACE ? bs[i] : 1 - ys[i];
			mesh.vertex(across(a + as[i], b + bs[i]) * mesh.edge, down(a + as[i], b + bs[i], y + ys[i]) * mesh.edge, sprite.getU(u), sprite.getV(v), colour);
		}
	}

	/** Brightness of one cell; also notes whether a torch rather than the sky lights it. */
	private float light(int a, int b, int y) {
		int dx = camera.x(a, b), dz = camera.z(a, b);
		int block = cells.block(dx, y, dz);
		float sun = cells.sky(dx, y, dz) / 15F * day, lamp = block / 15F;
		warm = lamp > sun && block > 0;
		float light = Math.max((float) Math.pow(lamp, 1.1), sun);
		if (!cells.indoors) return .52F + .50F * light;
		// A soft lift round the bot, or a dark cave would be a black window.
		light = Math.max(light, 1.25F - (float) Math.sqrt(a * a + b * b + (y - 1) * (y - 1)) / 13F);
		return .80F + .72F * Math.max(0F, light);
	}

	private static int colour(float shade, int tint, float red, float green, float blue) {
		int r = Math.clamp((int) ((tint >> 16 & 255) * shade * red), 0, 255);
		int g = Math.clamp((int) ((tint >> 8 & 255) * shade * green), 0, 255);
		int b = Math.clamp((int) ((tint & 255) * shade * blue), 0, 255);
		return 0xFF000000 | r << 16 | g << 8 | b;
	}

	private void emit(Face face, int a, int b, int y, float s0, float s1, float s2, float s3, int tint, float red, float green, float blue) {
		for (int i = 0; i < 4; i++) {
			float shade = i == 0 ? s0 : i == 1 ? s1 : i == 2 ? s2 : s3;
			mesh.vertex(across(a + face.a[i], b + face.b[i]) * mesh.edge, down(a + face.a[i], b + face.b[i], y + face.y[i]) * mesh.edge,
					UVPair.unpackU(face.uv[i]), UVPair.unpackV(face.uv[i]), colour(shade, tint, red, green, blue));
		}
	}
}
