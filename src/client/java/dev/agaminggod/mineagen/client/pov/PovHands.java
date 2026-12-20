package dev.agaminggod.mineagen.client.pov;

/**
 * Smoothed look for the agent's first-person hands, kept like LocalPlayer's xBob/yBob (half the gap per tick).
 * Yaw is unwrapped so a view crossing 180 degrees never jolts the hands.
 */
public final class PovHands {
	private static final float CHASE = 0.5F;
	private boolean seeded;
	private float xBob;
	private float yBob;
	private float xBobO;
	private float yBobO;

	/** The first tick after a reset seeds the bob. */
	public void tick(float pitch, float yaw) {
		if (!Float.isFinite(pitch) || !Float.isFinite(yaw)) return;
		if (!seeded) {
			xBob = xBobO = pitch;
			yBob = yBobO = yaw;
			seeded = true;
			return;
		}
		xBobO = xBob;
		yBobO = yBob;
		xBob += (pitch - xBob) * CHASE;
		yBob += PovLook.wrapDegrees(yaw - yBob) * CHASE;
	}

	public float xBob(float partialTick) {
		return xBobO + (xBob - xBobO) * partialTick;
	}

	public float yBob(float partialTick) {
		return yBobO + (yBob - yBobO) * partialTick;
	}

	/** On the bob's unwrapped scale, so {@code viewYaw - yBob} is the short way round. */
	public float viewYaw(float partialTick, float actualYaw) {
		float bob = yBob(partialTick);
		return bob + PovLook.wrapDegrees(actualYaw - bob);
	}

	public boolean seeded() {
		return seeded;
	}

	public void reset() {
		seeded = false;
		xBob = yBob = xBobO = yBobO = 0.0F;
	}
}
