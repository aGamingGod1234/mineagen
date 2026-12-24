package dev.agaminggod.mineagen.server.runtime.reflex;

import com.mojang.authlib.GameProfile;
import dev.agaminggod.mineagen.compat.McEntityTypes;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Cornered by a lit creeper (sprint_away found no safe heading), the run's guard turns a shield to it or hits it back.
 * Drives the real {@link ReflexActions.SprintAway#tick} with an Unsafe-allocated player, creeper and level. The input sink
 * applies the chosen hotbar slot between ticks, as the client does; an input with no hand throws, a "reflex error".
 */
public final class CreeperGuardVerification {
	private static final ReflexScheduler.ActionStatus RUNNING = ReflexScheduler.ActionStatus.RUNNING;
	private static final ReflexScheduler.ActionStatus DONE = ReflexScheduler.ActionStatus.DONE;
	private static int assertions;

	private CreeperGuardVerification() {
	}

	public static void main(String[] arguments) throws Exception {
		System.out.println("PASS: " + verify() + " creeper guard assertions");
	}

	public static int verify() throws Exception {
		assertions = 0;
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		try (ShieldBinding ignored = new ShieldBinding()) {
			shieldInHotbarIsTakenUpThenRaised();
			shieldInEitherHandIsRaised();
			noShieldSwingsWhenCharged();
			guardEndsWhenTheDangerGoes();
			blastShieldChoosesInTime();
			aRunCaughtByTheBlastRaisesTheShield();
		}
		return assertions;
	}

	/** A shield carried in the hotbar: the first tick selects it (main hand), the next raises it toward the creeper. */
	private static void shieldInHotbarIsTakenUpThenRaised() throws Exception {
		Fixture fixture = Fixture.create(2.0D);
		fixture.player.getInventory().setItem(3, new ItemStack(Items.SHIELD));
		fixture.player.getInventory().setSelectedSlot(0);
		ReflexActions.SprintAway run = fixture.cornered();

		ReflexActions.Step first = fixture.tick(run);
		check(first.status() == RUNNING && first.detail().contains("taking up the shield"), "the guard takes up the hotbar shield: " + first);
		AgentInputState take = fixture.only();
		check(take.selectedSlot() == 3, "the shield's hotbar slot is selected: " + take.selectedSlot());
		check(take.hand() == InteractionHand.MAIN_HAND, "taking up the shield carries the main hand");
		check(!take.use() && !take.attack(), "nothing is used or swung while the shield comes up");
		check(Math.abs(net.minecraft.util.Mth.wrapDegrees(take.yaw() - fixture.yawToCreeper())) < 1.0F, "the body faces the creeper");

		check(fixture.player.getMainHandItem().is(Items.SHIELD), "the sink put the shield in the main hand");
		for (int tick = 0; tick < 3; tick++) {
			ReflexActions.Step raised = fixture.tick(run);
			check(raised.status() == RUNNING && raised.detail().contains("shield raised"), "the shield is raised the next tick: " + raised);
			AgentInputState use = fixture.only();
			check(use.use() && use.hand() == InteractionHand.MAIN_HAND, "use is held with the main-hand shield");
			check(use.selectedSlot() == 3, "the shield's slot stays selected while it is raised");
		}
	}

	private static void shieldInEitherHandIsRaised() throws Exception {
		Fixture offhand = Fixture.create(2.0D);
		offhand.player.getInventory().setItem(Inventory.SLOT_OFFHAND, new ItemStack(Items.SHIELD));
		ReflexActions.SprintAway run = offhand.cornered();
		ReflexActions.Step step = offhand.tick(run);
		check(step.status() == RUNNING && step.detail().contains("shield raised"), "the offhand shield is raised: " + step);
		AgentInputState input = offhand.only();
		check(input.use() && input.hand() == InteractionHand.OFF_HAND, "use is held with the offhand shield");

		Fixture main = Fixture.create(2.0D);
		main.player.getInventory().setItem(5, new ItemStack(Items.SHIELD));
		main.player.getInventory().setSelectedSlot(5);
		run = main.cornered();
		step = main.tick(run);
		check(step.status() == RUNNING && step.detail().contains("shield raised"), "the main-hand shield is raised: " + step);
		input = main.only();
		check(input.use() && input.hand() == InteractionHand.MAIN_HAND && input.selectedSlot() == 5, "use is held with the main-hand shield");
	}

	/**
	 * With no shield the guard hits the creeper in its crosshair once recharged, and waits while recharging. The hit itself
	 * is checked: a held attack key on the input lands no hit in game.
	 */
	private static void noShieldSwingsWhenCharged() throws Exception {
		Fixture fixture = Fixture.create(2.0D);
		fixture.player.getInventory().setSelectedSlot(2);
		ReflexActions.SprintAway run = fixture.cornered();
		fixture.player.charge = 1.0F;
		ReflexActions.Step swing = fixture.tick(run);
		check(swing.status() == RUNNING && swing.detail().equals("cornered by a lit creeper with no shield, hitting it back"),
				"a charged guard hits the creeper back: " + swing);
		check(fixture.player.attacks.size() == 1 && fixture.player.attacks.getFirst() == fixture.creeper, "the hit lands on the creeper");
		AgentInputState aim = fixture.only();
		check(!aim.attack() && !aim.use(), "the hit is the server's, not a held attack key");
		check(aim.hand() == InteractionHand.MAIN_HAND && aim.selectedSlot() == 2, "the guard aims with the main hand, on the held slot");
		check(Math.abs(net.minecraft.util.Mth.wrapDegrees(aim.yaw() - fixture.yawToCreeper())) < 1.0F, "the guard faces the creeper");

		fixture.player.charge = 0.2F;
		ReflexActions.Step wait = fixture.tick(run);
		check(wait.status() == RUNNING && wait.detail().endsWith("(recharging)"), "a recharging guard waits: " + wait);
		AgentInputState recharge = fixture.only();
		check(!recharge.attack() && !recharge.use() && recharge.hand() == InteractionHand.MAIN_HAND, "the recharging guard keeps aiming");
		check(fixture.player.attacks.size() == 1, "no hit while recharging");

		fixture.player.charge = 1.0F;
		fixture.tick(run);
		fixture.only();
		check(fixture.player.attacks.size() == 2, "recharged, the guard hits again");

		Fixture far = Fixture.create(4.5D);
		ReflexActions.SprintAway farRun = far.cornered();
		far.player.charge = 1.0F;
		ReflexActions.Step reach = far.tick(farRun);
		check(reach.status() == RUNNING && reach.detail().endsWith("turning to hit it"), "a creeper beyond 3 blocks is not hit: " + reach);
		check(far.player.attacks.isEmpty(), "no hit at a creeper beyond 3 blocks");
		check(far.only().hand() == InteractionHand.MAIN_HAND, "the far guard still aims with the main hand");
	}

	private static void guardEndsWhenTheDangerGoes() throws Exception {
		Fixture fuseOut = Fixture.create(2.0D);
		ReflexActions.SprintAway run = fuseOut.cornered();
		fuseOut.tick(run);
		fuseOut.only();
		fuseOut.creeper.swellDir = -1;
		ReflexActions.Step out = fuseOut.tick(run);
		check(out.status() == DONE && out.detail().contains("fuse went out"), "the guard ends when the fuse goes out: " + out);

		Fixture gone = Fixture.create(2.0D);
		run = gone.cornered();
		gone.tick(run);
		gone.only();
		gone.creeper.alive = false;
		ReflexActions.Step blown = gone.tick(run);
		check(blown.status() == DONE && blown.detail().contains("creeper is gone"), "the guard ends when the creeper is gone: " + blown);
	}

	/** creeper.blockBlast: only late in the fuse, only while the shield still fits, only when the run ends inside the blast. */
	private static void blastShieldChoosesInTime() {
		check(BlastShield.ticksLeft(0.0F) == 30 && BlastShield.ticksLeft(1.0F) == 2 && BlastShield.ticksLeft(21.0F / 28.0F) == 9,
				"the fuse left is read from the swelling");
		check(!BlastShield.due(10, 2.0D, 0.0D, false), "with time left the run goes first");
		check(BlastShield.due(9, 2.0D, 0.0D, false), "stuck beside it with 9 ticks left: shield");
		check(BlastShield.due(6, 2.0D, 0.28D, false), "6 ticks left still fit the shield");
		check(!BlastShield.due(5, 2.0D, 0.0D, false), "5 ticks left do not: run on");
		check(!BlastShield.due(9, 3.8D, 0.28D, false), "a sprint that clears the blast is not stopped");
		check(BlastShield.due(9, 3.0D, 0.28D, false), "a sprint that ends inside the blast is");
		check(BlastShield.due(9, 3.5D, 3.0D, false), "one tick's push does not count as the run's pace");
		check(!BlastShield.due(9, 6.2D, -0.5D, false), "outside the blast nothing is raised");
		check(BlastShield.due(9, 7.0D, 0.28D, true), "a charged creeper's blast reaches twice as far");
	}

	private static void aRunCaughtByTheBlastRaisesTheShield() throws Exception {
		Fixture fixture = Fixture.create(2.5D);
		fixture.player.getInventory().setItem(Inventory.SLOT_OFFHAND, new ItemStack(Items.SHIELD));
		fixture.player.setYRot(180.0F);
		fixture.creeper.swelling = 21.0F / 28.0F;
		ReflexActions.SprintAway run = new ReflexActions.SprintAway(8.0D);
		run.blockBlast = true;
		run.blast.behind = (player, yaw) -> false;
		for (int tick = 0; tick < 5; tick++) {
			ReflexActions.Step step = fixture.tick(run);
			check(step.status() == RUNNING && step.detail().contains("shield raised"), "the shield comes up at once: " + step);
			AgentInputState input = fixture.only();
			check(input.use() && input.hand() == InteractionHand.OFF_HAND, "use is held from the first tick, while it still turns");
			fixture.creeper.swelling += 1.0F / 28.0F;
		}
		check(Math.abs(net.minecraft.util.Mth.wrapDegrees(fixture.player.getYRot() - fixture.yawToCreeper())) < 10.0F,
				"the eased turn is as good as done when the shield starts to block: " + fixture.player.getYRot());

		Fixture bare = Fixture.create(2.5D);
		bare.creeper.swelling = 21.0F / 28.0F;
		BlastShield level = new BlastShield();
		level.behind = (player, yaw) -> false;
		check(level.due(bare.player, bare.creeper) == null, "with no shield in hand the run goes on");
		bare.player.getInventory().setItem(Inventory.SLOT_OFFHAND, new ItemStack(Items.SHIELD));
		check(level.due(bare.player, bare.creeper) != null, "with one it stops");
		bare.player.airborne = true;
		check(level.due(bare.player, bare.creeper) == null, "in the middle of a hop it doesn't let the keys go");
		bare.player.airborne = false;
		float[] thrown = {Float.NaN};
		level.behind = (player, yaw) -> { thrown[0] = yaw; return true; };
		check(level.due(bare.player, bare.creeper) == null, "with a deadly drop or lava behind it runs on");
		check(Math.abs(net.minecraft.util.Mth.wrapDegrees(thrown[0] - bare.yawToCreeper() - 180.0F)) < 1.0F,
				"behind is straight away from the creeper: " + thrown[0]);
		level.behind = (player, yaw) -> false;
		bare.creeper.swellDir = -1;
		check(level.due(bare.player, bare.creeper) == null, "a fuse going out needs no shield");
	}

	private static final class Fixture {
		final GuardPlayer player;
		final GuardCreeper creeper;
		final List<AgentInputState> inputs = new ArrayList<>();

		private Fixture(GuardPlayer player, GuardCreeper creeper) {
			this.player = player;
			this.creeper = creeper;
		}

		/** The body at the end of a north-south tunnel, the creeper {@code distance} blocks up it (south). */
		static Fixture create(double distance) throws Exception {
			Field unsafeField = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			unsafeField.setAccessible(true);
			sun.misc.Unsafe unsafe = (sun.misc.Unsafe) unsafeField.get(null);
			GuardLevel level = (GuardLevel) unsafe.allocateInstance(GuardLevel.class);
			set(unsafe, level, Level.class, "dimension", Level.OVERWORLD);

			GuardPlayer player = (GuardPlayer) unsafe.allocateInstance(GuardPlayer.class);
			player.setId(1347);
			player.fixtureLevel = level;
			player.attacks = new ArrayList<>();
			UUID playerId = UUID.fromString("00000000-0000-4000-8000-000000000347");
			set(unsafe, player, Entity.class, "uuid", playerId);
			set(unsafe, player, Player.class, "gameProfile", new GameProfile(playerId, "Cornered"));
			set(unsafe, player, Entity.class, "type", McEntityTypes.PLAYER);
			set(unsafe, player, Entity.class, "level", level);
			// The main hand reads the selected hotbar slot, as in a game.
			var equipment = new net.minecraft.world.entity.player.PlayerEquipment(player);
			set(unsafe, player, LivingEntity.class, "equipment", equipment);
			set(unsafe, player, Player.class, "inventory", new Inventory(player, equipment));
			set(unsafe, player, Player.class, "abilities", new Abilities());
			set(unsafe, player, Player.class, "foodData", new FoodData());
			set(unsafe, player, LivingEntity.class, "activeEffects", new HashMap<>());
			set(unsafe, player, LivingEntity.class, "attributes",
					new net.minecraft.world.entity.ai.attributes.AttributeMap(Player.createAttributes().build()));
			place(unsafe, player, new Vec3(0.5D, 64.0D, 0.5D), 0.6D, 1.8D);
			unsafe.putFloat(player, unsafe.objectFieldOffset(Entity.class.getDeclaredField("eyeHeight")), 1.62F);
			entityData(unsafe, player);

			GuardCreeper creeper = (GuardCreeper) unsafe.allocateInstance(GuardCreeper.class);
			creeper.setId(1348);
			creeper.fixtureLevel = level;
			creeper.alive = true;
			creeper.swellDir = 1;
			creeper.swelling = 0.5F;
			set(unsafe, creeper, Entity.class, "uuid", UUID.fromString("00000000-0000-4000-8000-000000000348"));
			set(unsafe, creeper, Entity.class, "level", level);
			set(unsafe, creeper, LivingEntity.class, "activeEffects", new HashMap<>());
			set(unsafe, creeper, LivingEntity.class, "equipment", new EntityEquipment());
			place(unsafe, creeper, new Vec3(0.5D, 64.0D, 0.5D + distance), 0.6D, 1.7D);
			entityData(unsafe, creeper);

			level.entities = List.of(player, creeper);
			return new Fixture(player, creeper);
		}

		/** A creeper run that found every heading walled off and fell back to its guard (creeper.guard on). */
		ReflexActions.SprintAway cornered() throws Exception {
			ReflexActions.SprintAway run = new ReflexActions.SprintAway(8.0D);
			Field note = ReflexActions.SprintAway.class.getDeclaredField("guardNote");
			note.setAccessible(true);
			note.set(run, "no safe heading away: wall N, NE, NW, E, W");
			return run;
		}

		/** One reflex tick; a throw here is what the engine reports as a reflex error. */
		ReflexActions.Step tick(ReflexActions.SprintAway run) {
			ReflexActions.Step step;
			try {
				step = run.tick(new ReflexActions.Context(player, creeper, false, null), input -> {
					inputs.add(input);
					// The client turns to the leased look and selects the leased slot, as the input sink does in a game.
					player.setYRot(input.yaw());
					player.setXRot(input.pitch());
					player.getInventory().setSelectedSlot(input.selectedSlot());
				});
			} catch (RuntimeException error) {
				throw new AssertionError("the cornered guard threw (a reflex error in game): " + error, error);
			}
			check(step != null, "the guard reports a step");
			return step;
		}

		/** The one input this tick issued (a reflex applies at most one per tick). */
		AgentInputState only() {
			check(inputs.size() == 1, "exactly one input per tick: " + inputs.size());
			AgentInputState input = inputs.getFirst();
			inputs.clear();
			return input;
		}

		float yawToCreeper() {
			Vec3 delta = creeper.getBoundingBox().getCenter().subtract(player.getEyePosition());
			return (float) Math.toDegrees(Math.atan2(-delta.x, delta.z));
		}
	}

	/** Unit bootstrap leaves item components unbound; bind what a vanilla registry load gives the shield. */
	static final class ShieldBinding implements AutoCloseable {
		private final net.minecraft.core.Holder.Reference<net.minecraft.world.item.Item> holder = Items.SHIELD.builtInRegistryHolder();
		private final net.minecraft.core.component.DataComponentMap original;

		ShieldBinding() {
			original = holder.areComponentsBound() ? holder.components() : null;
			holder.bindComponents(net.minecraft.core.component.DataComponentMap.builder()
					.set(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE, 1)
					.set(net.minecraft.core.component.DataComponents.MAX_DAMAGE, 336)
					.set(net.minecraft.core.component.DataComponents.DAMAGE, 0).build());
		}

		@Override
		public void close() throws Exception {
			if (original != null) {
				holder.bindComponents(original);
				return;
			}
			Field components = net.minecraft.core.Holder.Reference.class.getDeclaredField("components");
			components.setAccessible(true);
			components.set(holder, null);
		}
	}

	static void place(sun.misc.Unsafe unsafe, Entity entity, Vec3 position, double width, double height) throws Exception {
		set(unsafe, entity, Entity.class, "position", position);
		set(unsafe, entity, Entity.class, "blockPosition", BlockPos.containing(position));
		set(unsafe, entity, Entity.class, "bb", new AABB(position.x - width / 2.0D, position.y, position.z - width / 2.0D,
				position.x + width / 2.0D, position.y + height, position.z + width / 2.0D));
	}

	@SuppressWarnings("unchecked")
	private static void entityData(sun.misc.Unsafe unsafe, LivingEntity entity) throws Exception {
		Field healthField = LivingEntity.class.getDeclaredField("DATA_HEALTH_ID");
		healthField.setAccessible(true);
		EntityDataAccessor<Float> health = (EntityDataAccessor<Float>) healthField.get(null);
		Field flagsField = Entity.class.getDeclaredField("DATA_SHARED_FLAGS_ID");
		flagsField.setAccessible(true);
		EntityDataAccessor<Byte> flags = (EntityDataAccessor<Byte>) flagsField.get(null);
		var items = new SynchedEntityData.DataItem<?>[Math.max(health.id(), flags.id()) + 1];
		items[health.id()] = new SynchedEntityData.DataItem<>(health, 20.0F);
		items[flags.id()] = new SynchedEntityData.DataItem<>(flags, (byte) 0);
		var constructor = SynchedEntityData.class.getDeclaredConstructor(
				net.minecraft.network.syncher.SyncedDataHolder.class, SynchedEntityData.DataItem[].class);
		constructor.setAccessible(true);
		set(unsafe, entity, Entity.class, "entityData", constructor.newInstance(entity, items));
	}

	static void set(sun.misc.Unsafe unsafe, Object target, Class<?> owner, String name, Object value) throws Exception {
		unsafe.putObject(target, unsafe.objectFieldOffset(owner.getDeclaredField(name)), value);
	}

	private static void check(boolean condition, String label) {
		if (!condition) throw new AssertionError("CreeperGuardVerification: " + label);
		assertions++;
	}

	/** A stone tunnel floor at y 63; the guard reads no terrain, only entities. */
	private static final class GuardLevel extends ServerLevel {
		private int fixtureEntityIds = 200_000;
		private List<Entity> entities;

		private GuardLevel() {
			super(null, Runnable::run, null, null, Level.OVERWORLD, null, false, 0L, List.of(), false);
		}

		public int getNextEntityId() { return ++fixtureEntityIds; }
		@Override public MinecraftServer getServer() { return null; }
		@Override public long getGameTime() { return 1_000L; }
		@Override public boolean hasChunkAt(BlockPos position) { return true; }
		@Override public boolean hasChunk(int x, int z) { return true; }
		@Override public int getHeight() { return 384; }
		@Override public int getMinY() { return -64; }
		@Override public int getMaxY() { return 320; }
		@Override public List<Entity> getEntities(Entity except, AABB bounds, java.util.function.Predicate<? super Entity> predicate) {
			return entities.stream().filter(entity -> entity != except).filter(entity -> entity.getBoundingBox().intersects(bounds))
					.filter(predicate).toList();
		}
		@Override public <T extends Entity> List<T> getEntitiesOfClass(Class<T> type, AABB bounds,
				java.util.function.Predicate<? super T> predicate) {
			return entities.stream().filter(type::isInstance).map(type::cast)
					.filter(entity -> entity.getBoundingBox().intersects(bounds)).filter(predicate).toList();
		}
		@Override public net.minecraft.world.level.material.FluidState getFluidState(BlockPos position) {
			return net.minecraft.world.level.material.Fluids.EMPTY.defaultFluidState();
		}
		@Override public BlockState getBlockState(BlockPos position) {
			return position.getY() < 64 ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState();
		}
	}

	private static final class GuardPlayer extends dev.agaminggod.mineagen.compat.TestServerPlayerBase {
		private GuardLevel fixtureLevel;
		private float charge = 1.0F;
		private List<Entity> attacks;
		private boolean airborne;

		private GuardPlayer() {
			super(null, null, null, null);
		}

		@Override public ServerLevel level() { return fixtureLevel; }
		@Override public boolean isAlive() { return true; }
		@Override public boolean isUsingItem() { return false; }
		@Override public boolean isSpectator() { return false; }
		@Override public boolean isCreative() { return false; }
		@Override public boolean onGround() { return !airborne; }
		@Override public boolean isInWater() { return false; }
		@Override public boolean isUnderWater() { return false; }
		@Override public boolean isInLava() { return false; }
		@Override public float getHealth() { return 20.0F; }
		@Override public net.minecraft.world.item.ItemCooldowns getCooldowns() { return new net.minecraft.world.item.ItemCooldowns(); }
		@Override public float getAttackStrengthScale(float partialTick) { return charge; }
		// The raised shield's attacker list reads each mob's swing through a mixin accessor, which this unit run (no
		// mixins) cannot load; a pinned guard faces its creeper whatever else is near, so the list does not change it.
		@Override public boolean hasLineOfSight(Entity entity) { return false; }
		@Override protected boolean testSwing(InteractionHand hand, boolean toSelf) { return true; }

		@Override
		public void attack(Entity target) {
			attacks.add(target);
		}
	}

	private static final class GuardCreeper extends Creeper {
		private GuardLevel fixtureLevel;
		private boolean alive;
		private int swellDir;
		private float swelling = 0.5F;

		private GuardCreeper() {
			super(null, null);
		}

		@Override public Level level() { return fixtureLevel; }
		@Override public boolean isAlive() { return alive; }
		@Override public int getSwellDir() { return swellDir; }
		@Override public float getSwelling(float partialTick) { return swellDir > 0 ? swelling : 0.0F; }
		@Override public boolean isPowered() { return false; }
		@Override public boolean isSilent() { return false; }
		@Override public boolean isInvisibleTo(Player observer) { return false; }
	}
}
