package dev.agaminggod.mineagen.server.perception;

import dev.agaminggod.mineagen.compat.McCompat;
import dev.agaminggod.mineagen.world.LevelReads;
import dev.agaminggod.mineagen.world.ReadyChunks;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import java.util.Objects;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;

public final class ObservationVisibility {
	private static final double TOUCH_AWARENESS_DISTANCE_SQUARED = 4.0D;
	private static final double MINIMUM_VIEW_DOT = 0.25D;
	private static final double MINIMUM_VIEW_DOT_SQUARED = MINIMUM_VIEW_DOT * MINIMUM_VIEW_DOT;
	private static final double[] CELL_SAMPLE_HEIGHTS = {0.98D, 0.15D};

	private ObservationVisibility() {
	}

	public static boolean canSeeEntity(ServerPlayer observer, Entity entity) {
		Objects.requireNonNull(observer, "observer must not be null");
		Objects.requireNonNull(entity, "entity must not be null");
		return frame(observer.level(), observer).canSeeEntity(entity);
	}

	public static boolean canSeeBlock(ServerLevel level, ServerPlayer observer, BlockPos position) {
		Objects.requireNonNull(level, "level must not be null");
		Objects.requireNonNull(observer, "observer must not be null");
		Objects.requireNonNull(position, "position must not be null");
		return frame(level, observer).canSeeBlock(position);
	}

	public static Frame frame(ServerLevel level, ServerPlayer observer) {
		return new Frame(level, observer);
	}

	static boolean isWithinViewCone(Vec3 eye, Vec3 view, Vec3 target) {
		Objects.requireNonNull(eye, "eye must not be null");
		Objects.requireNonNull(view, "view must not be null");
		Objects.requireNonNull(target, "target must not be null");
		double dx = target.x - eye.x, dy = target.y - eye.y, dz = target.z - eye.z;
		double dSq = dx * dx + dy * dy + dz * dz;
		if (dSq <= TOUCH_AWARENESS_DISTANCE_SQUARED) return true;
		double vSq = view.x * view.x + view.y * view.y + view.z * view.z;
		if (vSq == 0.0D) return false;
		double dot = dx * view.x + dy * view.y + dz * view.z;
		return dot > 0.0D && dot * dot >= MINIMUM_VIEW_DOT_SQUARED * dSq * vSq;
	}

	private static boolean isWithinNormalizedViewCone(Vec3 eye, Vec3 normalizedView, double tx, double ty, double tz) {
		double dx = tx - eye.x, dy = ty - eye.y, dz = tz - eye.z;
		double dSq = dx * dx + dy * dy + dz * dz;
		if (dSq <= TOUCH_AWARENESS_DISTANCE_SQUARED) return true;
		double dot = dx * normalizedView.x + dy * normalizedView.y + dz * normalizedView.z;
		return dot > 0.0D && dot * dot >= MINIMUM_VIEW_DOT_SQUARED * dSq;
	}

	private static boolean isWithinNormalizedViewCone(Vec3 eye, Vec3 normalizedView, Vec3 target) {
		return isWithinNormalizedViewCone(eye, normalizedView, target.x, target.y, target.z);
	}

	static boolean isInFrontOfEye(Vec3 eye, Vec3 normalizedView, double tx, double ty, double tz) {
		double dx = tx - eye.x, dy = ty - eye.y, dz = tz - eye.z;
		double dSq = dx * dx + dy * dy + dz * dz;
		if (dSq == 0.0D) return false;
		double dot = dx * normalizedView.x + dy * normalizedView.y + dz * normalizedView.z;
		return dot > 0.0D && dot * dot >= MINIMUM_VIEW_DOT_SQUARED * dSq;
	}

	static boolean isInFrontOfEye(Vec3 eye, Vec3 normalizedView, Vec3 target) {
		return isInFrontOfEye(eye, normalizedView, target.x, target.y, target.z);
	}

	public static final class Frame {
		private final ServerLevel level;
		private final ServerPlayer observer;
		private final LevelReads reads;
		private final Vec3 eye;
		private final Vec3 normalizedView;
		private CollisionContext context;
		private Long2ByteOpenHashMap visibleBlocks;
		private Long2ByteOpenHashMap seenCells;

		private Frame(ServerLevel level, ServerPlayer observer) {
			this.level = Objects.requireNonNull(level, "level must not be null");
			this.observer = Objects.requireNonNull(observer, "observer must not be null");
			this.reads = new LevelReads(level);
			this.eye = observer.getEyePosition();
			Vec3 view = observer.getViewVector(1.0F);
			double lenSq = view.lengthSqr();
			this.normalizedView = lenSq == 0.0D ? Vec3.ZERO : (Math.abs(lenSq - 1.0D) < 1.0E-9D ? view : view.normalize());
		}

		private CollisionContext context() {
			CollisionContext c = context;
			if (c == null) context = c = CollisionContext.of(observer);
			return c;
		}

		public boolean isEntityWithinView(Entity entity) {
			Objects.requireNonNull(entity, "entity must not be null");
			if (entity instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon dragon && anyPart(dragon, this::isEntityWithinView)) return true;
			return !entity.isInvisibleTo(observer)
					&& isWithinNormalizedViewCone(eye, normalizedView, entity.getBoundingBox().getCenter());
		}

		/** The dragon's visible body is its parts: its root box centre sits inside them, and inside the fountain when perched. */
		private static boolean anyPart(net.minecraft.world.entity.boss.enderdragon.EnderDragon dragon, java.util.function.Predicate<Entity> test) {
			var parts = dragon.getSubEntities();
			if (parts != null) for (var part : parts) if (part != null && test.test(part)) return true;
			return false;
		}

		public boolean hasLineOfSight(Entity entity) {
			Objects.requireNonNull(entity, "entity must not be null");
			if (entity instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon dragon && anyPart(dragon, this::hasLineOfSight)) return true;
			CollisionContext context = context();
			Blockers blockers = new Blockers();
			reads.start();
			return EntityHitboxSight.point(eye, entity.getBoundingBox(), point -> {
				Vec3 hit = EntityHitboxSight.intersection(eye, point, entity.getBoundingBox());
				return hit != null && hasLoadedSightPath(level, eye, hit.x, hit.y, hit.z)
						&& clearOfBlocksAndLava(reads, context, eye, hit, blockers);
			}) != null;
		}

		public boolean canSeeEntity(Entity entity) {
			return isEntityWithinView(entity) && hasLineOfSight(entity);
		}

		/** Visual details have no nearby touch-awareness exception, including behind the viewer. */
		public boolean canSeeAppearance(Entity entity) {
			return !entity.isInvisibleTo(observer)
					&& observer.distanceToSqr(entity) <= 128.0D * 128.0D
					&& (isInFrontOfEye(eye, normalizedView, entity.getBoundingBox().getCenter())
							|| entity instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon dragon
									&& anyPart(dragon, part -> isInFrontOfEye(eye, normalizedView, part.getBoundingBox().getCenter())))
					&& hasLineOfSight(entity);
		}

		public boolean canSeeBlock(BlockPos position) {
			Objects.requireNonNull(position, "position must not be null");
			return isBlockWithinView(position) && hasLineOfSight(position);
		}

		public boolean isBlockWithinView(BlockPos position) {
			Objects.requireNonNull(position, "position must not be null");
			return isWithinNormalizedViewCone(eye, normalizedView, position.getX() + 0.5D, position.getY() + 0.5D, position.getZ() + 0.5D);
		}

		public boolean hasLineOfSight(BlockPos position) {
			Objects.requireNonNull(position, "position must not be null");
			long key = position.asLong();
			if (visibleBlocks != null) {
				byte cached = visibleBlocks.get(key);
				if (cached != 0) return cached == 2;
			} else {
				visibleBlocks = new Long2ByteOpenHashMap(64);
			}
			boolean visible = traceBlock(position);
			visibleBlocks.put(key, visible ? (byte) 2 : (byte) 1);
			return visible;
		}

		private boolean traceBlock(BlockPos position) {
			if (!hasLoadedSightPath(level, eye, position.getX() + 0.5D, position.getY() + 0.5D, position.getZ() + 0.5D)) return false;
			return ObservationVisibility.traceBlock(reads.start(), context(), eye, position);
		}

		/** {@link ObservationVisibility#seesCell} from this eye; open air counts, lava hides what is behind it. */
		public boolean seesCell(BlockPos position) {
			Objects.requireNonNull(position, "position must not be null");
			long key = position.asLong();
			if (seenCells != null) {
				byte cached = seenCells.get(key);
				if (cached != 0) return cached == 2;
			} else {
				seenCells = new Long2ByteOpenHashMap(64);
			}
			boolean visible = traceCell(position);
			seenCells.put(key, visible ? (byte) 2 : (byte) 1);
			return visible;
		}

		/** {@link #seesCell} without the memo, for a caller that asks each cell at most once. */
		public boolean seesCellOnce(BlockPos position) {
			Objects.requireNonNull(position, "position must not be null");
			return traceCell(position);
		}

		private boolean traceCell(BlockPos cell) {
			// One question for all its rays; a shape reaches at most one block out of its cell.
			if (loadedAround(eye.x, eye.z, cell.getX() - 1, cell.getZ() - 1, cell.getX() + 2, cell.getZ() + 2, (x, z) -> ReadyChunks.ready(level, x, z))) {
				return ObservationVisibility.seesCell(reads.startLoaded(), context(), eye, normalizedView, cell);
			}
			return hasLoadedSightPath(level, eye, cell.getX() + 0.5D, cell.getY() + 0.5D, cell.getZ() + 0.5D)
					&& ObservationVisibility.seesCell(reads.start(), context(), eye, normalizedView, cell);
		}
	}

	/** {@link EntityHitboxSight#clear} with the visual shape, skipping a ray through a full block an earlier ray of the same look met. */
	static boolean clearOfBlocks(BlockGetter level, CollisionContext context, Vec3 eye, Vec3 hit, Blockers blockers) {
		if (blockers.crosses(eye, hit)) return false;
		BlockHitResult result = level.clip(EntityHitboxSight.visualClip(eye, hit, context));
		if (result.getType() == HitResult.Type.MISS) return true;
		blockers.note(level, context, eye, null, result.getBlockPos());
		return false;
	}

	private static boolean clearOfBlocksAndLava(BlockGetter level, CollisionContext context, Vec3 eye, Vec3 hit, Blockers blockers) {
		if (blockers.crosses(eye, hit)) return false;
		ClipContext clip = EntityHitboxSight.visualClip(eye, hit, context);
		BlockHitResult result = level.clip(clip);
		if (result.getType() != HitResult.Type.MISS) {
			blockers.note(level, context, eye, null, result.getBlockPos());
			return false;
		}
		return !EntityHitboxSight.needsLavaCheck(clip) || !lavaBetween(level, eye, hit, null);
	}

	/**
	 * Whether the eye sees this cell, open air included: in the view cone, with no block or lava between. Unlike block
	 * rows there is no touch allowance, as closeness says nothing about the cells behind the eye. Air needs evidence of
	 * the opening's depth.
	 */
	static boolean seesCell(BlockGetter level, CollisionContext context, Vec3 eye, Vec3 normalizedView, BlockPos position) {
		double vLenSq = normalizedView.x * normalizedView.x + normalizedView.y * normalizedView.y + normalizedView.z * normalizedView.z;
		if (vLenSq == 0.0D) return false;
		int px = position.getX(), py = position.getY(), pz = position.getZ();
		double cx = px + 0.5D, cy = py + 0.5D, cz = pz + 0.5D;
		double dxCenter = cx - eye.x, dyCenter = cy - eye.y, dzCenter = cz - eye.z;
		double dSqCenter = dxCenter * dxCenter + dyCenter * dyCenter + dzCenter * dzCenter;
		// Any point in the unit cube lies within sqrt(3)/2 of its centre; a cube wholly outside the cone skips every probe.
		boolean cubeOutsideCone = dSqCenter > 1.0D && Math.abs(vLenSq - 1.0D) < 1.0E-6D
				&& (dxCenter * normalizedView.x + dyCenter * normalizedView.y + dzCenter * normalizedView.z)
						< MINIMUM_VIEW_DOT * Math.sqrt(dSqCenter) - 1.1D;
		if (cubeOutsideCone) {
			BlockState state = level.getBlockState(position);
			if (state.isAir()) return false;
			var shape = state.getShape(LevelReads.level(level), position, context);
			if (shape.isEmpty() || shape == net.minecraft.world.phys.shapes.Shapes.block()) return false;
			BlockPos cell = position.immutable();
			Blockers blockers = new Blockers();
			for (AABB local : shape.toAabbs()) {
				AABB box = local.move(cell);
				if (seesShapeBox(level, context, eye, normalizedView, cell, box, blockers)) return true;
			}
			return false;
		}
		// Copied once: callers pass a reused mutable cursor, and the rays below compare hits against this cell.
		BlockPos cell = position.immutable();
		Blockers blockers = new Blockers();
		if (dSqCenter > 0.0D) {
			double dot = dxCenter * normalizedView.x + dyCenter * normalizedView.y + dzCenter * normalizedView.z;
			if (dot > 0.0D && dot * dot >= MINIMUM_VIEW_DOT_SQUARED * dSqCenter
					&& seesPoint(level, context, eye, cell, new Vec3(cx, cy, cz), blockers)) return true;
		}
		blockers.noteCover(level, context, eye, cell);
		// A nearby opening can be in view at its lower interior while its centre is above the view cone.
		for (double dy : CELL_SAMPLE_HEIGHTS) {
			double sy = py + dy;
			for (double dx = 0.15D; dx < 1.0D; dx += 0.7D) {
				double sx = px + dx;
				for (double dz = 0.15D; dz < 1.0D; dz += 0.7D) {
					double sz = pz + dz;
					if (isInFrontOfEye(eye, normalizedView, sx, sy, sz)
							&& seesPoint(level, context, eye, cell, new Vec3(sx, sy, sz), blockers)) return true;
				}
			}
		}
		BlockState state = level.getBlockState(cell);
		// A glimpse at an empty cell's near boundary does not establish the depth of that opening.
		if (state.isAir()) return false;
		var shape = state.getShape(LevelReads.level(level), cell, context);
		if (shape.isEmpty()) return false;
		if (shape == net.minecraft.world.phys.shapes.Shapes.block()) {
			return seesShapeBox(level, context, eye, normalizedView, cell, new AABB(px, py, pz, px + 1.0D, py + 1.0D, pz + 1.0D), blockers);
		}
		for (AABB local : shape.toAabbs()) {
			if (seesShapeBox(level, context, eye, normalizedView, cell, local.move(cell), blockers)) return true;
		}
		return false;
	}

	private static boolean seesShapeBox(BlockGetter level, CollisionContext context, Vec3 eye, Vec3 normalizedView,
			BlockPos cell, AABB box, Blockers blockers) {
		Vec3 viewHit = EntityHitboxSight.intersection(eye, eye.add(normalizedView.scale(eye.distanceTo(box.getCenter()) + 2D)), box);
		if (viewHit != null && isInFrontOfEye(eye, normalizedView, viewHit)
				&& seesPoint(level, context, eye, cell, viewHit, blockers)) return true;
		return EntityHitboxSight.point(eye, box, point -> isInFrontOfEye(eye, normalizedView, point)
				&& seesPoint(level, context, eye, cell, point, blockers)) != null;
	}

	private static boolean seesPoint(BlockGetter level, CollisionContext context, Vec3 eye, BlockPos position, Vec3 target, Blockers blockers) {
		// A ray through a full block already in the way stops there. Only for a point inside the target's own cell: a shape
		// reaching out of it (a piston rod) can meet the target first.
		if (insideCell(target, position) && blockers.crosses(eye, target)) return false;
		if (!hasLoadedSightPath(level, eye, target)) return false;
		CellSightClip clip = new CellSightClip(eye, target, context, position);
		BlockHitResult hit = level.clip(clip);
		if (hit.getType() != HitResult.Type.MISS && !hit.getBlockPos().equals(position)) {
			blockers.note(level, context, eye, position, hit.getBlockPos());
			return false;
		}
		if (clip.fluidChecked && !clip.sawLava && (hit.getType() == HitResult.Type.MISS || endsInCell(eye, target, position))) {
			return true;
		}
		return !lavaBetween(level, eye, target, position);
	}

	private static boolean endsInCell(Vec3 eye, Vec3 target, BlockPos position) {
		return Mth.floor(Mth.lerp(-1.0E-7D, target.x, eye.x)) == position.getX()
				&& Mth.floor(Mth.lerp(-1.0E-7D, target.y, eye.y)) == position.getY()
				&& Mth.floor(Mth.lerp(-1.0E-7D, target.z, eye.z)) == position.getZ();
	}

	private static boolean insideCell(Vec3 point, BlockPos cell) {
		return point.x >= cell.getX() && point.x <= cell.getX() + 1.0D
				&& point.y >= cell.getY() && point.y <= cell.getY() + 1.0D
				&& point.z >= cell.getZ() && point.z <= cell.getZ() + 1.0D;
	}

	/**
	 * The shape a cell sight ray meets: the target's own one-layer snow dusting is ignored, never intervening cover.
	 * Without a target cell (entity sight) it is the plain visual shape.
	 */
	private static net.minecraft.world.phys.shapes.VoxelShape cellSightShape(
			BlockState state, BlockGetter world, BlockPos cell, CollisionContext context, BlockPos position) {
		if (position != null && cell.getX() == position.getX() && cell.getZ() == position.getZ() && cell.getY() == position.getY() + 1
				&& state.is(Blocks.SNOW) && state.getValue(BlockStateProperties.LAYERS) == 1) {
			return net.minecraft.world.phys.shapes.Shapes.empty();
		}
		net.minecraft.world.phys.shapes.VoxelShape fluid = EntityHitboxSight.fluidBlockShape(state, context);
		return fluid != null ? fluid : ClipContext.Block.VISUAL.get(state, world, cell, context);
	}

	private static final class CellSightClip extends ClipContext {
		private final CollisionContext context;
		private final BlockPos position;
		private boolean fluidChecked;
		private boolean sawLava;

		CellSightClip(Vec3 eye, Vec3 target, CollisionContext context, BlockPos position) {
			super(eye, target, ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, context);
			this.context = context;
			this.position = position;
		}

		@Override
		public net.minecraft.world.phys.shapes.VoxelShape getBlockShape(BlockState state, BlockGetter world, BlockPos cell) {
			return cellSightShape(state, world, cell, context, position);
		}

		@Override
		public net.minecraft.world.phys.shapes.VoxelShape getFluidShape(FluidState fluid, BlockGetter world, BlockPos cell) {
			fluidChecked = true;
			if (!sawLava && !cell.equals(position) && McCompat.sameFluid(Fluids.LAVA, fluid.getType())) sawLava = true;
			return net.minecraft.world.phys.shapes.Shapes.empty();
		}
	}

	/**
	 * Full blocks that already stopped a ray, or cover the cell, during one {@link #seesCell} or {@link Frame#hasLineOfSight} call. A later ray
	 * through the inside of one (a {@link #MARGIN} clear of its faces) would fail too, since the trace visits every cell
	 * the ray crosses; a cell ray is skipped only when it ends inside the target's own cell.
	 * <p>Not kept: a block the eye is in or touches. Not skipped: rays under about 1e-3 blocks (vanilla misses very short
	 * rays) or over {@link #MAX_SKIP_DISTANCE}, where the grid stepping's drift could exceed the margin.
	 */
	static final class Blockers {
		private static final double MARGIN = 1.0E-4D;
		private static final double MAX_SKIP_DISTANCE = 512.0D;
		private static final double MIN_SKIP_LENGTH_SQR = 1.0E-6D;
		// Made on the first block noted: most checks see their cell on the first ray and note nothing.
		private int[] cells;
		private int size;

		void note(BlockGetter level, CollisionContext context, Vec3 eye, BlockPos position, BlockPos hit) {
			// From inside a block, the trace only finds that block when the ray's first thousandth is still in it.
			if (near(eye.x, hit.getX()) && near(eye.y, hit.getY()) && near(eye.z, hit.getZ())) return;
			int x = hit.getX();
			int y = hit.getY();
			int z = hit.getZ();
			for (int index = 0; index < size; index += 3) if (cells[index] == x && cells[index + 1] == y && cells[index + 2] == z) return;
			BlockPos cell = hit.immutable();
			if (cellSightShape(level.getBlockState(cell), LevelReads.level(level), cell, context, position) != net.minecraft.world.phys.shapes.Shapes.block()) return;
			if (cells == null) cells = new int[12];
			else if (size == cells.length) cells = java.util.Arrays.copyOf(cells, size * 2);
			cells[size++] = x;
			cells[size++] = y;
			cells[size++] = z;
		}

		/**
		 * The full blocks on this cell's sides toward the eye: a buried cell is settled without a ray. Only from the
		 * cell's own chunk, the one the caller knows can be read.
		 */
		void noteCover(BlockGetter level, CollisionContext context, Vec3 eye, BlockPos cell) {
			int x = cell.getX(), y = cell.getY(), z = cell.getZ();
			if (eye.y < y) note(level, context, eye, cell, cell.below());
			else if (eye.y > y + 1.0D) note(level, context, eye, cell, cell.above());
			if (eye.x < x) {
				if ((x & 15) != 0) note(level, context, eye, cell, cell.west());
			} else if (eye.x > x + 1.0D && (x & 15) != 15) note(level, context, eye, cell, cell.east());
			if (eye.z < z) {
				if ((z & 15) != 0) note(level, context, eye, cell, cell.north());
			} else if (eye.z > z + 1.0D && (z & 15) != 15) note(level, context, eye, cell, cell.south());
		}

		private static boolean near(double eye, int low) {
			return eye >= low - MARGIN && eye <= low + 1.0D + MARGIN;
		}

		boolean crosses(Vec3 from, Vec3 to) {
			// Vanilla's shape test misses any ray shorter than about 3e-4 blocks, so a very short ray is traced as before.
			double lengthSqr = from.distanceToSqr(to);
			if (size == 0 || lengthSqr < MIN_SKIP_LENGTH_SQR || lengthSqr > MAX_SKIP_DISTANCE * MAX_SKIP_DISTANCE) return false;
			for (int index = 0; index < size; index += 3) {
				if (crossesInside(from, to, cells[index], cells[index + 1], cells[index + 2])) return true;
			}
			return false;
		}

		/** Whether the segment runs a positive length through the cube [x, x+1]^3 shrunk by {@link #MARGIN}. */
		static boolean crossesInside(Vec3 from, Vec3 to, int x, int y, int z) {
			double enter = 0.0D;
			double exit = 1.0D;
			// No arrays: this runs for every remembered block on every ray, and the small arrays showed up as garbage.
			for (int axis = 0; axis < 3; axis++) {
				int low = axis == 0 ? x : axis == 1 ? y : z;
				double start = axis == 0 ? from.x : axis == 1 ? from.y : from.z;
				double delta = (axis == 0 ? to.x : axis == 1 ? to.y : to.z) - start;
				double min = low + MARGIN;
				double max = low + 1.0D - MARGIN;
				if (Math.abs(delta) < 1.0E-12D) {
					if (start < min || start > max) return false;
					continue;
				}
				double first = (min - start) / delta;
				double second = (max - start) / delta;
				enter = Math.max(enter, Math.min(first, second));
				exit = Math.min(exit, Math.max(first, second));
				if (enter >= exit) return false;
			}
			return exit - enter > 1.0E-9D;
		}
	}

	public static boolean lavaBetween(BlockGetter level, Vec3 from, Vec3 to, BlockPos target) {
		return BlockGetter.traverseBlocks(from, to, level, (getter, cell) -> {
			if (cell.equals(target)) return null;
			FluidState fluid = getter.getFluidState(cell);
			if (!McCompat.sameFluid(Fluids.LAVA, fluid.getType()) || fluid.getShape(getter, cell).clip(from, to, cell) == null) return null;
			return Boolean.TRUE;
		}, getter -> Boolean.FALSE);
	}

	/** Every ray of a cell is asked, not only the one to its centre: near a chunk corner they cross different chunks. */
	static boolean hasLoadedSightPath(BlockGetter level, Vec3 origin, Vec3 target) {
		return level instanceof LevelReads reads && reads.loadedAround() || !(LevelReads.level(level) instanceof ServerLevel server) || hasLoadedSightPath(server, origin, target.x, target.y, target.z);
	}

	private static boolean hasLoadedSightPath(ServerLevel level, Vec3 origin, double tx, double ty, double tz) {
		return touchesOnlyLoaded(origin, tx, tz, (x, z) -> ReadyChunks.ready(level, x, z))
				|| hasLoadedSightPath(origin, new Vec3(tx, ty, tz), cell -> ReadyChunks.ready(level, cell));
	}

	@FunctionalInterface
	interface ChunkTest {
		boolean test(int chunkX, int chunkZ);
	}

	/**
	 * Whether the ray stays within four chunks that are all loaded, which settles {@link #hasLoadedSightPath} without
	 * following it; false decides nothing. The margin covers the ends vanilla clipping adds and ties at a chunk corner.
	 */
	static boolean touchesOnlyLoaded(Vec3 origin, double tx, double tz, ChunkTest loaded) {
		return loadedAround(origin.x, origin.z, tx, tz, tx, tz, loaded);
	}

	/** {@link #touchesOnlyLoaded} for every ray from this column into the box. */
	private static boolean loadedAround(double x0, double z0, double minX, double minZ, double maxX, double maxZ, ChunkTest loaded) {
		int west = Mth.floor(Math.min(x0, minX) - 1.0E-3D) >> 4, east = Mth.floor(Math.max(x0, maxX) + 1.0E-3D) >> 4;
		int north = Mth.floor(Math.min(z0, minZ) - 1.0E-3D) >> 4, south = Mth.floor(Math.max(z0, maxZ) + 1.0E-3D) >> 4;
		if (east - west > 1 || south - north > 1) return false;
		for (int x = west; x <= east; x++) for (int z = north; z <= south; z++) if (!loaded.test(x, z)) return false;
		return true;
	}

	/** Where a sight line of {@code range} ends, short of ground that cannot be read yet: {@code pending} when that ground is still being made. */
	public record ReadyLine(Vec3 end, boolean whole, boolean pending) { }

	/** The line along the unit {@code direction}, with no end when the eye's own ground is unfinished. A whole one ends exactly at {@code range}. */
	public static ReadyLine readyLine(ServerLevel level, Vec3 eye, Vec3 direction, double range) {
		boolean[] cut = new boolean[2];
		Vec3 end = ServerObservationCollector.loadedSightEndpoint(eye, direction, range, cell -> {
			if (ReadyChunks.ready(level, cell)) return true;
			cut[0] = true;
			cut[1] = ReadyChunks.pending(level, cell);
			return false;
		});
		return new ReadyLine(end, !cut[0], cut[1]);
	}

	static boolean hasLoadedSightPath(Vec3 origin, Vec3 target, Predicate<BlockPos> loaded) {
		Vec3 delta = target.subtract(origin);
		double distance = delta.length();
		Vec3 direction = delta.normalize();
		Vec3 endpoint = ServerObservationCollector.loadedSightEndpoint(origin, direction, distance, loaded);
		return origin.add(direction.scale(distance)).equals(endpoint);
	}

	static boolean traceBlock(BlockGetter level, CollisionContext context, Vec3 eye, BlockPos position) {
		BlockHitResult hit = level.clip(new ClipContext(
				eye, Vec3.atCenterOf(position), ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, context));
		// Fluids and partial visual shapes can leave a clear ray without a block hit.
		if (hit.getType() != HitResult.Type.MISS) return hit.getBlockPos().equals(position);
		BlockState state = level.getBlockState(position);
		return !state.isAir()
				&& (state.getRenderShape() != RenderShape.INVISIBLE || !state.getFluidState().isEmpty()
						// End portal surfaces are drawn by block-entity renderers, despite an invisible block model.
						|| state.is(Blocks.END_PORTAL) || state.is(Blocks.END_GATEWAY));
	}
}
