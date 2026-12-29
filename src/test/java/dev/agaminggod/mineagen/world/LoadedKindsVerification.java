package dev.agaminggod.mineagen.world;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;

import dev.agaminggod.mineagen.compat.McCompat;
import dev.agaminggod.mineagen.compat.TestServerLevelBase;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.Predicate;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.arrow.Arrow;
import net.minecraft.world.entity.projectile.hurtingprojectile.AbstractHurtingProjectile;
import net.minecraft.world.entity.projectile.hurtingprojectile.LargeFireball;
import net.minecraft.world.phys.AABB;

/** {@link LoadedKinds} against a full search of every entity, as entities load, move and unload. */
public final class LoadedKindsVerification {
	private static sun.misc.Unsafe unsafe;

	private LoadedKindsVerification() { }

	public static int verify() {
		try {
			Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			field.setAccessible(true);
			unsafe = (sun.misc.Unsafe) field.get(null);
			return run();
		} catch (ReflectiveOperationException failure) {
			throw new AssertionError("loaded kinds fixture failed", failure);
		}
	}

	private static int run() throws ReflectiveOperationException {
		Random random = new Random(24);
		SearchedLevel level = (SearchedLevel) unsafe.allocateInstance(SearchedLevel.class);
		level.entities = new ArrayList<>();
		assertTrue(LoadedKinds.all(level, Mob.class) == null, "a level not followed says so");
		LoadedKinds.near(level, Creeper.class, new AABB(0, 0, 0, 1, 1, 1), entity -> true);
		assertEquals(1, level.searches, "and is searched");

		List<Class<? extends Entity>> made = List.of(Creeper.class, McCompat.ENDERMAN, Arrow.class, LargeFireball.class, Pig.class);
		List<Class<? extends Entity>> asked = List.of(Creeper.class, McCompat.ENDERMAN, Projectile.class, AbstractHurtingProjectile.class);
		int wrong = 0, found = 0, questions = 0;
		level.searches = 0;
		for (int i = 0; i < 40_000; i++) {
			int change = random.nextInt(4);
			if (level.entities.size() < 6 || change == 0 && level.entities.size() < 30) {
				Entity entity = (Entity) unsafe.allocateInstance(made.get(random.nextInt(made.size())));
				entity.setId(i + 1);
				entity.setBoundingBox(box(random, 1));
				level.entities.add(entity);
				LoadedKinds.loaded(level, entity);
			} else if (change == 1) LoadedKinds.unloaded(level, level.entities.remove(random.nextInt(level.entities.size())));
			else level.entities.get(random.nextInt(level.entities.size())).setBoundingBox(box(random, 1));
			for (Class<? extends Entity> kind : asked) {
				AABB box = box(random, 60);
				questions++;
				List<Entity> expected = level.search(kind, box, entity -> true);
				if (!LoadedKinds.near(level, kind, box, entity -> true).equals(expected)) wrong++;
				if (!expected.isEmpty()) found++;
			}
			if (!List.copyOf(LoadedKinds.all(level, Mob.class)).equals(level.entities.stream().filter(Mob.class::isInstance).toList())) wrong++;
		}
		assertEquals(0, wrong, "every answer is the full search's, in its order");
		assertTrue(found > 20_000 && found < questions - 20_000, "some questions find one and some do not, " + found + " of " + questions);
		assertEquals(found, level.searches, "only a question with something near is searched");
		return 5;
	}

	private static AABB box(Random random, double size) {
		double x = random.nextInt(-100, 100), y = random.nextInt(-20, 20), z = random.nextInt(-100, 100);
		return new AABB(x, y, z, x + size, y + size, z + size);
	}

	private static final class SearchedLevel extends TestServerLevelBase {
		List<Entity> entities;
		int searches;
		private SearchedLevel() { super(null, null, null, null, null, null, false, 0L, List.of(), false); }

		List<Entity> search(Class<? extends Entity> kind, AABB box, Predicate<? super Entity> wanted) {
			List<Entity> found = new ArrayList<>();
			for (Entity entity : entities) if (kind.isInstance(entity) && entity.getBoundingBox().intersects(box) && wanted.test(entity)) found.add(entity);
			return found;
		}

		@Override @SuppressWarnings("unchecked")
		public <T extends Entity> List<T> getEntitiesOfClass(Class<T> kind, AABB box, Predicate<? super T> wanted) {
			searches++;
			return (List<T>) search(kind, box, (Predicate<? super Entity>) wanted);
		}
	}
}
