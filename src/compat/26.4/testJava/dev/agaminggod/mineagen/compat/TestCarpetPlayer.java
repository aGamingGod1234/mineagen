package dev.agaminggod.mineagen.compat;

import carpet.fakes.ServerPlayerInterface;

/** What Carpet adds to every player, for fixtures that run without its mixins; 26.4 asks four things more. */
public interface TestCarpetPlayer extends ServerPlayerInterface {
	@Override default long getMenuGeneration() { return 0; }
	@Override default boolean isClosingMenu() { return false; }
	@Override default void setPendingShadow() { }
	@Override default boolean isPendingShadow() { return false; }
}
