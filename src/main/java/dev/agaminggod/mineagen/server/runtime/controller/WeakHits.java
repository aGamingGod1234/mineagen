package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.WorldMemory;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Mob;

/**
 * Whether all that hurt a body in a while were blows of weak mobs ({@link TravelStops#BEATABLE}). An order that lets one
 * such mob come goes on after its blows; lava, a fall, an arrow or any other mob still ends it.
 */
public final class WeakHits {
	/** Per body, the game tick anything else last hurt it. */
	private static final Map<UUID, Long> OTHER = new ConcurrentHashMap<>();
	private static boolean registered;

	private WeakHits() { }

	public static synchronized void register() {
		if (registered) return;
		ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, baseDamage, damageTaken, blocked) -> {
			if (entity instanceof ServerPlayer body && !weak(source)) OTHER.put(body.getUUID(), body.level().getGameTime());
		});
		WorldMemory.atStop(OTHER::clear);
		registered = true;
	}

	private static boolean weak(DamageSource source) {
		return source.getEntity() instanceof Mob mob && source.getDirectEntity() == mob
				&& TravelStops.BEATABLE.contains(BuiltInRegistries.ENTITY_TYPE.getKey(mob.getType()).toString());
	}

	/** Since the tick {@code from}, that one included. */
	static boolean onlySince(ServerPlayer body, long from) {
		return only(OTHER.get(body.getUUID()), from);
	}

	/** {@code other}: the tick of the last other hurt, or null for none. */
	static boolean only(Long other, long from) {
		return other == null || other < from;
	}
}
