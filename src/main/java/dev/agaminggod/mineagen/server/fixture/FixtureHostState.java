package dev.agaminggod.mineagen.server.fixture;

/** Whether the test-only warm fixture host is active; pure JDK so classes can read it without Minecraft on the classpath. */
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
