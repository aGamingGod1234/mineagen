package dev.agaminggod.mineagen.client.gui.ground;

import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;

/**
 * The ground as the game's own shading and water code wants to read it. What the bot has not seen answers as plain rock
 * without light, so neither a shaded corner nor the slope of water can give a hidden hollow away.
 */
final class GroundView implements BlockAndTintGetter {
	private static final BlockState AIR = Blocks.AIR.defaultBlockState();
	private final GroundBuilder builder;
	private final GroundCells cells;

	GroundView(GroundBuilder builder, GroundCells cells) {
		this.builder = builder;
		this.cells = cells;
	}

	@Override
	public BlockState getBlockState(BlockPos pos) {
		int dx = pos.getX() - cells.x, dy = pos.getY() - cells.y, dz = pos.getZ() - cells.z;
		BlockState real = cells.state(dx, dy, dz);
		if (real == null) return AIR;
		return cells.open(dx, dy, dz) ? real : builder.shown(real, dx, dy, dz);
	}

	@Override
	public FluidState getFluidState(BlockPos pos) {
		return getBlockState(pos).getFluidState();
	}

	@Override
	public int getBrightness(LightLayer layer, BlockPos pos) {
		int dx = pos.getX() - cells.x, dy = pos.getY() - cells.y, dz = pos.getZ() - cells.z;
		if (!cells.open(dx, dy, dz)) return 0;
		return layer == LightLayer.SKY ? cells.sky(dx, dy, dz) : cells.block(dx, dy, dz);
	}

	@Override
	public int getRawBrightness(BlockPos pos, int darken) {
		return Math.max(getBrightness(LightLayer.BLOCK, pos), getBrightness(LightLayer.SKY, pos) - darken);
	}

	@Override
	public CardinalLighting cardinalLighting() {
		return cells.level == null ? CardinalLighting.DEFAULT : cells.level.cardinalLighting();
	}

	@Override
	public int getBlockTint(BlockPos pos, ColorResolver colours) {
		return cells.level == null ? -1 : cells.level.getBlockTint(pos, colours);
	}

	@Override
	public LevelLightEngine getLightEngine() {
		return cells.level == null ? LevelLightEngine.EMPTY : cells.level.getLightEngine();
	}

	@Override
	public BlockEntity getBlockEntity(BlockPos pos) {
		return null;
	}

	@Override
	public int getHeight() {
		return cells.level == null ? 384 : cells.level.getHeight();
	}

	@Override
	public int getMinY() {
		return cells.level == null ? -64 : cells.level.getMinY();
	}
}
