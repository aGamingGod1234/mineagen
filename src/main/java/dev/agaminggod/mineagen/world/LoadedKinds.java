package dev.agaminggod.mineagen.world;

import dev.agaminggod.mineagen.compat.McCompat;
import dev.agaminggod.mineagen.server.WorldMemory;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.boss.enderdragon.EndCrystal;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.hurtingprojectile.AbstractHurtingProjectile;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;

/**
 * The loaded entities of the kinds every body looks for every tick, kept as they load and unload. A search round a body
 * walks every chunk section in reach and every entity in it, and nearly always finds no arrow, creeper or enderman; the
 * few there are answer that first. Server thread only.
 */
public final class LoadedKinds {
	private static final List<Class<? extends Entity>> KINDS = List.of(Projectile.class, AbstractHurtingProjectile.class, Creeper.class,
			McCompat.ENDERMAN, AreaEffectCloud.class, EndCrystal.class, Mob.class);
	/** A level is here from its first loaded entity on. */
	private static final Map<Level, Map<Class<?>, Set<Entity>>> LOADED = WorldMemory.perWorld(new IdentityHashMap<>());
	private static boolean registered;

	private LoadedKinds() {
	}

	public static synchronized void register() {
		if (registered) return;
		ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> loaded(level, entity));
		ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> unloaded(level, entity));
		registered = true;
	}

	static void loaded(Level level, Entity entity) {
		Map<Class<?>, Set<Entity>> kinds = LOADED.get(level);
		if (kinds == null) {
			kinds = new IdentityHashMap<>();
			for (Class<?> kind : KINDS) kinds.put(kind, new ReferenceLinkedOpenHashSet<>());
			LOADED.put(level, kinds);
		}
		for (Class<?> kind : KINDS) if (kind.isInstance(entity)) kinds.get(kind).add(entity);
	}

	static void unloaded(Level level, Entity entity) {
		Map<Class<?>, Set<Entity>> kinds = LOADED.get(level);
		if (kinds == null) return;
		for (Class<?> kind : KINDS) if (kind.isInstance(entity)) kinds.get(kind).remove(entity);
	}

	/** Every loaded entity of one of the kinds above, or null when this level's entities were not followed. */
	public static Set<Entity> all(Level level, Class<? extends Entity> kind) {
		Map<Class<?>, Set<Entity>> kinds = LOADED.get(level);
		return kinds == null ? null : kinds.get(kind);
	}

	/** The game's own {@code getEntitiesOfClass}, with the same answer in the same order, not searched when none of the kind touches the box. */
	public static <T extends Entity> List<T> near(Level level, Class<T> kind, AABB box, Predicate<? super T> wanted) {
		Set<Entity> loaded = all(level, kind);
		if (loaded != null && !touches(loaded, box)) return new ArrayList<>();
		return level.getEntitiesOfClass(kind, box, wanted);
	}

	private static boolean touches(Set<Entity> loaded, AABB box) {
		if (loaded.isEmpty()) return false;
		for (Entity entity : loaded) if (entity.getBoundingBox().intersects(box)) return true;
		return false;
	}
}
