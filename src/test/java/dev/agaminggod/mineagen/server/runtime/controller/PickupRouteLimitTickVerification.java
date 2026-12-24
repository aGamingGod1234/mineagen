package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.PathNode;
import dev.agaminggod.mineagen.client.navigation.PathOutcome;
import dev.agaminggod.mineagen.client.navigation.PathPlan;
import dev.agaminggod.mineagen.client.navigation.TraversalType;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * pick_up_item's walk limit through the controller's own tick, with a stub body, level and drop and no physics: a route
 * longer than the straight line, or through cobwebs (crouched under a fight's sneak:true), raises the walk limit.
 */
public final class PickupRouteLimitTickVerification {
	private static final long TIMEOUT_MS = 30_000L;
	private static final Vec3 HERE = new Vec3(0.5D, 64.0D, 0.5D);
	private static final Vec3 LEDGE_DROP = new Vec3(8.5D, 67.0D, 0.5D);
	private static int assertions;
	private static sun.misc.Unsafe unsafe;

	private PickupRouteLimitTickVerification() {
	}

	public static void main(String[] arguments) throws Exception {
		System.out.println("PASS: " + verify() + " pickup route limit tick assertions");
	}

	public static int verify() throws Exception {
		assertions = 0;
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		Field singleton = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
		singleton.setAccessible(true);
		unsafe = (sun.misc.Unsafe) singleton.get(null);
		// The drop's stack needs its item's components; bind a stack size only when nothing else has, and put it back after.
		var holder = Items.COBBLESTONE.builtInRegistryHolder();
		Field components = net.minecraft.core.Holder.Reference.class.getDeclaredField("components");
		components.setAccessible(true);
		Object original = components.get(holder);
		if (!holder.areComponentsBound()) holder.bindComponents(net.minecraft.core.component.DataComponentMap.builder()
				.set(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE, 64).build());
		try {
			verifyLedgeRoute();
			verifyStraightRoute();
			verifyCobwebRoute();
			verifyCrouchedCobwebRoute();
			verifyDropBehindTheLip();
		} finally {
			components.set(holder, original);
		}
		return assertions;
	}

	/** A drop on a ledge 8 blocks off whose only way up is a stair 12 blocks along and back (PickupBudgetVerification's ledge). */
	private static void verifyLedgeRoute() throws Exception {
		List<GridPosition> ledge = new ArrayList<>();
		for (int z = 1; z <= 12; z++) ledge.add(new GridPosition(0, 64, z));
		for (int x = 1; x <= 8; x++) ledge.add(new GridPosition(x, 64 + Math.min(x, 3), 12));
		for (int z = 11; z >= 0; z--) ledge.add(new GridPosition(8, 67, z));
		double straight = HERE.distanceTo(LEDGE_DROP);
		double blocks = PickupBudget.routeBlocks(HERE.x, HERE.y, HERE.z, ledge);
		long straightLimit = PickupBudget.walkLimitMs(straight, TIMEOUT_MS);
		long routeLimit = PickupBudget.walkLimitMs(blocks, TIMEOUT_MS);
		check(routeLimit > straightLimit + 5_000L && routeLimit + 1_000L < TIMEOUT_MS, "the fixture's route limit sits well between the straight line's and the call's");

		Fixture fixture = fixture(LEDGE_DROP, ledge);
		ServerController.TickResult first = fixture.pickup.tick(fixture.player, 50L);
		check("UNSUPPORTED_NAVIGATION_MODE".equals(first.reasonCode()), "the walk got its tick and handed back at its first check: " + first);
		long limit = (Long) get(fixture.pickup, "walkLimitMs");
		System.out.printf("K3 tick metric: ledge drop %.1f blocks off, %.1f blocks of planned route: controller walk limit %.1f s (straight line %.1f s)%n",
				straight, blocks, limit / 1000.0D, straightLimit / 1000.0D);
		check(limit == routeLimit, "the controller's walk limit follows the planned route once it is known: " + limit + " ms, route " + routeLimit
				+ " ms, straight line " + straightLimit + " ms");

		ServerController.TickResult between = fixture.pickup.tick(fixture.player, (straightLimit + routeLimit) / 2L);
		check(!"ITEM_PICKUP_TIMED_OUT".equals(between.reasonCode()) && "UNSUPPORTED_NAVIGATION_MODE".equals(between.reasonCode()),
				"past the straight line's limit but within the route's the walk still runs: " + between);

		ServerController.TickResult late = fixture.pickup.tick(fixture.player, routeLimit + 50L);
		String expected = String.format(java.util.Locale.ROOT, "%.1f blocks away by its %.1f-block planned route within the %.1f s pickup walk limit",
				straight, blocks, routeLimit / 1000.0D);
		check("ITEM_PICKUP_TIMED_OUT".equals(late.reasonCode()) && late.message().contains(expected),
				"past the route's limit the pickup times out naming the route it had time for: " + late.message());
	}

	/** A route no longer than the straight line leaves the straight line's limit and its message as they were. */
	private static void verifyStraightRoute() throws Exception {
		Vec3 drop = new Vec3(8.5D, 64.0D, 0.5D);
		List<GridPosition> straight = new ArrayList<>();
		for (int x = 1; x <= 8; x++) straight.add(new GridPosition(x, 64, 0));
		long straightLimit = PickupBudget.walkLimitMs(8.0D, TIMEOUT_MS);
		Fixture fixture = fixture(drop, straight);
		// Built as a fight's or barter's drop collection builds it, with no keepsKnockbackMargin().
		check(get(fixture.pickup, "knockbackHolds") == null, "a pickup that does not opt in has no knockback holds");
		fixture.pickup.tick(fixture.player, 50L);
		check((Long) get(fixture.pickup, "walkLimitMs") == straightLimit, "a straight route keeps the straight line's limit");
		ServerController.TickResult late = fixture.pickup.tick(fixture.player, straightLimit + 50L);
		check("ITEM_PICKUP_TIMED_OUT".equals(late.reasonCode())
				&& late.message().endsWith("dropped item 8.0 blocks away within the 8.8 s pickup walk limit"),
				"the straight line's timeout names only the distance: " + late.message());
	}

	/** A drop 8 blocks off along a straight row of cobwebs: well under a block a second, so the length limit runs out first. */
	private static void verifyCobwebRoute() throws Exception {
		Vec3 drop = new Vec3(8.5D, 64.0D, 0.5D);
		List<GridPosition> row = new ArrayList<>();
		for (int x = 1; x <= 8; x++) row.add(new GridPosition(x, 64, 0));
		long lengthLimit = PickupBudget.walkLimitMs(8.0D, TIMEOUT_MS);

		Fixture fixture = cobwebFixture(drop, row, TIMEOUT_MS);
		ServerNavigationController walk = (ServerNavigationController) get(fixture.pickup, "navigation");
		double seconds = walk.plannedTravelSeconds();
		check(seconds > 10.0D, "the walk's own estimate reads the cobwebs as slow ground: " + seconds + " s for 8 blocks");
		ServerController.TickResult first = fixture.pickup.tick(fixture.player, 50L);
		check("UNSUPPORTED_NAVIGATION_MODE".equals(first.reasonCode()), "the walk got its tick and handed back at its first check: " + first);
		long limit = (Long) get(fixture.pickup, "walkLimitMs");
		System.out.printf("K3 tick metric: 8 blocks of cobweb, %.1f s to walk: controller walk limit %.1f s (length alone %.1f s)%n",
				seconds, limit / 1000.0D, lengthLimit / 1000.0D);
		check(limit == PickupBudget.BASE_MS + Math.round(seconds * 1_000.0D), "the controller's walk limit is the route's walking time plus the base: " + limit + " ms");

		ServerController.TickResult past = fixture.pickup.tick(fixture.player, lengthLimit + 50L);
		check("UNSUPPORTED_NAVIGATION_MODE".equals(past.reasonCode()), "past the length limit an uninterrupted cobweb walk still runs: " + past);

		ServerController.TickResult late = fixture.pickup.tick(fixture.player, limit + 50L);
		check("ITEM_PICKUP_TIMED_OUT".equals(late.reasonCode()) && late.message().contains(String.format(java.util.Locale.ROOT,
				"by its 8.0-block planned route (about %.1f s to walk over its ground) within the %.1f s pickup walk limit", seconds, limit / 1000.0D)),
				"past the route's walking time the pickup times out naming it: " + late.message());

		Fixture capped = cobwebFixture(drop, row, 10_000L);
		capped.pickup.tick(capped.player, 50L);
		check((Long) get(capped.pickup, "walkLimitMs") == 10_000L, "a slow route never passes the call's own timeout");
	}

	/** A fight's sneak:true holds the pickup walk crouched: the limit past two cobwebs is the crouched walking time plus the base. */
	private static void verifyCrouchedCobwebRoute() throws Exception {
		Vec3 drop = new Vec3(3.5D, 64.0D, 0.5D);
		List<GridPosition> row = List.of(new GridPosition(1, 64, 0), new GridPosition(2, 64, 0));
		double upright = ((ServerNavigationController) get(cobwebFixture(drop, row, TIMEOUT_MS).pickup, "navigation")).plannedTravelSeconds();

		Fixture fixture = cobwebFixture(drop, row, TIMEOUT_MS);
		fixture.pickup.crouched(true);
		ServerNavigationController walk = (ServerNavigationController) get(fixture.pickup, "navigation");
		walk.crouched(true);
		double seconds = walk.plannedTravelSeconds();
		check(Math.abs(seconds * 0.3D - upright) < 1.0E-9, "a crouched walk prices its ground at crouch speed: " + seconds + " s against " + upright + " s upright");
		ServerController.TickResult first = fixture.pickup.tick(fixture.player, 50L);
		check("UNSUPPORTED_NAVIGATION_MODE".equals(first.reasonCode()), "the crouched walk got its tick and handed back at its first check: " + first);
		long limit = (Long) get(fixture.pickup, "walkLimitMs");
		long uprightLimit = PickupBudget.BASE_MS + Math.round(upright * 1_000.0D);
		System.out.printf("K3 tick metric: 2 blocks of cobweb crouched, %.1f s to walk: controller walk limit %.1f s (upright estimate gave %.1f s)%n",
				seconds, limit / 1000.0D, uprightLimit / 1000.0D);
		check(limit == PickupBudget.BASE_MS + Math.round(seconds * 1_000.0D), "the crouched walking time plus the base sets the limit: " + limit + " ms");

		ServerController.TickResult past = fixture.pickup.tick(fixture.player, uprightLimit + 50L);
		check("UNSUPPORTED_NAVIGATION_MODE".equals(past.reasonCode()), "past the upright estimate's limit a crouched cobweb walk still runs: " + past);
		ServerController.TickResult late = fixture.pickup.tick(fixture.player, limit + 50L);
		check("ITEM_PICKUP_TIMED_OUT".equals(late.reasonCode()), "past the crouched walking time the pickup times out: " + late);
	}

	/**
	 * A block broken one below the feet: its drop is last seen in the air and lands behind the lip of the hole, out of view.
	 * From the seen height the lip counts as in reach, and the body once waited there until the pickup timed out.
	 */
	private static void verifyDropBehindTheLip() {
		Vec3 inTheAir = new Vec3(1.13D, 63.9D, 0.5D), landed = new Vec3(1.13D, 63.0D, 0.5D);
		Vec3 onTheLip = new Vec3(0.4D, 64.0D, 0.5D);
		check(reach(inTheAir).contains(onTheLip) && !reach(landed).contains(onTheLip), "the lip reaches the drop in the air and not the landed one");

		check(ServerItemPickupController.settled(inTheAir, hole(1, true)).equals(landed), "a drop that fell out of view is looked for on the seen floor below");
		check(ServerItemPickupController.settled(inTheAir, hole(1, false)).equals(inTheAir), "an unseen floor is not assumed: the drop stays where it was seen");
		check(ServerItemPickupController.settled(inTheAir, hole(20, true)).equals(inTheAir), "a shaft deeper than the limit is not followed down");
		check(ServerItemPickupController.settled(landed, hole(1, true)).equals(landed), "a drop on the floor stays put");

		Vec3 overTheRim = new Vec3(1.05D, 64.5D, 0.5D), pastTheRim = new Vec3(1.13D, 64.5D, 0.5D);
		check(ServerItemPickupController.settled(overTheRim, hole(1, true)).equals(new Vec3(1.05D, 64.0D, 0.5D)), "a drop whose edge is still over the rim rests on the rim");
		check(ServerItemPickupController.settled(pastTheRim, hole(1, true)).equals(landed), "a drop clear of the rim falls to the floor");
	}

	private static AABB reach(Vec3 drop) {
		return ServerItemPickupController.pickupStandingRegion(new AABB(HERE.x - 0.3D, HERE.y, HERE.z - 0.3D, HERE.x + 0.3D, HERE.y + 1.8D, HERE.z + 0.3D), HERE,
				new AABB(drop.x - 0.125D, drop.y, drop.z - 0.125D, drop.x + 0.125D, drop.y + 0.25D, drop.z + 0.125D));
	}

	/** Stone up to 63 with a hole {@code depth} deep at 1,0; {@code floorSeen} false hides only the hole's floor. */
	private static MinecraftNavigationWorld hole(int depth, boolean floorSeen) {
		CobwebTerrain terrain = new CobwebTerrain(List.of()) {
			@Override public BlockState getBlockState(BlockPos position) {
				boolean open = position.getX() == 1 && position.getZ() == 0 && position.getY() < 64 && position.getY() >= 64 - depth;
				return open ? Blocks.AIR.defaultBlockState() : super.getBlockState(position);
			}
			@Override public boolean sees(int x, int y, int z) { return floorSeen || x != 1 || z != 0 || y != 63 - depth; }
		};
		return new MinecraftNavigationWorld(terrain,
				new dev.agaminggod.mineagen.server.perception.SeenTerrain.Reader<>(new dev.agaminggod.mineagen.server.perception.SeenTerrain.Memory<>(), terrain, 1L, null));
	}

	private static Fixture cobwebFixture(Vec3 dropAt, List<GridPosition> route, long timeoutMs) throws Exception {
		Fixture fixture = fixture(dropAt, route, timeoutMs);
		CobwebTerrain terrain = new CobwebTerrain(route);
		set(get(fixture.pickup, "navigation"), "navigationWorld", new MinecraftNavigationWorld(terrain,
				new dev.agaminggod.mineagen.server.perception.SeenTerrain.Reader<>(new dev.agaminggod.mineagen.server.perception.SeenTerrain.Memory<>(), terrain, 1L, null)));
		return fixture;
	}

	/** Stone floor, cobweb in each route cell, air above; all of it in sight. */
	private static class CobwebTerrain implements net.minecraft.world.level.BlockGetter,
			dev.agaminggod.mineagen.server.perception.SeenTerrain.Source<BlockState> {
		private final java.util.Set<BlockPos> webs = new java.util.HashSet<>();

		CobwebTerrain(List<GridPosition> route) {
			for (GridPosition cell : route) webs.add(new BlockPos(cell.x(), cell.y(), cell.z()));
		}

		@Override public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(BlockPos position) { return null; }
		@Override public BlockState getBlockState(BlockPos position) {
			if (position.getY() < 64) return Blocks.STONE.defaultBlockState();
			return webs.contains(position) ? Blocks.COBWEB.defaultBlockState() : Blocks.AIR.defaultBlockState();
		}
		@Override public FluidState getFluidState(BlockPos position) { return getBlockState(position).getFluidState(); }
		@Override public int getHeight() { return 384; }
		@Override public int getMinY() { return -64; }
		@Override public BlockState live(int x, int y, int z) { return getBlockState(new BlockPos(x, y, z)); }
		@Override public boolean sees(int x, int y, int z) { return true; }
	}

	private record Fixture(PickupPlayer player, ServerItemPickupController pickup) {
	}

	private static Fixture fixture(Vec3 dropAt, List<GridPosition> route) throws Exception {
		return fixture(dropAt, route, TIMEOUT_MS);
	}

	private static Fixture fixture(Vec3 dropAt, List<GridPosition> route, long timeoutMs) throws Exception {
		PickupPlayer player = player();
		Drop drop = (Drop) unsafe.allocateInstance(Drop.class);
		drop.fixtureLevel = player.fixtureLevel;
		drop.stack = new ItemStack(Items.COBBLESTONE);
		put(drop, Entity.class, "uuid", UUID.randomUUID());
		put(drop, Entity.class, "position", dropAt);
		put(drop, Entity.class, "bb", new AABB(dropAt.x - 0.125D, dropAt.y, dropAt.z - 0.125D, dropAt.x + 0.125D, dropAt.y + 0.25D, dropAt.z + 0.125D));
		dev.agaminggod.mineagen.server.perception.ObservedDrops.remember(player, drop);
		ServerItemPickupController pickup = new ServerItemPickupController(player, drop, 0L, timeoutMs);

		ServerNavigationController walk = ServerItemPickupController.walk(dropAt, new AABB(dropAt, dropAt).inflate(1.0D), 0L, timeoutMs, 0, false,
				false, HERE.y);
		// A found plan starts at the body's own cell, as the planner's do; it adds nothing to the route's length.
		List<PathNode> nodes = new ArrayList<>();
		GridPosition previous = new GridPosition(0, 64, 0);
		nodes.add(new PathNode(previous, TraversalType.START));
		for (GridPosition cell : route) {
			nodes.add(new PathNode(cell, cell.y() > previous.y() ? TraversalType.JUMP_UP : TraversalType.WALK));
			previous = cell;
		}
		set(walk, "plan", new PathPlan(nodes, PathOutcome.FOUND, nodes.size()));
		set(pickup, "navigation", walk);
		set(pickup, "navigationTarget", dropAt);
		return new Fixture(player, pickup);
	}

	private static PickupPlayer player() throws Exception {
		PickupPlayer player = (PickupPlayer) unsafe.allocateInstance(PickupPlayer.class);
		player.setId(1017); // 26.3 assigns entity IDs in the constructor, which Unsafe allocation skips.
		player.fixtureLevel = (PickupLevel) unsafe.allocateInstance(PickupLevel.class);
		EntityEquipment equipment = new EntityEquipment();
		player.inventory = new Inventory(player, equipment);
		player.food = new FoodData();
		put(player, Entity.class, "level", player.fixtureLevel);
		put(player, Entity.class, "position", HERE);
		put(player, Entity.class, "bb", new AABB(HERE.x - 0.3D, HERE.y, HERE.z - 0.3D, HERE.x + 0.3D, HERE.y + 1.8D, HERE.z + 0.3D));
		Field grounded = Entity.class.getDeclaredField("onGround");
		grounded.setAccessible(true);
		grounded.setBoolean(player, true);
		return player;
	}

	private static void put(Object target, Class<?> owner, String name, Object value) throws Exception {
		unsafe.putObject(target, unsafe.objectFieldOffset(owner.getDeclaredField(name)), value);
	}

	private static Object get(Object target, String name) throws ReflectiveOperationException {
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		return field.get(target);
	}

	private static void set(Object target, String name, Object value) throws ReflectiveOperationException {
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError("PickupRouteLimitTickVerification: " + message);
		assertions++;
	}

	private static final class PickupPlayer extends dev.agaminggod.mineagen.compat.TestServerPlayerBase {
		PickupLevel fixtureLevel;
		Inventory inventory;
		FoodData food;

		private PickupPlayer() {
			super(null, null, null, null);
		}

		@Override public ServerLevel level() { return fixtureLevel; }
		@Override public Inventory getInventory() { return inventory; }
		@Override public FoodData getFoodData() { return food; }
		@Override public float getHealth() { return 20.0F; }
		@Override public boolean isAlive() { return true; }
		/** The walk's first check hands a gliding body back before any planning, so the stub level is never searched. */
		@Override public boolean isFallFlying() { return true; }
		@Override public boolean isInWater() { return false; }
	}

	/** A landed cobblestone drop, with its synched data (stack, gravity, invisibility) answered directly. */
	private static final class Drop extends ItemEntity {
		PickupLevel fixtureLevel;
		ItemStack stack;

		private Drop() {
			super(null, null);
		}

		@Override public Level level() { return fixtureLevel; }
		@Override public ItemStack getItem() { return stack; }
		@Override public boolean isAlive() { return true; }
		@Override public boolean onGround() { return true; }
		@Override public boolean isNoGravity() { return false; }
		@Override public boolean isInWater() { return false; }
		@Override public boolean isInLava() { return false; }
		@Override public boolean isInvisibleTo(Player observer) { return false; }
	}

	private static final class PickupLevel extends dev.agaminggod.mineagen.compat.TestServerLevelBase {
		private PickupLevel() {
			super(null, Runnable::run, null, null, Level.OVERWORLD, null, false, 0L, List.of(), false);
		}

		@Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
		@Override public long getGameTime() { return 0L; }
		@Override public int getMinY() { return -64; }
		@Override public int getHeight() { return 384; }
		@Override public BlockState getBlockState(BlockPos position) {
			return position.getY() < 64 ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState();
		}
		@Override public FluidState getFluidState(BlockPos position) { return Fluids.EMPTY.defaultFluidState(); }

		@Override
		public <T extends Entity> List<T> getEntitiesOfClass(Class<T> type, AABB bounds, java.util.function.Predicate<? super T> predicate) {
			return List.of();
		}
	}
}
