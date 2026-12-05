package dev.agaminggod.mineagen.compat;

/**
 * Only 26.3 extracts the first-person body through LevelExtractor and asserts it is an avatar; this target draws the
 * arm from the agent directly, so there is nothing to check.
 */
public final class PovAvatarCompatVerification {
	private PovAvatarCompatVerification() {
	}

	public static int verify() {
		return 0;
	}
}
