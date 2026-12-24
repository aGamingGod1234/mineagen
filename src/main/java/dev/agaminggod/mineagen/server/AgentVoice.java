package dev.agaminggod.mineagen.server;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.goal.GoalEvidence;
import dev.agaminggod.mineagen.protocol.ActionType;
import dev.agaminggod.mineagen.server.runtime.ServerActionResult;
import dev.agaminggod.mineagen.server.runtime.ServerActionState;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What people read in chat: the bot speaking as "I", with no tool names or codes. Bots and the console keep the exact
 * lines ({@link AgentChatReporter#broadcast}), so nothing here may ever reach a bot. Unknown input gets a plain sentence.
 */
final class AgentVoice {
	static final int CHALK = 0xF4F1EA, ASH = 0xB4B0B8, EMERALD = 0x5FE08C, LANTERN = 0xFFC95E, REDSTONE = 0xFF7A6B;

	/** do_step's verbs as the coordinator writes them in front of the model's own sentence (STEP_VERBS). */
	static final Set<String> STEPS = Set.of("travel to", "dig to", "mine", "cast obsidian", "fight until", "build", "build shelter",
			"barter until", "rest", "gather", "find", "craft", "smelt", "obtain", "repair inventory", "escape");
	private static final Pattern STEP = Pattern.compile("^([a-z]+(?: [a-z]+)?): (?=\\S)");
	/** Words the model starts a step with that read right after "I'll", from 12 recorded games. Others stay as written. */
	private static final Set<String> VERBS = Set.of(("abandon add advance allow angle approach avoid back backtrack barter batch block "
			+ "branch break bridge bring brew build burn bypass carry cast catch check chop circle clear climb close collect combine "
			+ "commit complete continue convert cook cool craft create cross cut deal defeat descend detour dig discard dodge drink "
			+ "drop eat engage enter equip escape establish exit explore expose extend face fell fetch fight fill find finish flee "
			+ "follow gain gather get give go grab harvest head heal hide hunt investigate jump keep kill leave let light locate look "
			+ "loot lure make meet melt mine move obtain open pick pillar place plug pour prepare preserve probe prospect push put "
			+ "raise reach reacquire rebuild reclaim reconnect recover refill regain rejoin remove reopen repair replace replenish "
			+ "rest resume retreat retrace retry retrieve return rise run scan scout seal search secure seek set shelter shift sit "
			+ "skip sleep smelt source sprint stage stair staircase stand start stay step stock stop surface sweep swim switch take "
			+ "test throw top trade travel trim try tunnel turn upgrade use wait walk win work").split(" "));

	private static final Pattern NOT_A_VERB = Pattern.compile("^ (?:is|are|was|were|has|have|will|can)\\b");

	private AgentVoice() { }

	/** "dig to: Start a staircase" becomes "I'll start a staircase". The model's sentence itself is never reworded. */
	static String step(String line) {
		Matcher step = STEP.matcher(line);
		if (!step.find() || !STEPS.contains(step.group(1))) return line;
		String why = line.substring(step.end());
		int end = 0;
		while (end < why.length() && Character.isLetter(why.charAt(end))) end++;
		boolean verb = end > 0 && (end == why.length() || why.charAt(end) == ' ' || why.charAt(end) == ',')
				&& VERBS.contains(why.substring(0, end).toLowerCase(java.util.Locale.ROOT))
				&& !NOT_A_VERB.matcher(why.substring(end)).find(); // "Light is fading" is no order.
		return verb ? "I'll " + Character.toLowerCase(why.charAt(0)) + why.substring(1) : why;
	}

	/** Why a job stopped. Only what the reason code and its message really say, never a guess. */
	static String problem(ServerActionResult result) {
		String detail = result.message() == null ? "" : result.message();
		String block = AgentFeedPolicy.obstruction(detail);
		if (block != null) return "I can't get to that because of the " + block + ".";
		if (detail.startsWith("No part of it is visible within reach")) return "I can't reach that from here.";
		String doing = doing(result.actionType()), stopped = doing.isEmpty() ? "." : ", so I've stopped " + doing + ".";
		String reason = AgentFeedPolicy.normalize(result.reasonCode());
		return switch (reason) {
			case "HOSTILE_NEAR" -> "There's a mob close by" + stopped;
			case "DAMAGE_TAKEN", "TRAVEL_DAMAGED", "NAVIGATION_DAMAGED" -> "Something hurt me" + stopped;
			case "LOW_HEALTH", "LOW_HEALTH_BAILOUT" -> "I'm badly hurt" + stopped;
			case "LOW_FOOD" -> "I'm getting too hungry" + stopped;
			case "IN_LAVA" -> "I'm in lava!";
			case "ON_FIRE", "BURNING", "ESCAPE_BURNING" -> "I'm on fire!";
			case "WATER_AHEAD" -> (detail.startsWith("The body's eyes are under water") || detail.contains("The body is under water") ? "I'm under water" : "There's water ahead") + stopped;
			case "LAVA_AHEAD", "LAVA_FLOW", "LAVA_INCOMING", "LAVA_OPENED", "LAVA_STEP" -> "There's lava close by" + stopped;
			case "LAVA_BEHIND" -> "There's lava right by that block, so I'm leaving it alone.";
			case "CAVE_OPENING" -> "There's a cave or a big drop in my way" + stopped;
			case "UNSEEN_BELOW" -> "It might not be safe under that block, so I'm not breaking it.";
			case "FALLING_BLOCKS" -> "There are loose blocks above me" + stopped;
			case "TUNNEL_FLOODED" -> detail.startsWith("Lava above") ? "There's lava above my tunnel, so I'm not going on."
					: "My tunnel is flooding" + (detail.contains("not entered") ? ", so I'm staying out of it." : stopped);
			case "TUNNEL_LAVA_PLUGGED" -> "There was lava above my tunnel, so I've plugged it.";
			case "AIR_RESERVE_REACHED" -> "I'm running out of air" + stopped;
			case "BREATH_NOT_COVERED" -> "I don't think my air will last" + stopped;
			case "NO_TOOL" -> "I don't have the right tool for that.";
			case "TOOL_WORN" -> "My tools for that are nearly worn out.";
			case "ORE_TOOL_REQUIRED" -> "I need a better pickaxe for that ore.";
			case "DIG_STUCK", "STALLED_IN_PLACE" -> "I got stuck" + stopped;
			case "UNBREAKABLE" -> "That block can't be broken.";
			case "NO_ROUTE" -> "I can't get there from here.";
			case "NO_PATH", "NO_STANDABLE_PATH", "NO_SEEN_ROUTE", "PATH_LIMIT_REACHED", "TARGET_UNREACHABLE" -> "I can't find a way there.";
			case "PATH_BLOCKED", "APPROACH_BLOCKED" -> "Something's blocking my way.";
			case "FLEE_BLOCKED" -> "I can't get away from here.";
			case "REACHED_FRONTIER" -> "That's as far as I can see a way for now.";
			case "NO_FLOOR" -> "There's a hole in my way that I can't fill.";
			case "MISSED_LANDING" -> "I landed lower than I meant to" + stopped;
			case "DISPLACED" -> "I got knocked off my way" + stopped;
			case "BUILD_FAILED" -> "I couldn't build my way there.";
			case "OUT_OF_BLOCKS", "ROOF_BLOCKS_MISSING" -> "I don't have enough blocks to build that.";
			case "BUILD_SHORT" -> detail.contains("no lava source in reach") ? "I can't reach enough lava from here to finish that."
					: "I don't have everything I need to build that.";
			case "BUILD_NO_SITE" -> "I can't find a good place to build that.";
			case "BUILD_BLOCKED" -> "I couldn't finish building that.";
			case "SHELTER_BLOCKED" -> "I couldn't finish my shelter.";
			case "INVALID_VEIN_TARGET" -> detail.contains("is not in view") ? "I can't see that ore or tree from here."
					: "That isn't a tree or an ore.";
			case "NOTHING_MINED" -> "I couldn't get at any of that from here.";
			case "VEIN_UNDER_BODY" -> "What I'm after is right under my feet, so I can't mine it from here.";
			case "TREE_TOO_BIG" -> "That tree is too big for me to cut down in one go.";
			case "TREE_OUT_OF_REACH" -> "I can't reach the top of that tree.";
			case "NO_STANCE", "NO_STAND_SPOT" -> "I can't find a good spot to stand for that.";
			case "SPOT_UNREACHABLE" -> "I can't get to the spot where I need to stand.";
			case "AREA_CLEARED" -> "There's nothing left to fight here.";
			case "NO_TARGET_SEEN" -> "I can't see the mob I'm after.";
			case "TARGET_GONE" -> "The mob is gone.";
			case "TARGET_NOT_FOUND", "TARGET_UNAVAILABLE", "TARGET_LOST", "TARGET_ESCAPED" -> "I can't find what I was after anymore.";
			case "TARGET_NOT_VISIBLE" -> "I can't see that from here.";
			case "TARGET_OBSTRUCTED" -> "I can't get at that from here.";
			case "TARGET_TOO_FAR", "TARGET_OUT_OF_REACH", "TARGET_OUT_OF_RANGE" -> "That's too far away for me.";
			case "TARGET_NOT_LOADED" -> "That place is too far away right now.";
			case "TARGET_AIR" -> "There's no block there.";
			case "TARGET_OCCUPIED", "PLACEMENT_CONFLICT" -> "There's already something in that spot.";
			case "PLACEMENT_NOT_CONFIRMED", "PLACEMENT_STATE_MISMATCH" -> "I couldn't place that block.";
			case "NO_PLACEMENT_SUPPORT" -> "I can't place a block there.";
			case "INVENTORY_FULL" -> "My inventory's full, so I can't pick up any more.";
			case "DESTINATION_FULL" -> "There's no room for these items.";
			case "DESTINATION_REJECTED" -> "I can't move that item there.";
			case "ITEM_UNAVAILABLE" -> "I can't see that item on the ground.";
			case "SELECTION_NOT_CONFIRMED" -> "I can't use that item right now.";
			case "ITEM_NOT_FOUND" -> result.actionType() == ActionType.PICK_UP_ITEM ? "I can't see that item on the ground." : "I don't have that item.";
			case "EMPTY_SLOT" -> "There's nothing in that slot.";
			case "SOURCE_MISMATCH" -> "My items weren't where I expected them.";
			case "USE_NOT_ACCEPTED" -> "I tried to use that, but nothing happened.";
			case "CRAFT_REMAINDER_UNSAFE" -> "I can't craft that with my inventory the way it is.";
			case "RECIPE_INPUTS_UNAVAILABLE" -> "I don't have everything I need to craft that.";
			case "RECIPE_LOCKED" -> "I haven't unlocked that recipe yet.";
			case "SHIELD_USE_NOT_STARTED" -> "I couldn't get my shield up.";
			case "SHIELD_USE_INTERRUPTED" -> "I couldn't keep my shield up.";
			case "SHIELD_RELEASE_NOT_OBSERVED" -> "I couldn't put my shield down.";
			case "RANGED_USE_NOT_STARTED" -> "I couldn't get my shot ready.";
			case "RANGED_RELEASE_NOT_OBSERVED" -> "I couldn't get my shot off.";
			case "RANGED_TARGET_DENIED" -> "I can't shoot at that.";
			case "OUT_OF_ARROWS" -> "I'm out of arrows.";
			case "NO_LAVA_IN_REACH" -> "I can't find any lava I can reach from here.";
			case "NO_WATER_BUCKET" -> "I don't have a water bucket.";
			case "NO_EMPTY_BUCKET" -> "I don't have an empty bucket.";
			case "PORTAL_NOT_LIT" -> "I couldn't get the portal to light.";
			case "PORTAL_NOT_CROSSED" -> "I stood in the portal, but it didn't take me anywhere.";
			case "PORTAL_NOT_REACHED" -> "I couldn't get into the portal.";
			case "NO_PIGLIN" -> "I can't see a piglin to trade with.";
			case "PIGLIN_ANGRY" -> "A piglin is angry with me" + stopped;
			case "PIGLINS_NEAR_GOLD" -> "There's a piglin close by, and breaking gold would make it angry.";
			case "NO_GOLD_ARMOUR" -> "I need to wear some gold before I go near piglins.";
			case "OUT_OF_GOLD" -> "I'm out of gold to trade.";
			case "REST_NOT_NIGHT" -> "It's still day, so I can't sleep through the night yet.";
			case "REST_NOT_HERE" -> "I can't sleep here. Beds explode in this place.";
			case "REST_STUCK" -> "I couldn't make a safe place to rest here.";
			case "REST_TIMEOUT" -> "I ran out of time before morning came.";
			case "ESCAPE_NO_WAY" -> "I can't find a way out of here yet.";
			case "ESCAPE_NO_SHORE" -> "I can't see any dry land close by.";
			case "ESCAPE_EXPOSED" -> "I'm still not safe here.";
			case "ESCAPE_TIMEOUT" -> "I still haven't got to safety.";
			case "AGENT_TAKEN_OVER" -> "Someone else is playing as me right now.";
			default -> result.state() == ServerActionState.TIMED_OUT || reason.contains("TIMEOUT") || reason.contains("TIMED_OUT")
					? "That was taking too long" + stopped : "That didn't work" + stopped;
		};
	}

	private static String doing(ActionType type) {
		return switch (type) {
			case MOVE_TO, NAVIGATE_TO, TRAVEL_TO -> "walking";
			case DIG_TO -> "digging this way";
			case MINE_VEIN, BREAK_BLOCK -> "mining";
			case BUILD, BUILD_SHELTER, BUILD_SEQUENCE, PLACE_BLOCK -> "building";
			case CAST_OBSIDIAN -> "making obsidian";
			case BARTER_UNTIL -> "trading";
			case ATTACK, FIGHT_TARGET, FIGHT_UNTIL -> "fighting";
			case USE_RANGED -> "shooting";
			case REST -> "resting";
			case FOLLOW_ENTITY -> "following";
			case FLEE_FROM -> "running";
			case CRAFT_INVENTORY, CRAFT_TABLE -> "crafting";
			default -> "";
		};
	}

	static String health(float health) {
		int halves = Math.max(1, (int) Math.ceil(health)); // The game draws half a heart for anything above zero.
		if (halves == 1) return "I'm down to half a heart.";
		int hearts = halves / 2;
		return "I'm down to " + hearts + (halves % 2 == 1 ? " and a half hearts." : hearts == 1 ? " heart." : " hearts.");
	}

	static String hungry() { return "I'm almost out of food."; }

	/** Only {@link AgentFeedPolicy#IMPORTANT_ITEMS} come here, so the plain plural fits. */
	static String got(String itemId, int count) {
		if (UNCOUNTED.contains(itemId)) return "I've got some " + name(itemId) + ".";
		String name = plural(itemId, count);
		return "I've got " + (count > 1 ? count : "aeiou".indexOf(name.charAt(0)) >= 0 ? "an" : "a") + " " + name + ".";
	}

	private static final Set<String> UNCOUNTED = Set.of("minecraft:raw_iron", "minecraft:obsidian", "minecraft:netherite_scrap");

	private static String plural(String itemId, int count) {
		if (itemId.equals("minecraft:ender_eye")) return count > 1 ? "eyes of ender" : "eye of ender";
		return name(itemId) + (count > 1 ? "s" : "");
	}

	static String entered(String dimension) {
		return switch (dimension) {
			case "minecraft:the_nether" -> "I'm in the Nether now.";
			case "minecraft:the_end" -> "I'm in the End now.";
			case "minecraft:overworld" -> "I'm back in the Overworld.";
			default -> "I'm in the " + name(dimension) + " now.";
		};
	}

	/** Above the hotbar: the job in a few words. {@code target} is the id of the block it points at, or "". */
	static String doing(ActionType type, JsonObject arguments, String target) {
		return switch (type) {
			case CONTROL, CONTROL_SEQUENCE, WAIT -> "Working on it";
			case MOVE_TO, NAVIGATE_TO, TRAVEL_TO -> "Walking";
			case DIG_TO -> "Digging";
			case MINE_VEIN, BREAK_BLOCK -> mining(target.isEmpty() ? id(arguments, "expectedBlockId") : target);
			case BUILD_SHELTER -> "Building a shelter";
			case CAST_OBSIDIAN -> "Making obsidian";
			case BARTER_UNTIL -> "Trading with piglins";
			case REST -> "Waiting out the night";
			case ESCAPE -> "Getting to safety";
			case BUILD, BUILD_SEQUENCE -> named("Building", id(arguments, "structure"), " a ", "");
			case LOOK_AT -> "Looking around";
			case ATTACK, FIGHT_TARGET -> "Fighting";
			case FIGHT_UNTIL -> named("Fighting", id(arguments, "mob"), " a ", "");
			case SELECT_ITEM, SELECT_TOOL -> "Picking the right item";
			case USE_ITEM -> "Using an item";
			case PLACE_BLOCK -> named("Placing", id(arguments, "itemId"), " ", " a block");
			case CHAT -> "Talking";
			case SET_DOOR -> "Using a door";
			case PICK_UP_ITEM -> "Picking something up";
			case DROP_ITEM -> "Dropping something";
			case FLEE_FROM -> "Running away";
			case FOLLOW_ENTITY -> "Following";
			case TRANSFER_CONTAINER, MENU_TRANSFER -> "Moving items";
			case CRAFT_INVENTORY, CRAFT_TABLE -> named("Crafting", id(arguments, "recipeId"), " ", "");
			case FURNACE_TRANSACTION -> "Using a furnace";
			case EQUIP_ITEM -> "Putting on gear";
			case BLOCK_WITH_SHIELD -> "Blocking with a shield";
			case USE_RANGED -> "Shooting";
			case INTERACT_BLOCK -> named("Using", USABLE.matcher(name(target)).matches() ? target : "", " a ", " a block");
			case INTERACT_ENTITY -> "Using something nearby";
			case DISMOUNT -> "Getting off";
			case START_FALL_FLYING -> "Taking off";
			case SET_FLIGHT -> "Flying";
			case WAKE_UP -> "Getting up";
			case WRITE_SIGN -> "Writing a sign";
			case EDIT_BOOK -> "Writing a book";
			case MENU_CLICK, MENU_BUTTON, MENU_CLOSE -> "Using a menu";
			case BEACON_EFFECTS -> "Setting a beacon";
			case ANVIL_RENAME -> "Naming an item";
			case RESPAWN -> "Respawning";
			case COMPLETE_GOAL -> "Checking its work";
		};
	}

	/** Blocks a player would say they use. The bot also points this action at the ground and at water, to fill or empty a bucket. */
	private static final Pattern USABLE = Pattern.compile("(?:.* )?(?:chest|barrel|furnace|smoker|table|anvil|shulker box|lever|button|door|trapdoor"
			+ "|gate|bed|hopper|dispenser|dropper|crafter|loom|stonecutter|grindstone|beacon|brewing stand|lectern|composter|cauldron|bell"
			+ "|respawn anchor|jukebox|campfire|cake)");

	private static String mining(String id) {
		String block = name(id);
		if (block.matches(".+ (?:log|wood|hyphae)|(?:stripped )?(?:crimson|warped) stem")) return "Chopping " + block.substring(0, block.lastIndexOf(' ')).replaceFirst("^stripped ", "");
		return block.isEmpty() ? "Mining" : "Mining " + block;
	}

	private static String named(String verb, String id, String article, String unnamed) {
		String thing = name(id);
		if (thing.isEmpty()) return verb + unnamed;
		return verb + (article.equals(" a ") && thing.matches("[aeiou].*") ? " an " : article) + thing;
	}

	/** Only a plain id: the model writes these arguments. */
	private static String id(JsonObject arguments, String key) {
		if (!arguments.has(key) || !arguments.get(key).isJsonPrimitive()) return "";
		String id = arguments.get(key).getAsString();
		return id.length() <= 64 && id.matches("(?:[a-z0-9_.-]+:)?[a-z0-9_/.-]+") ? id : "";
	}

	static String thinking(long elapsedMs) {
		long seconds = Math.max(0, elapsedMs) / 1_000L, minutes = seconds / 60;
		if (seconds == 0) return "Thinking";
		return "Thinking, " + (minutes > 0 ? minutes + (minutes == 1 ? " minute" : " minutes") : seconds + (seconds == 1 ? " second" : " seconds")) + " so far";
	}

	/** The plan's step without its label, route and coordinates: "mine iron: need 3 raw iron; via strip mine" is "Need 3 raw iron". */
	static String planStep(String line) {
		if (line == null) return "";
		String step = line.strip().replaceFirst("; (?:via|heading) .*$", "").replaceFirst("^[^:]{1,60}: (?=\\S)", "");
		return step.isEmpty() ? "" : Character.toUpperCase(step.charAt(0)) + step.substring(1);
	}

	/** Facts hold ids and coordinates ("minecraft:iron_ingot x3"), so only an item one is worth reading out. */
	static String done(List<GoalEvidence.Fact> facts) {
		return facts != null && facts.size() == 1 && facts.getFirst().type().equals("inventory_contains")
				? "I'm done. I've got what you asked for: " + amount(facts.getFirst().expectedValue()) + "." : "I'm done with your task.";
	}

	static String notDone(List<GoalEvidence.Fact> facts, String commandName) {
		var unmet = facts.stream().filter(fact -> !fact.satisfied()).toList();
		if (!unmet.isEmpty() && unmet.stream().allMatch(fact -> fact.type().equals("operator_confirmed"))) {
			return "I think I'm done. Have a look, and type /mineagen goal complete " + commandName + " if you agree.";
		}
		return !unmet.isEmpty() && unmet.getFirst().type().equals("inventory_contains")
				? "I'm not done yet. I still need this: " + amount(unmet.getFirst().expectedValue()) + ". I'll keep going."
				: "I'm not done yet, so I'll keep going.";
	}

	/** What a player who cannot control agents reads when the reason is not theirs to see. */
	static final String CANNOT_THINK = "I can't think right now. An operator needs to take a look.";

	/** The AI itself stopped. Its own words when they are plain, else what the code is known to mean. */
	static String needsYou(String reasonCode, String exactMessage) { return "I need you: " + reason(reasonCode, exactMessage); }

	/** The same trouble for someone who can't do anything about it. */
	static String trouble(String reasonCode, String exactMessage) {
		String reason = reason(reasonCode, exactMessage);
		return Character.toUpperCase(reason.charAt(0)) + reason.substring(1);
	}

	private static String reason(String reasonCode, String exactMessage) {
		String reason = exactMessage.startsWith("Can't continue: ") ? exactMessage.substring("Can't continue: ".length()) : exactMessage;
		String code = AgentFeedPolicy.normalize(reasonCode);
		if (!reason.equals(AgentFeedPolicy.plainReason(code) + ".") && !CODE.matcher(reason).find()) return reason;
		return code.equals("AUTHENTICATION_REQUIRED") ? "my AI isn't signed in."
				: code.contains("TIMEOUT") || code.contains("TIMED_OUT") ? "my AI took too long to answer." : "something went wrong with my AI.";
	}

	/** The AI program on the computer running the world can't be used; the server log keeps the full reason and every way to fix it. */
	static String programTrouble(String code, String provider) {
		String program = provider.equals("codex") ? "Codex" : provider.equals("claude") ? "Claude Code" : "my AI";
		String signIn = provider.equals("codex") ? "Run codex login there" : provider.equals("claude") ? "Run claude auth login there" : "Sign in there";
		return "I need you: " + switch (code) {
			case "PROVIDER_CLI_UNAUTHENTICATED" -> program + " isn't signed in on the computer running this world. " + signIn + ", then restart Minecraft there too.";
			case "PROVIDER_CLI_MISSING" -> program + " isn't installed on the computer running this world. Install it there and sign in, then restart Minecraft there too.";
			default -> program + " isn't working on the computer running this world. The reason is in logs/latest.log there.";
		};
	}

	/** What a player who cannot control agents reads for {@link #accountTrouble}. */
	static final String NO_ANSWER = "My AI can't answer right now.";

	/**
	 * The AI program refused, such as for an expired login, used-up credit or too many requests. Some of these pass by
	 * themselves, so this asks for nobody. It keeps the program's own sentences, less any the coordinator blanked a part of
	 * ("Please run [location redacted]" was "/login") and the raw data at the end, which the log does have.
	 */
	static String accountTrouble(String message) {
		int data = message.indexOf('{');
		var parts = new java.util.ArrayList<String>();
		for (String part : (data < 0 ? message : message.substring(0, data)).strip().split(" · ")) {
			String kept = java.util.Arrays.stream(part.strip().split("(?<=[.!?])\\s+")).filter(sentence -> !BLANKED.matcher(sentence).find())
					.collect(java.util.stream.Collectors.joining(" "));
			if (!kept.isEmpty()) parts.add(kept);
		}
		String words = String.join(" · ", parts);
		return NO_ANSWER + (words.isEmpty() ? "" : " It says: " + words + (words.matches(".*[.!?]") ? "" : "."))
				+ (LIMIT.matcher(message).find() ? " I'll carry on by myself when it's back." : "")
				+ (SIGN_IN.matcher(message).find() ? " You may have to sign it in again on the computer running this world." : "")
				+ (data < 0 && !words.isEmpty() ? "" : " There's more in logs/latest.log on the computer running this world.");
	}

	private static final Pattern BLANKED = Pattern.compile("[\\[\\]<>]");
	/** A plan's limit that comes back by itself, unlike credit someone has to buy. */
	private static final Pattern LIMIT = Pattern.compile("(?i)\\b(?:hit|reached) your\\b.{0,30}\\blimit\\b|\\blimit reached\\b");
	private static final Pattern SIGN_IN = Pattern.compile("(?i)\\blog(?:ged)? ?in\\b|\\bsign(?:ed)? ?in\\b|api key|oauth|authenticat|\\b401\\b");
	private static final Pattern CODE = Pattern.compile("[A-Za-z0-9]+_[A-Za-z0-9_]+|[{}<>\\[\\]]");

	private static String amount(String expected) {
		Matcher item = Pattern.compile("^([a-z0-9_.-]+:[a-z0-9_/.-]+)(?: x(\\d+))?$").matcher(expected);
		if (!item.matches()) return "a few more things";
		return name(item.group(1)) + (item.group(2) == null || item.group(2).equals("1") ? "" : " x" + item.group(2));
	}

	private static String name(String id) { return id.substring(id.indexOf(':') + 1).replace('_', ' ').replace('/', ' '); }
}
