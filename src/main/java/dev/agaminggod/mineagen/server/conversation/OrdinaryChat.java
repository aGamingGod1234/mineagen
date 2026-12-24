package dev.agaminggod.mineagen.server.conversation;

import dev.agaminggod.mineagen.agent.AgentId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * chat.hearsName: whether a player's line in ordinary chat is meant for this bot, judged as a player would. It is when it
 * says the bot's name, when the player spoke to the bot within the last minute, or when the bot is the one beside the
 * player. A line that says another bot's name is that bot's. The AI may still keep quiet.
 */
final class OrdinaryChat {
	static final long GOING_ON_MS = 60_000L;
	/** How near a player stands to a bot they are with. */
	static final double BESIDE = 16.0D;

	private record Pair(AgentId agentId, String playerId) { }

	private final Map<Pair, Long> talking = new HashMap<>();

	synchronized boolean meantFor(AgentId agentId, String playerId, String text, Set<List<String>> names,
			Set<List<String>> otherNames, boolean beside, long nowMs) {
		Pair pair = new Pair(Objects.requireNonNull(agentId, "agentId must not be null"), Objects.requireNonNull(playerId, "playerId must not be null"));
		talking.values().removeIf(at -> nowMs - at >= GOING_ON_MS);
		boolean named = HeardName.says(text, names, otherNames);
		if (!named && HeardName.says(text, otherNames, names)) {
			talking.remove(pair);
			return false;
		}
		if (!named && !beside && !talking.containsKey(pair)) return false;
		talking.put(pair, nowMs);
		return true;
	}

	synchronized void removeAgent(AgentId agentId) {
		talking.keySet().removeIf(pair -> pair.agentId().equals(agentId));
	}
}
