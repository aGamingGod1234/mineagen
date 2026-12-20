package dev.agaminggod.mineagen.agent.goal;

/**
 * Coordinates no Minecraft dimension can represent are refused here; a dimension's narrower build height is
 * checked live by the verifier.
 */
public final class MinecraftCoordinateBounds {
	public static final int MIN_HORIZONTAL = -30_000_000;
	public static final int MAX_HORIZONTAL_EXCLUSIVE = 30_000_000;
	public static final int MIN_BUILD_HEIGHT = -2_032;
	public static final int MAX_BUILD_HEIGHT_EXCLUSIVE = 2_032;

	private MinecraftCoordinateBounds() {
	}

	public static boolean isReachable(double x, double y, double z) {
		return Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z)
				&& x >= MIN_HORIZONTAL && x < MAX_HORIZONTAL_EXCLUSIVE
				&& z >= MIN_HORIZONTAL && z < MAX_HORIZONTAL_EXCLUSIVE
				&& y >= MIN_BUILD_HEIGHT && y < MAX_BUILD_HEIGHT_EXCLUSIVE;
	}

	public static boolean isReachable(int x, int y, int z) {
		return x >= MIN_HORIZONTAL && x < MAX_HORIZONTAL_EXCLUSIVE
				&& z >= MIN_HORIZONTAL && z < MAX_HORIZONTAL_EXCLUSIVE
				&& y >= MIN_BUILD_HEIGHT && y < MAX_BUILD_HEIGHT_EXCLUSIVE;
	}
}
