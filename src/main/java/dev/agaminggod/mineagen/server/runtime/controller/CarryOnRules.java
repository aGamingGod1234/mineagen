package dev.agaminggod.mineagen.server.runtime.controller;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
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
	static final int MAX_PASSES = 8;
	/** An order with less time left than this is handed back instead of carried on. */
	static final long MIN_LEFT_MS = 3_000L;

	/**
	 * Whether a dig may let a lone mob come: only while its owner would still fight it. Past its limit (dig.longTime) the
	 * owner deals with nothing more, so the dig stops for that mob from afar as it always did.
	 */
	static boolean meetsMob(int fights, long leftMs, boolean longTime) {
		return fights < MAX_FIGHTS && (!longTime || leftMs >= MIN_LEFT_MS);
	}
	/** Health a fight inside an order starts with at least. */
	static final float FIGHT_HEALTH = ThreatPerception.ORDER_FIGHT_HEALTH;
	/** A fight inside an order is broken off at this health, sooner than the model's own fights: the work is worth less than the body. */
	static final float FLEE_HEALTH = ThreatPerception.ORDER_FLEE_HEALTH;
	/** A mob is fought near the work: past this many blocks from where the order stopped, the body turns back. */
	static final double LEASH = 10.0D;
	/** Ground the body must be able to put between itself and a creeper it lets come. */
	static final double CREEPER_ROOM = ThreatPerception.ORDER_CREEPER_ROOM;
	/** While a pickaxe is made, a hostile hunting the body, or any this near, comes first. */
	static final double CRAFT_CLOSE = ThreatPerception.ORDER_CRAFT_CLOSE;
	/** A mob the body could not get at is fought after all once it stands this near. */
	static final double IN_REACH = 3.5D;
	/** Bows reach 15 blocks and tridents 20. */
	static final double SHOT_RANGE = ThreatPerception.ORDER_SHOT_RANGE;
	/** Mobs counted as in the same fight are within this many blocks. */
	static final double PACK_RANGE = ThreatPerception.ORDER_PACK_RANGE;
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
			case "HOSTILE_NEAR", "TRAVEL_DAMAGED", "DAMAGE_TAKEN", "NAVIGATION_DAMAGED" -> Kind.MOB;
			default -> Kind.ASK;
		};
	}

	/**
	 * Whether the body fights now: every hostile within {@link #PACK_RANGE} is one it can beat, at most {@link #MAX_PACK} of
	 * them, a sword or axe in the bag, and health for {@link TravelStops#SAFE_HITS} hits from each.
	 */
	static boolean fights(java.util.List<String> pack, double hitsTogether, boolean weapon, float health, float minHealth) {
		return refuses(pack, hitsTogether, weapon, health, minHealth) == null;
	}

	/** Why the body does not fight now, for the model that takes over, or null. */
	static String refuses(java.util.List<String> pack, double hitsTogether, boolean weapon, float health, float minHealth) {
		if (pack.isEmpty()) return "nobody to fight";
		for (String mob : pack) if (!FIGHTABLE.contains(mob)) return "a " + mob.replace("minecraft:", "") + " is near";
		if (pack.size() > MAX_PACK) return pack.size() + " hostiles are near";
		if (!weapon) return "no sword or axe";
		if (health < FIGHT_HEALTH || health <= minHealth || health <= TravelStops.SAFE_HITS * hitsTogether)
			return String.format(Locale.ROOT, "health %.1f is too low for it", health);
		return null;
	}

	/**
	 * A lone uncharged creeper is let come: its blast is stepped out of, and it leaves nothing behind to stop the order again.
	 * Only on a walk, with the creeper instinct on and ground to run over: a dig's tunnel has no way out of the blast.
	 */
	static boolean waitsForCreeper(java.util.List<String> pack, boolean charged, boolean dig, boolean instincts, boolean roomToRun, float health, float minHealth) {
		return pack.size() == 1 && !charged && !dig && instincts && roomToRun && health >= FIGHT_HEALTH && health > minHealth;
	}

	/** Mobs a walk may go on past while they are far: they walk. Shooters of fire, witches, flyers and the like are the model's call. */
	static boolean walker(String mob) {
		return FIGHTABLE.contains(mob) || mob.equals("minecraft:creeper");
	}

	/** Whether a walk goes on though a mob is after the body: further than a fight reaches, and one that shoots further than its shot. */
	static boolean walksOn(String mob, boolean shoots, double distance, int passes, float health, float minHealth) {
		return distance > (shoots ? SHOT_RANGE : PACK_RANGE) && passes < MAX_PASSES && walker(mob) && health >= FIGHT_HEALTH && health > minHealth;
	}

	/** Whether a fight that has begun is still the one it began as: no creeper, witch or fourth mob joined. */
	static boolean stillFights(java.util.List<String> pack) {
		return pack.size() <= MAX_PACK && FIGHTABLE.containsAll(pack);
	}

	private static final Pattern BLOCK = Pattern.compile("(?<!dimension=)\\b(minecraft:[a-z0-9_]+)");
	private static final Pattern MOB = Pattern.compile("minecraft:[a-z0-9_]+ ([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})");
	private static final Pattern DUG = Pattern.compile(" heading (north|south|east|west|none); (\\d+) blocks mined in \\d+ steps");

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

	/** What a dig's own report says it did: its heading (or null) and the blocks it broke. */
	record Dug(String heading, int blocks) {
	}

	/** Null when the message is not a dig's report: such a dig is handed back, since its blocks could not be counted. */
	static Dug dug(String message) {
		Matcher found = DUG.matcher(message);
		return !found.find() ? null : new Dug(found.group(1).equals("none") ? null : found.group(1), Integer.parseInt(found.group(2)));
	}

	/** dig_to's own block limit when the order names none. */
	static final int DIG_BLOCKS = 1024;

	/**
	 * The same order for what is left of it: its time, and for a dig ({@code dug} given) its blocks and the way it was
	 * heading, since the body may face elsewhere by now. Null when a dig has no blocks left.
	 */
	static JsonObject left(JsonObject order, long leftMs, Dug dug) {
		JsonObject left = order.deepCopy();
		left.addProperty("timeoutMs", leftMs);
		if (dug == null) return left;
		int blocks = (order.has("maxBlocks") ? order.get("maxBlocks").getAsInt() : DIG_BLOCKS) - dug.blocks();
		if (blocks <= 0) return null;
		left.addProperty("maxBlocks", blocks);
		boolean headed = !order.has("pattern") || !order.get("pattern").getAsString().equals("shaft");
		if (headed && dug.heading() != null && !order.has("heading") && !order.has("x") && !order.has("z")) left.addProperty("heading", dug.heading());
		return left;
	}

	/** What the bag holds toward a pickaxe. {@code stone}: cobblestone, cobbled deepslate and blackstone together. */
	record Bag(int logs, int planks, int sticks, int stone, boolean table) {
	}

	enum Step { PLANKS, STICKS, TABLE, PICKAXE }

	/** The next craft toward {@code recipe}, or null when the bag cannot make it. {@code tableNear}: a table stands in reach. */
	static Step next(Bag bag, String recipe, boolean tableNear) {
		boolean wooden = recipe.equals("minecraft:wooden_pickaxe");
		if (recipe.equals("minecraft:stone_pickaxe") && bag.stone() < 3) return null;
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
