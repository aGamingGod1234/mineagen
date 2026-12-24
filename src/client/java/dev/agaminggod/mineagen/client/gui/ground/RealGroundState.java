package dev.agaminggod.mineagen.client.gui.ground;

import java.util.List;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

/**
 * One frame of the window for the game's own renderer. {@code camera} is the point drawn at the feet's place on the
 * screen, {@code yaw} the way the window looks; {@code cracked} is null while the bot mines nothing that shows.
 */
public record RealGroundState(RealGroundMesh mesh, Vec3 camera, Matrix4f view, Matrix4f flat, float yaw, boolean indoors, long time, float partial,
		List<EntityRenderState> bodies, List<BlockEntityRenderState> chests, BlockPos cracked, BlockState crackedBlock, int crack,
		int x0, int y0, int x1, int y1, ScreenRectangle scissorArea) implements PictureInPictureRenderState {
	@Override
	public float scale() {
		return 1F;
	}

	@Override
	public ScreenRectangle bounds() {
		return scissorArea;
	}
}
