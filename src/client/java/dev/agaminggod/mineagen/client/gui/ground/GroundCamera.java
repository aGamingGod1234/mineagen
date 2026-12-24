package dev.agaminggod.mineagen.client.gui.ground;

/** The four corners the window can look from. {@code a} runs down to the right of the picture, {@code b} down to the left. */
enum GroundCamera {
	SOUTH_EAST(1, 0, 0, 1),
	SOUTH_WEST(0, 1, -1, 0),
	NORTH_WEST(-1, 0, 0, -1),
	NORTH_EAST(0, -1, 1, 0);

	/** Screen units of one block edge, seen from 30 degrees above. */
	static final float ACROSS = 0.70711F;
	static final float DOWN = 0.35355F;
	static final float UP = 0.86603F;

	final int ax;
	final int az;
	final int bx;
	final int bz;

	GroundCamera(int ax, int az, int bx, int bz) {
		this.ax = ax;
		this.az = az;
		this.bx = bx;
		this.bz = bz;
	}

	int x(int a, int b) {
		return a * ax + b * bx;
	}

	int z(int a, int b) {
		return a * az + b * bz;
	}

	float a(float x, float z) {
		return x * ax + z * az;
	}

	float b(float x, float z) {
		return x * bx + z * bz;
	}
}
