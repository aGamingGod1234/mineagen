package dev.agaminggod.mineagen.client.pov;

/** Spectate free look: while sneak is held the camera takes its rotation from the mouse, then eases back on release. */
public final class PovFreeLook {
	public enum Mode { LOCKED, FREE, RETURNING }

	/** Long enough to read as a glide, short enough to feel like a release. */
	public static final long RETURN_NANOS = 200_000_000L;
	private static Mode mode = Mode.LOCKED;
	private static float yaw;
	private static float pitch;
	private static float fromYaw;
	private static float fromPitch;
	private static long returnStart;
	private static boolean shown;
	private static float shownYaw;
	private static float shownPitch;

	private PovFreeLook() {
	}

	/** Pressing starts from what the camera last showed, so grabbing mid-return continues from there. */
	public static void hold(boolean wanted, long now) {
		if (wanted) {
			if (mode == Mode.FREE) return;
			if (!shown) return;
			yaw = shownYaw;
			pitch = shownPitch;
			mode = Mode.FREE;
		} else if (mode == Mode.FREE) {
			fromYaw = yaw;
			fromPitch = pitch;
			returnStart = now;
			mode = Mode.RETURNING;
		}
	}

	/** Same scale as Entity.turn; ignored unless free look is held. */
	public static boolean turn(double dx, double dy) {
		if (mode != Mode.FREE) return false;
		if (!Double.isFinite(dx) || !Double.isFinite(dy)) return true;
		yaw = PovLook.wrapDegrees(yaw + (float) dx * PovLook.TURN_SCALE);
		pitch = PovLook.clampPitch(pitch + (float) dy * PovLook.TURN_SCALE);
		return true;
	}

	public static float yaw(float agentYaw, long now) {
		float result = switch (current(now)) {
			case FREE -> yaw;
			case RETURNING -> fromYaw + PovLook.wrapDegrees(agentYaw - fromYaw) * progress(now);
			case LOCKED -> agentYaw;
		};
		shownYaw = result;
		shown = true;
		return result;
	}

	public static float pitch(float agentPitch, long now) {
		float result = switch (current(now)) {
			case FREE -> pitch;
			case RETURNING -> fromPitch + (agentPitch - fromPitch) * progress(now);
			case LOCKED -> agentPitch;
		};
		shownPitch = result;
		return result;
	}

	/** The agent's hands would mislead while this is true. */
	public static boolean detached(long now) {
		return current(now) != Mode.LOCKED;
	}

	public static Mode mode(long now) {
		return current(now);
	}

	public static void reset() {
		mode = Mode.LOCKED;
		yaw = pitch = fromYaw = fromPitch = shownYaw = shownPitch = 0.0F;
		returnStart = 0L;
		shown = false;
	}

	/** Ease-out cubic: quick departure from the free view, gentle landing on the agent's. */
	static float ease(float t) {
		float clamped = Math.clamp(t, 0.0F, 1.0F);
		float inverse = 1.0F - clamped;
		return 1.0F - inverse * inverse * inverse;
	}

	private static float progress(long now) {
		return ease((float) (now - returnStart) / RETURN_NANOS);
	}

	private static Mode current(long now) {
		if (mode == Mode.RETURNING && now - returnStart >= RETURN_NANOS) mode = Mode.LOCKED;
		return mode;
	}
}
