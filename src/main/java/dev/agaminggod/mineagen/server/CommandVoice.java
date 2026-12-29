package dev.agaminggod.mineagen.server;

import dev.agaminggod.mineagen.agent.AgentLifecycleState;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.control.AgentControlSnapshot;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a command answers when a person typed it. The console keeps the coded answers in {@link AgentCommands}: the test
 * tools read those.
 */
public final class CommandVoice {
	public static final String WENT_WRONG = "Something went wrong on the server, so that didn't happen. The server log has the details.";
	private static final Pattern NAMED = Pattern.compile("^(?:Unknown agent|Agent selector is ambiguous): (.+)$", Pattern.DOTALL);
	private static final Pattern LIMIT = Pattern.compile("(\\d+)(?: characters)?$");

	/** The agent a command was about: the name above its head, the one /mineagen accepts, and what it is doing. */
	public record Who(String name, String typed, AgentLifecycleState state) {
		public static Who of(String displayName, AgentRecord record) {
			return new Who(displayName, record.profile().userName().orElse(record.agentId().shortValue()), record.state());
		}
	}

	private CommandVoice() { }

	/** {@code who} is null when the command names no agent, or one that isn't there. */
	public static String refusal(String code, String message, Who who) {
		String name = who == null ? "That agent" : who.name();
		String typed = who == null ? "<agent>" : who.typed();
		boolean dead = who != null && who.state() == AgentLifecycleState.DEAD;
		return switch (code) {
			case "AGENT_NOT_FOUND" -> "There's no agent called " + named(message) + ". Press Tab to see who's here.";
			case "AMBIGUOUS_AGENT" -> "More than one agent matches " + named(message) + ". Press Tab to pick the one you mean.";
			case "AUTOMATION_UNAVAILABLE", "COORDINATOR_DISCONNECTED" -> asleep(message);
			case "MODEL_CATALOG_UNAVAILABLE" -> "Mineagen is still checking which AIs you can use. Try again in a few seconds.";
			case "UNSUPPORTED_MODEL_PROFILE" -> message.contains("(provider profiles: 0)")
					? "That AI isn't ready on the computer running this world. Press G to open the control center and sign in."
					: "You can't use that AI and thinking level here. Press Tab to see the AIs, or pick one in the control center.";
			case "AGENT_LIMIT_REACHED" -> "Your world is full of agents already" + limit(message, " (%s is the most)") + ". Type /mineagen remove and a name to make room.";
			case "AGENT_NAME_ALLOCATION_EXHAUSTED" -> "Mineagen couldn't find a free name for that agent. Give it a name of your own.";
			case "INVALID_TRANSITION" -> cannotNow(message, who, name, typed);
			case "NO_CURRENT_GOAL", "TERMINAL_GOAL" -> name + " doesn't have a task right now.";
			case "QUEUE_FULL" -> name + "'s list is full" + limit(message, ", with %s tasks waiting") + ". Let it finish one first.";
			case "STEERING_LIMIT_REACHED" -> name + " can't take any more changes to this task. Pause it and start a new one.";
			case "AGENT_NOT_DEAD" -> name + " isn't dead, so there's nothing to bring back.";
			case "RESPAWN_ALREADY_PENDING" -> name + " is already on its way back.";
			case "AGENT_NOT_PRESENT", "AGENT_PLAYER_MISSING" -> dead ? name + " is dead. Type /mineagen respawn " + typed + " to bring it back first."
					: name + " isn't in your world right now.";
			case "PLAYER_SPAWN_FAILED", "PLAYER_SPAWN_VERIFY_FAILED", "RESPAWN_TARGET_CHANGED", "STALE_RESPAWN_ATTEMPT" ->
					name + " couldn't join your world. Try again in a moment.";
			case "REQUESTER_OFFLINE" -> "The player who asked has left.";
			case "FACTUAL_GOAL_NOT_CONFIRMABLE" -> "Minecraft checks this task by itself, so you don't have to confirm it.";
			case "GOAL_DRAFT_FORBIDDEN" -> "Only an operator can answer that.";
			case "GOAL_DRAFT_NOT_READY" -> name + " is still reading that task. Try again in a moment.";
			case "GOAL_DRAFT_CHOICE_INVALID", "GOAL_DRAFT_CHOICE_REQUIRED" -> "That answer doesn't fit here. Use one of the choices in the message.";
			case "STALE_GOAL_DRAFT", "STALE_REVISION", "STALE_GOAL_CONFIRMATION" -> name + "'s task changed in the meantime. Have a look and try again.";
			case "INVALID_GOAL_DRAFT_ID" -> "That isn't a task you can answer. Use the command from the message.";
			case "GOAL_REQUIRES_CLARIFICATION", "PROVIDER_REMOVED" -> message;
			case "GOAL_TRANSLATION_CANDIDATES_UNAVAILABLE" -> "I don't know which item or mob you mean. Use its Minecraft name.";
			case "GOAL_TRANSLATION_CATALOG_TOO_BROAD" -> "That could mean too many things. Say exactly which item or mob you want.";
			case "GOAL_VERIFIER_UNAVAILABLE" -> "Your world is still starting up. Try again in a few seconds.";
			case "EMPTY_VALUE" -> "There's nothing in there. Write a few words and try again.";
			case "VALUE_TOO_LONG" -> "That's too long" + limit(message, ". Keep it to %s characters") + ".";
			case "CONTROL_CHARACTER" -> "There's a character in there Minecraft can't use. Type it again by hand.";
			case "PLAYER_REQUIRED" -> "Only a player in the world can do that.";
			case "VOICE_PROFILE_UNKNOWN" -> "There's no voice called that. Type /mineagen voice profiles to see them all.";
			case "VOICE_TONE_INVALID" -> "There's no tone called that. Press Tab to see them all.";
			case "VOICE_UNAVAILABLE" -> "Voices need two more mods: Mineagen Voice and Simple Voice Chat. Install both, then restart Minecraft.";
			// Better a dry reason than none: the rest are rare, and the console has the code.
			default -> "That didn't work: " + lowered(message) + (message.matches("(?s).*[.!?]$") ? "" : ".");
		};
	}

	private static String cannotNow(String message, Who who, String name, String typed) {
		if (who == null) return "That agent can't do that right now.";
		if (who.state() == AgentLifecycleState.DEAD) return name + " is dead. Type /mineagen respawn " + typed + " to bring it back first.";
		if (message.startsWith("Cannot start ")) {
			return name + " is busy with a task. Type /mineagen queue " + typed + " and your task to line it up for later, or /mineagen stop "
					+ typed + " to pause it first.";
		}
		if (message.startsWith("Cannot resume ")) return name + " isn't paused.";
		return name + " can't do that right now.";
	}

	/** The coordinator is starting, or it is off and only a restart helps. */
	private static String asleep(String message) {
		if (message.equals(AgentControlSnapshot.STATUS_CONNECTING)) return "Your agents are still waking up. Try again in a few seconds.";
		if (message.contains("Node.js")) {
			return "Your agents can't think right now. " + message.replaceFirst("^Automation is offline: ", "");
		}
		if (message.contains("set not to start")) return "Your agents can't think right now, because Minecraft is set not to start their AI.";
		int mistake = message.indexOf(AgentServerRuntime.SETTINGS_MISTAKE);
		if (mistake >= 0) {
			return "Your agents can't think, because Mineagen's settings file has a mistake: "
					+ message.substring(mistake + AgentServerRuntime.SETTINGS_MISTAKE.length()).replace(". File: ", ". Correct it in ")
					+ ". They wake up by themselves once it's saved.";
		}
		int port = message.indexOf(AgentServerRuntime.PORT_TAKEN);
		if (port >= 0) return "Your agents can't think right now. " + message.substring(port);
		return "Your agents can't think right now. Restart Minecraft to wake them up; if that doesn't help, the reason is in"
				+ " logs/mineagen-coordinator-error.log or logs/latest.log.";
	}

	static String spawnProtected(String name) {
		return name + " is inside this server's spawn protection, so it can't dig or build here. Send it further out, or set spawn-protection=0"
				+ " in server.properties and restart the server.";
	}

	static String creating(Who who) { return who.name() + " is on the way. You can give it a task as soon as it joins."; }

	/** Chat only: the control center has its own box and buttons for this. {@code offline} is why no agent can think, or empty. */
	static String createdInChat(Who who, String offline) {
		if (!offline.isEmpty() && !offline.equals(AgentControlSnapshot.STATUS_CONNECTING)) {
			return who.name() + " is on the way, but it will only stand there. " + asleep(offline);
		}
		return who.name() + " is on the way. When it joins, type /mineagen start " + who.typed() + " and a task, or talk to it with /msg "
				+ who.typed() + ".";
	}

	/** Nobody chose the AI, so they hear which one it is when it isn't the usual one. */
	static String otherBrain(String provider) {
		return "Codex isn't ready here, so this agent uses " + (provider.equals("claude") ? "Claude" : provider) + ".";
	}

	/** Typed alone, /mineagen says how to begin. Without cheats the other commands don't even exist for that player. */
	static String howToBegin(boolean mayControl, boolean dedicated, boolean anyAgents) {
		if (!mayControl) {
			return dedicated ? "Only this server's operators can create agents and give them tasks. You can talk to an agent with /msg and its name."
					: "Cheats are off for you in this world, so you can't create agents or give them tasks. Press G to see what to do.";
		}
		return anyAgents ? "Type /mineagen start, an agent's name and a task. /mineagen list shows who's here. G opens the control center."
				: "Type /mineagen summon to bring an agent into your world, then /mineagen start, its name and a task. G opens the control center.";
	}

	/** The AI has read the task and Minecraft can check it. */
	public static String taken(String name, boolean queued, String task) {
		return name + (queued ? " will do this next: " : " has started: ") + task;
	}

	/** Minecraft announces the death, but nobody says that an agent without a task stays dead. */
	static String waitsDead(Who who) { return who.name() + " stays dead until you bring it back. Type /mineagen respawn " + who.typed() + "."; }

	/** Chat only: the control center has a button for this. */
	static String howToGoOn(Who who) {
		return who.state() == AgentLifecycleState.PAUSED ? " Type /mineagen resume " + who.typed() + " to let it go on." : "";
	}

	static String transition(String operation, Who who, boolean changed, int waiting) {
		String name = who.name();
		if (who.state() == AgentLifecycleState.DEAD && (operation.equals("stop") || operation.equals("steer"))) {
			return name + " is dead. Type /mineagen respawn " + who.typed() + " to bring it back.";
		}
		return switch (operation) {
			case "start" -> name + " has your task and is working out where to start.";
			case "queue" -> "That's on " + name + "'s list now, with " + tasks(waiting) + " waiting.";
			case "replace" -> name + " is dropping its old task for this one.";
			case "steer" -> name + " got that and is changing its plan.";
			case "stop" -> changed ? name + " is paused." : who.state() == AgentLifecycleState.PAUSED ? name + " is already paused." : name + " has stopped. There was nothing to pause.";
			case "resume" -> name + " is picking its task back up.";
			default -> name + "'s task has changed.";
		};
	}

	/** The coordinator still has to read the task, so this promises a try and not a start. */
	public static String reading(String operation, Who who) {
		return who.name() + " is reading your task first, then it'll " + (operation.equals("queue") ? "go on its list." : "get going.");
	}

	/** The player's OK is only part of some tasks, and the server still checks the rest. */
	public static String confirmed(Who who) { return "You've agreed that " + who.name() + " is done. Its task only ends if nothing else is missing."; }

	static String removed(Who who) { return who.name() + " has left your world."; }

	static String respawning(Who who) { return who.name() + " is on its way back."; }

	static String talkative(boolean enabled, Who who) {
		return enabled ? who.name() + " will tell you what it's doing again." : who.name() + " will keep quiet in chat now.";
	}

	static String status(Who who, String task, int waiting, boolean askingYou) {
		// Between two jobs a bot goes back to STARTING, and with a task in hand that is thinking and not waking up.
		String doing = askingYou && who.state().isActive() ? " thinks it's done. Type /mineagen goal complete " + who.typed() + " if you agree." : switch (who.state()) {
			case IDLE -> " has nothing to do yet.";
			case STARTING -> task.isEmpty() ? " is waking up." : " is thinking.";
			case PLANNING -> " is thinking.";
			case ACTING -> " is working.";
			case PAUSED -> " is paused.";
			case COMPLETED -> " is done.";
			case ERROR -> " couldn't go on. Type /mineagen start " + who.typed() + " and a task to get it going again.";
			case DEAD -> " is dead.";
			case DISCONNECTED -> " is away: its AI can't be reached.";
		};
		return who.name() + doing + (task.isEmpty() ? "" : " Its task: " + task + (task.matches("(?s).*[.!?]$") ? "" : "."))
				+ (waiting == 0 ? "" : " After that, " + tasks(waiting) + (waiting == 1 ? " is" : " are") + " waiting.");
	}

	private static String tasks(int count) { return count == 1 ? "1 task" : count + " tasks"; }

	private static String named(String message) {
		Matcher named = NAMED.matcher(message);
		return named.matches() ? named.group(1) : "that";
	}

	private static String limit(String message, String words) {
		Matcher limit = LIMIT.matcher(message);
		return limit.find() ? words.formatted(limit.group(1)) : "";
	}

	/** Only an ordinary first word: "AI" and "Rook" keep their capitals. */
	private static String lowered(String message) {
		return message.matches("(?s)^(?:The|This|That|Only|Unknown|Agent|Invalid|Unsupported|Requested|Could|Cannot|You|Your|Goal|No|A|An)\\b.*")
				? Character.toLowerCase(message.charAt(0)) + message.substring(1) : message;
	}
}
