package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.server.runtime.controller.LeaveSpot.Cause;
import dev.agaminggod.mineagen.server.runtime.controller.LeaveSpot.Spot;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;

/** body.leaveSpot's choice of ground, and travel.otherMove's count of moves that failed. */
public final class LeaveSpotVerification {
	private static int assertions;

	private LeaveSpotVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " leave-the-spot assertions");
	}

	public static int verify() {
		assertions = 0;
		for (String code : List.of("WATER_AHEAD", "TUNNEL_FLOODED", "LAVA_AHEAD")) that(LeaveSpot.cause(code) == Cause.FLUID, code);
		for (String code : List.of("HOSTILE_NEAR", "TRAVEL_DAMAGED")) that(LeaveSpot.cause(code) == Cause.MOB, code);
		for (String code : List.of("NO_ROUTE", "STALLED_IN_PLACE", "DIG_STUCK")) that(LeaveSpot.cause(code) == Cause.POCKET, code);
		for (String code : List.of("NO_TOOL", "ARRIVED", "TRAVEL_TIMEOUT", "LOW_FOOD", "AGENT_DEAD")) that(LeaveSpot.cause(code) == null, code + " does not blame the spot");
		for (String code : List.of("TRAVEL_DAMAGED", "NAVIGATION_DAMAGED", "LOW_HEALTH", "LOW_FOOD", "LAVA_INCOMING", "HOSTILE_NEAR")) that(LeaveSpot.dangerous(code, false), code + " on the way back ends the order");
		for (String code : List.of("NO_ROUTE", "TRAVEL_TIMEOUT", "ARRIVED", "WATER_AHEAD", "LAVA_STEP")) that(!LeaveSpot.dangerous(code, false), code + " on the way back lets the order begin");
		that(!LeaveSpot.dangerous("HOSTILE_NEAR", true), "a dig looks for the mob itself");
		String zombie = "minecraft:zombie";
		that(!LeaveSpot.closesIn(4.5D, 6.0D, 5.0D, true, zombie) && LeaveSpot.closesIn(3.8D, 6.0D, 4.5D, true, zombie) && LeaveSpot.closesIn(6.5D, 9.0D, 7.0D, true, "minecraft:creeper"), "the mob it leaves catches up");
		that(!LeaveSpot.closesIn(10.0D, 15.0D, 11.0D, true, zombie) && LeaveSpot.closesIn(10.0D, null, 11.0D, true, zombie), "a new one that comes, not one far off that was there");
		that(LeaveSpot.digsAlike(order("{\"y\":-20}"), 40, 45) && !LeaveSpot.digsAlike(order("{\"y\":50}"), 40, 52) && !LeaveSpot.digsAlike(order("{\"y\":40}"), 41, 38), "stairs from the same side of their goal");
		that(!LeaveSpot.digsAlike(order("{\"heading\":\"east\"}"), -54, -52) && LeaveSpot.digsAlike(order("{\"heading\":\"east\"}"), -54, -54), "a tunnel on its own level");

		Vec3 body = new Vec3(0.5D, 40.0D, 0.5D);
		Spot near = spot(3, 40, true), narrow = spot(8, 42, false), room = spot(12, 44, true), far = spot(40, 60, true);
		List<Spot> newest = List.of(near, narrow, room, far);
		that(LeaveSpot.choose(newest, Cause.FLUID, body, null, at -> 0.0D) == narrow, "the newest dry place that is not the same water again");
		that(LeaveSpot.choose(newest, Cause.POCKET, body, null, at -> 0.0D) == room, "out of a pocket only to ground with room");
		that(LeaveSpot.choose(List.of(near, far), Cause.FLUID, body, null, at -> 0.0D) == null, "too near and too far are no place");
		that(LeaveSpot.choose(newest, Cause.MOB, body, new Vec3(10.5D, 42.0D, 0.5D), at -> 0.0D) == null, "never toward the mob");
		that(LeaveSpot.choose(newest, Cause.MOB, body, new Vec3(-4.5D, 40.0D, 0.5D), at -> 0.0D) == narrow, "away from the mob");
		that(LeaveSpot.choose(List.of(spot(16, 40, true)), Cause.MOB, body, new Vec3(5.5D, 40.0D, 0.5D), at -> 0.0D) == null, "nor past it");
		that(LeaveSpot.choose(newest, Cause.FLUID, body, null, at -> Math.abs(at.x + 30.0D)) == narrow, "a little farther from the aim is worth it");
		that(LeaveSpot.choose(List.of(spot(20, 40, true)), Cause.FLUID, body, null, at -> Math.abs(at.x + 30.0D)) == null, "much farther is not");

		that(LeaveSpot.aimIsHere(order("{\"x\":4,\"z\":3}"), body) && !LeaveSpot.aimIsHere(order("{\"x\":14,\"z\":3}"), body), "the aim is right there");
		that(!LeaveSpot.aimIsHere(order("{\"x\":4,\"z\":3,\"y\":60}"), body), "high over the body is not right there");
		that(LeaveSpot.aimIsHere(order("{\"y\":38}"), body) && !LeaveSpot.aimIsHere(order("{\"y\":-59}"), body), "a dig with only a depth");
		that(!LeaveSpot.aimIsHere(order("{\"heading\":\"east\"}"), body), "a dig with no aim");

		OtherMove moves = new OtherMove();
		GridPosition at = new GridPosition(1, 2, 3);
		Direction[] toward = {Direction.EAST, Direction.SOUTH};
		that(moves.ways(at, toward).length == 2, "toward the target while nothing failed");
		moves.failed(at, Direction.EAST, TravelBuilder.Kind.STEP);
		that(moves.spent(at, Direction.EAST, TravelBuilder.Kind.STEP) && !moves.spent(at, Direction.EAST, TravelBuilder.Kind.TUNNEL), "not the same one again");
		that(moves.ways(at, toward).length == 4 && moves.ways(new GridPosition(2, 2, 3), toward).length == 2, "round it, only from there");
		that(moves.goesOn("BUILD_FAILED") && !moves.goesOn("OUT_OF_BLOCKS") && !moves.goesOn("NO_ROUTE"), "only after a move that failed");
		that(!OtherMove.paces(10_000L) && OtherMove.paces(30_000L), "pacing is time without getting closer");
		moves.goesRound(Direction.SOUTH, toward);
		for (int more = 2; more < OtherMove.MAX_FAILED; more++) moves.goesRound(Direction.WEST, toward);
		that(moves.goesOn("BUILD_FAILED"), "a move toward the target does not count");
		moves.goesRound(Direction.NORTH, toward);
		that(!moves.goesOn("BUILD_FAILED") && moves.ways(at, toward).length == 2, "and only so many times");
		return assertions;
	}

	private static Spot spot(int x, int y, boolean room) {
		return new Spot(new BlockPos(x, y, 0), room);
	}

	private static JsonObject order(String json) {
		return JsonParser.parseString(json).getAsJsonObject();
	}

	private static void that(boolean condition, String what) {
		check(condition, what);
		assertions++;
	}
}
