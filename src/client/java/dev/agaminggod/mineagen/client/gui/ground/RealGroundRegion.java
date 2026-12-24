package dev.agaminggod.mineagen.client.gui.ground;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCopy;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

/** The blocks of the window as the game's section mesher asks for them; only biome colours still come from the world. */
final class RealGroundRegion extends RenderSectionRegion {
	private final RealGroundBlocks blocks;
	private final int x;
	private final int y;
	private final int z;

	RealGroundRegion(ClientLevel level, RealGroundBlocks blocks) {
		super(level, 0, 0, 0, new SectionCopy[0]);
		this.blocks = blocks;
		x = blocks.cells.x;
		y = blocks.cells.y;
		z = blocks.cells.z;
	}

	@Override
	public BlockState getBlockState(BlockPos pos) {
		return blocks.state(pos.getX() - x, pos.getY() - y, pos.getZ() - z);
	}

	@Override
	public FluidState getFluidState(BlockPos pos) {
		return getBlockState(pos).getFluidState();
	}

	@Override
	public BlockEntity getBlockEntity(BlockPos pos) {
		return null;
	}

	@Override
	public int getBrightness(LightLayer layer, BlockPos pos) {
		int dx = pos.getX() - x, dy = pos.getY() - y, dz = pos.getZ() - z;
		return layer == LightLayer.SKY ? blocks.sky(dx, dy, dz) : blocks.block(dx, dy, dz);
	}
}
