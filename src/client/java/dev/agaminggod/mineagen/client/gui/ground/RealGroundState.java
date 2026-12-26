package dev.agaminggod.mineagen.client.gui.ground;

import java.util.List;
import java.util.Map;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3x2f;
import org.joml.Matrix4f;
import org.joml.Vector4f;

/**
 * One frame of the window for the game's own renderer. {@code camera} is the point drawn at the feet's place on the
 * screen, {@code yaw} the way the window looks; {@code cracked} is null while the bot mines nothing that shows,
 * {@code specks} the particles that show. Two states with one {@code picture} number are the same picture, which is drawn once.
 */
public record RealGroundState(long picture, RealGroundMesh mesh, Vec3 camera, Matrix4f view, Matrix4f flat, float yaw, boolean dark, Haze haze, List<RealGroundSky.Strip> sky, long time, float partial,
		List<EntityRenderState> bodies, List<BlockEntityRenderState> chests, BlockPos cracked, BlockState crackedBlock, int crack, Map<SingleQuadParticle.Layer, List<RealGroundSpecks.Quad>> specks,
		int x0, int y0, int x1, int y1, Matrix3x2f pose, ScreenRectangle scissorArea) implements PictureInPictureRenderState {
	/** The colour where nothing is drawn, and the blocks from the bot between which the air and the end of the land fade into it. */
	public record Haze(Vector4f colour, float airStart, float airEnd, float landStart, float landEnd) {
	}

	/** The same picture once more, where the page lies now. */
	RealGroundState at(int x0, int y0, int x1, int y1, Matrix3x2f pose) {
		return new RealGroundState(picture, mesh, camera, view, flat, yaw, dark, haze, sky, time, partial, bodies, chests, cracked, crackedBlock, crack, specks,
				x0, y0, x1, y1, pose, new ScreenRectangle(x0, y0, x1 - x0, y1 - y0));
	}

	@Override
	public float scale() {
		return 1F;
	}

	@Override
	public ScreenRectangle bounds() {
		return scissorArea;
	}
}
