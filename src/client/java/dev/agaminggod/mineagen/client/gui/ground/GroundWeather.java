package dev.agaminggod.mineagen.client.gui.ground;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.agaminggod.mineagen.client.compat.TexturedQuads;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.Heightmap;
import org.joml.Matrix3x2f;

/**
 * Rain and snow round the bot, falling as in the game: one strip a block wide over every column, down to the first
 * thing that stops it, at the game's own speeds. Nothing is worked out while the sky is dry.
 */
final class GroundWeather {
	private static final Identifier RAIN = Identifier.withDefaultNamespace("textures/environment/rain.png");
	private static final Identifier SNOW = Identifier.withDefaultNamespace("textures/environment/snow.png");
	/** Ticks between two looks at where the rain stops. */
	private static final int LOOK_EVERY = 20;
	/** Six numbers a strip: blocks to the right, blocks down the picture, bottom, speed or drift, phase, and how strong it is. */
	private static final int PARTS = 6;

	private BlockPos centre;
	private GroundCamera camera;
	private long lookedAt;
	private Strips rain = Strips.NONE;
	private Strips snow = Strips.NONE;

	private record Strips(float[] parts, int count) {
		static final Strips NONE = new Strips(new float[0], 0);
	}

	/** {@code middle} and {@code feet} are where the picture's own middle block lies on the screen, {@code edge} one block edge there. */
	void draw(GuiRenderState gui, Matrix3x2f pose, ScreenRectangle window, ClientLevel level, GroundMesh shown, float middle, float feet, float edge, float partial) {
		float falling = level.getRainLevel(partial);
		if (falling <= 0 || shown.cells.indoors) return;
		long now = level.getGameTime();
		BlockPos at = new BlockPos(shown.cells.x, shown.cells.y, shown.cells.z);
		if (!at.equals(centre) || camera != shown.camera || now < lookedAt || now - lookedAt >= LOOK_EVERY) {
			centre = at;
			camera = shown.camera;
			lookedAt = now;
			look(level);
		}
		int colour = shown.light.colour(LightCoordsUtil.FULL_SKY) & 0xFFFFFF;
		float time = (now & 131071L) + partial;
		if (rain.count > 0) {
			Strips strips = rain;
			gui.addGuiElement(TexturedQuads.of(RAIN, window, buffer -> strips(buffer, pose, strips, window, middle, feet, edge, falling, colour, time, false)));
		}
		if (snow.count > 0) {
			Strips strips = snow;
			gui.addGuiElement(TexturedQuads.of(SNOW, window, buffer -> strips(buffer, pose, strips, window, middle, feet, edge, falling, colour, time, true)));
		}
	}

	private void look(ClientLevel level) {
		int reach = Minecraft.getInstance().options.weatherRadius().get();
		int most = (2 * reach + 1) * (2 * reach + 1);
		float[] wet = new float[most * PARTS], white = new float[most * PARTS];
		int rains = 0, snows = 0;
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		RandomSource random = RandomSource.create(0L);
		for (int dz = -reach; dz <= reach; dz++) for (int dx = -reach; dx <= reach; dx++) {
			int x = centre.getX() + dx, z = centre.getZ() + dz, bottom = Math.max(-reach, level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) - centre.getY());
			if (bottom >= reach) continue;
			Biome.Precipitation kind = level.getBiome(pos.set(x, centre.getY(), z)).value().getPrecipitationAt(pos, level.getSeaLevel());
			if (kind == Biome.Precipitation.NONE) continue;
			random.setSeed(x * x * 3121 + x * 45238971 ^ z * z * 418711 + z * 13761);
			boolean flakes = kind == Biome.Precipitation.SNOW;
			float[] into = flakes ? white : wet;
			int slot = (flakes ? snows++ : rains++) * PARTS;
			float a = camera.a(dx, dz), b = camera.b(dx, dz), far = Math.min(1F, (dx * dx + dz * dz) / (float) (reach * reach));
			into[slot] = (a - b) * GroundCamera.ACROSS;
			into[slot + 1] = (a + b) * GroundCamera.DOWN;
			into[slot + 2] = bottom;
			into[slot + 3] = flakes ? (float) random.nextGaussian() : 3 + random.nextFloat();
			into[slot + 4] = flakes ? random.nextFloat() : x * x * 3121 + x * 45238971 + z * z * 418711 + z * 13761 & 0xFF;
			into[slot + 5] = (flakes ? .8F : 1F) * (1 - far) + .5F * far;
		}
		rain = new Strips(wet, rains);
		snow = new Strips(white, snows);
	}

	private static void strips(VertexConsumer buffer, Matrix3x2f pose, Strips strips, ScreenRectangle window, float middle, float feet, float edge, float falling, int light, float time, boolean flakes) {
		for (int at = 0; at < strips.count * PARTS; at += PARTS) {
			float[] parts = strips.parts;
			float x0 = middle + (parts[at] - .5F) * edge, x1 = x0 + edge;
			float low = feet + (parts[at + 1] - parts[at + 2] * GroundCamera.UP) * edge;
			if (x1 <= window.left() || x0 >= window.right() || low <= window.top()) continue;
			// Only what the window shows of the strip; a block of height is a quarter of the texture.
			float y0 = window.top(), y1 = Math.min(low, window.bottom()), perPixel = .25F / (GroundCamera.UP * edge);
			float fall = flakes ? -(time % 512F) / 512F + parts[at + 4] * 7.31F : -(time + parts[at + 4]) / 32F * parts[at + 3] % 32F;
			float u = flakes ? parts[at + 4] + time * .01F * parts[at + 3] % 1F : 0F;
			float v0 = fall - (low - y0) * perPixel, v1 = fall - (low - y1) * perPixel;
			int colour = Math.round(parts[at + 5] * falling * 255F) << 24 | light;
			buffer.addVertexWith2DPose(pose, x0, y0).setUv(u, v0).setColor(colour);
			buffer.addVertexWith2DPose(pose, x0, y1).setUv(u, v1).setColor(colour);
			buffer.addVertexWith2DPose(pose, x1, y1).setUv(u + 1F, v1).setColor(colour);
			buffer.addVertexWith2DPose(pose, x1, y0).setUv(u + 1F, v0).setColor(colour);
		}
	}
}
