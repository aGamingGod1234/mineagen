package dev.agaminggod.mineagen.server.conversation;

import dev.agaminggod.mineagen.agent.AgentId;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * How often players who are not operators may wake one bot: six times a minute each and twelve times a minute together.
 * Every wake is a turn of the AI, so without a limit anyone on the server can keep it busy. What comes on top is read on
 * the bot's next turn.
 */
final class WakeLimit {
	static final int PER_PLAYER = 6;
	static final int PER_BOT = 12;
	static final long WINDOW_MS = 60_000L;

	private record Pair(AgentId agentId, String playerId) { }

	private final Map<AgentId, ArrayDeque<Long>> byBot = new HashMap<>();
	private final Map<Pair, ArrayDeque<Long>> byPlayer = new HashMap<>();

	/** Counts this message and returns true when it may wake the bot; a message over the limit is not counted. */
	synchronized boolean allows(AgentId agentId, String playerId, long nowMs) {
		Objects.requireNonNull(playerId, "playerId must not be null");
		forget(byBot, nowMs);
		forget(byPlayer, nowMs);
		ArrayDeque<Long> bot = byBot.computeIfAbsent(Objects.requireNonNull(agentId, "agentId must not be null"), ignored -> new ArrayDeque<>());
		ArrayDeque<Long> player = byPlayer.computeIfAbsent(new Pair(agentId, playerId), ignored -> new ArrayDeque<>());
		if (bot.size() >= PER_BOT || player.size() >= PER_PLAYER) return false;
		bot.addLast(nowMs);
		player.addLast(nowMs);
		return true;
	}

	/** What the sender of a message over the limit is told. */
	static String waits(String botName) {
		return botName + " has a lot of messages right now and will read this one later.";
	}

	synchronized void removeAgent(AgentId agentId) {
		byBot.remove(agentId);
		byPlayer.keySet().removeIf(pair -> pair.agentId().equals(agentId));
	}

	private static void forget(Map<?, ArrayDeque<Long>> counts, long nowMs) {
		counts.values().removeIf(times -> {
			while (!times.isEmpty() && nowMs - times.getFirst() >= WINDOW_MS) times.removeFirst();
			return times.isEmpty();
		});
	}
}
