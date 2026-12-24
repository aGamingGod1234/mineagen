package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.agaminggod.mineagen.server.runtime.controller.CarryOnRules.Bag;
import dev.agaminggod.mineagen.server.runtime.controller.CarryOnRules.Kind;
import dev.agaminggod.mineagen.server.runtime.controller.CarryOnRules.Step;
import java.util.List;

public final class CarryOnRulesVerification {
	private static final String STONE = "minecraft:stone_pickaxe", WOOD = "minecraft:wooden_pickaxe";
	private static int assertions;

	private CarryOnRulesVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " carry-on assertions");
	}

	public static int verify() {
		assertions = 0;
		for (String code : List.of("NO_TOOL", "TOOL_WORN", "ORE_TOOL_REQUIRED")) that(CarryOnRules.kind(code) == Kind.TOOL, code + " makes a pickaxe");
		for (String code : List.of("HOSTILE_NEAR", "TRAVEL_DAMAGED", "DAMAGE_TAKEN")) that(CarryOnRules.kind(code) == Kind.MOB, code + " is a mob's doing");
		for (String code : List.of("LAVA_AHEAD", "IN_LAVA", "LOW_HEALTH", "LOW_FOOD", "NO_ROUTE", "DIG_STUCK", "LOW_HEALTH_BAILOUT", "AGENT_DEAD"))
			that(CarryOnRules.kind(code) == Kind.ASK, code + " goes to the model");

		// The words of the real stops (numbers changed).
		that("minecraft:stone".equals(CarryOnRules.block("Stopped: No hotbar tool can harvest minecraft:stone at 9,17,-6. At 8,16,-6, tunnel heading east")), "dig stop block");
		that("minecraft:deepslate".equals(CarryOnRules.block("A tunnel heading needs a usable tool: minecraft:deepslate at 1,2,3; no harvesting tool in slots 0-35")), "walk stop block");
		that("minecraft:redstone_ore".equals(CarryOnRules.block("Stopped: minecraft:redstone_ore at 1,2,3 not broken: selected minecraft:stone_pickaxe would yield no block drops")), "ore stop block");
		that("minecraft:andesite".equals(CarryOnRules.block("Every hotbar tool for minecraft:andesite has 2 or fewer uses left")), "worn stop block");
		that("minecraft:stone".equals(CarryOnRules.block("Retrace 1/2 toward Point[dimension=minecraft:overworld, x=1, y=2, z=3]: A tunnel heading needs a usable tool: minecraft:stone at 1,2,3")), "a retraced walk's block");
		that(CarryOnRules.block("Fell") == null, "no block named");
		that(CarryOnRules.mob("minecraft:zombie 0a789539-f52c-4f07-99b7-98b5d85c1f80 9.7 blocks away").toString().equals("0a789539-f52c-4f07-99b7-98b5d85c1f80"), "the mob named");
		that(CarryOnRules.mob("Took 3.0 damage (arrow from minecraft:skeleton); health 9.0") == null, "a hit names no single mob");
		CarryOnRules.Dug stairs = CarryOnRules.dug("Stopped: x. At 1,2,3, stairs_down heading north; 43 blocks mined in 14 steps over 71 s (y45 to y31)");
		that(stairs.blocks() == 43 && "north".equals(stairs.heading()), "a dig's report");
		CarryOnRules.Dug shaft = CarryOnRules.dug("Stopped: x. At 1,2,3, shaft (two columns, checks each floor) to y20 then steep_down heading none; 7 blocks mined in 7 steps over 9 s (y45 to y38)");
		that(shaft.blocks() == 7 && shaft.heading() == null, "a shaft's report");
		that(CarryOnRules.dug("Fell") == null, "not a dig's report");

		JsonObject order = order("{\"pattern\":\"stairs_down\",\"y\":10,\"maxBlocks\":100,\"timeoutMs\":60000}");
		JsonObject left = CarryOnRules.left(order, 20_000L, stairs);
		that(left.get("timeoutMs").getAsLong() == 20_000L && left.get("maxBlocks").getAsInt() == 57, "time and blocks left");
		that(left.get("heading").getAsString().equals("north") && left.get("y").getAsInt() == 10, "keeps its way and aim");
		that(!order.has("heading") && order.get("maxBlocks").getAsInt() == 100, "the order itself is not changed");
		that(CarryOnRules.left(left, 9_000L, stairs).get("maxBlocks").getAsInt() == 14, "blocks add up over two stops");
		that(CarryOnRules.left(order("{\"pattern\":\"stairs_down\",\"maxBlocks\":43}"), 9_000L, stairs) == null, "no blocks left");
		that(CarryOnRules.left(order("{\"pattern\":\"stairs_down\"}"), 9_000L, stairs).get("maxBlocks").getAsInt() == 1024 - 43, "the default limit counts too");
		that(!CarryOnRules.left(order("{\"pattern\":\"tunnel\",\"x\":4}"), 9_000L, stairs).has("heading"), "an aim is its own way");
		that(CarryOnRules.left(order("{\"y\":10}"), 9_000L, stairs).get("heading").getAsString().equals("north"), "a dig with only a depth keeps its way");
		that(!CarryOnRules.left(order("{\"pattern\":\"shaft\"}"), 9_000L, stairs).has("heading"), "a shaft takes no heading");
		that(CarryOnRules.left(order("{\"pattern\":\"tunnel\",\"heading\":\"east\"}"), 9_000L, stairs).get("heading").getAsString().equals("east"), "a given heading stays");
		JsonObject walk = CarryOnRules.left(order("{\"x\":1,\"z\":2}"), 9_000L, null);
		that(walk.get("timeoutMs").getAsLong() == 9_000L && !walk.has("maxBlocks"), "a walk has only its time");

		that(CarryOnRules.next(new Bag(0, 0, 2, 3, true), STONE, false) == Step.PICKAXE, "all there");
		that(CarryOnRules.next(new Bag(0, 0, 2, 3, false), STONE, true) == Step.PICKAXE, "a table in reach");
		that(CarryOnRules.next(new Bag(0, 0, 2, 3, false), STONE, false) == null, "no table and no wood");
		that(CarryOnRules.next(new Bag(0, 0, 2, 2, true), STONE, false) == null, "two cobblestone are not enough");
		that(CarryOnRules.next(new Bag(0, 0, 1, 9, true), STONE, false) == null, "one stick and no wood");
		that(CarryOnRules.next(new Bag(1, 0, 0, 9, false), STONE, false) == null, "one log is 4 planks: not a table and sticks");
		that(CarryOnRules.next(new Bag(2, 0, 0, 9, false), STONE, false) == Step.PLANKS, "two logs are");
		that(CarryOnRules.next(new Bag(1, 4, 0, 9, false), STONE, false) == Step.PLANKS, "planks for both first");
		that(CarryOnRules.next(new Bag(0, 8, 0, 9, false), STONE, false) == Step.STICKS, "then sticks");
		that(CarryOnRules.next(new Bag(0, 6, 4, 9, false), STONE, false) == Step.TABLE, "then the table");
		that(CarryOnRules.next(new Bag(0, 2, 4, 9, true), STONE, false) == Step.PICKAXE, "then the pickaxe");
		that(CarryOnRules.next(new Bag(0, 2, 4, 0, true), WOOD, false) == null, "a wooden one takes 3 planks");
		that(CarryOnRules.next(new Bag(0, 3, 4, 0, true), WOOD, false) == Step.PICKAXE, "wooden pickaxe");

		that("minecraft:dark_oak_planks".equals(CarryOnRules.planks("minecraft:dark_oak_log")), "planks of a log");
		that("minecraft:oak_planks".equals(CarryOnRules.planks("minecraft:stripped_oak_wood")), "planks of stripped wood");
		that("minecraft:crimson_planks".equals(CarryOnRules.planks("minecraft:crimson_stem")), "planks of a stem");

		that(CarryOnRules.fights(List.of("minecraft:zombie"), 3.0D, true, 20.0F, 8.0F), "a lone zombie at full health");
		that(!CarryOnRules.fights(List.of("minecraft:zombie"), 3.0D, false, 20.0F, 8.0F), "never without a weapon");
		that(!CarryOnRules.fights(List.of("minecraft:zombie"), 3.0D, true, 11.5F, 8.0F), "not under 12 health");
		that(!CarryOnRules.fights(List.of("minecraft:zombie"), 3.0D, true, 14.0F, 15.0F), "not under the order's own floor");
		that(!CarryOnRules.fights(List.of("minecraft:zombie", "minecraft:creeper"), 3.0D, true, 20.0F, 8.0F), "a creeper beside it goes to the model");
		that(!CarryOnRules.fights(List.of("minecraft:zombie", "minecraft:skeleton", "minecraft:spider"), 9.0D, true, 20.0F, 8.0F), "three that hit for 9 together are too much");
		that(!CarryOnRules.fights(List.of("minecraft:zombie", "minecraft:zombie", "minecraft:zombie", "minecraft:zombie"), 1.0D, true, 20.0F, 8.0F), "four are a crowd");
		that(!CarryOnRules.fights(List.of(), 0.0D, true, 20.0F, 8.0F), "nobody to fight");
		that(CarryOnRules.walksOn("minecraft:drowned", false, 30.0D, 0, 20.0F, 8.0F), "a drowned 30 blocks off stops no walk");
		that(CarryOnRules.walksOn("minecraft:creeper", false, 14.0D, 3, 20.0F, 8.0F), "nor does a creeper 14 blocks off");
		that(!CarryOnRules.walksOn("minecraft:skeleton", true, 14.0D, 0, 20.0F, 8.0F), "an archer in range is dealt with");
		that(CarryOnRules.walksOn("minecraft:skeleton", true, 24.0D, 0, 20.0F, 8.0F), "one out of range is not");
		that(!CarryOnRules.walksOn("minecraft:zombie", false, 11.0D, 0, 20.0F, 8.0F), "a near one is dealt with");
		that(!CarryOnRules.walksOn("minecraft:blaze", false, 20.0D, 0, 20.0F, 8.0F), "a blaze goes to the model");
		that(!CarryOnRules.walksOn("minecraft:zombie", false, 20.0D, 0, 11.0F, 8.0F), "not when hurt");
		that(!CarryOnRules.walksOn("minecraft:zombie", false, 20.0D, CarryOnRules.MAX_PASSES, 20.0F, 8.0F), "not without end");
		that(CarryOnRules.refuses(List.of("minecraft:witch"), 1.0D, true, 20.0F, 8.0F).contains("witch"), "says who");
		that(CarryOnRules.refuses(List.of("minecraft:zombie"), 3.0D, true, 9.0F, 8.0F).contains("9.0"), "says the health");
		that(CarryOnRules.stillFights(List.of("minecraft:zombie", "minecraft:skeleton")), "a second one it can beat");
		that(CarryOnRules.stillFights(List.of()), "all dead");
		that(!CarryOnRules.stillFights(List.of("minecraft:zombie", "minecraft:creeper")), "a creeper joined");
		that(!CarryOnRules.stillFights(List.of("minecraft:zombie", "minecraft:zombie", "minecraft:zombie", "minecraft:zombie")), "a fourth joined");
		List<String> lone = List.of("minecraft:creeper");
		that(CarryOnRules.waitsForCreeper(lone, false, false, true, true, 20.0F, 8.0F), "a lone creeper is let come");
		that(!CarryOnRules.waitsForCreeper(List.of("minecraft:creeper", "minecraft:zombie"), false, false, true, true, 20.0F, 8.0F), "not with company");
		that(!CarryOnRules.waitsForCreeper(lone, true, false, true, true, 20.0F, 8.0F), "never a charged one");
		that(!CarryOnRules.waitsForCreeper(lone, false, true, true, true, 20.0F, 8.0F), "not in a dig");
		that(!CarryOnRules.waitsForCreeper(lone, false, false, false, true, 20.0F, 8.0F), "not without the instinct that steps out");
		that(!CarryOnRules.waitsForCreeper(lone, false, false, true, false, 20.0F, 8.0F), "not in a dead end");
		that(!CarryOnRules.waitsForCreeper(lone, false, false, true, true, 9.0F, 8.0F), "not when hurt");
		return assertions;
	}

	private static JsonObject order(String json) {
		return JsonParser.parseString(json).getAsJsonObject();
	}

	private static void that(boolean condition, String what) {
		check(condition, what);
		assertions++;
	}
}
