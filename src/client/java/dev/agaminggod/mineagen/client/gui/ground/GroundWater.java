package dev.agaminggod.mineagen.client.gui.ground;

import com.mojang.blaze3d.vertex.VertexConsumer;

/** Collects the four-cornered faces the game's water code makes, and hands each on when its last corner is in. */
final class GroundWater implements VertexConsumer {
	interface Faces {
		void face(float[] x, float[] y, float[] z, float[] u, float[] v, int[] colour, int[] light);
	}

	private final Faces faces;
	private final float[] x = new float[4];
	private final float[] y = new float[4];
	private final float[] z = new float[4];
	private final float[] u = new float[4];
	private final float[] v = new float[4];
	private final int[] colour = new int[4];
	private final int[] light = new int[4];
	private int corner = -1;

	GroundWater(Faces faces) {
		this.faces = faces;
	}

	@Override
	public VertexConsumer addVertex(float px, float py, float pz) {
		if (corner == 3) finish();
		corner++;
		x[corner] = px;
		y[corner] = py;
		z[corner] = pz;
		return this;
	}

	/** Call once after each block. */
	void finish() {
		if (corner == 3) faces.face(x, y, z, u, v, colour, light);
		corner = -1;
	}

	@Override
	public VertexConsumer setColor(int red, int green, int blue, int alpha) {
		return setColor(alpha << 24 | red << 16 | green << 8 | blue);
	}

	@Override
	public VertexConsumer setColor(int argb) {
		colour[corner] = argb;
		return this;
	}

	@Override
	public VertexConsumer setUv(float pu, float pv) {
		u[corner] = pu;
		v[corner] = pv;
		return this;
	}

	@Override
	public VertexConsumer setUv1(int first, int second) {
		return this;
	}

	@Override
	public VertexConsumer setUv2(int block, int sky) {
		light[corner] = block & 0xFFFF | sky << 16;
		return this;
	}

	/** Only the newest game version asks for this one. */
	public VertexConsumer setUv3(float first, float second) {
		return this;
	}

	@Override
	public VertexConsumer setNormal(float nx, float ny, float nz) {
		return this;
	}

	@Override
	public VertexConsumer setLineWidth(float width) {
		return this;
	}
}
