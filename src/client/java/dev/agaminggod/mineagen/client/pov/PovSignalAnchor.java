package dev.agaminggod.mineagen.client.pov;

import dev.agaminggod.mineagen.compat.McEntityTypes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.Level;

/**
 * The camera's stand-in while the agent is out of view: one client-only marker held at the agent's last eye position,
 * reused while the signal stays lost and dropped when the agent returns or the view ends.
 */
final class PovSignalAnchor {
	/**
	 * Since 26.2 only a server level hands out entity IDs, so a marker built on the client level keeps the "unassigned"
	 * ID 0 and {@code getId()} throws; a minimap that read the camera's ID crashed the client. Server IDs are positive,
	 * so a fixed negative ID can never be mistaken for a real entity.
	 */
	static final int ENTITY_ID = -0x4D41;

	private Marker marker;

	/** The marker for this level, created on first loss and reused until it is discarded. Null if none can be made. */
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
