package dev.agaminggod.mineagen.server.runtime.controller;

import java.lang.reflect.Field;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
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
		verifyBuildLast();
		return assertions;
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

	/** travel.buildLast: the walk that would stop standing in place builds on once, and only when both the order and the switch say so. */
	private static void verifyBuildLast() throws Exception {
		String property = "mineagen.travel.buildLast", before = System.getProperty(property);
		try {
			System.clearProperty(property);
			check("STALLED_IN_PLACE".equals(trip(false).buildLast(true).tick(player(), 10_000L).reasonCode()), "switched off: the walk stops as before");
			System.setProperty(property, "true");
			check("STALLED_IN_PLACE".equals(trip(false).buildLast(false).tick(player(), 10_000L).reasonCode()), "an order without the field stops as before");
			ServerTravelController trip = trip(false).buildLast(true);
			ServerController.TickResult on = trip.tick(player(), 10_000L);
			check(on.state() == ServerController.State.RUNNING && get(trip, "phase") == phase("PLAN") && Boolean.TRUE.equals(get(trip, "build")),
					"it goes on from there, building: " + on);
			((TravelStallWatch) get(trip, "stallWatch")).observe(0L, HERE.x, HERE.y, HERE.z, 0L);
			set(trip, "ticks", TravelStallWatch.WINDOW_TICKS - 1);
			ServerController.TickResult again = trip.tick(player(), 20_000L);
			check("STALLED_IN_PLACE".equals(again.reasonCode()) && again.message().contains("no way on foot, so built on from 0,64,0"), "once, and the end says what it did: " + again);
			ServerTravelController rest = trip(false).buildLast(true);
			rest.goesOnFrom(trip);
			check(Boolean.TRUE.equals(get(rest, "build")) && Boolean.FALSE.equals(get(rest, "buildLast")) && get(rest, "builtFrom").equals(get(trip, "builtFrom")), "what is left of an order after a stop goes on building, not once more");
		} finally {
			if (before == null) System.clearProperty(property);
			else System.setProperty(property, before);
		}
		check(BuildLast.goesOn("NO_ROUTE", Double.NaN, false, false) && BuildLast.goesOn("NO_ROUTE", 12.0D, false, false), "a heading and a climb of 12 build on");
		check(!BuildLast.goesOn("NO_ROUTE", 12.5D, false, false), "a higher look-out does not");
		check(!BuildLast.goesOn("NO_ROUTE", 0.0D, true, false) && !BuildLast.goesOn("NO_ROUTE", 0.0D, false, true), "nor a swimming body or one backing off from lava");
		check(!BuildLast.goesOn("HOSTILE_NEAR", 0.0D, false, false), "nor a walk stopped by a mob");
		check(!BuildLast.goesOn("NO_ROUTE", -13.0D, false, false), "nor one far below");
		check(!BuildLast.spent(47, 1) && BuildLast.spent(48, 1) && BuildLast.spent(64, 0), "64 blocks, a staircase as 16, and it is on foot again");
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

		@Override public BlockState getBlockState(BlockPos position) {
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
}
