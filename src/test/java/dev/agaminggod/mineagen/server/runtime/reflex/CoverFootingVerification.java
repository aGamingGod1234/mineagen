package dev.agaminggod.mineagen.server.runtime.reflex;

import static dev.agaminggod.mineagen.server.runtime.reflex.CreeperGuardVerification.place;
import static dev.agaminggod.mineagen.server.runtime.reflex.CreeperGuardVerification.set;
import static dev.agaminggod.mineagen.server.runtime.reflex.ReflexScheduler.ActionStatus.DONE;
import static dev.agaminggod.mineagen.server.runtime.reflex.ReflexScheduler.ActionStatus.FAILED;
import static dev.agaminggod.mineagen.server.runtime.reflex.ReflexScheduler.ActionStatus.RUNNING;

import com.mojang.serialization.Lifecycle;
import dev.agaminggod.mineagen.compat.McEntityTypes;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.runtime.controller.BrinkGuard;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Scripted poses, vanilla block collisions and the actual wall and cover inputs. */
public final class CoverFootingVerification {
	private static final BlockPos SITE = new BlockPos(0, 10, 0);
	private static sun.misc.Unsafe unsafe;
	private static int assertions;
	private static boolean verbose;
	private static final List<String> failures = new ArrayList<>();

	private CoverFootingVerification() { }

	public static void main(String[] args) throws Exception {
		verbose = true;
		System.out.println("PASS: " + verify() + " shelter and cover assertions");
	}

	public static int verify() throws Exception {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
		field.setAccessible(true);
		unsafe = (sun.misc.Unsafe) field.get(null);
		assertions = 0;
		failures.clear();
		walling(1);
		walling(-1);
		cover();
		escapeGaze("default-breath");
		escapeGaze("default-end-throw");
		try (var binding = new CreeperGuardVerification.ShieldBinding()) {
			bouncing(false);
			bouncing(true);
			guardedWalk();
		}
		if (!failures.isEmpty()) throw new AssertionError(failures.toString());
		return assertions;
	}

	private static void check(boolean ok, String name) {
		if (!ok) failures.add(name);
		assertions++;
		if (verbose) System.out.println((ok ? "PASS " : "FAIL ") + name);
	}

	private static void walling(int side) throws Exception {
		Fixture f = new Fixture();
		World w = f.world;
		// Mirror the shot and the view too. An unseen drop on the far side of a shove rules out the inland stand.
		place(unsafe, f.shooter, new Vec3(0.5, 10, 0.5 - side * 9), 0.6, 1.8);
		f.body.setYRot(side == 1 ? 0 : 180);
		w.blocks.put(SITE.above(2), Blocks.STONE.defaultBlockState());
		for (int y = 0; y < 2; y++) {
			for (BlockPos wall : List.of(SITE.east(), SITE.west(), SITE.offset(0, 0, -side))) {
				w.blocks.put(wall.above(y), Blocks.STONE.defaultBlockState());
			}
		}
		for (int i = 1; i <= 12; i++) w.blocks.put(SITE.below(i), Blocks.AIR.defaultBlockState());
		f.move(0.404, 10, 0.5 + side * 0.49);
		Vec3 centre = new Vec3(0.5, 10, 0.5);
		check(!w.noCollision(f.body, f.body.getBoundingBox().move(0, -0.1, 0))
				&& w.noCollision(f.body, f.body.getBoundingBox().move(centre.subtract(f.body.position())).move(0, -0.1, 0))
				&& BrinkGuard.brinkFrom(f.body, centre, f.shooter.position()) == null, "only the edge supports the body " + side);
		var defend = new ReflexActions.Defend();
		var offBrink = defend.getClass().getDeclaredMethod("offBrink", ServerPlayer.class, net.minecraft.world.entity.LivingEntity.class,
				java.util.function.Consumer.class, String.class);
		offBrink.setAccessible(true);
		var step = (ReflexActions.Step) offBrink.invoke(defend, f.body, f.shooter, (java.util.function.Consumer<AgentInputState>) f.keys::add, "");
		check(step != null && step.status() == RUNNING && f.keys.size() == 1 && f.keys.getFirst().sneak()
				&& f.keys.getFirst().forward() > 0, "defend heads inland " + side);
		f.keys.clear();
		// Start both versions with a chosen stand, even if the first decision missed the hole.
		var inland = defend.getClass().getDeclaredField("inland");
		inland.setAccessible(true);
		inland.set(defend, centre.add(0, 0, side));
		BlockPos support = SITE.offset(0, -1, side);
		w.blocks.put(support, Blocks.AIR.defaultBlockState());
		offBrink.invoke(defend, f.body, f.shooter, (java.util.function.Consumer<AgentInputState>) f.keys::add, "");
		check(f.keys.isEmpty(), "no step to a vanished inland stand " + side);
		w.blocks.remove(support);
		f.keys.clear();
		var wall = new ReflexActions.WallIn(f.shooter);
		var attempt = wall.tick(f.context, f.keys::add);
		check(attempt.status() == FAILED && f.keys.isEmpty(), "no step into shaft " + side + ", " + attempt.detail());
		wall.end(f.body);
		f.keys.clear();
		w.blocks.put(SITE.below(), Blocks.STONE.defaultBlockState());
		wall = new ReflexActions.WallIn(f.shooter);
		check(wall.tick(f.context, f.keys::add).status() == RUNNING && f.keys.size() == 1 && f.keys.getFirst().sneak()
				&& f.keys.getFirst().forward() < 0, "crouch inward on stone " + side);
		f.keys.clear();
		f.body.airborne = true;
		f.move(0.404, 11, 0.5 + side * 0.49);
		var lifted = wall.tick(f.context, f.keys::add);
		check(lifted.status() == RUNNING && f.keys.size() == 1, "a hit that lifts the body does not end the walls " + side + ", " + lifted.detail());
		f.body.airborne = false;
		f.move(0.404, 10, 0.5 + side * 0.49);
		f.keys.clear();
		w.blocks.put(SITE.below(), Blocks.AIR.defaultBlockState());
		var changed = wall.tick(f.context, f.keys::add);
		check(changed.status() == FAILED && f.keys.isEmpty(), "stop if floor disappears " + side + ", " + changed.detail());
		wall.end(f.body);
		w.blocks.put(SITE.below(), Blocks.STONE_SLAB.defaultBlockState());
		check(ReflexActions.WallIn.refusal(f.body, SITE, f.shooter.position()) == null, "slab within step " + side);
		w.blocks.put(SITE.below(), Blocks.STONE.defaultBlockState());
		w.blocks.put(SITE, Blocks.WATER.defaultBlockState());
		f.body.water = true;
		f.body.airborne = true;
		f.move(0.5, 10.75, 0.5);
		check(ReflexActions.WallIn.settling(f.body) && ReflexActions.WallIn.refusal(f.body, SITE, f.shooter.position()) == null,
				"settle in shallow water " + side);
		w.blocks.remove(SITE);
		f.body.water = false;
		for (int y = 0; y < 2; y++) w.blocks.put(SITE.offset(0, y, side), Blocks.STONE.defaultBlockState());
		w.blocks.remove(SITE.above(2));
		f.move(0.5, 11.1, 0.5);
		check(ReflexActions.WallIn.enclosed(w, SITE) && ReflexActions.WallIn.refusal(f.body, SITE, f.shooter.position()) == null,
				"roof jump in closed walls " + side);
		SeenTerrain.forget(f.body);
	}

	private static void cover() throws Exception {
		Fixture f = new Fixture();
		var walk = new ReflexActions.TakeCover(3, false, true, false);
		check(f.tick(walk).status() == RUNNING && f.keys.getFirst().forward() > 0, "starts walking to cover");
		f.move(0.5, 10, 1.5);
		check(f.tick(walk).status() == DONE && f.keys.isEmpty(), "arrives in cover");

		f.world.hiddenAfter = 2;
		f.move(0.5, 10, 0.5);
		walk = new ReflexActions.TakeCover(3, false);
		boolean moving = true;
		for (int z = 0; z <= 1; z++) {
			f.move(0.5, 10, z + 0.5);
			for (int i = 0; i < 20; i++) moving &= f.tick(walk).status() == RUNNING && f.keys.size() == 1;
		}
		f.move(0.5, 10, 2.5);
		check(moving && f.tick(walk).status() == DONE, "each step gets its own stall window");
		SeenTerrain.forget(f.body);

		f = new Fixture();
		f.world.blocks.put(SITE.south(), Blocks.STONE.defaultBlockState());
		walk = new ReflexActions.TakeCover(3, false);
		check(f.tick(walk).status() == RUNNING && f.keys.getFirst().jump(), "jumps up a real step");
		f.body.airborne = true;
		f.move(0.5, 10.7, 0.8);
		check(f.tick(walk).status() == RUNNING && !f.keys.getFirst().jump(), "continues in the air");
		f.body.airborne = false;
		f.move(0.5, 11, 1.5);
		check(f.tick(walk).status() == DONE, "lands on higher cover");
		SeenTerrain.forget(f.body);

		f = new Fixture();
		walk = new ReflexActions.TakeCover(3, false);
		f.tick(walk);
		f.world.blocks.put(SITE.south(), Blocks.LAVA.defaultBlockState());
		SeenTerrain.forget(f.body);
		f.move(0.5, 10, 0.9);
		ReflexActions.Step lava = null;
		for (int i = 0; i < 5; i++) lava = f.tick(walk);
		check(lava.status() == RUNNING && lava.detail().contains("lava") && f.keys.isEmpty(), "new lava cancels the next step");
		SeenTerrain.forget(f.body);

		f = new Fixture();
		walk = new ReflexActions.TakeCover(3, false);
		f.tick(walk);
		for (int y = 6; y < 10; y++) for (int z = 0; z <= 1; z++) {
			f.world.blocks.put(new BlockPos(0, y, z), Blocks.AIR.defaultBlockState());
		}
		f.body.airborne = true;
		f.move(0.5, 7, 0.5);
		check(f.tick(walk).status() == RUNNING && !f.keys.isEmpty(), "a fall in flight waits for landing");
		f.body.airborne = false;
		f.move(0.5, 6, 0.5);
		SeenTerrain.forget(f.body);
		check(f.tick(walk).status() == RUNNING && f.keys.isEmpty(), "drops stale climb on landing");
		check(f.tick(walk).status() == RUNNING && f.keys.size() == 1 && !f.keys.getFirst().jump()
				&& f.keys.getFirst().forward() > 0, "new path follows lower floor away from shooter");
		f.move(0.5, 6, 1.5);
		check(f.tick(walk).status() == DONE, "arrives at lower cover");
		SeenTerrain.forget(f.body);

		f = new Fixture();
		walk = new ReflexActions.TakeCover(3, false, false, false);
		f.tick(walk);
		f.world.hiddenAfter = 99;
		ReflexActions.Step last = null;
		boolean pressedOn = false;
		for (int i = 1; i <= 50; i++) {
			f.move(0.5, 10 + (i % 2) * 0.5, 0.5);
			last = f.tick(walk);
			if (i >= 30 && !f.keys.isEmpty()) pressedOn |= f.keys.getFirst().forward() != 0 || f.keys.getFirst().strafe() != 0;
			if (last.status() != RUNNING) break;
		}
		check(last.status() == FAILED && !pressedOn, "hands back if no cover remains after a stall");
		SeenTerrain.forget(f.body);
	}

	private static void bouncing(boolean shield) throws Exception {
		var f = new Fixture();
		if (shield) f.body.shield = new ItemStack(Items.SHIELD);
		var walk = new ReflexActions.TakeCover(3, false, true, false);
		int replans = 0;
		int stopped = 0;
		for (int i = 1; i <= 70; i++) {
			f.move(0.5, i % 2 == 1 ? 10 : 10.5, 0.5);
			var step = f.tick(walk);
			if (step.status() == FAILED) { stopped = i; break; }
			if (step.status() != RUNNING) throw new AssertionError("claimed cover without moving");
			if (f.keys.isEmpty()) replans++;
		}
		check(replans == 1 && stopped > 30 && stopped <= 65 && f.keys.isEmpty(), "bounded bounce recovery, shield " + shield
				+ ", replans " + replans + ", " + (stopped == 0 ? "still walking at 70" : "stopped at " + stopped));
		SeenTerrain.forget(f.body);
	}

	private static void guardedWalk() throws Exception {
		var f = new Fixture();
		f.body.shield = new ItemStack(Items.SHIELD);
		var walk = new ReflexActions.TakeCover(3, false, true, false);
		boolean guarded = true;
		for (int i = 0; i < 28; i++) guarded &= f.tick(walk).status() == RUNNING && f.keys.size() == 1 && f.keys.getFirst().use();
		// Inject the last sighting, so the next six ticks turn to block without spending the movement budget.
		var from = walk.getClass().getDeclaredField("shotFrom");
		from.setAccessible(true);
		from.set(walk, f.shooter.position());
		var tick = walk.getClass().getDeclaredField("shotTick");
		tick.setAccessible(true);
		tick.setLong(walk, f.world.time + 1);
		boolean blocked = true;
		for (int i = 0; i < 6; i++) blocked &= f.tick(walk).detail().contains("blocking a shot")
				&& f.keys.getFirst().use() && f.keys.getFirst().forward() == 0;
		check(guarded && blocked, "shot pauses a shield walk");
		for (int i = 1; i <= 45; i++) {
			f.move(0.5, 10, 0.5 + 0.012 * i);
			guarded &= f.tick(walk).status() == RUNNING && f.keys.size() == 1 && f.keys.getFirst().movementBasis() != null;
		}
		f.move(0.5, 10, 1.5);
		check(guarded && f.tick(walk).status() == DONE, "slow shield walk survives the pause");
		SeenTerrain.forget(f.body);
	}

	/** The gaze reflex cannot interrupt either escape. Feed the real run an already chosen line of footing. */
	private static void escapeGaze(String id) throws Exception {
		var f = new Fixture();
		set(unsafe, f.world, Level.class, "dimension", Level.END);
		set(unsafe, f.body, net.minecraft.world.entity.LivingEntity.class, "equipment", new EntityEquipment());
		var mob = (PathEnderman) unsafe.allocateInstance(PathEnderman.class);
		mob.setId(2323);
		set(unsafe, mob, Entity.class, "level", f.world);
		set(unsafe, mob, Entity.class, "type", McEntityTypes.ENDERMAN);
		unsafe.putFloat(mob, unsafe.objectFieldOffset(Entity.class.getDeclaredField("eyeHeight")), 2.55F);
		// Eye level crosses a flat approach at range and a one-block drop closer in.
		Vec3 at = "default-end-throw".equals(id) ? new Vec3(0.5, 9, 16.5) : new Vec3(0.5, 10, 24.5);
		if (at.y < 10) f.world.blocks.put(BlockPos.containing(at), Blocks.AIR.defaultBlockState());
		place(unsafe, mob, at, 0.6, 2.9);
		f.world.enderman = mob;
		var scheduler = new ReflexScheduler();
		scheduler.replace(EndBreathFloorVerification.endDefaults(), 0);
		var yes = new ReflexScheduler.Sense(true, false);
		check(id.equals(scheduler.step(1, Map.of(id, yes), RUNNING, "", false).started()), id + " starts");
		var escape = ReflexActions.createForRule(scheduler.rule(id));
		var path = java.util.stream.IntStream.rangeClosed(1, 5)
				.mapToObj(z -> new dev.agaminggod.mineagen.client.navigation.GridPosition(0, 10, z)).toList();
		set(unsafe, escape, escape.getClass(), "walk", new ReflexActions.PathWalk(path));
		if (escape instanceof ReflexActions.SprintAway) set(unsafe, escape, escape.getClass(), "walkNote", "; along known ground");
		var context = new ReflexActions.Context(f.body, null, false, null, new Vec3(0.5, 10, -1.5));
		check(mob.isLookingAtMe(f.body, 0.025D, true, false, mob.getEyeY()), id + " level view meets visible eyes");
		int stares = 0;
		boolean keptRunning = true;
		for (int i = 0; i < 8; i++) {
			f.move(0.5, 10, 0.5 + i * 0.25);
			f.keys.clear();
			f.world.time++;
			boolean gaze = mob.isLookingAtMe(f.body, 0.05D, true, false, mob.getEyeY());
			var step = escape.tick(context, f.keys::add);
			var key = f.keys.getFirst();
			keptRunning &= step.status() == RUNNING && f.keys.size() == 1 && key.forward() == 1 && key.sprint()
					&& !key.jump() && !key.use() && key.yaw() == 0;
			f.body.setYRot(key.yaw());
			f.body.setYHeadRot(key.yaw());
			f.body.setXRot(key.pitch());
			if (mob.isLookingAtMe(f.body, 0.025D, true, false, mob.getEyeY())) stares++;
			var senses = Map.of(id, yes, "default-gaze", new ReflexScheduler.Sense(gaze, false));
			keptRunning &= !scheduler.step(i + 2, senses, step.status(), "", false).changed();
		}
		check(keptRunning, id + " keeps sprinting along the path through the initial gaze");
		check(stares == 0, id + " stares on " + stares + " of 8 escape steps");
		// Mid-turn the applied yaw differs from the path heading. Only the intermediate view would provoke it.
		f.body.setYRot(45);
		f.body.setXRot(0);
		float nextYaw = dev.agaminggod.mineagen.server.runtime.input.AgentInputStates.turnYaw(45, 0);
		place(unsafe, mob, f.body.position().add(Vec3.directionFromRotation(0, nextYaw).scale(24)), 0.6, 2.9);
		f.keys.clear();
		escape.tick(context, f.keys::add);
		var turn = f.keys.getFirst();
		f.body.setYRot(turn.yaw());
		f.body.setYHeadRot(turn.yaw()); // Player.aiStep copies yaw to head yaw.
		check(turn.yaw() == nextYaw && mob.isLookingAtMe(f.body, 0.025D, true, false, mob.getEyeY()), id + " turns through the eyes");
		f.body.setXRot(turn.pitch());
		check(!mob.isLookingAtMe(f.body, 0.025D, true, false, mob.getEyeY()), id + " clears the eyes mid-turn");
		f.body.setYRot(0);
		f.body.setYHeadRot(0);
		// Looking down from a vertical shot, the next pitch sits exactly at the turn limit.
		// Clamping a correction back onto the same eyes would still provoke this mob.
		place(unsafe, mob, f.body.getEyePosition().add(0, 12 - mob.getEyeHeight(), 12), 0.6, 2.9);
		f.body.setXRot(-45);
		check(mob.isLookingAtMe(f.body, 0.025D, true, false, mob.getEyeY()), id + " unguarded pitch meets raised eyes");
		f.body.setXRot(-90);
		f.keys.clear();
		escape.tick(context, f.keys::add);
		f.body.setXRot(f.keys.getFirst().pitch());
		check(f.body.getXRot() <= -45 && !mob.isLookingAtMe(f.body, 0.025D, true, false, mob.getEyeY()),
				id + " clears raised eyes inside the turn limit");
		place(unsafe, mob, at, 0.6, 2.9);
		for (boolean hidden : List.of(true, false)) {
			f.world.blockSight = hidden;
			mob.target = hidden ? null : f.body;
			check(f.body.hasLineOfSight(mob) != hidden, id + " sight control, hidden " + hidden);
			f.body.setXRot(0);
			f.keys.clear();
			escape.tick(context, f.keys::add);
			check(f.keys.getFirst().pitch() == 0, id + " leaves the view alone when " + (hidden ? "hidden" : "already attacking"));
		}
		mob.target = null;
		var r = scheduler.rule(id);
		var custom = ReflexActions.createForRule(new ReflexSpec.Rule(id, r.kind(), r.priority(), r.when(), r.action(), r.until(),
				r.maxMs(), r.cooldownMs(), r.ttlMs(), r.maxFirings(), r.wake(), false));
		set(unsafe, custom, custom.getClass(), "walk", new ReflexActions.PathWalk(path));
		if (custom instanceof ReflexActions.SprintAway) set(unsafe, custom, custom.getClass(), "walkNote", "; along known ground");
		f.keys.clear();
		custom.tick(context, f.keys::add);
		check(f.keys.getFirst().pitch() == 0, id + " a custom rule with the same name keeps its view");
		SeenTerrain.forget(f.body);
	}

	private static final class PathEnderman extends dev.agaminggod.mineagen.compat.TestEndermanBase {
		net.minecraft.world.entity.LivingEntity target;
		@Override public boolean isAlive() { return true; }
		@Override public boolean isInvisibleTo(net.minecraft.world.entity.player.Player observer) { return false; }
		@Override public net.minecraft.world.entity.LivingEntity getTarget() { return target; }
	}

	private static final class Fixture {
		final World world;
		final Body body;
		final Shooter shooter;
		final ReflexActions.Context context;
		final List<AgentInputState> keys = new ArrayList<>();

		Fixture() throws Exception {
			world = (World) unsafe.allocateInstance(World.class);
			world.blocks = new HashMap<>();
			world.hiddenAfter = 1;
			var enchantments = new MappedRegistry<>(Registries.ENCHANTMENT, Lifecycle.stable());
			world.registries = new RegistryAccess.ImmutableRegistryAccess(List.of(enchantments.freeze()));
			set(unsafe, world, Level.class, "dimension", Level.OVERWORLD);
			body = (Body) unsafe.allocateInstance(Body.class);
			body.setId(2321);
			body.world = world;
			body.inventory = new Inventory(body, new EntityEquipment());
			body.shield = ItemStack.EMPTY;
			set(unsafe, body, Entity.class, "level", world);
			set(unsafe, body, Entity.class, "uuid", UUID.randomUUID());
			set(unsafe, body, Entity.class, "type", McEntityTypes.PLAYER);
			unsafe.putFloat(body, unsafe.objectFieldOffset(Entity.class.getDeclaredField("eyeHeight")), 1.62F);
			move(0.5, 10, 0.5);
			shooter = (Shooter) unsafe.allocateInstance(Shooter.class);
			shooter.setId(2322);
			set(unsafe, shooter, Entity.class, "level", world);
			set(unsafe, shooter, Entity.class, "type", McEntityTypes.BLAZE);
			place(unsafe, shooter, new Vec3(0.5, 10, -8.5), 0.6, 1.8);
			context = new ReflexActions.Context(body, shooter, false, null);
		}

		void move(double x, double y, double z) throws Exception {
			place(unsafe, body, new Vec3(x, y, z), 0.6, 1.8);
		}

		ReflexActions.Step tick(ReflexActions.TakeCover walk) {
			keys.clear();
			world.time++;
			return walk.tick(context, keys::add);
		}
	}

	private static final class Body extends ServerPlayer {
		World world;
		boolean airborne, water;
		Inventory inventory;
		ItemStack shield;
		Body() { super(null, null, null, null); }
		@Override public ServerLevel level() { return world; }
		@Override public boolean onGround() { return !airborne; }
		@Override public boolean isInWater() { return water; }
		@Override public boolean isInLava() { return false; }
		@Override public boolean isUnderWater() { return false; }
		@Override public boolean onClimbable() { return false; }
		@Override public boolean isShiftKeyDown() { return false; }
		@Override public boolean hasEffect(net.minecraft.core.Holder<net.minecraft.world.effect.MobEffect> effect) { return false; }
		@Override public Inventory getInventory() { return inventory; }
		@Override public ItemStack getMainHandItem() { return ItemStack.EMPTY; }
		@Override public ItemStack getOffhandItem() { return shield; }
		@Override public ItemStack getItemInHand(net.minecraft.world.InteractionHand hand) { return hand == net.minecraft.world.InteractionHand.OFF_HAND ? shield : ItemStack.EMPTY; }
		@Override public FoodData getFoodData() { return new FoodData(); }
		@Override public float maxUpStep() { return 0.6F; }
		@Override public float getHealth() { return 20; }
		@Override public float getAbsorptionAmount() { return 0; }
	}

	private static final class Shooter extends Blaze {
		Shooter() { super(null, null); }
		@Override public boolean isAlive() { return true; }
		@Override public boolean hasLineOfSight(Entity entity) { return true; }
		@Override public boolean isShiftKeyDown() { return false; }
		@Override public ItemStack getMainHandItem() { return ItemStack.EMPTY; }
	}

	private static final class World extends dev.agaminggod.mineagen.compat.TestServerLevelBase {
		Map<BlockPos, BlockState> blocks;
		RegistryAccess registries;
		long time;
		int hiddenAfter;
		PathEnderman enderman;
		boolean blockSight;
		World() { super(null, Runnable::run, null, null, Level.OVERWORLD, null, false, 0L, List.of(), false); }
		@Override public RegistryAccess registryAccess() { return registries; }
		@Override public long getGameTime() { return time; }
		@Override public boolean hasChunk(int x, int z) { return true; }
		@Override public boolean hasChunkAt(BlockPos pos) { return true; }
		@Override public int getHeight() { return 384; }
		@Override public int getMinY() { return -64; }
		@Override public int getMaxY() { return 320; }
		@Override public net.minecraft.world.level.BlockGetter getChunkForCollisions(int x, int z) { return this; }
		@Override public List<net.minecraft.world.phys.shapes.VoxelShape> getEntityCollisions(Entity e, AABB b) { return List.of(); }
		@Override public net.minecraft.world.level.border.WorldBorder getWorldBorder() { return new net.minecraft.world.level.border.WorldBorder(); }
		@Override public <T extends Entity> List<T> getEntitiesOfClass(Class<T> type, AABB box,
				java.util.function.Predicate<? super T> test) {
			if (type.isInstance(enderman) && box.intersects(enderman.getBoundingBox()) && test.test(type.cast(enderman))) return List.of(type.cast(enderman));
			return List.of();
		}
		@Override public BlockState getBlockState(BlockPos pos) {
			return blocks.getOrDefault(pos, pos.getY() < 10 ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState());
		}
		@Override public net.minecraft.world.level.material.FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
		@Override public BlockHitResult clip(ClipContext ray) {
			// The End test can block sight. For the shooter, use its own sight line. The next cell south hides both torso and head.
			if (blockSight || ray.getFrom().z < -8 && ray.getTo().z > hiddenAfter) {
				return new BlockHitResult(ray.getTo(), Direction.NORTH, BlockPos.containing(ray.getTo()), false);
			}
			return BlockHitResult.miss(ray.getTo(), Direction.UP, BlockPos.containing(ray.getTo()));
		}
	}
}
