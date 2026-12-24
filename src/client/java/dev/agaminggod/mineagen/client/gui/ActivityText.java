package dev.agaminggod.mineagen.client.gui;

import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import dev.agaminggod.mineagen.protocol.ActionType;
import dev.agaminggod.mineagen.server.AgentActivityPresentation;
import dev.agaminggod.mineagen.server.AgentChatSanitizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the coordinator's live events into lines a player reads ("Mining 3 iron ore"). Tool calls are cut at 1200
 * characters, so arguments are read field by field; plumbing and unknown events are dropped rather than shown raw.
 */
final class ActivityText {
	/** {@code ASIDE} is an action of the head alone, such as a look or a plan: the body may be walking meanwhile. */
	enum Kind { ACTION, ASIDE, THOUGHT, SAID, LIFE, WARNING, ERROR }

	/** {@code job} is the text in a word or two when the text is the bot's own reason; {@code spot} is where it goes, in numbers. */
	record Line(Kind kind, String text, String job, String spot) {
		Line(Kind kind, String text) {
			this(kind, text, text, "");
		}
	}

	private static final Pattern STRING_FIELD = Pattern.compile("\"(\\w+)\"\\s*:\\s*\"([^\"]*)\"");
	private static final Pattern NUMBER_FIELD = Pattern.compile("\"(\\w+)\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?)");
	private static final Pattern FIRST_IN_ARRAY = Pattern.compile("\"(blockIds|ids|items|itemIds)\"\\s*:\\s*\\[\\s*\"([^\"]+)\"");
	private static final Pattern WHY = Pattern.compile("\"why\"\\s*:\\s*\"((?:[^\"\\\\]++|\\\\.)*+)\"");
	private static final Pattern ID = Pattern.compile("#?\\b(?:minecraft|c):[a-z0-9_/]+|\\b[a-z0-9]+(?:_[a-z0-9]+)+\\b");
	private static final int MAX = 160;

	private ActivityText() {
	}

	/** Null for plumbing or unknown events; {@code stage} may carry its "live_" prefix. */
	static Line of(String stage, String message) {
		String kind = stage == null ? "" : stage.trim().toLowerCase(Locale.ROOT);
		if (kind.startsWith("live_")) kind = kind.substring(5);
		String text = message == null ? "" : message.replace('\n', ' ').replace('\r', ' ').replaceAll("\\s+", " ").trim();
		if (text.isEmpty()) return null;
		return switch (kind) {
			case "tool", "action" -> tool(text);
			case "delta", "summary", "reasoning", "thinking" -> new Line(Kind.THOUGHT, cap(text));
			case "agent_message", "say", "chat" -> new Line(Kind.SAID, "Said: " + cap(unquote(text)));
			case "lifecycle" -> lifecycle(text);
			case "retry" -> new Line(Kind.WARNING, "Hit a snag, trying again");
			case "error", "failure" -> new Line(Kind.ERROR, cap(sentence(text)));
			default -> null;
		};
	}

	static Line lifecycle(String text) {
		String lower = text.toLowerCase(Locale.ROOT);
		if (lower.contains("registered and ready")) return new Line(Kind.LIFE, "Joined the world");
		if (lower.contains("reconciled and ready")) return new Line(Kind.LIFE, "Reconnected");
		if (lower.contains("removed from the coordinator")) return new Line(Kind.LIFE, "Left the roster");
		Matcher operation = Pattern.compile("operation '(\\w+)'").matcher(lower);
		if (operation.find()) {
			return switch (operation.group(1)) {
				case "start" -> new Line(Kind.LIFE, "Started a new task");
				case "queue" -> new Line(Kind.LIFE, "Queued the next task");
				case "steer" -> new Line(Kind.LIFE, "Took new directions");
				case "stop", "pause" -> new Line(Kind.LIFE, "Paused");
				case "resume" -> new Line(Kind.LIFE, "Picked the task back up");
				default -> null;
			};
		}
		return null;
	}

	/** A tool call, {@code name {args...}}: what the bot does, with the object named by the arguments when they name one. */
	static Line tool(String text) {
		int space = text.indexOf(' ');
		String name = toolName(text);
		String args = space < 0 ? "" : text.substring(space + 1);
		Line toSpot = toSpot(name, args);
		if (toSpot != null) return toSpot;
		String phrase = switch (key(name)) {
			// These wrap a job: the verb or the first action type says which.
			case "dostep", "step" -> wrapped(firstOf(args, "verb"), target(args), "Working on the plan");
			case "act", "startaction", "replaceaction", "sequence" -> firstAction(args);
			case "observe", "inspect", "lookaround", "survey", "scan", "look" -> "Looking around";
			case "wait", "sleep", "idle" -> "Waiting";
			case "taskplan", "plan", "updateplan" -> "Planning the task";
			case "querymemory" -> "Checking its notes";
			case "taskmemory" -> firstOf(args, "operation").equals("query") ? "Checking its notes" : null;
			case "taketask" -> "Taking on a task";
			case "finish", "done", "complete" -> "Wrapping up the task";
			case "runprogram", "program" -> "Running a routine";
			case "inventory", "checkinventory" -> "Checking its inventory";
			case "cancelaction" -> "Stopping what it was doing";
			case "say", "chat", "capabilities", "actionstatus", "reflexes", "notebook" -> null;
			default -> job(name, args);
		};
		if (phrase == null || phrase.isBlank()) return null;
		boolean aside = switch (key(name)) {
			case "observe", "inspect", "lookaround", "survey", "scan", "look", "taskplan", "plan", "updateplan", "querymemory", "taskmemory", "inventory", "checkinventory" -> true;
			default -> false;
		};
		return new Line(aside ? Kind.ASIDE : Kind.ACTION, cap(phrase.trim()));
	}

	/** The first word of a call, without the server Claude puts before it: {@code mcp__minecraft__observe} is {@code observe}. */
	static String toolName(String call) {
		return call.split(" ", 2)[0].replaceFirst("^mcp__.+?__", "");
	}

	/** Going somewhere reads as the bot's own reason, since the numbers of a spot say little; null for any other tool call. */
	private static Line toSpot(String tool, String args) {
		String type, target;
		switch (key(tool)) {
			case "dostep", "step" -> {
				type = firstOf(args, "verb");
				target = target(args);
			}
			case "act", "startaction", "replaceaction" -> {
				type = firstOf(args, "actionType", "type", "action");
				target = withoutReflexes(args);
			}
			default -> {
				type = tool;
				target = withoutReflexes(args);
			}
		}
		boolean walk = walks(type), dig = key(type).equals("digto") && hasSpot(target);
		if (!walk && !dig) return null;
		String reason = reason(args);
		return new Line(Kind.ACTION, cap(reason.isEmpty() ? job(type, target) : sentence(reason)), walk ? "Walking" : "Digging", spot(target));
	}

	/** The bot wrote it itself, so secrets and technical details are hidden as in chat: empty then, as when it gave none. Ids read as words. */
	private static String reason(String args) {
		Matcher why = WHY.matcher(args);
		if (!why.find()) return "";
		String reason;
		try {
			reason = JsonParser.parseString('"' + why.group(1) + '"').getAsString().replaceAll("\\s+", " ").trim();
		} catch (JsonParseException broken) {
			return "";
		}
		return AgentChatSanitizer.hides(reason) ? "" : ID.matcher(reason).replaceAll(id -> Matcher.quoteReplacement(name(id.group())));
	}

	private static boolean walks(String type) {
		return switch (key(type)) {
			case "travelto", "moveto", "goto", "walkto", "navigate", "navigateto", "walk", "pathto" -> true;
			default -> false;
		};
	}

	/** A sequence reads as its first action, so a later action's item never lands in the first one's line. */
	private static String firstAction(String args) {
		String action = withoutReflexes(args);
		int actions = action.indexOf("\"actions\":[");
		int first = actions < 0 ? -1 : action.indexOf('{', actions);
		if (first >= 0) action = action.substring(first, closing(action, first));
		return wrapped(firstOf(action, "actionType", "type", "action"), action, "Acting");
	}

	private static String target(String args) {
		String job = withoutReflexes(args);
		int target = job.indexOf("\"target\":{");
		if (target < 0) return job;
		int open = job.indexOf('{', target);
		return job.substring(open, closing(job, open));
	}

	/** The reflex rules a call can carry name items for another moment. */
	private static String withoutReflexes(String args) {
		int reflexes = args.indexOf("\"reflexes\":[");
		return reflexes < 0 ? args : args.substring(0, reflexes) + args.substring(closing(args, args.indexOf('[', reflexes)));
	}

	/** Just past the bracket that closes the one at {@code open}, or the end of text that was cut short. */
	private static int closing(String text, int open) {
		int depth = 0;
		boolean quoted = false;
		for (int index = open; index < text.length(); index++) {
			char at = text.charAt(index);
			if (quoted) {
				if (at == '\\') index++;
				else if (at == '"') quoted = false;
			} else if (at == '"') quoted = true;
			else if (at == '{' || at == '[') depth++;
			else if ((at == '}' || at == ']') && --depth == 0) return index + 1;
		}
		return text.length();
	}

	private static String wrapped(String type, String args, String fallback) {
		return type.isEmpty() ? fallback : key(type).equals("chat") ? null : job(type, args);
	}

	private static String job(String type, String args) {
		if (walks(type)) {
			String sight = firstOf(args, "stopWhenSeen");
			return sight.isEmpty() ? "Walking" + place(args) : "Walking until it sees " + name(sight);
		}
		String block = blockOf(args);
		String item = firstOf(args, "itemId", "item", "output", "recipe", "recipeId");
		String entity = firstOf(args, "mob", "entity", "target", "entityId");
		long count = number(args, "count", "quantity", "amount");
		return switch (key(type)) {
			case "mine", "minevein", "collect", "harvest", "dig", "break", "breakblock", "mineblock" ->
					"Mining " + amount(count, block.isEmpty() ? item : block, "blocks");
			case "gather" -> "Gathering " + amount(count, item.isEmpty() ? block : item, "blocks");
			case "obtain" -> "Getting " + amount(count, item, "an item");
			case "find" -> "Looking for " + named(firstOf(args, "block", "blockId", "biome", "mob", "structure", "item"), "something");
			case "digdown" -> "Digging down";
			case "digto" -> firstOf(args, "pattern").equals("tunnel") ? "Digging a tunnel"
					: hasSpot(args) ? "Digging" + place(args)
					: number(args, "y") != Long.MIN_VALUE ? "Digging to height " + number(args, "y") : "Digging";
			case "explorefrontier", "explore", "wander" -> "Exploring";
			case "craft", "craftitem", "crafttable", "craftinventory" -> "Crafting " + amount(count, item, "an item");
			case "smelt", "smeltitem" -> "Smelting " + amount(count, item, "an item");
			case "place", "placeblock" -> "Placing " + amount(count, block.isEmpty() ? item : block, "a block");
			case "build" -> "Building " + withArticle(firstOf(args, "structure"), "something");
			case "equip", "equipitem" -> "Equipping " + named(item, "gear");
			case "eat", "consume" -> ("Eating " + named(item, "")).trim();
			case "attack", "fight", "fighttarget", "fightuntil", "kill", "hunt" -> "Fighting " + named(entity, "a mob");
			case "use", "useitem" -> "Using " + named(item, "an item");
			case "repairinventory" -> "Repairing gear";
			default -> ActionType.fromWireName(type).map(AgentActivityPresentation::action).orElseGet(() -> {
				String verb = words(type);
				String object = !item.isEmpty() ? item : !block.isEmpty() ? block : entity;
				return verb == null || object.isEmpty() ? verb : verb + " " + name(object);
			});
		};
	}

	private static String blockOf(String args) {
		String block = firstOf(args, "expectedBlockId", "blockId", "block", "targetBlock");
		return block.isEmpty() ? firstInArray(args) : block;
	}

	private static String key(String name) {
		return name.replaceAll("[_\\-\\s]", "").toLowerCase(Locale.ROOT);
	}

	private static String withArticle(String id, String fallback) {
		return id.isEmpty() ? fallback : "a " + name(id);
	}

	private static String amount(long count, String id, String fallback) {
		if (id.isEmpty()) return fallback;
		String noun = name(id);
		return count > 1 ? count + " " + noun : noun;
	}

	private static String named(String id, String fallback) {
		return id.isEmpty() ? fallback : name(id);
	}

	private static boolean hasSpot(String args) {
		return number(args, "x") != Long.MIN_VALUE && number(args, "z") != Long.MIN_VALUE;
	}

	private static String spot(String args) {
		if (!hasSpot(args)) return "";
		long y = number(args, "y");
		return number(args, "x") + ", " + (y == Long.MIN_VALUE ? "" : y + ", ") + number(args, "z");
	}

	/** " to home" when the call names the place, else nothing: it may be walking back, so never "a new spot". */
	private static String place(String args) {
		String target = firstOf(args, "target", "destination", "label", "name", "blockId");
		return target.isEmpty() ? "" : " to " + name(target);
	}

	/** "minecraft:iron_ore" reads "iron ore". */
	static String name(String id) {
		String path = id.substring(id.indexOf(':') + 1).replace("#", "");
		return path.replace('_', ' ').replace('/', ' ').trim().toLowerCase(Locale.ROOT);
	}

	/** "lookAround" or "check_furnace" reads "Look around", "Check furnace". */
	static String words(String name) {
		String spaced = name.replaceAll("([a-z])([A-Z])", "$1 $2").replace('_', ' ').replace('-', ' ').trim().toLowerCase(Locale.ROOT);
		if (spaced.isEmpty() || !spaced.matches("[a-z0-9 ]+")) return null;
		return Character.toUpperCase(spaced.charAt(0)) + spaced.substring(1);
	}

	private static String firstOf(String args, String... keys) {
		Matcher matcher = STRING_FIELD.matcher(args);
		String[] found = new String[keys.length];
		while (matcher.find()) {
			for (int index = 0; index < keys.length; index++) {
				if (found[index] == null && matcher.group(1).equals(keys[index]) && !matcher.group(2).isBlank()) found[index] = matcher.group(2).trim();
			}
		}
		for (String value : found) if (value != null) return value;
		return "";
	}

	private static String firstInArray(String args) {
		Matcher matcher = FIRST_IN_ARRAY.matcher(args);
		return matcher.find() ? matcher.group(2).trim() : "";
	}

	private static long number(String args, String... keys) {
		Matcher matcher = NUMBER_FIELD.matcher(args);
		while (matcher.find()) {
			for (String key : keys) {
				if (matcher.group(1).equals(key)) return Math.round(Double.parseDouble(matcher.group(2)));
			}
		}
		return Long.MIN_VALUE;
	}

	private static String unquote(String text) {
		if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")) return text.substring(1, text.length() - 1);
		return text;
	}

	private static String sentence(String text) {
		return Character.toUpperCase(text.charAt(0)) + text.substring(1);
	}

	private static String cap(String text) {
		return text.length() <= MAX ? text : text.substring(0, MAX).stripTrailing() + "...";
	}
}
