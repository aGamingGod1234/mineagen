package dev.agaminggod.mineagen.client.gui.ground;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.level.dimension.DimensionType;
import org.joml.Vector4f;

/**
 * The sky over the far end of the land, from the haze there up to its own blue. A window shows it only from high above
 * the land. It is a stack of level strips, each one step of colour, so it needs no shader and costs nothing elsewhere.
 */
public final class RealGroundSky {
	/** How far above the land's end the sky has its own colour, in blocks on the screen. */
	private static final float RISE = 8F;

	/** One strip, right across the picture; {@code y} counts pixels from its lower edge. */
	public record Strip(int y, int height, Vector4f colour) {
	}

	private RealGroundSky() {
	}

	/** The strips of a picture {@code height} pixels high whose feet line lies {@code feet} pixels up, for a camera at {@code cameraY}. */
	static List<Strip> over(GroundMesh shown, GroundLight light, double cameraY, int height, float feet, float edge) {
		GroundFar far = shown.real.blocks.far;
		if (far == null || far.level().dimensionType().skybox() != DimensionType.Skybox.OVERWORLD) return List.of();
		float end = Math.min(light.land, GroundFar.FURTHEST), land = far.heightAt(end);
		if (Float.isNaN(land)) return List.of();
		float up = end / 2 - (float) (cameraY - shown.cells.y - land) * GroundCamera.UP;
		return strips(new Vector4f(light.haze, 1F), new Vector4f(light.sky, 1F), feet + up * edge, RISE * edge, height);
	}

	/** From {@code low}, where the picture still has the haze's colour, {@code rise} pixels up to the sky's and on to the top. */
	static List<Strip> strips(Vector4f haze, Vector4f sky, float low, float rise, int height) {
		if (low >= height) return List.of();
		float most = Math.max(Math.abs(sky.x - haze.x), Math.max(Math.abs(sky.y - haze.y), Math.abs(sky.z - haze.z)));
		int steps = Math.min(Math.round(most * 255), (int) rise);
		List<Strip> strips = new ArrayList<>();
		for (int step = 1; step <= steps; step++) {
			int from = Math.max(0, Math.round(low + rise * (step - 1) / steps)), to = step == steps ? height : Math.min(height, Math.round(low + rise * step / steps));
			if (to > from) strips.add(new Strip(from, to - from, new Vector4f(haze).lerp(sky, (float) step / steps)));
		}
		return strips;
	}
}
