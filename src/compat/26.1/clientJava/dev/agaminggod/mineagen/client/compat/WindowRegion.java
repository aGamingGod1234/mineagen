package dev.agaminggod.mineagen.client.compat;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.EmptySectionRegion;

/** What the game's section mesher reads, holding no blocks: whoever extends it answers for every one. */
public abstract class WindowRegion extends EmptySectionRegion {
	protected WindowRegion(ClientLevel level) {
		super(level);
	}
}
