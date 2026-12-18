package dev.agaminggod.mineagen.server.fixture;

/**
 * Pure-JDK runtime flag indicating whether the test-only warm fixture host is active in this JVM.
 * Kept separate from {@link FixtureServerHost} so standalone classes like {@code DurableActionJournal}
 * can query it without pulling Minecraft classes onto minimal verification classpaths.
 */
public final class FixtureHostState {
	private static volatile boolean active;

	private FixtureHostState() {}

	public static boolean isActive() {
		return active;
	}

	static void setActive(boolean value) {
		active = value;
	}
}
