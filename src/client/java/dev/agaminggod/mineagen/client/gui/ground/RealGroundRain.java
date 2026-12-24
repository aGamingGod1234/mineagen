package dev.agaminggod.mineagen.client.gui.ground;

import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import net.minecraft.client.renderer.WeatherEffectRenderer.ColumnInstance;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/**
 * Rain and snow as the game itself lays them out round a camera, fitted to the window: the strips reach its upper edge,
 * and from under a roof only those show that the bot sees through a door.
 */
public final class RealGroundRain {
	private RealGroundRain() {
	}

	/** The bot's eyes, round which the game lays the strips out: the feet stand on a block's edge, where the rain would jump up and down. */
	public static Vec3 eyes(RealGroundState state) {
		return state.camera().add(0, GroundWindow.EYES, 0);
	}

	/** Client thread, on the game's own list of strips for the window's camera. */
	public static void fit(RealGroundState state, WeatherRenderState rain) {
		// How high something at the bot's place is at the picture's upper edge, in blocks.
		float top = (1 - state.flat().m31()) / state.flat().m11();
		for (List<ColumnInstance> strips : List.of(rain.rainColumns, rain.snowColumns)) {
			List<ColumnInstance> fitted = strips.stream().map(strip -> fit(strip, state, top)).filter(strip -> strip.topY() > strip.bottomY()).toList();
			strips.clear();
			strips.addAll(fitted);
		}
	}

	private static ColumnInstance fit(ColumnInstance strip, RealGroundState state, float top) {
		double aside = state.view().m01() * (strip.x() + .5 - state.camera().x) + state.view().m21() * (strip.z() + .5 - state.camera().z);
		int edge = Mth.ceil(state.camera().y + (top - aside) / state.view().m11()) + 1;
		return withTop(strip, top(state.mesh().blocks.cells, strip.x(), strip.z(), strip.bottomY(), Math.max(strip.topY(), edge)));
	}

	/** The game counts the drops from the strip's upper end: moved along with it, each of them stays where it is. */
	static ColumnInstance withTop(ColumnInstance strip, int top) {
		return new ColumnInstance(strip.x(), strip.z(), strip.bottomY(), top, strip.uOffset(), strip.vOffset() + (strip.topY() - top) * .25F, strip.lightCoords());
	}

	/** How high a strip that starts at {@code bottom} goes: all the way under the sky, and as far as the bot sees it from under a roof. */
	static int top(GroundCells cells, int x, int z, int bottom, int high) {
		if (!cells.indoors) return high;
		int top = bottom;
		while (top < high && cells.open(x - cells.x, top - cells.y, z - cells.z)) top++;
		return top;
	}

	/** The four corners of every strip, rain first, as the game's own weather drawing sets them: for the versions whose drawing goes to the player's screen only. */
	public static void write(VertexConsumer to, WeatherRenderState rain, Vec3 camera) {
		for (ColumnInstance strip : rain.rainColumns) write(to, strip, camera, 1F, rain);
		for (ColumnInstance strip : rain.snowColumns) write(to, strip, camera, .8F, rain);
	}

	private static void write(VertexConsumer to, ColumnInstance strip, Vec3 camera, float strength, WeatherRenderState rain) {
		float x = (float) (strip.x() + .5 - camera.x), z = (float) (strip.z() + .5 - camera.z), away = x * x + z * z;
		int colour = ARGB.white(Mth.lerp(Math.min(away / (rain.radius * rain.radius), 1F), strength, .5F) * rain.intensity);
		// Each strip turns its face to the camera's own block.
		float acrossX = strip.x() - Mth.floor(camera.x), acrossZ = strip.z() - Mth.floor(camera.z), length = Mth.sqrt(acrossX * acrossX + acrossZ * acrossZ);
		float halfX = length == 0 ? 0 : -acrossZ / length / 2, halfZ = length == 0 ? 0 : acrossX / length / 2;
		float low = (float) (strip.bottomY() - camera.y), high = (float) (strip.topY() - camera.y);
		float u = strip.uOffset(), v0 = strip.bottomY() * .25F + strip.vOffset(), v1 = strip.topY() * .25F + strip.vOffset();
		to.addVertex(x - halfX, high, z - halfZ).setUv(u, v0).setColor(colour).setLight(strip.lightCoords());
		to.addVertex(x + halfX, high, z + halfZ).setUv(u + 1, v0).setColor(colour).setLight(strip.lightCoords());
		to.addVertex(x + halfX, low, z + halfZ).setUv(u + 1, v1).setColor(colour).setLight(strip.lightCoords());
		to.addVertex(x - halfX, low, z - halfZ).setUv(u, v1).setColor(colour).setLight(strip.lightCoords());
	}
}
