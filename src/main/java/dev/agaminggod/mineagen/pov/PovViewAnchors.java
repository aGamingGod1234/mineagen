package dev.agaminggod.mineagen.pov;

import dev.agaminggod.mineagen.server.WorldMemory;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;

/**
 * Maps an operator to the agent whose chunks, entities and sounds it receives instead of its own body's. Mixins read
 * it for every player every tick, so a lookup is one map read and allocates nothing.
 */
public final class PovViewAnchors {
	private static final ConcurrentHashMap<UUID, UUID> ANCHORS = WorldMemory.perWorld(new ConcurrentHashMap<>());

	private PovViewAnchors() {
	}

	public static void set(UUID operatorId, UUID agentPlayerUuid) {
		Objects.requireNonNull(operatorId, "operatorId must not be null");
		Objects.requireNonNull(agentPlayerUuid, "agentPlayerUuid must not be null");
		if (operatorId.equals(agentPlayerUuid)) throw new IllegalArgumentException("an operator cannot anchor to itself");
		ANCHORS.put(operatorId, agentPlayerUuid);
	}

	public static void clear(UUID operatorId) {
		ANCHORS.remove(operatorId);
	}

	public static boolean hasAnchor(UUID operatorId) {
		return ANCHORS.containsKey(operatorId);
	}

	/**
	 * Re-resolved by UUID because a respawn replaces the player object; empty when offline, removed or in another
	 * dimension. A dead agent stays the anchor until vanilla removes its body 20 ticks after death.
	 */
	public static Optional<ServerPlayer> anchor(ServerPlayer operator) {
		UUID agentId = ANCHORS.get(operator.getUUID());
		if (agentId == null) return Optional.empty();
		ServerLevel level = operator.level();
		ServerPlayer agent = level.getServer().getPlayerList().getPlayer(agentId);
		if (agent == null || agent.isRemoved() || agent.level().dimension() != level.dimension()) {
			return Optional.empty();
		}
		return Optional.of(agent);
	}

	public static void clearAll() {
		ANCHORS.clear();
	}
}
