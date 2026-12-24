package dev.agaminggod.mineagen.client.compat;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.resources.Identifier;

/** Many quads of one texture drawn as one piece of the interface; each corner gives its place, texture place and colour. */
public record TexturedQuads(TextureSetup textureSetup, ScreenRectangle scissorArea, Consumer<VertexConsumer> quads) implements GuiElementRenderState {
	public static TexturedQuads of(Identifier texture, ScreenRectangle area, Consumer<VertexConsumer> quads) {
		AbstractTexture image = Minecraft.getInstance().getTextureManager().getTexture(texture);
		return new TexturedQuads(TextureSetup.singleTexture(image.getTextureView(), image.getSampler()), area, quads);
	}

	@Override
	public void buildVertices(VertexConsumer buffer) {
		quads.accept(buffer);
	}

	@Override
	public RenderPipeline pipeline() {
		return RenderPipelines.GUI_TEXTURED;
	}

	@Override
	public ScreenRectangle bounds() {
		return scissorArea;
	}
}
