package dev.agaminggod.mineagen.server.runtime.menu;

import dev.agaminggod.mineagen.server.WorldMemory;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import net.minecraft.server.level.ServerPlayer;

/**
 * Agents using their own inventory screen (the 2x2 grid). Vanilla servers never learn when a client opens it, so the
 * action marks it here for the POV publisher to mirror to spectators. Server thread only.
 */
public final class AgentInventoryView {
	private static final Set<ServerPlayer> OPEN = WorldMemory.perWorld(Collections.newSetFromMap(new WeakHashMap<>()));

	private AgentInventoryView() {
	}

	public static synchronized void open(ServerPlayer player) {
		OPEN.add(Objects.requireNonNull(player, "player must not be null"));
	}

	public static synchronized void close(ServerPlayer player) {
		if (player != null) OPEN.remove(player);
	}

	/** True only while the agent's inventory menu is also its current menu; an opened container replaces it. */
	public static synchronized boolean isOpen(ServerPlayer player) {
		return player != null && OPEN.contains(player) && player.containerMenu == player.inventoryMenu;
	}
}
