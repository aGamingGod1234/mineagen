package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;

import dev.agaminggod.mineagen.server.runtime.controller.CarryOnRules.Bag;
import dev.agaminggod.mineagen.server.runtime.controller.CarryOnRules.Kind;
import dev.agaminggod.mineagen.server.runtime.controller.CarryOnRules.Step;
import java.util.List;

public final class CarryOnRulesVerification {
	private static final String STONE = "minecraft:stone_pickaxe", WOOD = "minecraft:wooden_pickaxe", IRON = "minecraft:iron_pickaxe";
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
		that(CarryOnRules.block("Fell") == null, "no block named");
		that(CarryOnRules.mob("minecraft:zombie 0a789539-f52c-4f07-99b7-98b5d85c1f80 9.7 blocks away").toString().equals("0a789539-f52c-4f07-99b7-98b5d85c1f80"), "the mob named");
		that(CarryOnRules.mob("Took 3.0 damage (arrow from minecraft:skeleton); health 9.0") == null, "a hit names no single mob");
		that(CarryOnRules.mined("Stopped: x. At 1,2,3, stairs_down heading north; 43 blocks mined in 14 steps over 71 s (y45 to y31)") == 43, "blocks mined");
		that(CarryOnRules.mined("nothing") == 0, "no count");

		that(CarryOnRules.next(new Bag(0, 0, 2, 3, 0, true), STONE, false) == Step.PICKAXE, "all there");
		that(CarryOnRules.next(new Bag(0, 0, 2, 3, 0, false), STONE, true) == Step.PICKAXE, "a table in reach");
		that(CarryOnRules.next(new Bag(0, 0, 2, 3, 0, false), STONE, false) == null, "no table and no wood");
		that(CarryOnRules.next(new Bag(0, 0, 2, 2, 0, true), STONE, false) == null, "two cobblestone are not enough");
		that(CarryOnRules.next(new Bag(0, 0, 1, 9, 0, true), STONE, false) == null, "one stick and no wood");
		that(CarryOnRules.next(new Bag(1, 0, 0, 9, 0, false), STONE, false) == null, "one log is 4 planks: not a table and sticks");
		that(CarryOnRules.next(new Bag(2, 0, 0, 9, 0, false), STONE, false) == Step.PLANKS, "two logs are");
		that(CarryOnRules.next(new Bag(1, 4, 0, 9, 0, false), STONE, false) == Step.PLANKS, "planks for both first");
		that(CarryOnRules.next(new Bag(0, 8, 0, 9, 0, false), STONE, false) == Step.STICKS, "then sticks");
		that(CarryOnRules.next(new Bag(0, 6, 4, 9, 0, false), STONE, false) == Step.TABLE, "then the table");
		that(CarryOnRules.next(new Bag(0, 2, 4, 9, 0, true), STONE, false) == Step.PICKAXE, "then the pickaxe");
		that(CarryOnRules.next(new Bag(0, 2, 4, 0, 0, true), WOOD, false) == null, "a wooden one takes 3 planks");
		that(CarryOnRules.next(new Bag(0, 3, 4, 0, 0, true), WOOD, false) == Step.PICKAXE, "wooden pickaxe");
		that(CarryOnRules.next(new Bag(0, 0, 4, 64, 2, true), IRON, false) == null, "iron takes 3 ingots");
		that(CarryOnRules.next(new Bag(0, 0, 4, 0, 3, true), IRON, false) == Step.PICKAXE, "iron pickaxe");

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
		that(CarryOnRules.waitsForCreeper(List.of("minecraft:creeper"), false, 20.0F, 8.0F), "a lone creeper is let come");
		that(!CarryOnRules.waitsForCreeper(List.of("minecraft:creeper", "minecraft:zombie"), false, 20.0F, 8.0F), "not with company");
		that(!CarryOnRules.waitsForCreeper(List.of("minecraft:creeper"), true, 20.0F, 8.0F), "never a charged one");
		that(!CarryOnRules.waitsForCreeper(List.of("minecraft:creeper"), false, 9.0F, 8.0F), "not when hurt");
		return assertions;
	}

	private static void that(boolean condition, String what) {
		check(condition, what);
		assertions++;
	}
}
