package dev.agaminggod.mineagen.client.compat;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.platform.IconSet;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.textures.GpuTexture;
import dev.agaminggod.mineagen.client.compat.mixin.LevelRendererProgressAccessor;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ServerboundSignUpdatePacket;
import net.minecraft.server.packs.resources.IoSupplier;
import net.minecraft.world.entity.player.Player;

public final class McClientCompat {
	private McClientCompat() {
	}

	/** Where this version keeps the switch that lets a world's host use operator commands. */
	public static String allowCheats(boolean hardcore) {
		return "Press Esc, Open to LAN, turn on Allow Cheats and start it.";
	}

	public static final InputConstants.Type KEYBOARD = InputConstants.Type.KEYSYM;

	/** Before 26.3 the HUD blinks the hearts while invulnerableTime is positive. */
	public static int damageBlinkTicks(Player player) {
		return player.invulnerableTime;
	}

	public static void setDamageBlinkTicks(Player player, int ticks) {
		player.invulnerableTime = ticks;
	}

	public static BlockPos signPosition(ServerboundSignUpdatePacket packet) {
		return packet.getPos();
	}

	public static boolean signFrontText(ServerboundSignUpdatePacket packet) {
		return packet.isFrontText();
	}

	public static List<String> signLines(ServerboundSignUpdatePacket packet) {
		return java.util.Arrays.asList(packet.getLines());
	}

	public static List<IoSupplier<InputStream>> windowIcons() throws IOException {
		return IconSet.RELEASE.getStandardIcons(Minecraft.getInstance().getVanillaPackResources());
	}

	public static final int TEXTURE_USAGE_COPY_SRC = GpuTexture.USAGE_COPY_SRC;

	public static GpuBuffer createReadbackBuffer(GpuDevice device, String label, long bytes) {
		return device.createBuffer(() -> label, GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST, bytes);
	}


	public static net.minecraft.client.gui.screens.Screen screen(net.minecraft.client.Minecraft client) {
		return client.screen;
	}

	/** Opens chat as the chat key does, or as the command key does (a leading slash). */
	public static void openChat(net.minecraft.client.Minecraft client, boolean command) {
		client.openChatScreen(command ? net.minecraft.client.gui.components.ChatComponent.ChatMethod.COMMAND : net.minecraft.client.gui.components.ChatComponent.ChatMethod.MESSAGE);
	}

	public static void setScreen(net.minecraft.client.Minecraft client, net.minecraft.client.gui.screens.Screen screen) {
		client.setScreen(screen);
	}

	public static net.minecraft.client.gui.screens.Overlay overlay(net.minecraft.client.Minecraft client) {
		return client.getOverlay();
	}

	public static void overlayMessage(net.minecraft.client.Minecraft client, net.minecraft.network.chat.Component message, boolean animate) {
		client.gui.setOverlayMessage(message, animate);
	}

	public static net.minecraft.client.Camera mainCamera(net.minecraft.client.Minecraft client) {
		return client.gameRenderer.getMainCamera();
	}

	public static net.minecraft.client.renderer.state.GameRenderState gameRenderState(net.minecraft.client.Minecraft client) {
		return client.gameRenderer.getGameRenderState();
	}

	public static net.minecraft.client.renderer.RenderBuffers renderBuffers(net.minecraft.client.Minecraft client) {
		return client.renderBuffers();
	}

	// Plan item icons: a private dispatcher and atlas, so the icon pass never consumes or draws game submissions.

	public static net.minecraft.client.renderer.feature.FeatureRenderDispatcher iconFeatures(net.minecraft.client.Minecraft client) {
		var buffers = client.renderBuffers();
		return new net.minecraft.client.renderer.feature.FeatureRenderDispatcher(new net.minecraft.client.renderer.SubmitNodeStorage(),
				client.getModelManager(), buffers.bufferSource(), client.getAtlasManager(), buffers.outlineBufferSource(),
				buffers.crumblingBufferSource(), client.font, gameRenderState(client));
	}

	/** 26.1's atlas submits into the dispatcher's storage and draws through the game buffer source, like GuiRenderer's. */
	public static net.minecraft.client.gui.render.GuiItemAtlas iconAtlas(net.minecraft.client.Minecraft client,
			net.minecraft.client.renderer.feature.FeatureRenderDispatcher features, int textureSize, int slotSize) {
		return new net.minecraft.client.gui.render.GuiItemAtlas(features.getSubmitNodeStorage(), features,
				client.renderBuffers().bufferSource(), textureSize, slotSize);
	}

	public static void readMapped(GpuBuffer buffer, java.util.function.Consumer<java.nio.ByteBuffer> reader) {
		try (var mapped = com.mojang.blaze3d.systems.RenderSystem.getDevice().createCommandEncoder().mapBuffer(buffer, true, false)) {
			reader.accept(mapped.data());
		}
	}

	/** Who is how far with digging which block; the level keeps it since 26.2, its renderer before. */
	public static it.unimi.dsi.fastutil.longs.Long2ObjectMap<java.util.SortedSet<net.minecraft.server.level.BlockDestructionProgress>> destructionProgress(net.minecraft.client.multiplayer.ClientLevel level) {
		return ((LevelRendererProgressAccessor) Minecraft.getInstance().levelRenderer).mineagen$destructionProgress();
	}

	/** Whether a boss in sight draws the game's haze in, as the Ender Dragon does. */
	public static boolean bossHaze(net.minecraft.client.Minecraft client) {
		return client.gui.getBossOverlay().shouldCreateWorldFog();
	}

	public static final com.mojang.blaze3d.pipeline.RenderPipeline GUI_TEXTURED = net.minecraft.client.renderer.RenderPipelines.GUI_TEXTURED;

	public static boolean visible(net.minecraft.client.gui.components.AbstractWidget widget) {
		return widget.visible;
	}

	public static void setVisible(net.minecraft.client.gui.components.AbstractWidget widget, boolean visible) {
		widget.visible = visible;
	}

	/** Draws one widget by hand; from 26.4 it reads the mouse from {@code graphics}. */
	public static void draw(net.minecraft.client.gui.components.AbstractWidget widget, net.minecraft.client.gui.GuiGraphicsExtractor graphics,
			int mouseX, int mouseY, float partialTick) {
		widget.extractRenderState(graphics, mouseX, mouseY, partialTick);
	}

	public static <T extends net.minecraft.world.entity.Entity> void registerRenderer(net.minecraft.world.entity.EntityType<T> type,
			net.minecraft.client.renderer.entity.EntityRendererProvider<T> renderer) {
		net.fabricmc.fabric.api.client.rendering.v1.EntityRendererRegistry.register(type, renderer);
	}

	/** Remembers the scissor that render types share, for a pass that changes it; run the result to put it back. */
	public static Runnable keepScissor() {
		var scissor = com.mojang.blaze3d.systems.RenderSystem.getScissorStateForRenderTypeDraws();
		boolean enabled = scissor.enabled();
		int x = scissor.x(), y = scissor.y(), width = scissor.width(), height = scissor.height();
		return () -> {
			if (enabled) com.mojang.blaze3d.systems.RenderSystem.enableScissorForRenderTypeDraws(x, y, width, height);
			else com.mojang.blaze3d.systems.RenderSystem.disableScissorForRenderTypeDraws();
		};
	}

	/** Copies a square of {@code texture} into {@code buffer}; {@code ready} runs once the copy can be read. */
	public static void copyToBuffer(GpuDevice device, GpuTexture texture, GpuBuffer buffer, int x, int y, int size, Runnable ready) {
		device.createCommandEncoder().copyTextureToBuffer(texture, buffer, 0, ready, 0, x, y, size, size);
	}

	/** How bright the game's block shading leaves one corner, as a grey. */
	public static int shade(com.mojang.blaze3d.vertex.QuadInstance quad, int corner) {
		return quad.getColor(corner);
	}

	/** Lets the game's water code write the faces of one fluid block into the consumer that {@code into} gives for a layer. */
	public static void fluidFaces(net.minecraft.client.renderer.block.FluidRenderer fluids, net.minecraft.client.renderer.block.BlockAndTintGetter level, net.minecraft.core.BlockPos pos,
			java.util.function.Function<net.minecraft.client.renderer.chunk.ChunkSectionLayer, com.mojang.blaze3d.vertex.VertexConsumer> into,
			net.minecraft.world.level.block.state.BlockState state, net.minecraft.world.level.material.FluidState fluid) {
		fluids.tesselate(level, pos, into::apply, state, fluid);
	}
}
