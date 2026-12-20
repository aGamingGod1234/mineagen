package dev.agaminggod.mineagen.server.runtime.reflex;

/**
 * The instincts arm on the mod side, on by default. {@code MINEAGEN_INSTINCTS} without {@code instincts} turns it off here
 * and in the coordinator; {@code -Dmineagen.instincts=true} turns this half back on, {@code =false} only with it unset.
 */
public final class Instincts {
	private static volatile Boolean override;

	private Instincts() {
	}

	public static boolean enabled() {
		Boolean forced = override;
		if (forced != null) return forced;
		return dev.agaminggod.mineagen.server.Switches.get("instincts");
	}
}
