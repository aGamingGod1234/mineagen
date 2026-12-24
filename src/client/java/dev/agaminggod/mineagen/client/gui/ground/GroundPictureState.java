package dev.agaminggod.mineagen.client.gui.ground;

import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
import org.joml.Matrix3x2f;

/** The ground picture for one frame: a finished mesh, moved by {@code pose} and cut off at the window's edge. */
public record GroundPictureState(GroundMesh mesh, float originY, int x0, int y0, int x1, int y1, float scale, Matrix3x2f pose,
		ScreenRectangle scissorArea) implements PictureInPictureRenderState {
	@Override
	public ScreenRectangle bounds() {
		return scissorArea;
	}
}
