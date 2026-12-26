package dev.agaminggod.mineagen.server.runtime.controller;

import java.lang.reflect.Field;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * travel_to's stall watchdog through the controller's own tick, with a stub body and level: the trip stops
 * STALLED_IN_PLACE, naming why building cannot continue; a lava retreat whose window runs out mid-leg is not a stall.
 */
public final class TravelStallTickVerification {
	private static final Vec3 HERE = new Vec3(0.5D, 64.0D, 0.5D);
	private static int assertions;
	private static sun.misc.Unsafe unsafe;

	private TravelStallTickVerification() {
	}

	public static void main(String[] arguments) throws Exception {
		System.out.println("PASS: " + verify() + " travel stall tick assertions");
	}

	public static int verify() throws Exception {
		assertions = 0;
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		Field singleton = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
		singleton.setAccessible(true);
		unsafe = (sun.misc.Unsafe) singleton.get(null);

		ServerController.TickResult plain = stalledTick(false, null, null);
		check(plain.state() == ServerController.State.FAILED && "STALLED_IN_PLACE".equals(plain.reasonCode())
				&& plain.message().startsWith("Feet moved 0.0 blocks in 10 s with no block placed or mined"), "the trip's tick stops a body standing in place: " + plain);
		check(!plain.message().contains("building cannot continue"), "no refusal, none named");

		ServerController.TickResult refused = stalledTick(true, "OUT_OF_BLOCKS", "no plain block to bridge with");
		check("STALLED_IN_PLACE".equals(refused.reasonCode()) && refused.message().contains("; building cannot continue: no plain block to bridge with"),
				"a stall after building was refused says why building cannot continue: " + refused.message());

		for (boolean build : new boolean[] {false, true}) {
			ServerTravelController trip = trip(build);
			// A lava retreat leg is under way as the window runs out; its leg ends on this tick (timed out) without planning.
			set(trip, "retreatCode", "LAVA_INCOMING");
			set(trip, "retreatWhy", "Seen lava was flowing into 0,64,0");
			set(trip, "phase", phase("LEG"));
			set(trip, "legTarget", new dev.agaminggod.mineagen.client.navigation.GridPosition(-3, 64, 0));
			set(trip, "legFinal", true);
			set(trip, "leg", new ServerNavigationController(new Vec3(-2.5D, 64.0D, 0.5D), ServerTravelController.RETREAT_TOLERANCE, true, 0L, 1L, true));
			ServerController.TickResult retreating;
			try {
				retreating = trip.tick(player(), 10_000L);
			} catch (RuntimeException planned) {
				// Turned to planning toward the target on the stub level: the assertions below name what went wrong.
				retreating = null;
			}
			Object phase = get(trip, "phase");
			check(retreating != null && retreating.state() == ServerController.State.RUNNING && phase == phase("WATCH")
					&& get(trip, "stallBuildAt") == null,
					"build " + build + ": a retreat whose stall window ran out finishes its leg into the watch: " + retreating + ", phase " + phase
							+ ", stall turn at " + get(trip, "stallBuildAt"));
		}
		verifyCutBamboo();
		verifyWaitsForGround();
		verifyWaitedTimeIsGivenBack();
		verifyWaitsItsTurn();
		return assertions;
	}

	/**
	 * Just after an arrival the ground ahead has a ticket but is still being made: a read there would stop the server, so
	 * the stub throws on one. The trip stands and waits without spending a look or a leg, plans once the ground is ready,
	 * and past its limit plans with what it sees.
	 */
	private static void verifyWaitsForGround() throws Exception {
		try {
			StallLevel.chunks = (StallChunks) unsafe.allocateInstance(StallChunks.class);
			StallLevel.unfinishedFrom = 2;
			StallPlayer player = player();
			ServerTravelController trip = trip(false);
			set(trip, "ticks", 0);
			for (int i = 1; i <= 12; i++) {
				ServerController.TickResult waiting = trip.tick(player, 50L * i);
				check(waiting.state() == ServerController.State.RUNNING && get(trip, "phase") == phase("PLAN") && (int) get(trip, "groundWait") == i
						&& (int) get(trip, "looks") == 0 && (int) get(trip, "failedLegs") == 0 && get(trip, "checkpointSearch") == null,
						"tick " + i + ": the trip waits for the ground ahead and spends nothing: " + waiting + ", waited " + get(trip, "groundWait"));
			}
			check((boolean) get(trip, "spotsPending"), "it knows why it waits");

			check((long) get(trip, "waitedMs") == 600L && (long) get(trip, "bestAt") == 600L, "twelve waiting ticks count neither for the order's limit nor as time without getting closer: "
					+ get(trip, "waitedMs") + ", " + get(trip, "bestAt"));
			check(((TravelStallWatch) get(trip, "stallWatch")).stillTicks(12) == 0L, "nor as standing still");

			set(trip, "groundWait", ServerTravelController.GROUND_WAIT_TICKS);
			check(planned(trip, player), "past the limit it plans with the ground it sees");
			long stillBefore = ((TravelStallWatch) get(trip, "stallWatch")).stillTicks(0);
			set(trip, "checkpointSearch", null);
			planned(trip, player);
			check(((TravelStallWatch) get(trip, "stallWatch")).stillTicks(0) == stillBefore && (long) get(trip, "waitedMs") == 600L, "and from then on time counts again, though the ground is still unfinished");
			check((int) get(trip, "groundWait") == ServerTravelController.GROUND_WAIT_TICKS, "and does not start waiting again while that ground is unfinished");

			StallLevel.unfinishedFrom = Integer.MAX_VALUE;
			trip = trip(false);
			set(trip, "ticks", 0);
			set(trip, "groundWait", 5);
			check(planned(trip, player) && (int) get(trip, "groundWait") == 0, "with the ground ready it plans at once, and may wait again after the next arrival");

			StallLevel.unfinishedFrom = 0;
			check(ServerTravelController.sees(player, "minecraft:stone") == null && trip.sightedSpots(player).isEmpty(), "on unfinished ground nothing is seen, and nothing waits");
			StallLevel.unfinishedFrom = 2;
			BlockPos seen = ServerTravelController.sees(player, "minecraft:stone");
			check(seen != null && seen.getX() < 32, "what lies before the unfinished ground is seen: " + seen);
		} finally {
			StallLevel.chunks = null;
			StallLevel.unfinishedFrom = Integer.MAX_VALUE;
		}
	}

	/** When the other bots used up this tick's planning, a trip neither looks nor picks: it asks again next tick, and the wait costs it nothing. */
	private static void verifyWaitsItsTurn() throws Exception {
		try {
			StallLevel.chunks = (StallChunks) unsafe.allocateInstance(StallChunks.class);
			StallLevel.unfinishedFrom = 2;
			StallPlayer player = player();
			ServerTravelController trip = trip(false);
			set(trip, "ticks", 0);
			for (int i = 1; i <= 250; i++) {
				long[] clock = {0L};
				try (ServerPathPlanner.TickScope scope = ServerPathPlanner.beginServerTick(1, 1L, () -> clock[0])) {
					clock[0] = 1L;
					ServerController.TickResult waiting = trip.tick(player, 50L * i);
					check(waiting.state() == ServerController.State.RUNNING && get(trip, "phase") == phase("PLAN") && get(trip, "checkpointSearch") == null
							&& !(boolean) get(trip, "spotsPending") && (int) get(trip, "groundWait") == 0, "tick " + i + ": no time left, so nothing is looked at or picked: " + waiting);
				}
			}
			check(((TravelStallWatch) get(trip, "stallWatch")).stillTicks(250) == 0L && (long) get(trip, "bestAt") == 12_500L, "waiting its turn is not standing still");
			try (ServerPathPlanner.TickScope scope = ServerPathPlanner.beginServerTick()) {
				trip.tick(player, 12_550L);
			}
			check((int) get(trip, "groundWait") == 1, "with time left it looks at once");
		} finally {
			StallLevel.chunks = null;
			StallLevel.unfinishedFrom = Integer.MAX_VALUE;
		}
	}

	/**
	 * A trip with a limit of 60 s stops at it, or, having waited for ground, that much later: a server that stood still for the
	 * ground cost the order no game time. The rest of the order after a fight keeps what was waited; no order gets over 10 s.
	 */
	private static void verifyWaitedTimeIsGivenBack() throws Exception {
		check(endsAt(0L) == 60_000L, "a trip that never waited stops at its limit: " + endsAt(0L));
		check(endsAt(3_000L) == 63_000L, "one that waited 3 s has them back: " + endsAt(3_000L));

		ServerTravelController waited = limited();
		set(waited, "waitedMs", 3_000L);
		ServerTravelController rest = limited();
		rest.goesOnFrom(waited);
		check((long) get(rest, "waitedMs") == 3_000L, "the rest of the order keeps it");

		StallPlayer player = player();
		java.lang.reflect.Method waits = ServerTravelController.class.getDeclaredMethod("waits", ServerPlayer.class, long.class);
		waits.setAccessible(true);
		for (int i = 0; i < 3 * ServerTravelController.GROUND_WAIT_TICKS; i++) waits.invoke(rest, player, 50L * i);
		check((long) get(rest, "waitedMs") == ServerTravelController.MAX_WAITED_MS, "waiting again and again adds no more than the most: " + get(rest, "waitedMs"));
		for (long limit : new long[] {5_000L, 60_000L, 100_000L, 120_000L, 600_000L}) {
			check(limit + TravelOvertime.extraMs(limit) + ServerTravelController.MAX_WAITED_MS < TravelOvertime.coordinatorWaitMs(limit),
					"with everything added an order of " + limit + " ms still ends before the coordinator gives it up");
		}
	}

	private static ServerTravelController limited() throws Exception {
		return new ServerTravelController(40.5D, Double.NaN, 0.5D, 3.0D, 60_000L, false, null, null, (body, at) -> true, 0L);
	}

	/** The first whole second at which a trip that gets nowhere is out of time. */
	private static long endsAt(long waitedMs) throws Exception {
		ServerTravelController trip = limited();
		set(trip, "waitedMs", waitedMs);
		java.lang.reflect.Method timeIsUp = ServerTravelController.class.getDeclaredMethod("timeIsUp", ServerPlayer.class, long.class);
		timeIsUp.setAccessible(true);
		StallPlayer player = player();
		for (long now = 0L; now < 200_000L; now += 1_000L) if ((boolean) timeIsUp.invoke(trip, player, now)) return now;
		return -1L;
	}

	/** Whether this tick went past the waiting into the plan itself, which the stub level may not carry to its end. */
	private static boolean planned(ServerTravelController trip, StallPlayer player) throws ReflectiveOperationException {
		try {
			trip.tick(player, 1_000L);
		} catch (RuntimeException onTheStub) {
			return true;
		}
		return get(trip, "phase") != phase("PLAN") || get(trip, "checkpointSearch") != null;
	}

	/**
	 * travel.cutBamboo: switched off, a stall with bamboo stalks east of the feet still stops STALLED_IN_PLACE; unset (on), the same stall turns
	 * to cutting, with each stalk on the path queued once at its base; on with no bamboo in the way, it stops as before.
	 */
	private static void verifyCutBamboo() throws Exception {
		String property = "mineagen.travel.cutBamboo";
		String before = System.getProperty(property);
		try {
			StallLevel.bambooEast = true;
			System.setProperty(property, "false");
			ServerController.TickResult off = stalledTick(false, null, null);
			check("STALLED_IN_PLACE".equals(off.reasonCode()), "switch off: a stall beside bamboo stops as before: " + off);

			System.clearProperty(property);
			// A walk that may not build: the cut comes before building, and the stub level has no terrain to plan on.
			ServerTravelController trip = trip(false);
			ServerController.TickResult on = trip.tick(player(), 10_000L);
			Object phase = get(trip, "phase");
			@SuppressWarnings("unchecked")
			java.util.ArrayDeque<BlockPos> stalks = (java.util.ArrayDeque<BlockPos>) get(trip, "bambooPath");
			check(on.state() == ServerController.State.RUNNING && phase == phase("CUT"), "unset: a stall with bamboo on the path turns to cutting: " + on + ", phase " + phase);
			check(stalks.contains(new BlockPos(1, 64, 0)) && stalks.contains(new BlockPos(2, 64, 0)) && stalks.size() == 2,
					"unset: each stalk on the path is queued once, at its base: " + stalks);

			StallLevel.bambooEast = false;
			ServerController.TickResult clear = stalledTick(false, null, null);
			check("STALLED_IN_PLACE".equals(clear.reasonCode()), "unset, no bamboo in the way: the stall stops as before: " + clear);
		} finally {
			StallLevel.bambooEast = false;
			if (before == null) System.clearProperty(property);
			else System.setProperty(property, before);
		}
	}

	private static Object phase(String name) throws ReflectiveOperationException {
		for (Class<?> nested : ServerTravelController.class.getDeclaredClasses()) {
			if (nested.isEnum() && nested.getSimpleName().equals("Phase")) {
				for (Object constant : nested.getEnumConstants()) if (((Enum<?>) constant).name().equals(name)) return constant;
			}
		}
		throw new IllegalStateException("no phase " + name);
	}

	/** One tick of a trip whose stall window started 10 s ago at the body's spot. */
	private static ServerController.TickResult stalledTick(boolean build, String refusalCode, String refusal) throws Exception {
		StallPlayer player = player();
		ServerTravelController trip = trip(build);
		if (refusal != null) {
			set(trip, "buildRefusal", refusal);
			set(trip, "buildRefusalCode", refusalCode);
		}
		return trip.tick(player, 10_000L);
	}

	/** A trip toward 40 blocks east whose stall window started 10 s ago at the body's spot; the next tick is the 200th. */
	private static ServerTravelController trip(boolean build) throws Exception {
		ServerTravelController trip = new ServerTravelController(40.5D, Double.NaN, 0.5D, 3.0D, 600_000L, build, null, null, (body, at) -> true, 0L);
		set(trip, "start", HERE);
		set(trip, "lastPosition", HERE);
		set(trip, "dimension", Level.OVERWORLD);
		set(trip, "startLeft", 40.0D);
		set(trip, "lastHealth", 20.0F);
		set(trip, "startHealth", 20.0F);
		set(trip, "startFood", 20);
		// The tick about to run is the 200th: the trip's own tick count, which a reflex pause or server lag does not move.
		set(trip, "ticks", TravelStallWatch.WINDOW_TICKS - 1);
		((TravelStallWatch) get(trip, "stallWatch")).observe(0L, HERE.x, HERE.y, HERE.z, 0L);
		return trip;
	}

	private static StallPlayer player() throws Exception {
		StallPlayer player = (StallPlayer) unsafe.allocateInstance(StallPlayer.class);
		player.setId(1016); // 26.3 assigns entity IDs in the constructor, which Unsafe allocation skips.
		player.fixtureLevel = (StallLevel) unsafe.allocateInstance(StallLevel.class);
		EntityEquipment equipment = new EntityEquipment();
		player.inventory = new Inventory(player, equipment);
		player.food = new FoodData();
		put(player, Entity.class, "level", player.fixtureLevel);
		put(player, net.minecraft.world.entity.LivingEntity.class, "equipment", equipment);
		put(player, net.minecraft.world.entity.LivingEntity.class, "activeEffects", new java.util.HashMap<>());
		put(player, Entity.class, "blockPosition", BlockPos.containing(HERE));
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
		if (!condition) throw new AssertionError("TravelStallTickVerification: " + message);
		assertions++;
	}

	private static final class StallPlayer extends dev.agaminggod.mineagen.compat.TestServerPlayerBase {
		StallLevel fixtureLevel;
		Inventory inventory;
		FoodData food;

		private StallPlayer() {
			super(null, null, null, null);
		}

		@Override public ServerLevel level() { return fixtureLevel; }
		@Override public Inventory getInventory() { return inventory; }
		@Override public FoodData getFoodData() { return food; }
		@Override public float getHealth() { return 20.0F; }
		@Override public boolean isAlive() { return true; }
		@Override public boolean isDescending() { return false; }
		@Override public boolean isFallFlying() { return false; }
		@Override public boolean isInWater() { return false; }
		@Override public double blockInteractionRange() { return 4.5D; }
	}

	private static final class StallLevel extends ServerLevel {
		private StallLevel() {
			super(null, Runnable::run, null, null, Level.OVERWORLD, null, false, 0L, List.of(), false);
		}

		@Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
		@Override public int getMinY() { return -64; }
		@Override public int getHeight() { return 384; }
		/** Bamboo stalks from the ground up to 3 high at 1,64,0 and 2,64,0, east of the feet on the way to the target. */
		static boolean bambooEast;

		/** The game's chunks, when the ground is being made; from this chunk x on it is unfinished. */
		static StallChunks chunks;
		static final net.minecraft.core.RegistryAccess registries = new net.minecraft.core.RegistryAccess.ImmutableRegistryAccess(List.of(
				new net.minecraft.core.MappedRegistry<>(net.minecraft.core.registries.Registries.ENCHANTMENT, com.mojang.serialization.Lifecycle.stable()).freeze()));
		static int unfinishedFrom = Integer.MAX_VALUE;
		@Override public net.minecraft.server.level.ServerChunkCache getChunkSource() { return chunks; }
		@Override public boolean hasChunk(int x, int z) { return true; }
		@Override public long getGameTime() { return 0L; }
		@Override public net.minecraft.core.RegistryAccess registryAccess() { return registries; }
		@Override public int getMaxY() { return 319; }
		@Override public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(BlockPos position) { return null; }
		@Override public List<Entity> getEntities(Entity except, AABB bounds, java.util.function.Predicate<? super Entity> predicate) { return List.of(); }
		@Override public boolean hasChunkAt(BlockPos position) { return true; }

		@Override public BlockState getBlockState(BlockPos position) {
			if (position.getX() >> 4 >= unfinishedFrom) throw new AssertionError("the trip waited for unfinished ground at " + position);
			if (bambooEast && position.getZ() == 0 && (position.getX() == 1 || position.getX() == 2) && position.getY() >= 64 && position.getY() <= 66)
				return Blocks.BAMBOO.defaultBlockState();
			return position.getY() < 64 ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState();
		}
		@Override public FluidState getFluidState(BlockPos position) { return Fluids.EMPTY.defaultFluidState(); }

		@Override
		public <T extends Entity> List<T> getEntitiesOfClass(Class<T> type, AABB bounds, java.util.function.Predicate<? super T> predicate) {
			return List.of();
		}
	}

	private static final class StallChunks extends dev.agaminggod.mineagen.compat.TestChunkCacheBase {
		private StallChunks() { super(); }
		@Override public net.minecraft.world.level.chunk.LevelChunk getChunkNow(int x, int z) {
			if (x >= StallLevel.unfinishedFrom) return null;
			try {
				return (StallChunk) unsafe.allocateInstance(StallChunk.class);
			} catch (InstantiationException failure) {
				throw new AssertionError(failure);
			}
		}
	}

	private static final class StallChunk extends net.minecraft.world.level.chunk.LevelChunk {
		private StallChunk() { super(null, null); }
		@Override public BlockState getBlockState(BlockPos position) { return position.getY() < 64 ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState(); }
	}
}
