package dev.agaminggod.mineagen.client.compat;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import java.util.function.Consumer;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;

/** Many quads without a texture drawn as one piece of the interface, as the game's own fill draws one; nothing outside {@code scissorArea} shows (null: no limit), {@code bounds} must hold every quad. */
public record PlainQuads(ScreenRectangle scissorArea, ScreenRectangle bounds, Consumer<VertexConsumer> quads) implements GuiElementRenderState {
	@Override
	public void buildVertices(VertexConsumer buffer) {
		quads.accept(buffer);
	}

	@Override
	public RenderPipeline pipeline() {
		return RenderPipelines.GUI;
	}

	@Override
	public TextureSetup textureSetup() {
		return TextureSetup.noTexture();
	}
}
