package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

/** body.landHop: a flight that would end over a deadly drop is steered onto floor in reach, and every other flight keeps its keys. */
public final class LandHopVerification {
	private static int assertions;
	private static final BlockState AIR = Blocks.AIR.defaultBlockState();
	private static final BlockState STONE = Blocks.NETHERRACK.defaultBlockState();
	private static final BlockState LAVA = Blocks.LAVA.defaultBlockState();
	private static final double[] NONE = {0.0D, 0.0D};
	private static final double[] NORTH = {0.0D, -1.0D};
	private static final double SPRINT_AIR = BrinkGuard.jumpAirControl(true) * LandHop.INPUT;

	private LandHopVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " hop landing assertions");
	}

	public static int verify() {
		assertions = 0;
		verifySlideAlongWall();
		verifyLostKeys();
		verifyPlannedJumps();
		verifyNoFloorInReach();
		verifyFallAndLava();
		verifyEndPortal();
		verifyLowHealth();
		return assertions;
	}

	/** Floor with its top at 64 for z of 0 and more; north of it nothing but the lava sea at 40. */
	private static Map<Long, BlockState> ledge() {
		Map<Long, BlockState> blocks = new HashMap<>();
		for (int x = -8; x <= 8; x++) for (int z = -16; z <= 12; z++) for (int y = 38; y <= 63; y++)
			blocks.put(BlockPos.asLong(x, y, z), z >= 0 ? STONE : y <= 40 ? LAVA : AIR);
		return blocks;
	}

	private static void put(Map<Long, BlockState> blocks, int x, int y, int z, BlockState state) {
		blocks.put(BlockPos.asLong(x, y, z), state);
	}

	private static LandHop.Scene scene(Map<Long, BlockState> blocks, double health) {
		LavaStep.Read read = (x, y, z) -> blocks.getOrDefault(BlockPos.asLong(x, y, z), AIR);
		LandHop.Below below = (box, fallen) -> {
			for (int down = 0; down < 40; down++) {
				AABB at = box.move(0.0D, -down, 0.0D);
				if (LavaStep.touched(read, at) != null) return new BrinkGuard.Fall("lava", down);
				if (LavaStep.blocked(read, at.move(0.0D, -1.0D, 0.0D), 0.0D)) return fallen + down - 3.0D >= health ? new BrinkGuard.Fall("drop", down) : null;
			}
			return new BrinkGuard.Fall("void", 40);
		};
		return new LandHop.Scene(read, below, box -> false, 64.0D, health, true);
	}

	/** A body on the floor at (x, z) that jumps along {@code heading}; its box after the take-off tick. */
	private static LandHop.Flight jump(LandHop.Scene scene, double x, double z, double vx, double vz, double[] heading) {
		return jump(scene, x, z, vx, vz, heading, true);
	}

	private static LandHop.Flight jump(LandHop.Scene scene, double x, double z, double vx, double vz, double[] heading, boolean sprint) {
		double[] launch = BrinkGuard.jumpLaunch(vx, vz, heading, sprint);
		return new LandHop.Flight(new AABB(x - 0.3D, 64.0D, z - 0.3D, x + 0.3D, 65.8D, z + 0.3D), launch[0], LavaStep.JUMP_VELOCITY, launch[1], 0.0D, false)
				.next(scene.read(), NONE, 0.0D);
	}

	private record Played(LandHop.Flight at, int steered, boolean alive) {
	}

	/** Plays the flight tick by tick as the guard does; {@code keys} gives the body's own heading at each tick. */
	private static Played play(LandHop.Scene scene, LandHop.Flight flight, java.util.function.IntFunction<double[]> keys) {
		double[][] headings = LandHop.headings(0.0F);
		boolean steering = false;
		int steered = 0;
		for (int tick = 0; tick < 80; tick++) {
			double[] heading = keys.apply(tick);
			double air = SPRINT_AIR;
			boolean was = steering;
			steering = false;
			if (LandHop.end(scene, flight, heading, air) != null && (was || !LandHop.canWait(scene, flight, heading, air, headings, LandHop.STEER_AIR))) {
				double[] to = LandHop.landing(scene, flight, headings, LandHop.STEER_AIR);
				if (to != null) {
					steering = true;
					steered++;
					heading = to;
					air = LandHop.STEER_AIR;
				}
			}
			flight = flight.next(scene.read(), heading, air);
			if (flight.landed() || LandHop.portal(scene.read(), flight.box())) return new Played(flight, steered, true);
			if (LavaStep.touched(scene.read(), flight.box()) != null || flight.box().minY < 41.0D) return new Played(flight, steered, false);
		}
		return new Played(flight, steered, false);
	}

	private static void verifySlideAlongWall() {
		// A recorded death: a hop against a wall slid north along it and off the end of the floor. The body as the recording
		// has it 3 ticks after take-off, 0.14 past the lip, still rising.
		Map<Long, BlockState> blocks = ledge();
		for (int z = -9; z <= 3; z++) for (int y = 60; y <= 66; y++) put(blocks, 2, y, z, STONE);
		LandHop.Scene scene = scene(blocks, 16.0D);
		double[] northEast = {0.69D, -0.72D};
		LandHop.Flight hop = new LandHop.Flight(new AABB(1.399D, 64.42D, -0.44D, 1.999D, 66.22D, 0.16D), 0.0D, 0.33D, -0.1D, 0.0D, false);
		check(LandHop.end(scene, hop, northEast, SPRINT_AIR) != null, "the hop along the wall ends in the lava");
		Played played = play(scene, hop, tick -> northEast);
		check(played.alive() && played.steered() > 0 && played.at().box().minY > 63.9D, "steered back, it comes down on the ledge: " + played);
		// At full sprint from the same place nothing could turn it back: not begun. Further inland, or slower, it is.
		check(doomed(scene, 1.45D, 0.42D, northEast, true) != null, "a sprint hop along the wall off the lip is not begun");
		check(doomed(scene, 1.45D, 4.5D, northEast, true) == null, "the same hop four blocks inland is");
		check(doomed(scene, 1.45D, 0.42D, northEast, false) == null, "a walking hop there can still be steered back, so it is begun");
		check(play(scene, jump(scene, 1.45D, 4.5D, 0.09D, -0.1D, northEast), tick -> northEast).steered() == 0, "inland it keeps its keys");
	}

	private static BrinkGuard.Fall doomed(LandHop.Scene scene, double x, double z, double[] heading, boolean sprint) {
		return LandHop.doomed(scene, new AABB(x - 0.3D, 64.0D, z - 0.3D, x + 0.3D, 65.8D, z + 0.3D), BrinkGuard.jumpLaunch(0.09D, -0.1D, heading, sprint),
				heading, BrinkGuard.jumpAirControl(sprint) * LandHop.INPUT, LandHop.headings(0.0F), LandHop.STEER_AIR);
	}

	private static void verifyLostKeys() {
		// A recorded death: hopping from one ledge to the next, the keys were let go halfway.
		Map<Long, BlockState> blocks = ledge();
		for (int x = -8; x <= 8; x++) for (int z = -8; z <= -3; z++) put(blocks, x, 63, z, STONE);
		LandHop.Scene scene = scene(blocks, 16.0D);
		LandHop.Flight hop = jump(scene, 0.5D, 0.3D, 0.0D, -0.05D, NORTH, false);
		check(LandHop.end(scene, hop, NONE, 0.0D) != null, "with no keys the hop falls into the gap");
		Played played = play(scene, hop, tick -> tick < 2 ? NORTH : NONE);
		check(played.alive() && played.steered() > 0, "steered on, it comes down on a ledge: " + played);
	}

	private static void verifyPlannedJumps() {
		Map<Long, BlockState> blocks = ledge();
		for (int x = -8; x <= 8; x++) for (int z = -8; z <= -3; z++) put(blocks, x, 63, z, STONE);
		LandHop.Scene scene = scene(blocks, 16.0D);
		Played gap = play(scene, jump(scene, 0.5D, 0.1D, 0.0D, -0.15D, NORTH), tick -> NORTH);
		check(gap.alive() && gap.steered() == 0 && gap.at().box().maxZ < -1.5D, "a jump over a two-block gap keeps its keys: " + gap);
		Played turning = play(scene, jump(scene, 0.5D, 1.6D, 0.0D, 0.0D, NONE), tick -> tick < 2 ? NORTH : new double[] {0.0D, 1.0D});
		check(turning.alive() && turning.steered() == 0, "a hop whose keys turn back by themselves is left alone: " + turning);
		// Two blocks down onto a lower ledge: a drop a walk plans.
		Map<Long, BlockState> stairs = ledge();
		for (int x = -8; x <= 8; x++) for (int z = -8; z <= -1; z++) put(stairs, x, 61, z, STONE);
		LandHop.Scene lower = scene(stairs, 16.0D);
		Played down = play(lower, jump(lower, 0.5D, 0.3D, 0.0D, -0.1D, NORTH), tick -> NORTH);
		check(down.alive() && down.steered() == 0 && down.at().box().minY < 62.1D, "a hop down two blocks keeps its keys: " + down);
	}

	private static void verifyNoFloorInReach() {
		LandHop.Scene scene = scene(ledge(), 16.0D);
		LandHop.Flight far = new LandHop.Flight(new AABB(0.2D, 60.0D, -6.3D, 0.8D, 61.8D, -5.7D), 0.0D, -0.6D, -0.1D, 4.0D, false);
		check(LandHop.end(scene, far, NONE, 0.0D) != null, "a body falling far from the ledge meets the lava");
		check(LandHop.landing(scene, far, LandHop.headings(0.0F), LandHop.STEER_AIR) == null, "nothing to steer to: its own keys stay");
	}

	private static void verifyFallAndLava() {
		// The floor 12 below instead of the lava sea.
		Map<Long, BlockState> blocks = ledge();
		for (int x = -8; x <= 8; x++) for (int z = -16; z <= -1; z++) put(blocks, x, 51, z, STONE);
		LandHop.Flight hop = jump(scene(blocks, 16.0D), 0.5D, 0.3D, 0.0D, -0.1D, NORTH);
		check(LandHop.end(scene(blocks, 16.0D), hop, NORTH, SPRINT_AIR) == null, "a 12-block fall at full health may be taken");
		check(LandHop.end(scene(blocks, 6.0D), hop, NORTH, SPRINT_AIR) != null, "the same fall with 10 health left may not");
		// Lava level with the floor two cells on.
		Map<Long, BlockState> pool = ledge();
		for (int x = -8; x <= 8; x++) for (int z = 0; z <= 1; z++) put(pool, x, 63, z, LAVA);
		LandHop.Scene scene = scene(pool, 16.0D);
		LandHop.Flight into = jump(scene, 0.5D, 2.7D, 0.0D, -0.05D, NORTH, false);
		check(LandHop.end(scene, into, NORTH, SPRINT_AIR) != null, "a hop into a pool level with the floor is seen");
		Played played = play(scene, into, tick -> NORTH);
		check(played.alive() && played.steered() > 0, "steered back onto the bank: " + played);
	}

	private static void verifyEndPortal() {
		// A stronghold's portal: frame level with the floor's edge, the portal over a lava pool.
		Map<Long, BlockState> room = ledge();
		for (int x = -1; x <= 1; x++) for (int z = -3; z <= -1; z++) {
			put(room, x, 61, z, LAVA);
			put(room, x, 63, z, Blocks.END_PORTAL.defaultBlockState());
		}
		LandHop.Scene scene = scene(room, 16.0D);
		Played into = play(scene, jump(scene, 0.5D, 0.3D, 0.0D, -0.05D, NORTH, false), tick -> NORTH);
		check(into.steered() == 0, "a hop into the End portal keeps its keys: " + into);
		for (int x = -1; x <= 1; x++) for (int z = -3; z <= -1; z++) put(room, x, 63, z, AIR);
		check(play(scene, jump(scene, 0.5D, 0.3D, 0.0D, -0.05D, NORTH, false), tick -> NORTH).steered() > 0, "with the portal not lit the same hop is steered off the lava");
	}

	private static void verifyLowHealth() {
		check(LandHop.mayLose(20.0D) == 16.0D && LandHop.mayLose(2.0D) == 2.0D && LandHop.mayLose(5.0D) == 3.0D, "what a fall may cost");
		// Three blocks down: the most a walk plans.
		Map<Long, BlockState> lower = ledge();
		for (int x = -8; x <= 8; x++) for (int z = -8; z <= -1; z++) put(lower, x, 60, z, STONE);
		for (double health : new double[] {3.0D, 5.0D, 7.0D, 20.0D}) {
			LandHop.Scene scene = scene(lower, LandHop.mayLose(health));
			Played down = play(scene, jump(scene, 0.5D, 0.3D, 0.0D, -0.1D, NORTH), tick -> NORTH);
			check(down.alive() && down.steered() == 0, "a hop down three blocks at " + health + " health keeps its keys: " + down);
		}
	}

	private static void check(boolean condition, String message) {
		assertions++;
		if (!condition) throw new AssertionError(message);
	}
}
