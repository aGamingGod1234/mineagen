package dev.agaminggod.mineagen.server.pov;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.control.AgentControlCommandBuilder;
import dev.agaminggod.mineagen.server.WorldMemory;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.server.MinecraftServer;

/**
 * One operator's exclusive takeover of an agent's body. Normal control paths consult this gate; the POV runtime calls
 * the registry directly. Not persisted.
 */
public final class AgentControlReservations {
	public static final String RESERVED_CODE = "AGENT_RESERVED";
	private static final Map<MinecraftServer, Table> TABLES = WorldMemory.perWorld(new ConcurrentHashMap<>());

	private AgentControlReservations() {
	}

	public static void requireUnreserved(MinecraftServer server, AgentId agentId) {
		Objects.requireNonNull(agentId, "agentId must not be null");
		if (server == null) return;
		Table table = TABLES.get(server);
		if (table != null) table.requireUnreserved(agentId);
	}

	public static boolean isReserved(MinecraftServer server, AgentId agentId) {
		return owner(server, agentId).isPresent();
	}

	public static Optional<UUID> owner(MinecraftServer server, AgentId agentId) {
		if (server == null || agentId == null) return Optional.empty();
		Table table = TABLES.get(server);
		return table == null ? Optional.empty() : table.owner(agentId);
	}

	static void reserve(MinecraftServer server, AgentId agentId, UUID owner) {
		TABLES.computeIfAbsent(Objects.requireNonNull(server, "server must not be null"), ignored -> new Table())
				.reserve(agentId, owner);
	}

	static boolean release(MinecraftServer server, AgentId agentId, UUID owner) {
		Table table = TABLES.get(server);
		return table != null && table.release(agentId, owner);
	}

	static void releaseAll(MinecraftServer server) {
		TABLES.remove(server);
	}

	static final class Table {
		private final Map<AgentId, UUID> owners = new HashMap<>();

		synchronized Optional<UUID> owner(AgentId agentId) {
			return Optional.ofNullable(owners.get(agentId));
		}

		synchronized void requireUnreserved(AgentId agentId) {
			if (owners.containsKey(agentId)) {
				throw new AgentDomainException(RESERVED_CODE,
						"An operator is controlling this agent with /" + AgentControlCommandBuilder.ROOT + " takeover. Wait until they run /"
								+ AgentControlCommandBuilder.ROOT + " takeover exit");
			}
		}

		/** Re-reserving by the same owner is harmless; a second operator is always rejected. */
		synchronized void reserve(AgentId agentId, UUID owner) {
			Objects.requireNonNull(agentId, "agentId must not be null");
			Objects.requireNonNull(owner, "owner must not be null");
			UUID current = owners.putIfAbsent(agentId, owner);
			if (current != null && !current.equals(owner)) {
				throw new AgentDomainException(RESERVED_CODE, "Another operator is already controlling this agent");
			}
		}

		/** Only the owner can release, so a stale session never frees another operator's takeover. */
		synchronized boolean release(AgentId agentId, UUID owner) {
			return owners.remove(agentId, owner);
		}

		synchronized boolean isEmpty() {
			return owners.isEmpty();
		}
	}
}
