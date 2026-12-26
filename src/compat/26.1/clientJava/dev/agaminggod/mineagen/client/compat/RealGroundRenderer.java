package dev.agaminggod.mineagen.client.compat;

import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.textures.TextureFormat;
import dev.agaminggod.mineagen.client.gui.ground.RealGroundMesh;
import dev.agaminggod.mineagen.client.gui.ground.RealGroundRain;
import dev.agaminggod.mineagen.client.gui.ground.RealGroundSky;
import dev.agaminggod.mineagen.client.gui.ground.RealGroundSpecks;
import dev.agaminggod.mineagen.client.gui.ground.RealGroundState;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.EnumMap;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.PictureInPictureRendererRegistry;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.TextureFilteringMethod;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import net.minecraft.client.renderer.DynamicUniforms.ChunkSectionInfo;
import net.minecraft.client.renderer.GlobalSettingsUniform;
import net.minecraft.client.renderer.Lightmap;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.LightmapRenderState;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ARGB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The window's second camera: the game's own shaders draw the ground, the mobs and the chests into a picture of our own,
 * and everything the player's own view needs is put back afterwards. Runs only while a window is on the screen.
 */
public final class RealGroundRenderer extends PictureInPictureRenderer<RealGroundState> {
	private static final Logger LOGGER = LoggerFactory.getLogger(RealGroundRenderer.class);
	/** Farther than anything drawn: the clouds' and the sky's own haze stay out. */
	private static final float NEVER = 600F;
	private static final int FOG_BYTES = 48;
	private static final int FOG_USED = 40;
	private static final long LET_GO_NANOS = 5_000_000_000L;

	/** What the game's drawing reads as its table of light while the window is drawn; null at all other times. */
	private static GpuTextureView light;
	private static volatile boolean broken;
	private static final int TRIES = 3;
	private static int failures;

	private final ProjectionMatrixBuffer projection = new ProjectionMatrixBuffer("mineagen window");
	private final Map<ChunkSectionLayer, GpuBuffer> vertices = new EnumMap<>(ChunkSectionLayer.class);
	/**
	 * Makers of mobs with buffers of their own. A mod's mob that throws halfway leaves these unusable: with the game's own ones
	 * the next frame of the player's world would crash on that, with ours they are thrown away.
	 */
	private FeatureRenderDispatcher features;
	private RenderBuffers buffers;
	/** Weak, since the game keeps this renderer: a closed screen must not hold on to its world. */
	private WeakReference<RealGroundMesh> loaded = new WeakReference<>(null);
	private ByteBuffer staging = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder());
	private GpuBuffer indices;
	private GlobalSettingsUniform globals;
	private Lightmap cave;
	private WeatherEffectRenderer weather;
	private GpuBuffer falling;
	private GpuBuffer fog;
	private GpuSampler sampler;
	private GpuTexture colour;
	private GpuTexture depth;
	private GpuTextureView colourView;
	private GpuTextureView depthView;
	private long drawnAt;
	/** The number of the picture in {@link #colour}: the frames between two pictures only show it again. */
	private long drawn;

	private RealGroundRenderer(MultiBufferSource.BufferSource buffers) {
		super(buffers);
	}

	public static void register() {
		PictureInPictureRendererRegistry.register(context -> {
			RealGroundRenderer renderer = new RealGroundRenderer(context.bufferSource());
			ClientTickEvents.END_CLIENT_TICK.register(minecraft -> {
				if (renderer.colour != null && System.nanoTime() - renderer.drawnAt > LET_GO_NANOS) renderer.letGo();
			});
			return renderer;
		});
	}

	/** False once it has failed, with another graphics mod for example; that window then draws its plain picture. */
	public static boolean works() {
		return !broken;
	}

	/** A newly opened window tries once more, up to {@link #TRIES} failures in all: one bad mob does not cost the picture for good. */
	public static synchronized void again() {
		if (failures < TRIES) broken = false;
	}

	/** Any failure on the way to a picture, on any thread: from now on the window draws its plain one. */
	public static synchronized void fail(Throwable error) {
		if (broken) return;
		broken = true;
		failures++;
		LOGGER.warn("The control center's window can't use the game's own drawing here; it goes on with its plain picture", error);
	}

	public static GpuTextureView light() {
		return light;
	}

	/** The window's flat projection, with near and far the way round this version's depth wants them. */
	public static Matrix4f flat(float left, float right, float bottom, float top, float before, float behind) {
		return new Matrix4f().setOrtho(left, right, bottom, top, -before, behind, RenderSystem.getDevice().isZZeroToOne());
	}

	/** The game's own maker of block pictures, with the player's own settings. Client thread. */
	public static SectionCompiler compiler(Minecraft minecraft) {
		return new SectionCompiler(minecraft.options.ambientOcclusion().get(), minecraft.options.cutoutLeaves().get(),
				minecraft.getModelManager().getBlockStateModelSet(), minecraft.getModelManager().getFluidStateModelSet(), minecraft.getBlockColors(), minecraft.getBlockEntityRenderDispatcher());
	}

	@Override
	public Class<RealGroundState> getRenderStateClass() {
		return RealGroundState.class;
	}

	@Override
	protected void renderToTexture(RealGroundState state, PoseStack poseStack) {
	}

	@Override
	protected String getTextureLabel() {
		return "mineagen window";
	}

	@Override
	public void prepare(RealGroundState state, GuiRenderState gui, int guiScale) {
		if (broken) return;
		try {
			int width = (state.x1() - state.x0()) * guiScale, height = (state.y1() - state.y0()) * guiScale;
			if (state.picture() != drawn || colour == null || colour.getWidth(0) != width || colour.getHeight(0) != height) picture(state, width, height);
			drawn = state.picture();
			drawnAt = System.nanoTime();
			blitTexture(state, gui);
		} catch (RuntimeException | LinkageError error) {
			fail(error);
			features = null;
			buffers = null;
			try {
				letGo();
			} catch (RuntimeException | LinkageError left) {
				LOGGER.debug("Some of the window's memory stays taken", left);
			}
		}
	}

	private void picture(RealGroundState state, int width, int height) {
		Minecraft minecraft = Minecraft.getInstance();
		if (features == null) features(minecraft);
		GpuDevice device = RenderSystem.getDevice();
		load(state.mesh(), device);
		size(device, width, height);
		device.createCommandEncoder().clearColorAndDepthTextures(colour, ARGB.colorFromFloat(1F, state.haze().colour().x, state.haze().colour().y, state.haze().colour().z), depth, 1.0);
		for (RealGroundSky.Strip strip : state.sky()) device.createCommandEncoder().clearColorAndDepthTextures(colour, ARGB.colorFromFloat(1F, strip.colour().x, strip.colour().y, strip.colour().z), depth, 1.0, 0, strip.y(), width, strip.height());

		GpuBufferSlice oldFog = RenderSystem.getShaderFog(), oldLights = RenderSystem.getShaderLights();
		GpuBuffer oldGlobals = RenderSystem.getGlobalSettingsUniform();
		Matrix4fStack stack = RenderSystem.getModelViewStack();
		stack.pushMatrix();
		RenderSystem.backupProjectionMatrix();
		try {
			if (globals == null) globals = new GlobalSettingsUniform();
			if (sampler == null) sampler = device.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.LINEAR, FilterMode.LINEAR, 1, OptionalDouble.empty());
			light = state.dark() ? caveLight(minecraft) : minecraft.gameRenderer.levelLightmap();
			globals.update(width, height, .75, state.time(), new Partial(state.partial()), 0, state.camera(), minecraft.options.textureFiltering().get() == TextureFilteringMethod.RGSS);
			RenderSystem.setProjectionMatrix(projection.getBuffer(state.flat()), ProjectionType.ORTHOGRAPHIC);
			stack.set(state.view());
			RenderSystem.setShaderFog(fog(device, state.haze()));
			minecraft.gameRenderer.getLighting().setupFor(Lighting.Entry.LEVEL);
			submit(state, minecraft, features.getSubmitNodeStorage());

			GpuTextureView atlas = minecraft.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView();
			GpuBufferSlice place = place(state, atlas);
			RenderSystem.outputColorTextureOverride = colourView;
			RenderSystem.outputDepthTextureOverride = depthView;
			ground(state, device, atlas, place, ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT);
			features.renderSolidFeatures();
			buffers.bufferSource().endBatch();
			features.renderTranslucentFeatures();
			buffers.bufferSource().endBatch();
			buffers.crumblingBufferSource().endBatch();
			ground(state, device, atlas, place, ChunkSectionLayer.TRANSLUCENT);
			features.clearSubmitNodes();
			if (RealGroundSpecks.submit(state, new PoseStack(), features.getSubmitNodeStorage(), true)) {
				features.renderTranslucentFeatures();
				buffers.bufferSource().endBatch();
			}
			draw(rain(state, minecraft), state, minecraft, device);
		} finally {
			features.clearSubmitNodes();
			RenderSystem.outputColorTextureOverride = null;
			RenderSystem.outputDepthTextureOverride = null;
			light = null;
			stack.popMatrix();
			RenderSystem.restoreProjectionMatrix();
			RenderSystem.setShaderFog(oldFog);
			RenderSystem.setShaderLights(oldLights);
			RenderSystem.setGlobalSettingsUniform(oldGlobals);
		}
	}

	/** The strips of rain and snow round the window's camera; none while it is dry. */
	private WeatherRenderState rain(RealGroundState state, Minecraft minecraft) {
		WeatherRenderState rain = new WeatherRenderState();
		if (minecraft.level == null || minecraft.level.getRainLevel(state.partial()) <= 0) return rain;
		if (weather == null) weather = new WeatherEffectRenderer();
		weather.extractRenderState(minecraft.level, (int) (state.time() & 131071L), state.partial(), RealGroundRain.eyes(state), rain);
		RealGroundRain.fit(state, rain);
		return rain;
	}

	/** After the water, as in the game, whose own drawing would put it on the player's screen. */
	private void draw(WeatherRenderState rain, RealGroundState state, Minecraft minecraft, GpuDevice device) {
		int wet = rain.rainColumns.size(), white = rain.snowColumns.size();
		if (wet + white == 0) return;
		RenderSystem.AutoStorageIndexBuffer quads = RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS);
		try (ByteBufferBuilder memory = ByteBufferBuilder.exactlySized((wet + white) * 4 * DefaultVertexFormat.PARTICLE.getVertexSize())) {
			BufferBuilder builder = new BufferBuilder(memory, VertexFormat.Mode.QUADS, DefaultVertexFormat.PARTICLE);
			RealGroundRain.write(builder, rain, state.camera());
			try (MeshData strips = builder.buildOrThrow()) {
				if (falling == null || falling.size() < strips.vertexBuffer().remaining()) {
					if (falling != null) falling.close();
					falling = device.createBuffer(() -> "mineagen window rain", GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST, strips.vertexBuffer());
				} else {
					device.createCommandEncoder().writeToBuffer(falling.slice(), strips.vertexBuffer());
				}
			}
		}
		GpuBufferSlice transforms = RenderSystem.getDynamicUniforms().writeTransform(RenderSystem.getModelViewMatrix(), new Vector4f(1), new Vector3f(), new Matrix4f());
		try (RenderPass pass = device.createCommandEncoder().createRenderPass(() -> "mineagen window rain", colourView, OptionalInt.empty(), depthView, OptionalDouble.empty())) {
			pass.setPipeline(RenderPipelines.WEATHER_NO_DEPTH_WRITE);
			RenderSystem.bindDefaultUniforms(pass);
			pass.setUniform("DynamicTransforms", transforms);
			pass.bindTexture("Sampler2", light, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
			pass.setIndexBuffer(quads.getBuffer((wet + white) * 6), quads.type());
			pass.setVertexBuffer(0, falling);
			draw(pass, minecraft, "rain", 0, wet);
			draw(pass, minecraft, "snow", wet, white);
		}
	}

	private static void draw(RenderPass pass, Minecraft minecraft, String kind, int from, int count) {
		if (count == 0) return;
		AbstractTexture texture = minecraft.getTextureManager().getTexture(Identifier.withDefaultNamespace("textures/environment/" + kind + ".png"));
		pass.bindTexture("Sampler0", texture.getTextureView(), texture.getSampler());
		pass.drawIndexed(0, from * 6, count * 6, 1);
	}

	/** Kept as long as the game runs, since this version has no way to give the buffers back. */
	private void features(Minecraft minecraft) {
		buffers = new RenderBuffers(1);
		// Only for building chunks. Sodium builds them its own way and leaves the pool empty.
		SectionBufferBuilderPack chunks = buffers.sectionBufferPool().acquire();
		if (chunks != null) chunks.close();
		features = new FeatureRenderDispatcher(new SubmitNodeStorage(), minecraft.getModelManager(), buffers.bufferSource(), minecraft.getAtlasManager(), buffers.outlineBufferSource(),
				buffers.crumblingBufferSource(), minecraft.font, minecraft.gameRenderer.getGameRenderState());
	}

	private void load(RealGroundMesh mesh, GpuDevice device) {
		if (loaded.refersTo(mesh)) return;
		dropGround();
		mesh.layers.forEach((layer, ground) -> {
			vertices.put(layer, device.createBuffer(() -> "mineagen window ground", GpuBuffer.USAGE_VERTEX, staged(ground.vertices().length).put(ground.vertices()).flip()));
			if (ground.order() == null) return;
			ByteBuffer order = staged(ground.order().length * Integer.BYTES);
			order.asIntBuffer().put(ground.order());
			indices = device.createBuffer(() -> "mineagen window order", GpuBuffer.USAGE_INDEX, order);
		});
		loaded = new WeakReference<>(mesh);
	}

	private ByteBuffer staged(int bytes) {
		if (staging.capacity() < bytes) staging = ByteBuffer.allocateDirect(bytes + bytes / 4).order(ByteOrder.nativeOrder());
		return staging.clear().limit(bytes);
	}

	private void size(GpuDevice device, int width, int height) {
		if (colour != null && colour.getWidth(0) == width && colour.getHeight(0) == height) return;
		dropPicture();
		colour = device.createTexture(() -> "mineagen window", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST,
				TextureFormat.RGBA8, width, height, 1, 1);
		colourView = device.createTextureView(colour);
		depth = device.createTexture(() -> "mineagen window depth", GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_COPY_DST, TextureFormat.DEPTH32, width, height, 1, 1);
		depthView = device.createTextureView(depth);
	}

	/** The game's own night vision for a cave without a torch, in a table of our own: the player's screen keeps its own. */
	private GpuTextureView caveLight(Minecraft minecraft) {
		if (cave == null) cave = new Lightmap();
		LightmapRenderState own = minecraft.gameRenderer.getGameRenderState().lightmapRenderState, ours = new LightmapRenderState();
		ours.needsUpdate = true;
		ours.blockFactor = own.blockFactor;
		ours.blockLightTint = own.blockLightTint;
		ours.skyFactor = own.skyFactor;
		ours.skyLightColor = own.skyLightColor;
		ours.ambientColor = own.ambientColor;
		ours.brightness = own.brightness;
		ours.nightVisionColor = own.nightVisionColor;
		ours.nightVisionEffectIntensity = 1F;
		cave.render(ours);
		return cave.getTextureView();
	}

	private GpuBufferSlice fog(GpuDevice device, RealGroundState.Haze haze) {
		if (fog == null) fog = device.createBuffer(() -> "mineagen window fog", GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST, FOG_BYTES);
		ByteBuffer bytes = staged(FOG_BYTES);
		bytes.putFloat(haze.colour().x).putFloat(haze.colour().y).putFloat(haze.colour().z).putFloat(1F)
				.putFloat(haze.airStart()).putFloat(haze.airEnd()).putFloat(haze.landStart()).putFloat(haze.landEnd());
		while (bytes.hasRemaining()) bytes.putFloat(NEVER);
		device.createCommandEncoder().writeToBuffer(fog.slice(), bytes.flip());
		return fog.slice(0, FOG_USED);
	}

	private void submit(RealGroundState state, Minecraft minecraft, SubmitNodeStorage bodies) {
		Vec3 camera = state.camera();
		CameraRenderState eye = new CameraRenderState();
		eye.pos = camera;
		eye.blockPos = BlockPos.containing(camera);
		eye.initialized = true;
		eye.xRot = 30F;
		eye.yRot = state.yaw();
		eye.viewRotationMatrix.set(state.view());
		eye.projectionMatrix.set(state.flat());
		eye.orientation.set(state.view().getNormalizedRotation(new Quaternionf()).conjugate());
		PoseStack pose = new PoseStack();
		for (EntityRenderState body : state.bodies()) {
			minecraft.getEntityRenderDispatcher().submit(body, eye, body.x - camera.x, body.y - camera.y, body.z - camera.z, pose, bodies);
		}
		for (BlockEntityRenderState chest : state.chests()) {
			pose.pushPose();
			at(pose, chest.blockPos, camera);
			minecraft.getBlockEntityRenderDispatcher().submit(chest, pose, bodies, eye);
			pose.popPose();
		}
		RealGroundSpecks.submit(state, pose, bodies, false);
		if (state.cracked() == null) return;
		BlockStateModel model = minecraft.getModelManager().getBlockStateModelSet().get(state.crackedBlock());
		pose.pushPose();
		at(pose, state.cracked(), camera);
		bodies.submitBreakingBlockModel(pose, model, state.crackedBlock().getSeed(state.cracked()), state.crack());
		pose.popPose();
	}

	private static void at(PoseStack pose, BlockPos pos, Vec3 camera) {
		pose.translate(pos.getX() - camera.x, pos.getY() - camera.y, pos.getZ() - camera.z);
	}

	/** A pass of our own: the game's one for these layers draws only into the level's own picture. */
	private void ground(RealGroundState state, GpuDevice device, GpuTextureView atlas, GpuBufferSlice place, ChunkSectionLayer... layers) {
		try (RenderPass pass = device.createCommandEncoder().createRenderPass(() -> "mineagen window ground", colourView, OptionalInt.empty(), depthView, OptionalDouble.empty())) {
			RenderSystem.bindDefaultUniforms(pass);
			pass.setUniform("ChunkSection", place);
			pass.bindTexture("Sampler0", atlas, sampler);
			pass.bindTexture("Sampler2", light, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
			for (ChunkSectionLayer layer : layers) {
				RealGroundMesh.Layer ground = state.mesh().layers.get(layer);
				if (ground == null) continue;
				int count = ground.quads() * 6;
				pass.setPipeline(layer.pipeline());
				pass.setVertexBuffer(0, vertices.get(layer));
				if (ground.order() != null) {
					pass.setIndexBuffer(indices, VertexFormat.IndexType.INT);
				} else {
					RenderSystem.AutoStorageIndexBuffer quads = RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS);
					pass.setIndexBuffer(quads.getBuffer(count), quads.type());
				}
				pass.drawIndexed(0, 0, count, 1);
			}
		}
	}

	private static GpuBufferSlice place(RealGroundState state, GpuTextureView atlas) {
		BlockPos origin = state.mesh().origin;
		return RenderSystem.getDynamicUniforms().writeChunkSections(new ChunkSectionInfo(state.view(), origin.getX(), origin.getY(), origin.getZ(), 1F, atlas.getWidth(0), atlas.getHeight(0)))[0];
	}

	/** Opaque: the see-through edges of leaves in the picture must not let the page behind it shine through. */
	@Override
	protected void blitTexture(RealGroundState state, GuiRenderState gui) {
		gui.addBlitToCurrentLayer(new BlitRenderState(RenderPipelines.GUI_OPAQUE_TEXTURED_BACKGROUND,
				TextureSetup.singleTexture(colourView, RenderSystem.getSamplerCache().getRepeat(FilterMode.NEAREST)),
				state.pose(), state.x0(), state.y0(), state.x1(), state.y1(), 0F, 1F, 1F, 0F, -1, state.scissorArea(), null));
	}

	private void dropGround() {
		vertices.values().forEach(GpuBuffer::close);
		vertices.clear();
		if (indices != null) indices.close();
		indices = null;
		loaded = new WeakReference<>(null);
	}

	private void dropPicture() {
		if (colourView != null) colourView.close();
		if (colour != null) colour.close();
		if (depthView != null) depthView.close();
		if (depth != null) depth.close();
		colour = null;
		colourView = null;
		depth = null;
		depthView = null;
	}

	/** The memory of a window nobody looks at; the few small parts left over are kept for the next one. */
	private void letGo() {
		weather = null;
		if (falling != null) falling.close();
		falling = null;
		dropGround();
		dropPicture();
		staging = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder());
	}

	@Override
	public void close() {
		super.close();
		letGo();
		if (fog != null) fog.close();
		if (globals != null) globals.close();
		if (sampler != null) sampler.close();
		if (cave != null) cave.close();
		projection.close();
	}

	/** The part of a tick gone by, in the shape this version asks for. */
	private record Partial(float part) implements DeltaTracker {
		@Override
		public float getGameTimeDeltaTicks() {
			return part;
		}

		@Override
		public float getGameTimeDeltaPartialTick(boolean ignoreFrozenGame) {
			return part;
		}

		@Override
		public float getRealtimeDeltaTicks() {
			return part;
		}
	}
}
