package dev.agaminggod.mineagen.client.compat;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import dev.agaminggod.mineagen.client.gui.ground.GroundMesh;
import dev.agaminggod.mineagen.client.gui.ground.GroundPictureState;
import java.lang.ref.WeakReference;
import net.fabricmc.fabric.api.client.rendering.v1.PictureInPictureRendererRegistry;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;

/** Draws a ground picture once into its own texture; the game shows that texture again until the picture changes. */
public final class GroundPictureRenderer extends PictureInPictureRenderer<GroundPictureState> {
	/** Written as it is, so that the part lost in the haze lets through what the interface drew behind the picture. */
	private static final RenderType SOLID = type("ground", ColorTargetState.DEFAULT);
	private static final RenderType CLEAR = type("ground_clear", new ColorTargetState(BlendFunction.TRANSLUCENT));

	/** Weak, since the game keeps this renderer: a closed screen must not hold on to its world. */
	private WeakReference<GroundMesh> drawn = new WeakReference<>(null);

	public static void register() {
		PictureInPictureRendererRegistry.register(context -> new GroundPictureRenderer());
	}

	private static RenderType type(String name, ColorTargetState colours) {
		RenderPipeline pipeline = RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
				.withBindGroupLayout(BindGroupLayouts.PROJECTION).withBindGroupLayout(BindGroupLayouts.DYNAMIC_TRANSFORMS).withBindGroupLayout(BindGroupLayouts.SAMPLER0)
				.withVertexShader("core/position_tex_color").withFragmentShader("core/position_tex_color")
				.withVertexBinding(0, DefaultVertexFormat.POSITION_TEX_COLOR).withPrimitiveTopology(PrimitiveTopology.QUADS)
				.withLocation(Identifier.fromNamespaceAndPath("mineagen", "pipeline/" + name))
				.withColorTargetState(colours).withDepthStencilState(DepthStencilState.DEFAULT).build();
		return RenderType.create("mineagen_" + name, RenderSetup.nonOitBuilder(pipeline).withTexture("Sampler0", TextureAtlas.LOCATION_BLOCKS).createRenderSetup());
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
		GroundMesh mesh = state.mesh();
		if (!mesh.solid.empty()) collector.submitCustomGeometry(poseStack, SOLID, (pose, buffer) -> mesh.write(mesh.solid, pose, buffer, state.originY()));
		if (!mesh.clear.empty()) collector.order(1).submitCustomGeometry(poseStack, CLEAR, (pose, buffer) -> mesh.write(mesh.clear, pose, buffer, state.originY()));
		drawn = new WeakReference<>(mesh);
	}

	@Override
	protected String getTextureLabel() {
		return "mineagen ground";
	}
}
