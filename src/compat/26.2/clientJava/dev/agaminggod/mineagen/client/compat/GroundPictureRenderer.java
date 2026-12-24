package dev.agaminggod.mineagen.client.compat;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.agaminggod.mineagen.client.gui.ground.GroundMesh;
import dev.agaminggod.mineagen.client.gui.ground.GroundPictureState;
import java.lang.ref.WeakReference;
import net.fabricmc.fabric.api.client.rendering.v1.PictureInPictureRendererRegistry;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.TextureAtlas;

/** Draws a ground picture once into its own texture; the game shows that texture again until the picture changes. */
public final class GroundPictureRenderer extends PictureInPictureRenderer<GroundPictureState> {
	/** Weak, since the game keeps this renderer: a closed screen must not hold on to its world. */
	private WeakReference<GroundMesh> drawn = new WeakReference<>(null);

	public static void register() {
		PictureInPictureRendererRegistry.register(context -> new GroundPictureRenderer());
	}

	@Override
	public Class<GroundPictureState> getRenderStateClass() {
		return GroundPictureState.class;
	}

	@Override
	protected boolean textureIsReadyToBlit(GroundPictureState state) {
		return drawn.refersTo(state.mesh());
	}

	@Override
	protected float getTranslateY(int height, int guiScale) {
		return 0F;
	}

	@Override
	protected void renderToTexture(GroundPictureState state, PoseStack poseStack, SubmitNodeCollector collector) {
		collector.submitCustomGeometry(poseStack, RenderTypes.blockScreenEffect(TextureAtlas.LOCATION_BLOCKS),
				(pose, buffer) -> state.mesh().write(pose, buffer, state.originY()));
		drawn = new WeakReference<>(state.mesh());
	}

	@Override
	protected String getTextureLabel() {
		return "mineagen ground";
	}
}
