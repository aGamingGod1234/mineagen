package dev.agaminggod.mineagen.server;

import carpet.patches.EntityPlayerMPFake;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.impl.networking.PacketListenerExtensions;
import net.minecraft.server.level.ServerPlayer;

/**
 * The one place that forgets what the mod keeps in static fields about players and worlds. Weak keys are not enough: a
 * value that reaches its own key (a cached prediction holding the player's level) keeps the entry, and with it the closed
 * world, for good. Every static map, set or list about a player, mob, level, server or id is made through this class;
 * WorldMemoryVerification finds the ones whose types name one of these.
 */
public final class WorldMemory {
	private static final List<Runnable> AT_STOP = new CopyOnWriteArrayList<>();
	private static final List<Map<ServerPlayer, ?>> BODIES = new CopyOnWriteArrayList<>();
	private static final List<Map<ServerPlayer, ?>> LIVES = new CopyOnWriteArrayList<>();
	/** Bodies that left this tick, kept to its end: what still runs for them until then finds their memory in place. */
	private static final List<ServerPlayer> LEFT = new ArrayList<>();
	private static boolean registered;

	private WorldMemory() { }

	/** What is known per body, forgotten when that body leaves the game. A respawn is not leaving: the memory carries over. */
	public static <V> Map<ServerPlayer, V> perBody() {
		Map<ServerPlayer, V> map = Collections.synchronizedMap(new WeakHashMap<>());
		BODIES.add(map);
		return perWorld(map);
	}

	/** {@link #perBody()} for memory that counts in the body's own ticks: a new body starts again at 0, so it starts empty. */
	public static <V> Map<ServerPlayer, V> perLife() {
		Map<ServerPlayer, V> map = perBody();
		LIVES.add(map);
		return map;
	}

	/** Forgotten when the server stops. Kept by id or name, it is still there for a player that leaves and comes back. */
	public static <M extends Map<?, ?>> M perWorld(M map) {
		atStop(() -> { synchronized (map) { map.clear(); } });
		return map;
	}

	/** {@link #perWorld(Map)} for a set or a list. */
	public static <C extends Collection<?>> C perWorld(C collection) {
		atStop(() -> { synchronized (collection) { collection.clear(); } });
		return collection;
	}

	/** For memory that is not a plain map, set or list. */
	public static void atStop(Runnable forget) {
		AT_STOP.add(forget);
	}

	static synchronized void register() {
		if (registered) return;
		ServerPlayerEvents.LEAVE.register(WorldMemory::left);
		ServerPlayerEvents.AFTER_RESPAWN.register((dead, body, alive) -> respawned(body));
		ServerTickEvents.END_SERVER_TICK.register(server -> forgetLeft());
		// The last event of a server: its players are gone and its world is saved. One server runs at a time in a game.
		// A single-player world sends its bots away after its last tick; a dedicated server leaves them on its list.
		ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
			// No list yet when the server failed to start, on a taken port for one.
			if (server.getPlayerList() != null) server.getPlayerList().getPlayers().forEach(WorldMemory::endNetworking);
			forgetAll();
		});
		registered = true;
	}

	/**
	 * The new body has the id of the old one, so every map finds its memory, but still holds the old body as the weak key:
	 * once that one is collected the memory would go with it. Filed again under the new body, it stays.
	 */
	static void respawned(ServerPlayer body) {
		for (Map<ServerPlayer, ?> map : LIVES) map.remove(body);
		for (Map<ServerPlayer, ?> map : BODIES) fileUnder(map, body);
	}

	private static <V> void fileUnder(Map<ServerPlayer, V> map, ServerPlayer body) {
		synchronized (map) {
			V value = map.remove(body);
			if (value != null) map.put(body, value);
		}
	}

	static void left(ServerPlayer player) {
		LEFT.add(player);
	}

	static void forgetLeft() {
		if (LEFT.isEmpty()) return;
		for (Map<ServerPlayer, ?> map : BODIES) LEFT.forEach(map::remove);
		LEFT.forEach(WorldMemory::endNetworking);
		LEFT.clear();
	}

	/**
	 * Fabric lists every connected player until its connection closes. A Carpet fake player has no connection to close, so
	 * it, and its world, would stay on that list. Only the listing ends here: the disconnect event does not run for it.
	 */
	private static void endNetworking(ServerPlayer player) {
		if (player instanceof EntityPlayerMPFake && player.connection instanceof PacketListenerExtensions listener) listener.getAddon().endSession();
	}

	static void forgetAll() {
		forgetLeft();
		AT_STOP.forEach(Runnable::run);
	}
}
