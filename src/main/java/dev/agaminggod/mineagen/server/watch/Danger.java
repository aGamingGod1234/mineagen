package dev.agaminggod.mineagen.server.watch;

/**
 * One real danger the truth scan found this tick. {@code key} merges readings from one source into one episode (entity
 * UUID, a projectile's shooter, or the hazard kind); {@code etaS} 0 means harming now.
 */
public record Danger(String key, String kind, String sourceType, String entityId, int[] block, double etaS, double distance, boolean targeting) {
	public Danger {
		if (key == null || kind == null || sourceType == null) throw new IllegalArgumentException("key, kind and sourceType are required");
		etaS = Double.isFinite(etaS) ? Math.max(0.0D, etaS) : Double.POSITIVE_INFINITY;
	}

	public Danger(String key, String kind, String sourceType, String entityId, int[] block, double etaS, double distance) {
		this(key, kind, sourceType, entityId, block, etaS, distance, false);
	}
}
