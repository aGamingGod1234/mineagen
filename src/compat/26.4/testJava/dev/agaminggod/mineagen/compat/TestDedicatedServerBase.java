package dev.agaminggod.mineagen.compat;

import net.minecraft.server.dedicated.DedicatedServer;

/** A DedicatedServer a fixture builds without a world (26.3 and 26.4 constructor). */
public abstract class TestDedicatedServerBase extends DedicatedServer {
	protected TestDedicatedServerBase() {
		super(null, null, null, null, java.util.Optional.empty(), null, null, null, null, null);
	}
}
