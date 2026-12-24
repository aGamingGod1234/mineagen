package dev.agaminggod.mineagen.client.control;

import com.mojang.authlib.GameProfile;
import dev.agaminggod.mineagen.agent.AgentIdentity;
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
	 * its first roster; {@code look} is null for everyone else.
	 */
	public record Body(AgentControlAgent agent, UUID id, AgentVisualIdentity.Resolved look) {
		private static final Body NOT_A_BOT = new Body(null, null, null);

		/** A person can carry a bot's name, never its id. */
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
		body = find(roster, name);
		if (known.byName().size() >= MAX_NAMES) known.byName().clear();
		known.byName().put(name, body);
		return body;
	}

	private static Body find(AgentControlSnapshot roster, String name) {
		AgentControlAgent agent = roster == null ? null : AgentPlayerIdentity.find(roster, name).orElse(null);
		if (agent != null) {
			return new Body(agent, AgentIdentity.offlinePlayerUuid(agent.playerName()),
					AgentVisualIdentity.resolve(agent.provider(), agent.model(), agent.skinVariant()));
		}
		AgentIdentity.SkinIdentity old = AgentIdentity.skinForPlayerName(name).orElse(null);
		if (old == null) return Body.NOT_A_BOT;
		return new Body(null, AgentIdentity.offlinePlayerUuid(name), old.modelFamily().isBlank()
				? AgentVisualIdentity.resolveProviderFallback(old.provider(), old.variant())
				: AgentVisualIdentity.resolveFamily(old.provider(), old.modelFamily(), old.variant()));
	}

	static AgentControlSnapshotStore snapshots() {
		return SNAPSHOTS;
	}

	public static Optional<AgentControlAgent> agentForPlayer(String name) {
		return SNAPSHOTS.current().flatMap(snapshot -> AgentPlayerIdentity.find(snapshot, name));
	}

	public static Optional<String> displayName(GameProfile profile) {
		Body body = body(profile.name());
		return body.agent() != null && body.is(profile.id()) ? Optional.of(body.agent().displayName()) : Optional.empty();
	}
}
