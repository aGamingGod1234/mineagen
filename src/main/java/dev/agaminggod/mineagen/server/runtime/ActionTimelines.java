package dev.agaminggod.mineagen.server.runtime;

import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.server.WorldMemory;
import java.util.LinkedHashMap;
import java.util.Map;

/** Wall clock and tick marks of recent actions, for latency tracing only; never part of a result's identity. */
public final class ActionTimelines {
	private static final int CAPACITY = 256;
	private static final Map<String, Timeline> RECENT = WorldMemory.perWorld(new LinkedHashMap<>() {
		@Override
		protected boolean removeEldestEntry(Map.Entry<String, Timeline> eldest) {
			return size() > CAPACITY;
		}
	});

	private ActionTimelines() { }

	/** startedAtEpochMs and startedTick are 0 when the action ended before it started. */
	public record Timeline(long acceptedAtEpochMs, long startedAtEpochMs, long startedTick, long endedTick) { }

	public static synchronized void remember(AgentId agentId, String actionId, Timeline timeline) {
		RECENT.put(agentId + "/" + actionId, timeline);
	}

	public static synchronized Timeline recall(AgentId agentId, String actionId) {
		return RECENT.get(agentId + "/" + actionId);
	}
}
