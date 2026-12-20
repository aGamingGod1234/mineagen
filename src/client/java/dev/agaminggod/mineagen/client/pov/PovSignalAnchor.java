package dev.agaminggod.mineagen.client.pov;

import dev.agaminggod.mineagen.compat.McEntityTypes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.Level;

/** The camera's stand-in while the agent is out of view: one client-only marker at the agent's last eye position. */
final class PovSignalAnchor {
	/**
	 * Since 26.2 only a server level hands out entity IDs, so a client-built marker keeps ID 0 and {@code getId()} throws.
	 * Server IDs are positive, so a fixed negative ID never matches a real entity.
	 */
	static final int ENTITY_ID = -0x4D41;

	private Marker marker;

	/** Created on first loss and reused until discarded; null if none can be made. */
	Entity hold(Level level, double x, double eyeY, double z, float yaw, float pitch) {
		if (marker != null && !marker.isRemoved() && marker.level() == level) return marker;
		discard();
		// Never added to the level: the client level has no entity insertion, and the camera only needs a position.
		Marker created = McEntityTypes.MARKER.create(level, EntitySpawnReason.COMMAND);
		if (created == null) return null;
		created.setId(ENTITY_ID);
		created.snapTo(x, eyeY, z, yaw, pitch);
		marker = created;
		return created;
	}

	Entity current() {
		return marker;
	}

	void discard() {
		if (marker == null) return;
		marker.remove(Entity.RemovalReason.DISCARDED);
		marker = null;
	}
}
