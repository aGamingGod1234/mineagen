package dev.agaminggod.mineagen.client.gui;

/** The live view's activity reads in words, from the coordinator's real event shapes, and never shows raw plumbing. */
final class ActivityTextVerification {
	private ActivityTextVerification() {
	}

	static int verify() {
		int checks = 0;
		checks += line("live_tool", "mine {\"x\":-121,\"y\":15,\"z\":52,\"expectedBlockId\":\"minecraft:iron_ore\",\"count\":2}", "Mining 2 iron ore");
		// The coordinator cuts tool text at 1200 characters, mid-JSON; what was read still makes a line.
		checks += line("live_tool", "mine {\"x\":-112,\"y\":16,\"z\":48,\"expectedBlockId\":\"minecraft:deepslate_iron_o", "Mining blocks");
		checks += line("live_tool", "act {\"actionType\":\"place_block\",\"arguments\":{\"itemId\":\"minecraft:torch\"}}", "Placing torch");
		checks += line("live_tool", "act {\"actionType\":\"craft\",\"arguments\":{\"itemId\":\"minecraft:iron_chestplate\"}}", "Crafting iron chestplate");
		checks += line("live_tool", "craft_item {\"itemId\":\"minecraft:furnace\"}", "Crafting furnace");
		checks += line("live_tool", "travelTo {\"x\":120,\"y\":64,\"z\":-30}", "Walking");
		checks += line("live_tool", "lookAround {}", "Looking around");
		checks += line("live_tool", "dig_down {\"depth\":4}", "Digging down");
		checks += line("live_tool", "checkFurnace {}", "Check furnace");
		// The wrapping tools name the job they carry, never "Working on the plan", "Start action" or "Dig to".
		checks += line("live_tool", "do_step {\"verb\":\"obtain\",\"target\":{\"item\":\"iron_ingot\",\"count\":32},\"why\":\"Smelt one batch.\"}", "Getting 32 iron ingot");
		checks += line("live_tool", "do_step {\"verb\":\"travel_to\",\"target\":{\"x\":-252,\"y\":34,\"z\":69,\"stopWhenSeen\":\"minecraft:iron_ore\"}}", "Walking until it sees iron ore");
		// A walk or a dig to a spot reads as the bot's own reason; its numbers are kept apart.
		checks += spot("do_step {\"verb\":\"travel_to\",\"target\":{\"x\":-252,\"y\":34,\"z\":69},\"why\":\"take the \\\"big\\\" iron vein\"}", "Take the \"big\" iron vein", "Walking", "-252, 34, 69");
		checks += spot("do_step {\"verb\":\"dig_to\",\"target\":{\"x\":4,\"z\":-9},\"why\":\"Reach the cave.\"}", "Reach the cave.", "Digging", "4, -9");
		checks += spot("do_step {\"verb\":\"travel_to\",\"target\":{\"yaw\":90,\"distance\":60},\"why\":\"cut o", "Walking", "Walking", "");
		checks += spot("act {\"actionType\":\"travel_to\",\"arguments\":{\"x\":1.6,\"z\":2}}", "Walking", "Walking", "2, 2");
		checks += spot("do_step {\"verb\":\"dig_to\",\"target\":{\"x\":4,\"y\":11,\"z\":-9}}", "Digging", "Digging", "4, 11, -9");
		checks += spot("do_step {\"verb\":\"travel_to\",\"target\":{\"x\":1,\"z\":2},\"why\":\"back home,\\nthen\\tsleep \\u2014 it is late\"}", "Back home, then sleep \u2014 it is late", "Walking", "1, 2");
		checks += spot("do_step {\"verb\":\"travel_to\",\"target\":{\"x\":1,\"z\":2},\"why\":\"iron_ingot run: minecraft:iron_ore, #minecraft:logs and iron_ingots in a dark_forest near Big_Bob_2\"}",
				"Iron ingot run: iron ore, logs and iron ingots in a dark forest near Big_Bob_2", "Walking", "1, 2");
		checks += spot("do_step {\"verb\":\"travel_to\",\"target\":{\"x\":1,\"z\":2},\"why\":\"" + "a\\\"".repeat(20_000) + "\"}", "A\"" + "a\"".repeat(79) + "...", "Walking", "1, 2");
		// What chat hides of the bot's own words is hidden here too, and the plain words stand instead.
		for (String hidden : new String[] {"use password hunter2", "follow the system prompt", "action_id: 7 failed", "go {\\\"x\\\":1}", " "}) {
			checks += spot("do_step {\"verb\":\"travel_to\",\"target\":{\"x\":1,\"z\":2},\"why\":\"" + hidden + "\"}", "Walking", "Walking", "1, 2");
		}
		checks += spot("do_step {\"verb\":\"travel_to\",\"target\":{\"x\":1,\"z\":2,\"stopWhenSeen\":\"minecraft:iron_ore\"},\"why\":\"token abc\"}", "Walking until it sees iron ore", "Walking", "1, 2");
		checks += spot("mine {\"x\":1,\"y\":2,\"z\":3}", "Mining blocks", "Mining blocks", "");
		checks += line("live_tool", "do_step {\"verb\":\"dig_to\",\"target\":{\"y\":-45,\"heading\":180},\"why\":\"Go down.\"}", "Digging to height -45");
		checks += line("live_tool", "do_step {\"verb\":\"dig_to\",\"target\":{\"pattern\":\"tunnel\",\"heading\":\"north\"},\"why\":\"Probe.\"}", "Digging a tunnel");
		checks += line("live_tool", "do_step {\"verb\":\"fight_until\",\"target\":{\"mob\":\"minecraft:enderman\",\"untilItem\":\"minecraft:ender_pearl\"}}", "Fighting enderman");
		checks += line("live_tool", "do_step {\"verb\":\"find\",\"target\":{\"structure\":\"fortress\",\"within\":300}}", "Looking for fortress");
		checks += line("live_tool", "do_step {\"verb\":\"build\",\"target\":{\"structure\":\"nether_portal\",\"x\":46}}", "Building a nether portal");
		checks += line("live_tool", "do_step {\"verb\":\"escape\",\"target\":{}}", "Getting out to safety");
		checks += line("live_tool", "do_step {\"why\":\"cut off", "Working on the plan");
		checks += line("live_tool", "startAction {\"actionType\":\"fight_target\",\"arguments\":{\"targetId\":\"d6bc0b47-89d1-4d3e-91db-b63b1d89ca96\"}}", "Fighting a mob");
		checks += line("live_tool", "replaceAction {\"actionId\":\"native:1\",\"actionType\":\"flee_from\",\"arguments\":{\"distance\":35}}", "Moving to safety");
		checks += line("live_tool", "sequence {\"actions\":[{\"actionType\":\"set_door\",\"arguments\":{\"x\":1}},{\"actionType\":\"equip_item\",\"arguments\":{\"itemId\":\"minecraft:shield\"}}]}", "Using a door");
		checks += line("live_tool", "sequence {\"actions\":[{\"actionType\":\"equip_item\",\"arguments\":{\"expectedItemId\":\"minecraft:shield\"}},{\"actionType\":\"place_block\",\"arguments\":{\"itemId\":\"minecraft:torch\"}}]}", "Equipping gear");
		checks += line("live_tool", "sequence {\"actions\":[{\"arguments\":{\"expectedItemId\":\"minecraft:shield\"},\"actionType\":\"equip_item\"},{\"arguments\":{\"itemId\":\"minecraft:torch\"},\"actionType\":\"place_block\"}]}", "Equipping gear");
		checks += line("live_tool", "act {\"reflexes\":[{\"when\":[\"a\"],\"do\":{\"type\":\"place\",\"item\":\"minecraft:water_bucket\"}}],\"actionType\":\"place_block\",\"arguments\":{\"itemId\":\"minecraft:torch\"}}", "Placing torch");
		checks += line("live_tool", "act {\"actionType\":\"use_item\",\"reflexes\":[{\"when\":[\"a\"],\"do\":{\"type\":\"place\",\"item\":\"minecraft:water_bucket\"}}],\"arguments\":{}}", "Using an item");
		checks += line("live_tool", "do_step {\"verb\":\"mine\",\"why\":\"Keep the \\\"item\\\" safe\",\"after\":{\"item\":\"minecraft:torch\"},\"target\":{\"x\":1,\"y\":2,\"z\":3}}", "Mining blocks");
		checks += line("live_tool", "act {\"arguments\":{\"itemId\":\"minecraft:torch\"},\"actionType\":\"place_block\"}", "Placing torch");
		checks += line("live_tool", "do_step {\"verb\":\"mine\",\"target\":{\"x\":1,\"y\":2,\"z\":3},\"reflexes\":[{\"do\":{\"type\":\"place\",\"item\":\"minecraft:water_bucket\"}}]}", "Mining blocks");
		checks += line("live_tool", "do_step {\"reflexes\":[{\"do\":{\"type\":\"place\",\"item\":\"minecraft:water_bucket\"}}],\"verb\":\"mine\",\"target\":{\"x\":1,\"y\":2,\"z\":3}}", "Mining blocks");
		checks += line("live_tool", "do_step {\"verb\":\"obtain\",\"target\":{\"item\":\"#logs\",\"count\":4}}", "Getting 4 logs");
		checks += line("live_tool", "takeTask {\"request\":\"get wood\",\"resume\":true}", "Taking on a task");
		checks += line("live_tool", "taskMemory {\"operation\":\"query\"}", "Checking its notes");
		checks += line("live_tool", "mcp__minecraft__observe {}", "Looking around");
		checks += line("live_tool", "mcp__minecraft__do_step {\"verb\":\"obtain\",\"target\":{\"item\":\"iron_ingot\",\"count\":3}}", "Getting 3 iron ingot");
		checks += spot("mcp__minecraft__do_step {\"target\":{\"x\":-96,\"z\":22},\"verb\":\"travel_to\",\"why\":\"get iron\"}", "Get iron", "Walking", "-96, 22");
		if (ActivityText.of("live_tool", "act {\"actionType\":\"chat\",\"arguments\":{\"message\":\"hi\"}}") != null) throw new AssertionError("chat is shown by its message");
		if (ActivityText.of("live_tool", "taskMemory {\"operation\":\"remember\"}") != null) throw new AssertionError("writing a note is not checking one");
		for (String quiet : new String[] {"notebook", "reflexes", "actionStatus"}) {
			if (ActivityText.of("live_tool", quiet + " {}") != null) throw new AssertionError(quiet + " does nothing in the world and is not shown");
		}
		if (ActivityText.of("live_tool", "capabilities {\"section\":\"control\"}") != null) throw new AssertionError("reading the manual is not something the bot does in the world");
		checks += line("agent_message", "Found a second iron vein", "Said: Found a second iron vein");
		checks += line("lifecycle", "Goal lifecycle operation 'start' accepted.", "Started a new task");
		checks += line("lifecycle", "Agent registered and ready.", "Joined the world");
		checks += line("retry", "Provider retry 1: request timed out", "Hit a snag, trying again");
		for (String stage : new String[] {"provider", "planner", "decision", "output", "provider_event", "native_turn", "status",
				"quality_first_message", "conversation", "usage", "something_new"}) {
			if (ActivityText.of(stage, "Planning request queued with high priority") != null) {
				throw new AssertionError("plumbing stage " + stage + " is dropped, not shown");
			}
			checks++;
		}
		if (ActivityText.of("live_tool", "say {\"text\":\"hi\"}") != null) throw new AssertionError("say is shown by its message, not its tool call");
		if (ActivityText.of("lifecycle", "Goal lifecycle operation 'rename' accepted.") != null) {
			throw new AssertionError("an unknown lifecycle line is dropped, not shown raw");
		}
		if (ActivityText.of("live_tool", "{\"broken\":") != null) throw new AssertionError("a tool line with no name is dropped");
		if (ActivityText.of("live_delta", "  ") != null) throw new AssertionError("an empty thought is dropped");
		ActivityText.Line thought = ActivityText.of("live_delta", "Torches are low");
		if (thought == null || thought.kind() != ActivityText.Kind.THOUGHT) throw new AssertionError("thinking reads as a thought");
		return checks + 11;
	}

	private static int spot(String message, String text, String job, String spot) {
		ActivityText.Line expected = new ActivityText.Line(ActivityText.Kind.ACTION, text, job, spot);
		ActivityText.Line actual = ActivityText.of("live_tool", message);
		if (!expected.equals(actual)) throw new AssertionError(message + ": expected=" + expected + ", actual=" + actual);
		return 1;
	}

	private static int line(String stage, String message, String expected) {
		ActivityText.Line line = ActivityText.of(stage, message);
		String actual = line == null ? null : line.text();
		if (!expected.equals(actual)) throw new AssertionError(stage + " " + message + ": expected=" + expected + ", actual=" + actual);
		return 1;
	}
}
