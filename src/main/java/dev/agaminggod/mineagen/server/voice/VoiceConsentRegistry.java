package dev.agaminggod.mineagen.server.voice;

import dev.agaminggod.mineagen.server.WorldMemory;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.function.Predicate;
import net.minecraft.server.MinecraftServer;

/** The connected players whose microphone the agents may hear. Off for everyone, operators and the host too, until that player chooses. */
public final class VoiceConsentRegistry {
	private static final Map<MinecraftServer, Set<UUID>> ENABLED = WorldMemory.perWorld(new WeakHashMap<>());
	/** Connected players who never chose and have not been told yet that the agents cannot hear them. */
	private static final Map<MinecraftServer, Set<UUID>> UNTOLD = WorldMemory.perWorld(new WeakHashMap<>());

	private VoiceConsentRegistry() {
	}

	public static synchronized void grant(MinecraftServer server, UUID playerId) {
		remove(UNTOLD, server, playerId);
		ENABLED.computeIfAbsent(server, ignored -> new LinkedHashSet<>()).add(playerId);
	}

	/** On joining, on choosing and when the receiver changes. {@code choice} is empty when this player has not chosen for the receiver of now. */
	public static void apply(MinecraftServer server, UUID playerId, Optional<Boolean> choice) {
		if (choice.orElse(false)) {
			grant(server, playerId);
			return;
		}
		revoke(server, playerId);
		if (choice.isPresent()) return;
		synchronized (VoiceConsentRegistry.class) {
			UNTOLD.computeIfAbsent(server, ignored -> new LinkedHashSet<>()).add(playerId);
		}
	}

	/** Players to tell now: never chose, and voice chat is connected. Each is returned once per join or change of receiver. */
	public static List<UUID> takeUntold(MinecraftServer server, Predicate<UUID> hasVoiceChat) {
		List<UUID> waiting;
		synchronized (VoiceConsentRegistry.class) {
			Set<UUID> players = UNTOLD.get(server);
			if (players == null) return List.of();
			waiting = List.copyOf(players);
		}
		// Asked outside the lock: the voice subsystem takes its own lock and may be waiting for this one.
		List<UUID> ready = waiting.stream().filter(hasVoiceChat).toList();
		synchronized (VoiceConsentRegistry.class) {
			return ready.stream().filter(playerId -> remove(UNTOLD, server, playerId)).toList();
		}
	}

	public static void revoke(MinecraftServer server, UUID playerId) {
		synchronized (VoiceConsentRegistry.class) {
			remove(UNTOLD, server, playerId);
			remove(ENABLED, server, playerId);
		}
		VoiceSubsystemRuntime.cancelHumanSpeech(server, playerId);
	}

	public static void playerDisconnected(MinecraftServer server, UUID playerId) {
		revoke(server, playerId);
	}

	public static synchronized boolean granted(MinecraftServer server, UUID playerId) {
		return ENABLED.getOrDefault(server, Set.of()).contains(playerId);
	}

	public static synchronized boolean captureWhileGranted(
			MinecraftServer server,
			UUID playerId,
			Runnable capture
	) {
		java.util.Objects.requireNonNull(capture, "capture must not be null");
		if (!ENABLED.getOrDefault(server, Set.of()).contains(playerId)) return false;
		capture.run();
		return true;
	}

	public static synchronized void clear(MinecraftServer server) {
		ENABLED.remove(server);
		UNTOLD.remove(server);
	}

	private static boolean remove(Map<MinecraftServer, Set<UUID>> from, MinecraftServer server, UUID playerId) {
		Set<UUID> players = from.get(server);
		if (players == null || !players.remove(playerId)) return false;
		if (players.isEmpty()) from.remove(server);
		return true;
	}
}
