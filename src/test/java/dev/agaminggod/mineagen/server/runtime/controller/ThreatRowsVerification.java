package dev.agaminggod.mineagen.server.runtime.controller;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.compat.McEntityTypes;
import dev.agaminggod.mineagen.compat.TestEndermanBase;
import dev.agaminggod.mineagen.server.perception.AggressionLedger;
import dev.agaminggod.mineagen.server.perception.RiskAssessment;
import dev.agaminggod.mineagen.server.perception.ThreatDamage;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/**
 * The danger rows the AI is told, against rows worked out from how each random scene was made: which mobs count, for how
 * long, which eight are kept, and every number in the row. On {@link EndermanHuntTickVerification}'s level and body.
 */
public final class ThreatRowsVerification {
	private static final int SECTORS = 10;
	private static int assertions;

	private ThreatRowsVerification() {
	}

	public static int verify() throws Exception {
		assertions = 0;
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		var bare = SpawnerHoldTickVerification.bindBareItems();
		UUID body = null;
		try (var fixture = EndermanHuntTickVerification.Fixture.create()) {
			fixture.player.setId(30_002);
			body = fixture.player.getUUID();
			Scene.told.clear();
			Random random = new Random(24L);
			for (int scene = 0; scene < 40; scene++) new Scene(fixture, random, "dangers " + scene).play();
			for (String kind : List.of("rows", "none", "more than eight", "held", "gone", "swelling", "creeper_close", "ranged_sight", "ranged_aiming", "attacked",
					"imminent", "unseen", "not targetable", "contactRisk", "holding", "bestWeapon", "a new one let in", "after it", "not after it"))
				check(Scene.told.getOrDefault(kind, 0) >= 5, "every kind of danger came up, " + kind + ": " + Scene.told);
		} finally {
			if (body != null) AggressionLedger.server().forgetEverywhere(body);
			SpawnerHoldTickVerification.unbind(bare);
		}
		return assertions;
	}

	/** What the scene decides about one mob. */
	private static final class Traits {
		EndermanHuntTickVerification.ForestLevel level;
		LivingEntity target;
		boolean silent, aiming, swelling, reeling;
		/** Not read by the mob: shut in by stone, and when it last hurt the body. */
		boolean shutIn;
		long hurtAt = Long.MIN_VALUE;
		Vec3 velocity;
	}

	private interface Acting {
		Traits traits();
	}

	private static final class Scene {
		static final Map<String, Integer> told = new TreeMap<>();
		final EndermanHuntTickVerification.Fixture fixture;
		final ServerPlayer player;
		final Random random;
		final String where;
		final ThreatPerception perception = new ThreatPerception();
		final AgentId agent = AgentId.random();
		final List<Mob> mobs = new ArrayList<>();
		/** Each mob's signals: when first and last true. */
		final Map<String, Map<String, long[]>> signals = new HashMap<>();
		Set<String> announced;
		Vec3 velocity;
		int maceSlot;
		/** Ten mobs near it, nearly all after it: more than are told. */
		final boolean crowd;

		Scene(EndermanHuntTickVerification.Fixture fixture, Random random, String where) throws Exception {
			this.fixture = fixture;
			this.player = fixture.player;
			this.random = random;
			this.where = where;
			fixture.level.entities.removeIf(entity -> entity != player);
			crowd = random.nextInt(3) == 0;
			int count = crowd ? SECTORS : random.nextInt(7);
			for (int i = 0; i < count; i++) mobs.add(mob(i));
		}

		private Mob mob(int index) throws Exception {
			var unsafe = fixture.unsafe;
			int kind = random.nextInt(4);
			Class<? extends Mob> type = kind == 0 ? ActingZombie.class : kind == 1 ? ActingCreeper.class : kind == 2 ? ActingBlaze.class : ActingEnderman.class;
			Mob mob = (Mob) unsafe.allocateInstance(type);
			Traits traits = new Traits();
			traits.level = fixture.level;
			EndermanHuntTickVerification.set(unsafe, mob, type, "traits", traits);
			EntityType<?> entityType = kind == 0 ? McEntityTypes.ZOMBIE : kind == 2 ? McEntityTypes.BLAZE : kind == 3 ? McEntityTypes.ENDERMAN
					: BuiltInRegistries.ENTITY_TYPE.stream().filter(each -> BuiltInRegistries.ENTITY_TYPE.getKey(each).getPath().equals("creeper")).findFirst().orElseThrow();
			AttributeSupplier.Builder attributes = kind == 0 ? Zombie.createAttributes() : kind == 1 ? Creeper.createAttributes()
					: kind == 2 ? Blaze.createAttributes() : TestEndermanBase.endermanAttributes();
			mob.setId(4_000 + index);
			EndermanHuntTickVerification.set(unsafe, mob, Entity.class, "uuid", new UUID(random.nextLong(), random.nextLong()));
			EndermanHuntTickVerification.set(unsafe, mob, Entity.class, "type", entityType);
			EndermanHuntTickVerification.set(unsafe, mob, Entity.class, "level", fixture.level);
			EndermanHuntTickVerification.set(unsafe, mob, Entity.class, "dimensions", EntityDimensions.scalable(0.6F, (float) height(kind)));
			EndermanHuntTickVerification.set(unsafe, mob, LivingEntity.class, "activeEffects", new HashMap<>());
			EndermanHuntTickVerification.set(unsafe, mob, LivingEntity.class, "attributes", new AttributeMap(attributes.build()));
			EntityEquipment equipment = new EntityEquipment();
			equipment.set(EquipmentSlot.MAINHAND, new ItemStack(held()));
			equipment.set(EquipmentSlot.OFFHAND, new ItemStack(held()));
			EndermanHuntTickVerification.set(unsafe, mob, LivingEntity.class, "equipment", equipment);
			EndermanHuntTickVerification.health(unsafe, mob, 20.0F);
			unsafe.putFloat(mob, unsafe.objectFieldOffset(Entity.class.getDeclaredField("eyeHeight")), (float) height(kind) * 0.85F);
			fixture.level.entities.add(mob);
			return mob;
		}

		private static double height(int kind) {
			return kind == 0 ? 1.95D : kind == 1 ? 1.7D : kind == 2 ? 1.8D : 2.9D;
		}

		private Item held() {
			int pick = random.nextInt(10);
			return pick == 0 ? Items.BOW : pick == 1 ? Items.CROSSBOW : pick == 2 ? Items.TRIDENT : pick == 3 ? Items.STICK : Items.AIR;
		}

		void play() throws Exception {
			for (int step = 0; step < 5; step++) {
				fixture.level.time += random.nextInt(4) == 0 ? 90 + random.nextInt(30) : random.nextInt(8) == 0 ? 590 + random.nextInt(20) : 1 + random.nextInt(60);
				arrange(step == 0);
				Map<String, JsonObject> right = new HashMap<>();
				List<String> kept = expected(right);
				JsonObject json = ThreatPerception.toJson(perception.sample(agent, player));
				compare(json, kept, right, where + "." + step);
				// The AI has now been told of some of it, or all, or nobody knows.
				if (random.nextInt(4) == 0) announced = null;
				else {
					announced = new HashSet<>();
					boolean all = random.nextBoolean();
					signals.forEach((id, own) -> own.keySet().forEach(signal -> {
						if (all || random.nextInt(4) != 0) announced.add(id + "." + signal);
					}));
				}
				perception.acknowledge(agent, announced);
			}
		}

		/** Everyone somewhere new, each in its own direction so that nobody's walls hide another. */
		private void arrange(boolean first) throws Exception {
			fixture.level.blocks.clear();
			fixture.move(new Vec3(random.nextInt(40) - 20 + random.nextDouble(), 64.0D, random.nextInt(40) - 20 + random.nextDouble()));
			velocity = new Vec3(random.nextGaussian() * 0.1D, -0.08D, random.nextGaussian() * 0.1D);
			EndermanHuntTickVerification.set(fixture.unsafe, player, Entity.class, "deltaMovement", velocity);
			float yaw = random.nextFloat() * 360.0F - 180.0F;
			player.setYRot(yaw);
			player.setYHeadRot(yaw);
			player.setXRot(random.nextFloat() * 40.0F - 20.0F);
			maceSlot = random.nextInt(18);
			for (int slot = 0; slot < 9; slot++) player.getInventory().setItem(slot, slot == maceSlot ? new ItemStack(Items.MACE) : ItemStack.EMPTY);
			for (int i = 0; i < mobs.size(); i++) {
				Mob mob = mobs.get(i);
				Traits traits = ((Acting) mob).traits();
				double way = (i + random.nextDouble() * 0.16D) * Math.PI * 2.0D / SECTORS;
				double far = random.nextInt(6) == 0 ? 1.2D + random.nextDouble() * 4.0D : random.nextInt(crowd ? 40 : 7) == 0 ? 20.2D + random.nextDouble() * 3.0D : 5.0D + random.nextDouble() * (crowd ? 10.5D : 14.0D);
				traits.shutIn = far > 10.0D && random.nextInt(4) == 0;
				Vec3 at = player.position().add(Math.cos(way) * far, random.nextInt(3) == 0 ? random.nextDouble() * 2.5D : 0.0D, Math.sin(way) * far);
				double width = mob.getBbWidth(), height = mob.getBbHeight();
				EndermanHuntTickVerification.place(fixture.unsafe, mob, at, width, height);
				traits.velocity = new Vec3(-Math.cos(way), 0.0D, -Math.sin(way)).scale(random.nextGaussian() * 0.25D).add(random.nextGaussian() * 0.05D, 0.3D, random.nextGaussian() * 0.05D);
				EndermanHuntTickVerification.set(fixture.unsafe, mob, Entity.class, "deltaMovement", traits.velocity);
				if (first || random.nextInt(3) == 0) {
					traits.target = random.nextInt(crowd ? 8 : 2) > 0 ? player : null;
					traits.silent = random.nextInt(crowd ? 20 : 4) == 0;
					traits.aiming = random.nextBoolean();
					traits.swelling = random.nextInt(4) == 0;
				}
				// Just hit: how it flies back is not its own speed.
				traits.reeling = random.nextInt(4) == 0;
				mob.hurtTime = traits.reeling ? 5 : 0;
				if (random.nextInt(8) == 0) {
					traits.hurtAt = fixture.level.time;
					AggressionLedger.server().record(player.getUUID(), mob.getUUID(), traits.hurtAt);
				}
				// What it saw last tick is forgotten.
				EndermanHuntTickVerification.set(fixture.unsafe, mob, Mob.class, "sensing", new net.minecraft.world.entity.ai.sensing.Sensing(mob));
				if (!traits.shutIn) continue;
				var box = mob.getBoundingBox();
				BlockPos low = BlockPos.containing(box.minX, box.minY, box.minZ), high = BlockPos.containing(box.maxX, box.maxY, box.maxZ);
				for (BlockPos cell : BlockPos.betweenClosed(low.offset(-1, -1, -1), high.offset(1, 1, 1))) {
					boolean inside = cell.getX() >= low.getX() && cell.getX() <= high.getX() && cell.getY() >= low.getY() && cell.getY() <= high.getY()
							&& cell.getZ() >= low.getZ() && cell.getZ() <= high.getZ();
					if (!inside) fixture.level.blocks.put(cell.immutable(), Blocks.STONE.defaultBlockState());
				}
			}
		}

		/** The rows by mob, and which mobs' rows are told. */
		private List<String> expected(Map<String, JsonObject> rows) {
			long now = fixture.level.time;
			double turn = Math.toRadians(player.getYRot()), down = Math.toRadians(player.getXRot());
			Vec3 view = new Vec3(-Math.sin(turn) * Math.cos(down), -Math.sin(down), Math.cos(turn) * Math.cos(down));
			Map<String, Integer> urgent = new HashMap<>();
			for (Mob mob : mobs) {
				Traits traits = ((Acting) mob).traits();
				String id = mob.getUUID().toString();
				Vec3 to = mob.position().subtract(player.position());
				double distance = to.length();
				boolean creeper = mob instanceof Creeper, calm = mob instanceof ActingEnderman && traits.target == null;
				boolean targeting = traits.target != null, swelling = creeper && traits.swelling;
				boolean hurt = traits.hurtAt != Long.MIN_VALUE && now - traits.hurtAt <= 600L;
				Vec3 toMiddle = mob.getBoundingBox().getCenter().subtract(player.getEyePosition());
				boolean seen = !traits.shutIn && (toMiddle.length() <= 2.0D || toMiddle.normalize().dot(view) >= 0.25D);
				if (distance > 20.0D || traits.silent && !hurt && !seen) {
					if (signals.remove(id) != null) count("gone");
					continue;
				}
				String main = weapon(mob.getMainHandItem()), holding = main != null ? main : weapon(mob.getOffhandItem());
				boolean ranged = mob instanceof Blaze || main != null;
				boolean sight = distance <= 16.0D && !traits.shutIn && (targeting || creeper || ranged);
				// How much nearer it comes in a moment, along the ground.
				double moment = 1.0E-5D;
				Vec3 later = to.add(traits.velocity.subtract(velocity).scale(moment));
				double closing = (Math.hypot(to.x, to.z) - Math.hypot(later.x, later.z)) / moment * 20.0D;
				double contact = creeper ? 3.0D : 2.0D;
				double eta = ranged ? Double.NaN : distance <= contact ? 0.0D : closing >= 0.3D ? (distance - contact) / closing : Double.NaN;

				Set<String> raw = new HashSet<>();
				if (distance <= 16.0D && !calm) {
					if (targeting) raw.add("targeting");
					if (swelling) raw.add("swelling");
					if (creeper && distance <= 5.0D && (sight || targeting)) raw.add("creeper_close");
					if (ranged && sight) raw.add("ranged_sight");
					if (ranged && sight && targeting && traits.aiming) raw.add("ranged_aiming");
					if ((targeting || creeper && sight) && eta <= 3.0D) raw.add("imminent");
				}
				if (distance <= 16.0D && hurt && calm) raw.add("attacked");
				// An enderman after the body is hostile, a calm one that hurt it is only an attacker.
				Map<String, long[]> own = signals.computeIfAbsent(id, ignored -> new HashMap<>());
				for (String signal : raw) own.computeIfAbsent(signal, ignored -> new long[] {now, now})[1] = now;
				own.values().removeIf(times -> now - times[1] > 100L);
				if (own.isEmpty()) {
					signals.remove(id);
					continue;
				}
				if (raw.size() < own.size()) count("held");
				raw.forEach(this::count);
				urgent.put(id, own.containsKey("swelling") ? 3 : own.keySet().stream().anyMatch(Set.of("creeper_close", "attacked", "imminent", "ranged_aiming")::contains) ? 2 : 1);

				JsonObject row = new JsonObject();
				row.addProperty("uuid", id);
				row.addProperty("type", mob instanceof ActingZombie ? "minecraft:zombie" : creeper ? "minecraft:creeper" : mob instanceof Blaze ? "minecraft:blaze" : "minecraft:enderman");
				row.addProperty("distance", distance);
				double ahead = -Math.sin(turn) * to.x + Math.cos(turn) * to.z, right = -Math.cos(turn) * to.x - Math.sin(turn) * to.z;
				row.addProperty("bearing", Math.toDegrees(Math.atan2(right, ahead)));
				if (seen) row.addProperty("dy", to.y);
				if (seen && holding != null) row.addProperty("holding", holding);
				if (seen) row.addProperty("shot", "clear");
				row.addProperty("targeting", targeting);
				row.addProperty("swelling", swelling);
				row.addProperty("lineOfSight", sight);
				row.addProperty("visible", seen);
				boolean sensed = distance <= 16.0D && (hurt || !calm && (traits.silent ? seen : targeting || !traits.shutIn));
				row.addProperty("targetable", seen || sensed);
				JsonArray sorted = new JsonArray();
				new TreeSet<>(own.keySet()).forEach(sorted::add);
				row.add("signals", sorted);
				// How hard it hits is taken as told; the rest of the score is worked out here.
				double hit = RiskAssessment.assess(player, mob).hit().damage();
				boolean after = hurt || targeting || !calm && distance <= 16.0D && !traits.shutIn && (ranged || creeper && (swelling || distance <= 5.0D))
						|| swelling && distance <= 16.0D;
				double near = 3.0D / (distance + 3.0D);
				if (ranged && distance <= 16.0D && !traits.shutIn) near = Math.max(near, 0.4D);
				double score = score(mob, traits, near, hit) * (after ? 1.25D : 1.0D) * (swelling ? 3.0D : 1.0D);
				row.addProperty("risk", score);
				row.addProperty("expectedHitDamage", hit);
				if (after) count("after it");
				else count("not after it");
				row.addProperty("closingSpeed", closing);
				row.addProperty("approaching", closing >= 0.3D);
				if (!Double.isNaN(eta)) row.addProperty("etaSeconds", eta);
				if (!Double.isNaN(eta) && distance > contact) row.addProperty("contactRisk", score(mob, traits, 3.0D / (contact + 3.0D),
						creeper ? ThreatDamage.creeperBlastAt((Creeper) mob, player, contact) : hit) * 1.25D);
				rows.put(id, row);
			}
			List<String> ranked = new ArrayList<>(urgent.keySet());
			ranked.sort(Comparator.comparing((String id) -> 3 - urgent.get(id))
					.thenComparing(id -> signals.get(id).values().stream().mapToLong(times -> times[0]).min().orElseThrow()).thenComparing(id -> id));
			List<String> kept = new ArrayList<>(ranked.subList(0, Math.min(8, ranked.size())));
			if (ranked.size() > 8) count("more than eight");
			// One with something the AI was never told of takes the place of the last one it knows all about.
			for (String id : ranked.subList(kept.size(), ranked.size())) {
				if (!unheardOf(id)) continue;
				List<String> known = kept.stream().filter(each -> !unheardOf(each)).toList();
				if (known.isEmpty()) break;
				kept.remove(known.get(known.size() - 1));
				kept.add(id);
				count("a new one let in");
			}
			return kept;
		}

		/** Against a zombie of 20 health, 0.6 by 1.95, speed 0.23, that hits for 3 and scores 90 when it touches the body. */
		private static double score(Mob mob, Traits traits, double near, double hit) {
			boolean zombie = mob instanceof ActingZombie, enderman = mob instanceof ActingEnderman;
			// A zombie's skin is worth two points of armour, each a twenty-fifth more health.
			double health = enderman ? 2.0D : zombie ? 1.08D : 1.0D;
			double own = (enderman ? 0.3D : mob instanceof Creeper ? 0.25D : 0.23D) / 0.23D;
			double speed = traits.reeling ? own : Math.max(own, Math.hypot(traits.velocity.x, traits.velocity.z) / 0.2D);
			double size = 1.95D / height(zombie ? 0 : mob instanceof Creeper ? 1 : enderman ? 3 : 2);
			return 90.0D * near * Math.sqrt(health * speed * Math.max(0.05D, hit / 3.0D)) * Math.pow(size, 0.35D);
		}

		private boolean unheardOf(String id) {
			return announced != null && signals.get(id).keySet().stream().anyMatch(signal -> !announced.contains(id + "." + signal));
		}

		private static String weapon(ItemStack held) {
			return held.is(Items.BOW) ? "minecraft:bow" : held.is(Items.CROSSBOW) ? "minecraft:crossbow" : held.is(Items.TRIDENT) ? "minecraft:trident" : null;
		}

		private void compare(JsonObject json, List<String> kept, Map<String, JsonObject> right, String at) {
			if (kept.isEmpty()) {
				check(json == null, at + ": nothing threatens it, told " + json);
				count("none");
				return;
			}
			check(json != null, at + ": told nothing of " + kept.size());
			Set<String> ids = new HashSet<>();
			JsonObject before = null;
			for (JsonElement element : json.getAsJsonArray("entries")) {
				JsonObject row = element.getAsJsonObject();
				String id = row.get("uuid").getAsString();
				check(kept.contains(id) && ids.add(id), at + ": a row too many, " + row);
				JsonObject counted = right.get(id);
				check(row.keySet().equals(counted.keySet()), at + ": facts " + row + ", counted " + counted);
				for (String fact : counted.keySet()) check(same(counted.get(fact), row.get(fact), fact.equals("bearing")), at + ": " + fact + " in " + row + ", counted " + counted);
				if (before != null) {
					double less = before.get("risk").getAsDouble() - row.get("risk").getAsDouble();
					check(less > 0.0D || less == 0.0D && before.get("distance").getAsDouble() <= row.get("distance").getAsDouble(), at + ": most dangerous first, " + before + " then " + row);
				}
				before = row;
				count("rows");
				if (!row.get("visible").getAsBoolean()) count("unseen");
				if (!row.get("targetable").getAsBoolean()) count("not targetable");
				for (String fact : List.of("contactRisk", "holding")) if (row.has(fact)) count(fact);
			}
			check(ids.size() == kept.size(), at + ": " + ids.size() + " rows of " + kept.size());
			JsonObject weapon = json.getAsJsonObject("bestWeapon");
			check(maceSlot < 9 ? weapon != null && weapon.get("slot").getAsInt() == maceSlot && weapon.get("itemId").getAsString().equals("minecraft:mace") : weapon == null,
					at + ": the mace in slot " + maceSlot + ", told " + weapon);
			if (weapon != null) count("bestWeapon");
		}

		/** Numbers are told to one decimal. */
		private static boolean same(JsonElement counted, JsonElement told, boolean angle) {
			if (!counted.isJsonPrimitive() || !counted.getAsJsonPrimitive().isNumber()) return counted.equals(told);
			double apart = counted.getAsDouble() - told.getAsDouble();
			if (angle) apart -= 360.0D * Math.rint(apart / 360.0D);
			return Math.abs(apart) <= 0.051D;
		}

		private void count(String kind) {
			told.merge(kind, 1, Integer::sum);
		}
	}

	private static final class ActingZombie extends Zombie implements Acting {
		private Traits traits;
		private ActingZombie() { super(McEntityTypes.ZOMBIE, null); }
		@Override public Traits traits() { return traits; }
		@Override public Level level() { return traits.level; }
		@Override public boolean isAlive() { return true; }
		@Override public float getHealth() { return 20.0F; }
		@Override public boolean isSilent() { return traits.silent; }
		@Override public boolean isUsingItem() { return traits.aiming; }
		@Override public boolean isInvisibleTo(Player observer) { return false; }
		@Override public LivingEntity getTarget() { return traits.target; }
	}

	private static final class ActingCreeper extends Creeper implements Acting {
		private Traits traits;
		private ActingCreeper() { super(null, null); }
		@Override public Traits traits() { return traits; }
		@Override public Level level() { return traits.level; }
		@Override public boolean isAlive() { return true; }
		@Override public float getHealth() { return 20.0F; }
		@Override public boolean isSilent() { return traits.silent; }
		@Override public boolean isUsingItem() { return traits.aiming; }
		@Override public boolean isInvisibleTo(Player observer) { return false; }
		@Override public LivingEntity getTarget() { return traits.target; }
		@Override public int getSwellDir() { return traits.swelling ? 1 : -1; }
		@Override public float getSwelling(float partialTick) { return traits.swelling ? 0.5F : 0.0F; }
		@Override public boolean isPowered() { return false; }
	}

	private static final class ActingBlaze extends Blaze implements Acting {
		private Traits traits;
		private ActingBlaze() { super(null, null); }
		@Override public Traits traits() { return traits; }
		@Override public Level level() { return traits.level; }
		@Override public boolean isAlive() { return true; }
		@Override public float getHealth() { return 20.0F; }
		@Override public boolean isSilent() { return traits.silent; }
		@Override public boolean isUsingItem() { return traits.aiming; }
		@Override public boolean isInvisibleTo(Player observer) { return false; }
		@Override public LivingEntity getTarget() { return traits.target; }
	}

	private static final class ActingEnderman extends TestEndermanBase implements Acting {
		private Traits traits;
		private ActingEnderman() { }
		@Override public Traits traits() { return traits; }
		@Override public Level level() { return traits.level; }
		@Override public boolean isAlive() { return true; }
		@Override public float getHealth() { return 40.0F; }
		@Override public boolean isSilent() { return traits.silent; }
		@Override public boolean isUsingItem() { return traits.aiming; }
		@Override public boolean isInvisibleTo(Player observer) { return false; }
		@Override public LivingEntity getTarget() { return traits.target; }
	}

	private static void check(boolean condition, String label) {
		if (!condition) throw new AssertionError(label);
		assertions++;
	}
}
