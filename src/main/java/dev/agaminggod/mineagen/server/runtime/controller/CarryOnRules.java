package dev.agaminggod.mineagen.server.runtime.controller;

import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a walk or a dig does when something interrupts it, the same for every order: deal with it and carry on, or stop and
 * ask the model. {@link CarryOnController} acts on the answer.
 */
public final class CarryOnRules {
	private CarryOnRules() {
	}

	public enum Kind {
		/** The pickaxe is worn out, gone or too weak: make one from the bag. */
		TOOL,
		/** A mob is near or has hit the body: fight it when the body wins that fight. */
		MOB,
		/** Lava, low health, low food, no way through and everything else: the model decides. */
		ASK
	}

	/** Most pickaxes made and most mobs fought inside one order: past that the order is not going well, so the model decides. */
	static final int MAX_TOOLS = 3;
	static final int MAX_FIGHTS = 4;
	/** An order with less time left than this is handed back instead of carried on. */
	static final long MIN_LEFT_MS = 3_000L;
	/** Health a fight inside an order starts with at least. */
	static final float FIGHT_HEALTH = 12.0F;
	/** A fight inside an order is broken off at this health, sooner than the model's own fights: the work is worth less than the body. */
	static final float FLEE_HEALTH = 9.0F;
	/** A mob is fought near the work: past this many blocks from where the order stopped, the body turns back. */
	static final double LEASH = 10.0D;
	/** Mobs counted as in the same fight are within this many blocks. */
	static final double PACK_RANGE = 12.0D;
	static final int MAX_PACK = 3;

	/** Mobs a body with a sword or axe beats on foot. A creeper is let come instead ({@link #waitsForCreeper}); witches, endermen and flyers are the model's call. */
	static final Set<String> FIGHTABLE = Set.of("minecraft:zombie", "minecraft:husk", "minecraft:zombie_villager", "minecraft:drowned",
			"minecraft:spider", "minecraft:cave_spider", "minecraft:silverfish", "minecraft:slime",
			"minecraft:skeleton", "minecraft:stray", "minecraft:bogged");

	/** Fight endings after which the mob is no longer in the way: dead, out of sight or gone. */
	static final Set<String> FIGHT_OVER = Set.of("TARGET_GONE", "TARGET_NOT_VISIBLE", "TARGET_ESCAPED");
	/** The body could not get at the mob: the order goes on once, and the same mob stops it for good the next time. */
	static final Set<String> OUT_OF_REACH = Set.of("APPROACH_BLOCKED", "NO_SEEN_ROUTE", "TARGET_UNREACHABLE", "FIGHT_TIMED_OUT");

	static Kind kind(String code) {
		return switch (code) {
			case "NO_TOOL", "TOOL_WORN", "ORE_TOOL_REQUIRED" -> Kind.TOOL;
			case "HOSTILE_NEAR", "TRAVEL_DAMAGED", "DAMAGE_TAKEN" -> Kind.MOB;
			default -> Kind.ASK;
		};
	}

	/**
	 * Whether the body fights now: every hostile within {@link #PACK_RANGE} is one it can beat, at most {@link #MAX_PACK} of
	 * them, a weapon in reach, and health for {@link TravelStops#SAFE_HITS} hits from each.
	 */
	static boolean fights(java.util.List<String> pack, double hitsTogether, boolean weapon, float health, float minHealth) {
		return !pack.isEmpty() && pack.size() <= MAX_PACK && weapon && FIGHTABLE.containsAll(pack)
				&& health >= FIGHT_HEALTH && health > minHealth && health > TravelStops.SAFE_HITS * hitsTogether;
	}

	/** A lone uncharged creeper is let come: its blast is stepped out of, and it leaves nothing behind to stop the order again. */
	static boolean waitsForCreeper(java.util.List<String> pack, boolean charged, float health, float minHealth) {
		return pack.size() == 1 && !charged && health >= FIGHT_HEALTH && health > minHealth;
	}

	private static final Pattern BLOCK = Pattern.compile("\\b(minecraft:[a-z0-9_]+)");
	private static final Pattern MOB = Pattern.compile("minecraft:[a-z0-9_]+ ([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})");
	private static final Pattern MINED = Pattern.compile("; (\\d+) blocks mined in \\d+ steps");

	/** The block a tool stop names first, or null. */
	static String block(String message) {
		Matcher found = BLOCK.matcher(message);
		return found.find() ? found.group(1) : null;
	}

	/** The mob a stop names, or null. */
	static UUID mob(String message) {
		Matcher found = MOB.matcher(message);
		return found.find() ? UUID.fromString(found.group(1)) : null;
	}

	/** Blocks a dig says it mined before it stopped. */
	static int mined(String message) {
		Matcher found = MINED.matcher(message);
		return found.find() ? Integer.parseInt(found.group(1)) : 0;
	}

	/** What the bag holds toward a pickaxe. {@code stone}: cobblestone, cobbled deepslate and blackstone together. */
	record Bag(int logs, int planks, int sticks, int stone, int iron, boolean table) {
	}

	enum Step { PLANKS, STICKS, TABLE, PICKAXE }

	/** The next craft toward {@code recipe}, or null when the bag cannot make it. {@code tableNear}: a table stands in reach. */
	static Step next(Bag bag, String recipe, boolean tableNear) {
		boolean wooden = recipe.equals("minecraft:wooden_pickaxe");
		if (recipe.equals("minecraft:stone_pickaxe") && bag.stone() < 3 || recipe.equals("minecraft:iron_pickaxe") && bag.iron() < 3) return null;
		boolean table = tableNear || bag.table();
		int planks = (wooden ? 3 : 0) + (bag.sticks() < 2 ? 2 : 0) + (table ? 0 : 4);
		if (bag.planks() + 4 * bag.logs() < planks) return null;
		if (bag.planks() < planks) return Step.PLANKS;
		if (bag.sticks() < 2) return Step.STICKS;
		return table ? Step.PICKAXE : Step.TABLE;
	}

	static String note(String what, String code) {
		return what + " (" + code.toLowerCase(Locale.ROOT) + ")";
	}

	/** The planks one log makes: minecraft:stripped_oak_wood gives minecraft:oak_planks. */
	static String planks(String log) {
		return log.replace(":stripped_", ":").replaceFirst("_(log|wood|stem|hyphae)$", "_planks");
	}
}
