package dev.agaminggod.mineagen.client.compat;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCopy;

/** What the game's section mesher reads, holding no blocks: whoever extends it answers for every one. */
public abstract class WindowRegion extends RenderSectionRegion {
	protected WindowRegion(ClientLevel level) {
		super(level, 0, 0, 0, new SectionCopy[0]);
	}
}
