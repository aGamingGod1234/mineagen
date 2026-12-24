package dev.agaminggod.mineagen.server;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;
import static dev.agaminggod.mineagen.verification.Verify.check;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.goal.GoalEvidence.Fact;
import dev.agaminggod.mineagen.protocol.ActionType;
import dev.agaminggod.mineagen.server.runtime.ServerActionResult;
import dev.agaminggod.mineagen.server.runtime.ServerActionState;
import java.util.List;

/** What people read in chat: "I", no tool name and no code, and nothing the bot doesn't know. */
public final class AgentVoiceVerification {
	private static int assertions;

	private AgentVoiceVerification() { }

	public static int verify() {
		assertions = 0;
		says("I'll get a starter pickaxe from the nearby dark oak.", AgentVoice.step("obtain: Get a starter pickaxe from the nearby dark oak."));
		says("I'll start a sheltered staircase down to iron level.", AgentVoice.step("dig to: Start a sheltered staircase down to iron level."));
		says("I'll get out safely", AgentVoice.step("escape: get out safely"));
		says("The visible seam holds enough iron for a bucket.", AgentVoice.step("mine: The visible seam holds enough iron for a bucket."));
		says("Light is fading, so take cover.", AgentVoice.step("build shelter: Light is fading, so take cover."));
		says("Heading south for exposed iron.", AgentVoice.step("Heading south for exposed iron."));
		says("heads up: a creeper is behind you", AgentVoice.step("heads up: a creeper is behind you"));

		says("I can't get there from here.", failed(ActionType.TRAVEL_TO, "NO_ROUTE", ""));
		says("There's a mob close by, so I've stopped walking.", failed(ActionType.TRAVEL_TO, "HOSTILE_NEAR", ""));
		says("There's water ahead, so I've stopped digging this way.", failed(ActionType.DIG_TO, "WATER_AHEAD", ""));
		says("I'm under water, so I've stopped making obsidian.", failed(ActionType.CAST_OBSIDIAN, "WATER_AHEAD", "The body's eyes are under water (air 100/300)"));
		says("I can't see that ore or tree from here.", failed(ActionType.MINE_VEIN, "INVALID_VEIN_TARGET", "The block at 1,2,3 is not in view from here"));
		says("That isn't a tree or an ore.", failed(ActionType.MINE_VEIN, "INVALID_VEIN_TARGET", "minecraft:dirt at 1,2,3 is not a log, stem or ore"));
		says("I can't get to that because of the oak leaves.", failed(ActionType.TRAVEL_TO, "PATH_BLOCKED", "Seen obstruction: minecraft:oak_leaves"));
		says("That didn't work, so I've stopped mining.", failed(ActionType.BREAK_BLOCK, "SOME_NEW_CODE", "raw evidence"));
		says("That didn't work.", failed(ActionType.EQUIP_ITEM, "SOME_NEW_CODE", ""));
		says("That was taking too long, so I've stopped walking.", AgentVoice.problem(result(ServerActionState.TIMED_OUT, ActionType.TRAVEL_TO, "", "")));
		// One code, more than one situation: the message decides.
		says("I don't have that item.", failed(ActionType.PLACE_BLOCK, "ITEM_NOT_FOUND", "Agent does not have minecraft:dirt"));
		says("I can't see that item on the ground.", failed(ActionType.PICK_UP_ITEM, "ITEM_NOT_FOUND", "No dropped item is currently visible"));
		says("I don't have everything I need to build that.", failed(ActionType.BUILD, "BUILD_SHORT", "Short of material: no flint and steel"));
		says("I can't reach enough lava from here to finish that.", failed(ActionType.BUILD, "BUILD_SHORT", "Short of material: no lava source in reach after 4 of 10 cells"));
		says("My tunnel is flooding, so I'm staying out of it.", failed(ActionType.TRAVEL_TO, "TUNNEL_FLOODED", "Fluid flowed into the opened tunnel at 1,2,3; not entered"));
		says("My tunnel is flooding, so I've stopped walking.", failed(ActionType.TRAVEL_TO, "TUNNEL_FLOODED", "Fluid flowed in above the head at 1,2,3"));
		says("There's lava above my tunnel, so I'm not going on.", failed(ActionType.TRAVEL_TO, "TUNNEL_FLOODED", "Lava above the mined headroom at 1,2,3; backed out from under it"));
		says("There's a cave or a big drop in my way, so I've stopped digging this way.", failed(ActionType.DIG_TO, "CAVE_OPENING", "Cannot cross the cave at 1,2,3: no block to place"));
		says("I don't think my air will last, so I've stopped walking.", failed(ActionType.TRAVEL_TO, "BREATH_NOT_COVERED", ""));
		says("I'm under water, so I've stopped digging this way.", failed(ActionType.DIG_TO, "WATER_AHEAD", "Stopped: The body is under water at 1,2,3 (air 100/300)"));
		says("There's water ahead, so I've stopped digging this way.", failed(ActionType.DIG_TO, "WATER_AHEAD", "Water seen at 1,2,3 under the floor at 1,3,3; not breaking it"));
		// Every job with every kind of reason: a plain sentence, never a code or a tool name.
		for (ActionType type : ActionType.values()) {
			for (String code : List.of("NO_ROUTE", "HOSTILE_NEAR", "TRAVEL_TIMEOUT", "NO_TOOL", "SOME_NEW_CODE", "")) {
				String line = failed(type, code, "raw evidence");
				check(line.matches("[A-Z][^_:]*[.!]") && !line.contains("evidence"), "plain sentence for " + type + " " + code + ": " + line);
				assertions++;
			}
		}

		says("I'm down to 3 hearts.", AgentVoice.health(6));
		says("I'm down to 2 and a half hearts.", AgentVoice.health(4.2F));
		says("I'm down to 1 heart.", AgentVoice.health(2));
		says("I'm down to half a heart.", AgentVoice.health(0.3F));
		says("I've got some raw iron.", AgentVoice.got("minecraft:raw_iron", 1));
		says("I've got an iron ingot.", AgentVoice.got("minecraft:iron_ingot", 1));
		says("I've got 3 diamonds.", AgentVoice.got("minecraft:diamond", 3));
		says("I've got 2 eyes of ender.", AgentVoice.got("minecraft:ender_eye", 2));
		says("I'm in the Nether now.", AgentVoice.entered("minecraft:the_nether"));
		says("I'm in the sky lands now.", AgentVoice.entered("other:sky_lands"));

		var operator = new Fact("operator_confirmed", false, "operator confirmation", "not confirmed");
		says("I think I'm done. Have a look, and type /mineagen goal complete GPT_6_2_Sol if you agree.", AgentVoice.notDone(List.of(operator), "GPT_6_2_Sol"));
		var iron = new Fact("inventory_contains", false, "minecraft:iron_ingot x3", "minecraft:iron_ingot x1");
		says("I'm not done yet. I still need this: iron ingot x3. I'll keep going.", AgentVoice.notDone(List.of(iron, operator), "Rook"));
		says("I'm done. I've got what you asked for: iron ingot x3.", AgentVoice.done(List.of(iron)));
		says("I'm done with your task.", AgentVoice.done(List.of(operator)));

		says("I need you: Codex isn't signed in on the computer running this world. Run codex login there, then restart Minecraft there too.",
				AgentVoice.programTrouble("PROVIDER_CLI_UNAUTHENTICATED", "codex"));
		says("I need you: Claude Code isn't signed in on the computer running this world. Run claude auth login there, then restart Minecraft there too.",
				AgentVoice.programTrouble("PROVIDER_CLI_UNAUTHENTICATED", "claude"));
		says("I need you: Codex isn't working on the computer running this world. The reason is in logs/latest.log there.",
				AgentVoice.programTrouble("PROVIDER_CLI_BROKEN", "codex"));
		says("My AI can't answer right now. It says: Credit balance is too low.", AgentVoice.accountTrouble("Credit balance is too low"));
		says("My AI can't answer right now. It says: You've hit your limit · resets 3pm (America/New_York). I'll carry on by myself when it's back.",
				AgentVoice.accountTrouble("You've hit your limit · resets 3pm (America/New_York)"));
		String signIn = " You may have to sign it in again on the computer running this world.", log = " There's more in logs/latest.log on the computer running this world.";
		// The coordinator blanks out "/login" and "/model", which look like folders to it, so those sentences go.
		says("My AI can't answer right now. It says: Invalid API key." + signIn, AgentVoice.accountTrouble("Invalid API key · Please run [location redacted]"));
		says("My AI can't answer right now. It says: Login expired." + signIn, AgentVoice.accountTrouble("Login expired. Please run [location redacted]"));
		says("My AI can't answer right now. It says: That model isn't available.",
				AgentVoice.accountTrouble("That model isn't available. Run [location redacted] to pick a different model."));
		says("My AI can't answer right now. It says: API Error: 401." + signIn + log,
				AgentVoice.accountTrouble("Please run [location redacted] · API Error: 401 {\"message\":\"No. Not you.\"}"));
		says("My AI can't answer right now. It says: API Error: 529 Overloaded.", AgentVoice.accountTrouble("API Error: 529 Overloaded."));
		says("My AI can't answer right now." + log, AgentVoice.accountTrouble("You are out of usage credits, run [location redacted] to keep going"));
		says("My AI took too long to answer.", AgentVoice.trouble("REQUEST_TIMED_OUT", "Can't continue: " + AgentFeedPolicy.plainReason("REQUEST_TIMED_OUT") + "."));
		says("Something went wrong with my AI.", AgentVoice.trouble("CODEX_ROUTE_REFUSED", "Can't continue: codex route refused."));
		says("I need you: Sign in to Claude again.", AgentVoice.needsYou("PROVIDER_FAILED", "Can't continue: Sign in to Claude again."));
		says("I need you: something went wrong with my AI.", AgentVoice.needsYou("PROVIDER_FAILED", "Can't continue: provider failed."));
		says("I need you: something went wrong with my AI.", AgentVoice.needsYou("TURN_FAILED", "Can't continue: turn/start rejected: INVALID_THREAD_ID"));
		says("I need you: my AI isn't signed in.", AgentVoice.needsYou("AUTHENTICATION_REQUIRED", "Can't continue: authentication required."));

		var none = new com.google.gson.JsonObject();
		says("Mining iron ore", AgentVoice.doing(ActionType.MINE_VEIN, none, "minecraft:iron_ore"));
		says("Chopping dark oak", AgentVoice.doing(ActionType.MINE_VEIN, none, "minecraft:dark_oak_log"));
		says("Mining", AgentVoice.doing(ActionType.BREAK_BLOCK, none, ""));
		says("Mining stone", AgentVoice.doing(ActionType.BREAK_BLOCK, with("expectedBlockId", "minecraft:stone"), ""));
		says("Mining", AgentVoice.doing(ActionType.BREAK_BLOCK, with("expectedBlockId", "technical\ntext"), ""));
		says("Crafting iron pickaxe", AgentVoice.doing(ActionType.CRAFT_TABLE, with("recipeId", "minecraft:iron_pickaxe"), ""));
		says("Building a nether portal", AgentVoice.doing(ActionType.BUILD, with("structure", "nether_portal"), ""));
		says("Fighting an enderman", AgentVoice.doing(ActionType.FIGHT_UNTIL, with("mob", "minecraft:enderman"), ""));
		says("Using a crafting table", AgentVoice.doing(ActionType.INTERACT_BLOCK, none, "minecraft:crafting_table"));
		says("Using a spruce trapdoor", AgentVoice.doing(ActionType.INTERACT_BLOCK, none, "minecraft:spruce_trapdoor"));
		for (String ground : new String[] {"minecraft:stone", "minecraft:lava", "minecraft:bedrock", ""}) {
			says("Using a block", AgentVoice.doing(ActionType.INTERACT_BLOCK, none, ground)); // filling or emptying a bucket
		}
		says("Chopping crimson", AgentVoice.doing(ActionType.MINE_VEIN, none, "minecraft:crimson_stem"));
		says("Mining pumpkin stem", AgentVoice.doing(ActionType.BREAK_BLOCK, none, "minecraft:pumpkin_stem"));
		says("Placing a block", AgentVoice.doing(ActionType.PLACE_BLOCK, none, ""));
		for (ActionType type : ActionType.values()) {
			String words = AgentVoice.doing(type, none, "");
			assertTrue(words.matches("[A-Z][a-z]+(?: [a-z]+)*"), type + " reads as a few plain words: " + words);
			assertions++;
		}
		says("Thinking, 1 second so far", AgentVoice.thinking(1_900));
		says("Thinking, 1 minute so far", AgentVoice.thinking(119_000));
		says("Get a bucket before the lava pool", AgentVoice.planStep("bucket: get a bucket before the lava pool; heading @12,40,-7"));
		says("Beat the game", AgentVoice.planStep("Beat the game"));
		return assertions;
	}

	private static void says(String expected, String actual) {
		assertEquals(expected, actual, "what people read in chat");
		assertions++;
	}

	private static com.google.gson.JsonObject with(String key, String value) {
		var arguments = new com.google.gson.JsonObject();
		arguments.addProperty(key, value);
		return arguments;
	}

	private static String failed(ActionType type, String code, String message) {
		return AgentVoice.problem(result(ServerActionState.FAILED, type, code, message));
	}

	private static ServerActionResult result(ServerActionState state, ActionType type, String code, String message) {
		return new ServerActionResult(AgentId.parse("01234567-89ab-cdef-0123-456789abcdef"), 1L, "action", type, state, code, message, 1L, 1L);
	}
}
