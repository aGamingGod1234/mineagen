package dev.agaminggod.mineagen.client.control;

import com.mojang.authlib.GameProfile;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentIdentity;
import dev.agaminggod.mineagen.agent.AgentValidators;
import dev.agaminggod.mineagen.agent.AgentVisualIdentity;
import dev.agaminggod.mineagen.control.AgentControlAgent;
import dev.agaminggod.mineagen.control.AgentControlSnapshot;
import dev.agaminggod.mineagen.control.AgentControlSnapshotStore;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Skin lookup may read this before Minecraft's keybindings exist. */
public final class AgentClientRoster {
	private static final AgentControlSnapshotStore SNAPSHOTS = new AgentControlSnapshotStore();

	private AgentClientRoster() {
	}

	/**
	 * Whose body a player name stands for. {@code agent} is null for a bot known only by its old transport name, before
	 * its first roster. A null {@code look} leaves the player's skin to the game.
	 */
	public record Body(AgentControlAgent agent, UUID id, AgentVisualIdentity.Resolved look) {
		private static final Body NOT_A_BOT = new Body(null, null, null);

		/** A name alone does not establish identity. */
		public boolean is(UUID playerId) {
			return id != null && id.equals(playerId);
		}
	}

	/** Asked many times a frame for every player in sight, so each answer stands until the next roster. */
	private record Bodies(AgentControlSnapshot roster, ConcurrentHashMap<String, Body> byName) {
	}

	private static final int MAX_NAMES = 256;
	private static volatile Bodies bodies = new Bodies(null, new ConcurrentHashMap<>());

	public static Body body(String name) {
		AgentControlSnapshot roster = SNAPSHOTS.current().orElse(null);
		Bodies known = bodies;
		if (known.roster() != roster) bodies = known = new Bodies(roster, new ConcurrentHashMap<>());
		Body body = known.byName().get(name);
		if (body != null) return body;
		if (known.byName().size() >= MAX_NAMES) known.byName().clear();
		return known.byName().computeIfAbsent(name, key -> find(roster, key));
	}

	private static Body find(AgentControlSnapshot roster, String name) {
		AgentControlAgent agent = roster == null ? null : AgentPlayerIdentity.find(roster, name).orElse(null);
		if (agent != null) {
			return new Body(agent, AgentIdentity.offlinePlayerUuid(agent.playerName()), look(agent));
		}
		AgentIdentity.SkinIdentity old = AgentIdentity.skinForPlayerName(name).orElse(null);
		if (old == null) return Body.NOT_A_BOT;
		return new Body(null, AgentIdentity.offlinePlayerUuid(name), old.modelFamily().isBlank()
				? AgentVisualIdentity.resolveProviderFallback(old.provider(), old.variant())
				: AgentVisualIdentity.resolveFamily(old.provider(), old.modelFamily(), old.variant()));
	}

	/** Roster strings are length-limited, but a missing model or a removed provider must not break name rendering. */
	private static AgentVisualIdentity.Resolved look(AgentControlAgent agent) {
		if (agent.provider().trim().isBlank() || agent.model().trim().isBlank()) return null;
		try {
			return AgentVisualIdentity.resolve(agent.provider(), AgentValidators.requireModel(agent.model()), agent.skinVariant());
		} catch (AgentDomainException invalidRosterEntry) {
			return null;
		}
	}

	static AgentControlSnapshotStore snapshots() {
		return SNAPSHOTS;
	}

	public static Optional<AgentControlAgent> agentForPlayer(String name) {
		return Optional.ofNullable(body(name).agent());
	}

	public static Optional<String> displayName(GameProfile profile) {
		Body body = body(profile.name());
		return body.agent() != null && body.is(profile.id()) ? Optional.of(body.agent().displayName()) : Optional.empty();
	}
}
