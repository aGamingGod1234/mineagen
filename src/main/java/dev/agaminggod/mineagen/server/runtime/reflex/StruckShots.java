package dev.agaminggod.mineagen.server.runtime.reflex;

import dev.agaminggod.mineagen.server.WorldMemory;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.projectile.Projectile;

/**
 * Projectiles that already struck a player's body or shield. A blocked arrow bounces back past the head at a tenth of its
 * speed, so the flight estimate still reads it as incoming; turning the shield to it faces away from the archer.
 */
public final class StruckShots {
	private static final Map<Object, Set<UUID>> STRUCK = WorldMemory.perWorld(new WeakHashMap<>());
	private static boolean registered;

	private StruckShots() {
	}

	public static synchronized void register() {
		if (registered) return;
		registered = true;
		// Every hit reaches ALLOW_DAMAGE first, a blocked one and one in the hurt cooldown too.
		ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
			if (entity instanceof ServerPlayer player && source.getDirectEntity() instanceof Projectile shot) {
				record(shot, player.getUUID());
				OutOfShot.reached(player, source.getEntity());
			}
			return true;
		});
	}

	static synchronized void record(Object shot, UUID player) {
		STRUCK.computeIfAbsent(shot, key -> new HashSet<>()).add(player);
	}

	static synchronized boolean struck(Object shot, UUID player) {
		Set<UUID> players = STRUCK.get(shot);
		return players != null && players.contains(player);
	}
}
