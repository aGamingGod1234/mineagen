package dev.agaminggod.mineagen.world;

import dev.agaminggod.mineagen.compat.McCompat;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Reads the live level, keeping the 16-block cube it last read from: neighbouring cells of one sight ray or one scan
 * nearly always share it. Same answers as the level. Only within one uninterrupted check: call {@link #start} before
 * each, so a chunk unloaded or replaced since is never read.
 */
public final class LevelReads implements BlockGetter {
	private static final BlockState AIR = Blocks.AIR.defaultBlockState();
	private static final int WORLD_EDGE = 29_999_999;

	private final ServerLevel level;
	/** Debug worlds and verification doubles answer for themselves. */
	private final boolean direct;
	private boolean held;
	private boolean loadedAround;
	private int chunkX, sectionY, chunkZ;
	private LevelChunk chunk;
	private LevelChunkSection section;

	public LevelReads(ServerLevel level) {
		this.level = level;
		direct = level.getChunkSource() == null || McCompat.isDebugWorld(level);
	}

	public LevelReads start() {
		held = false;
		chunk = null;
		section = null;
		loadedAround = false;
		return this;
	}

	/** {@link #start}, for a check whose every ray is known to stay on loaded ground. */
	public LevelReads startLoaded() {
		start();
		loadedAround = true;
		return this;
	}

	public boolean loadedAround() {
		return loadedAround;
	}

	/** What block shapes are asked with: some of them test for the real level. */
	public static BlockGetter level(BlockGetter world) {
		return world instanceof LevelReads reads ? reads.level : world;
	}

	@Override
	public BlockState getBlockState(BlockPos position) {
		int x = position.getX(), y = position.getY(), z = position.getZ();
		if (direct || level.isOutsideBuildHeight(y) || Math.abs(x) > WORLD_EDGE || Math.abs(z) > WORLD_EDGE) return level.getBlockState(position);
		int cx = x >> 4, cy = y >> 4, cz = z >> 4;
		if (!held || cx != chunkX || cz != chunkZ || cy != sectionY) {
			if (chunk == null || cx != chunkX || cz != chunkZ) chunk = ReadyChunks.chunk(level, cx, cz);
			// A chunk of another kind (an empty or a stand-in one) answers for itself.
			if (chunk == null || chunk.getClass() != LevelChunk.class) {
				held = false;
				return level.getBlockState(position);
			}
			LevelChunkSection found = chunk.getSection(level.getSectionIndexFromSectionY(cy));
			section = found.hasOnlyAir() ? null : found;
			chunkX = cx;
			sectionY = cy;
			chunkZ = cz;
			held = true;
		}
		return section == null ? AIR : section.getBlockState(x & 15, y & 15, z & 15);
	}

	@Override
	public FluidState getFluidState(BlockPos position) {
		return direct ? level.getFluidState(position) : getBlockState(position).getFluidState();
	}

	/** The level's own ray, asking an air cell for no shape. */
	@Override
	public BlockHitResult clip(ClipContext ray) {
		return direct ? level.clip(ray) : clip(this, level, ray);
	}

	/** The game's ray over {@code cells}, asking {@code level} for their shapes. */
	public static BlockHitResult clip(BlockGetter cells, BlockGetter level, ClipContext ray) {
		return BlockGetter.traverseBlocks(ray.getFrom(), ray.getTo(), ray, (context, cell) -> {
			BlockState state = cells.getBlockState(cell);
			FluidState fluid = state.getFluidState();
			// Contexts note that they were asked about a cell's fluid.
			if (state.isAir()) {
				context.getFluidShape(fluid, level, cell);
				return null;
			}
			Vec3 from = context.getFrom(), to = context.getTo();
			VoxelShape blockShape = context.getBlockShape(state, level, cell);
			BlockHitResult block = level.clipWithInteractionOverride(from, to, cell, blockShape, state);
			BlockHitResult liquid = context.getFluidShape(fluid, level, cell).clip(from, to, cell);
			double blockDistance = block == null ? Double.MAX_VALUE : from.distanceToSqr(block.getLocation());
			double liquidDistance = liquid == null ? Double.MAX_VALUE : from.distanceToSqr(liquid.getLocation());
			return blockDistance <= liquidDistance ? block : liquid;
		}, context -> {
			Vec3 delta = context.getFrom().subtract(context.getTo());
			return BlockHitResult.miss(context.getTo(), net.minecraft.core.Direction.getApproximateNearest(delta.x, delta.y, delta.z),
					BlockPos.containing(context.getTo()));
		});
	}

	@Override
	public BlockEntity getBlockEntity(BlockPos position) { return level.getBlockEntity(position); }

	@Override
	public int getHeight() { return level.getHeight(); }

	@Override
	public int getMinY() { return level.getMinY(); }
}
