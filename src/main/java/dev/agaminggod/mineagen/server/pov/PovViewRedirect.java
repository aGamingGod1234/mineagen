package dev.agaminggod.mineagen.server.pov;

import dev.agaminggod.mineagen.pov.PovViewAnchors;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;

/**
 * Answers "where is this player?" for the reads that decide what its client is sent, so a POV operator receives the
 * world around the agent. Only view reads are redirected: the body's chunk ticket still uses its real section
 * ({@code SectionPos.of(player)}), so its area stays loaded and it stays as vulnerable as before. Without an anchor
 * (agent offline or in another level) every helper returns the vanilla value.
 */
public final class PovViewRedirect {
	private static final LongAdder ANCHORED_VIEWER_ADDS = new LongAdder();
	private static final LongAdder ENTITY_RANGE_CHECKS = new LongAdder();

	/** Cumulative hook work, not timings or a count of packets sent. */
	public record TrackingWork(long anchoredViewerAdds, long entityRangeChecks) { }

	public static TrackingWork trackingWork() {
		return new TrackingWork(ANCHORED_VIEWER_ADDS.sum(), ENTITY_RANGE_CHECKS.sum());
	}

	private PovViewRedirect() {
	}

	/** The agent whose surroundings this player's client receives, or null when it receives its own. */
	public static ServerPlayer anchorOf(ServerPlayer player) {
		if (player == null || !PovViewAnchors.hasAnchor(player.getUUID())) return null;
		return PovViewAnchors.anchor(player).orElse(null);
	}

	public static boolean followsAnchor(ServerPlayer player) {
		return anchorOf(player) != null;
	}

	public static ChunkPos chunkAnchor(ServerPlayer player, ChunkPos fallback) {
		ServerPlayer anchor = anchorOf(player);
		return anchor == null ? fallback : anchor.chunkPosition();
	}

	public static Vec3 positionAnchor(ServerPlayer player, Vec3 fallback) {
		ServerPlayer anchor = anchorOf(player);
		if (anchor != null) ENTITY_RANGE_CHECKS.increment();
		return anchor == null ? fallback : anchor.position();
	}

	public static BlockPos blockAnchor(ServerPlayer player, BlockPos fallback) {
		ServerPlayer anchor = anchorOf(player);
		return anchor == null ? fallback : anchor.blockPosition();
	}

	public static double anchorX(ServerPlayer player, double fallback) {
		ServerPlayer anchor = anchorOf(player);
		return anchor == null ? fallback : anchor.getX();
	}

	public static double anchorY(ServerPlayer player, double fallback) {
		ServerPlayer anchor = anchorOf(player);
		return anchor == null ? fallback : anchor.getY();
	}

	public static double anchorZ(ServerPlayer player, double fallback) {
		ServerPlayer anchor = anchorOf(player);
		return anchor == null ? fallback : anchor.getZ();
	}

	/**
	 * True when {@code entity} is the agent this viewer's camera sits on. The client binds its camera to that entity,
	 * so it must be sent even where vanilla would hide it (a spectator-mode agent from a non-spectator viewer).
	 */
	public static boolean isAnchorOf(ServerPlayer viewer, Entity entity) {
		if (!(entity instanceof ServerPlayer)) return false;
		return anchorOf(viewer) == entity;
	}

	/** The nearer of body and agent: an explosion packet also carries the knockback the body's client applies. */
	public static double nearestDistanceSqr(ServerPlayer player, Vec3 point, double bodyDistanceSqr) {
		ServerPlayer anchor = anchorOf(player);
		return nearestDistanceSqr(bodyDistanceSqr, point, anchor == null ? null : anchor.position());
	}

	static double nearestDistanceSqr(double bodyDistanceSqr, Vec3 point, Vec3 anchorPosition) {
		if (point == null || anchorPosition == null) return bodyDistanceSqr;
		return Math.min(bodyDistanceSqr, anchorPosition.distanceToSqr(point));
	}

	/**
	 * Vanilla re-evaluates entity tracking only for a player whose body moved; an operator's body stands still, so
	 * anchored players join {@code viewers} or entities near a moving agent would not appear.
	 */
	public static void addAnchoredViewers(List<ServerPlayer> players, List<ServerPlayer> viewers) {
		for (int index = 0; index < players.size(); index++) {
			ServerPlayer player = players.get(index);
			if (followsAnchor(player)) {
				viewers.add(player);
				ANCHORED_VIEWER_ADDS.increment();
			}
		}
	}
}
