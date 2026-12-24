package dev.agaminggod.mineagen.client.gui.ground;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.Arrays;
import net.minecraft.client.renderer.block.BlockStateModelSet;

/**
 * One finished picture of the ground: {@link #real} for the game's own renderer or, where that can't draw, flat quads in
 * screen pixels round the bot's feet, each corner with its nearness.
 */
public final class GroundMesh {
	/** Pixels of the picture's own depth for one block nearer to the camera; its range is 1,000 either way, whatever the window's size. */
	public static final float DEPTH = 8F;

	/** Quads drawn the same way. Five numbers a corner: x, y, nearness, u, v; x, y and nearness in screen pixels. */
	public static final class Part {
		float[] places;
		int[] colours;
		int corners;

		Part(int room) {
			places = new float[room * 5];
			colours = new int[room];
		}

		void corner(float x, float y, float near, float u, float v, int colour) {
			if (corners == colours.length) {
				colours = Arrays.copyOf(colours, corners * 2);
				places = Arrays.copyOf(places, places.length * 2);
			}
			int at = corners * 5;
			places[at] = x;
			places[at + 1] = y;
			places[at + 2] = near;
			places[at + 3] = u;
			places[at + 4] = v;
			colours[corners++] = colour;
		}

		public boolean empty() {
			return corners == 0;
		}
	}

	final GroundCells cells;
	final GroundCamera camera;
	final float edge;
	final GroundLight light;
	/** Which land far below it holds, 0 for none. */
	final long far;
	/** The block models it was drawn from; a resource pack brings new ones. */
	final BlockStateModelSet models;
	RealGroundMesh real;
	/** How high the land lies where the sky begins, for {@link RealGroundSky}. */
	float horizon = Float.NaN;
	/** Full blocks and plants. Colours are already multiplied by their own alpha, which is what the far haze leaves of them. */
	public final Part solid = new Part(256);
	/** Water, ice and coloured glass, back to front, to blend over the rest. */
	public final Part clear = new Part(256);

	GroundMesh(GroundCells cells, GroundCamera camera, float edge, GroundLight light, long far, BlockStateModelSet models) {
		this.cells = cells;
		this.camera = camera;
		this.edge = edge;
		this.light = light;
		this.far = far;
		this.models = models;
	}

	/** In a cave under the sky's world the far end is darkness; anywhere else it is the haze. */
	boolean dark() {
		return cells.indoors && cells.level != null && cells.level.dimensionType().hasSkyLight();
	}

	int quads() {
		return (solid.corners + clear.corners) / 4;
	}

	public void write(Part part, PoseStack.Pose pose, VertexConsumer buffer, float originY) {
		float deep = -DEPTH / edge;
		for (int i = 0, at = 0; i < part.corners; i++, at += 5) {
			buffer.addVertex(pose, part.places[at], part.places[at + 1] + originY, part.places[at + 2] * deep)
					.setUv(part.places[at + 3], part.places[at + 4]).setColor(part.colours[i]);
		}
	}
}
