package dev.agaminggod.mineagen.client.gui.ground;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.Arrays;
import net.minecraft.client.renderer.block.BlockStateModelSet;

/**
 * One finished picture of the ground: {@link #real} for the game's own renderer or, where that can't draw, flat quads in
 * screen pixels round the bot's feet, back to front.
 */
public final class GroundMesh {
	final GroundCells cells;
	final GroundCamera camera;
	final float edge;
	final int day;
	/** The block models it was drawn from; a resource pack brings new ones. */
	final BlockStateModelSet models;
	RealGroundMesh real;
	float[] places = new float[1_024];
	int[] colours = new int[256];
	private int vertices;

	GroundMesh(GroundCells cells, GroundCamera camera, float edge, int day, BlockStateModelSet models) {
		this.cells = cells;
		this.camera = camera;
		this.edge = edge;
		this.day = day;
		this.models = models;
	}

	void vertex(float x, float y, float u, float v, int colour) {
		if (vertices == colours.length) {
			colours = Arrays.copyOf(colours, vertices * 2);
			places = Arrays.copyOf(places, places.length * 2);
		}
		int at = vertices * 4;
		places[at] = x;
		places[at + 1] = y;
		places[at + 2] = u;
		places[at + 3] = v;
		colours[vertices++] = colour;
	}

	int quads() {
		return vertices / 4;
	}

	public void write(PoseStack.Pose pose, VertexConsumer buffer, float originY) {
		for (int i = 0, at = 0; i < vertices; i++, at += 4) {
			buffer.addVertex(pose, places[at], places[at + 1] + originY, 0F).setUv(places[at + 2], places[at + 3]).setColor(colours[i]);
		}
	}
}
