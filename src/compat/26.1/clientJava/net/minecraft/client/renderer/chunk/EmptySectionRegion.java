package net.minecraft.client.renderer.chunk;

import net.minecraft.client.multiplayer.ClientLevel;

/** Ours, not the game's: 26.1 lets only its own package make a section region. An access widener would change every build's copy of the game. */
public abstract class EmptySectionRegion extends RenderSectionRegion {
	protected EmptySectionRegion(ClientLevel level) {
		super(level, 0, 0, 0, new SectionCopy[0]);
	}
}
