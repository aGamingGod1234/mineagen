package dev.agaminggod.mineagen.server;

import carpet.patches.EntityPlayerMPFake;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.agaminggod.mineagen.agent.AgentLifecycleState;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.compat.TestCompat;
import dev.agaminggod.mineagen.compat.TestServerLevelBase;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;

/** Types each command from the console and as a person: the console's answer is what the test tools match, so it never changes. */
public final class CommandAnswersVerification {
	private static final Pattern CODE = Pattern.compile("[A-Z]+_[A-Z_]+");
	private static int assertions;
	private final CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
	private final sun.misc.Unsafe unsafe;
	private final MinecraftServer server;
	private final AgentManager manager;
	private final FixtureLevel level;

	private CommandAnswersVerification() throws Exception {
		Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
		field.setAccessible(true);
		unsafe = (sun.misc.Unsafe) field.get(null);
		server = (MinecraftServer) unsafe.allocateInstance(DedicatedServer.class);
		manager = (AgentManager) unsafe.allocateInstance(AgentManager.class);
		set(manager, AgentManager.class, "server", server);
		set(manager, AgentManager.class, "pendingVerifiedRespawns", new HashMap<>());
		set(manager, AgentManager.class, "pendingPlayerSpawns", new HashMap<>());
		manager.setRuntimeHooks(new AgentRuntimeHooks() { });
		set(server, MinecraftServer.class, "playerList", unsafe.allocateInstance(FixturePlayers.class));
		level = (FixtureLevel) unsafe.allocateInstance(FixtureLevel.class);
		level.server = server;
		set(level, Level.class, "dimension", Level.OVERWORLD);
		set(server, MinecraftServer.class, "levels", Map.of(Level.OVERWORLD, level));
		AgentCommands.register(dispatcher);
	}

	public static int verify() throws Exception {
		assertions = 0;
		new CommandAnswersVerification().run();
		words();
		waitingDead();
		return assertions;
	}

	public static void main(String[] args) throws Exception {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		System.out.println("PASS: " + verify() + " command answer assertions");
	}

	@SuppressWarnings("unchecked")
	private void run() throws Exception {
		Field instances = AgentManager.class.getDeclaredField("INSTANCES");
		instances.setAccessible(true);
		var managers = (Map<MinecraftServer, AgentManager>) instances.get(null);
		managers.put(server, manager);
		try {
			Setup empty = () -> { };
			Setup ready = () -> add("Rook");
			Setup busy = () -> {
				AgentRecord rook = add("Rook");
				manager.registry().start(rook.agentId(), "Beat the game", 2_000L);
				manager.registry().queue(rook.agentId(), "Dig a hole.", 3_000L);
			};
			Setup paused = () -> { busy.run(); manager.registry().stop(manager.resolve("Rook").agentId(), 4_000L); };
			Setup quiet = () -> manager.registry().setAutomaticProgress(add("Rook").agentId(), false, 2_000L);

			answers(empty, "status", "You have not created any agents yet.", "Nobody's here yet. Type /mineagen summon to bring a player into your world.");
			answers(empty, "", "Type /mineagen summon to bring an agent into your world, then /mineagen start, its name and a task. G opens the control center.",
					"Type /mineagen summon to bring an agent into your world, then /mineagen start, its name and a task. G opens the control center.");
			answers(ready, "", "Type /mineagen start, an agent's name and a task. /mineagen list shows who's here. G opens the control center.",
					"Type /mineagen start, an agent's name and a task. /mineagen list shows who's here. G opens the control center.");
			answers(empty, "stop rok", "AGENT_NOT_FOUND: Unknown agent: rok", "There's no agent called rok. Press Tab to see who's here.");
			answers(empty, "goal cancel nonsense", "INVALID_GOAL_DRAFT_ID: Draft ID must be a UUID", "That isn't a task you can answer. Use the command from the message.");
			answers(ready, "status Rook", "Rook | Ready. Current task: none. Queued tasks: 0.", "Rook has nothing to do yet.");
			answers(ready, "list", "Rook | Ready. Current task: none. Queued tasks: 0.", "Rook has nothing to do yet.");
			answers(ready, "stop Rook", "Stopped Rook's current action (no task to pause).", "Rook has stopped. There was nothing to pause.");
			answers(ready, "resume Rook", "AUTOMATION_UNAVAILABLE: Automation is offline. Restart Minecraft after checking the bridge setup.",
					"Your agents can't think right now. Restart Minecraft to wake them up; if that doesn't help, the reason is in logs/mineagen-coordinator-error.log or logs/latest.log.");
			answers(ready, "respawn Rook", "AGENT_NOT_DEAD: Only a dead agent can be respawned", "Rook isn't dead, so there's nothing to bring back.");
			answers(ready, "auto Rook", "Automatic agent progress disabled", "Rook will keep quiet in chat now.");
			answers(quiet, "auto Rook", "Automatic agent progress enabled", "Rook will tell you what it's doing again.");
			answers(ready, "voice profile Rook voice.nobody.v1", "VOICE_PROFILE_UNKNOWN: Unknown voice profile. Use /mineagen voice profiles",
					"There's no voice called that. Type /mineagen voice profiles to see them all.");
			answers(busy, "status Rook", "Rook | Starting up.... Current task: Beat the game. Queued tasks: 1.",
					"Rook is thinking. Its task: Beat the game. After that, 1 task is waiting.");
			answers(busy, "stop Rook", "Paused Rook.", "Rook is paused. Type /mineagen resume Rook to let it go on.");
			answers(paused, "status Rook", "Rook | Paused. Current task: Beat the game. Queued tasks: 1.",
					"Rook is paused. Its task: Beat the game. After that, 1 task is waiting.");
		} finally {
			managers.remove(server);
			WorldMemory.forgetAll();
		}
	}

	private AgentRecord add(String name) { return manager.registry().create("codex", "gpt-6.1-sol", "low", Optional.of(name), 1_000L); }

	/** The console, a bot body and a person each type the command in their own fresh copy of the same world. */
	private void answers(Setup setup, String command, String console, String person) throws Exception {
		same(command, "the console", console, ask(setup, command, null));
		same(command, "a bot body", console, ask(setup, command, unsafe.allocateInstance(EntityPlayerMPFake.class)));
		if (Boolean.getBoolean("mineagen.consoleAnswersOnly")) return;
		same(command, "a person", person, ask(setup, command, unsafe.allocateInstance(ServerPlayer.class)));
		check(!CODE.matcher(person).find(), "a person never sees a code: " + person);
	}

	private String ask(Setup setup, String command, Object asker) throws Exception {
		set(manager, AgentManager.class, "savedData", new AgentSavedData());
		setup.run();
		List<String> heard = new ArrayList<>();
		CommandSourceStack source = TestCompat.commandSource(new CommandSource() {
			@Override public void sendSystemMessage(Component message) { heard.add(message.getString()); }
			@Override public boolean acceptsSuccess() { return true; }
			@Override public boolean acceptsFailure() { return true; }
			@Override public boolean shouldInformAdmins() { return true; }
		}, Vec3.ZERO, Vec2.ZERO, level, PermissionSet.ALL_PERMISSIONS, Component.literal("Asker"));
		set(source, CommandSourceStack.class, "server", server);
		if (asker != null) {
			set(asker, Entity.class, "uuid", UUID.randomUUID());
			set(source, CommandSourceStack.class, "entity", asker);
		}
		try {
			dispatcher.execute(("mineagen " + command).strip(), source);
		} catch (CommandSyntaxException refused) {
			heard.add(refused.getRawMessage().getString());
		}
		return String.join("\n", heard);
	}

	/** The refusals the fixture world can't reach, and the state each one depends on. */
	private static void words() {
		var working = new CommandVoice.Who("Rook 2", "Rook_2", AgentLifecycleState.ACTING);
		var dead = new CommandVoice.Who("Rook", "Rook", AgentLifecycleState.DEAD);
		says("Rook 2 is busy with a task. Type /mineagen queue Rook_2 and your task to line it up for later, or /mineagen stop Rook_2 to pause it first.",
				CommandVoice.refusal("INVALID_TRANSITION", "Cannot start agent while it is ACTING", working));
		says("Rook 2 isn't paused.", CommandVoice.refusal("INVALID_TRANSITION", "Cannot resume agent while it is ACTING", working));
		says("Rook is dead. Type /mineagen respawn Rook to bring it back first.",
				CommandVoice.refusal("INVALID_TRANSITION", "Cannot start agent while it is DEAD", dead));
		says("Rook 2 doesn't have a task right now.", CommandVoice.refusal("NO_CURRENT_GOAL", "Agent has no current goal to steer", working));
		says("Rook 2 got that and is changing its plan.", CommandVoice.transition("steer", working, true, 0));
		for (String operation : List.of("stop", "steer")) {
			says("Rook is dead. Type /mineagen respawn Rook to bring it back.", CommandVoice.transition(operation, dead, true, 0));
		}
		says("Your agents can't think right now. Node.js 22+ not found. Put it in the folder.", CommandVoice.refusal("AUTOMATION_UNAVAILABLE",
				"Automation is offline: Node.js 22+ not found. Put it in the folder.", working));
		says("Your agents can't think right now, because Minecraft is set not to start their AI.", CommandVoice.refusal("AUTOMATION_UNAVAILABLE",
				"Automation is offline. Minecraft is set not to start the coordinator, and none is connected.", working));
		says("Your agents can't think, because Mineagen's settings file has a mistake: limits.agentCap must not exceed 16. Correct it in"
				+ " mineagen-runtime/runtime/dynamic-agents.json. They wake up by themselves once it's saved.", CommandVoice.refusal("AUTOMATION_UNAVAILABLE",
				AgentServerRuntime.settingsMistakeStatus("limits.agentCap must not exceed 16"), working));
		says("Your agents can't think right now. Another program or server has Mineagen's port. Set another bridge.port in"
				+ " mineagen-runtime/runtime/dynamic-agents.json.", CommandVoice.refusal("AUTOMATION_UNAVAILABLE", "Automation is offline. "
				+ AgentServerRuntime.PORT_TAKEN + "Set another bridge.port in mineagen-runtime/runtime/dynamic-agents.json.", working));
		says("Rook is inside this server's spawn protection, so it can't dig or build here. Send it further out, or set spawn-protection=0"
				+ " in server.properties and restart the server.", CommandVoice.spawnProtected("Rook"));
		says("Rook 2's list is full, with 16 tasks waiting. Let it finish one first.", CommandVoice.refusal("QUEUE_FULL", "Agent queue limit reached: 16", working));
		says("Your world is full of agents already (8 is the most). Type /mineagen remove and a name to make room.", CommandVoice.refusal("AGENT_LIMIT_REACHED", "Agent limit reached: 8", null));
		says("That's too long. Keep it to 64 characters.", CommandVoice.refusal("VALUE_TOO_LONG", "name must not exceed 64 characters", null));
		says("Your agents are still waking up. Try again in a few seconds.", CommandVoice.refusal("AUTOMATION_UNAVAILABLE",
				dev.agaminggod.mineagen.control.AgentControlSnapshot.STATUS_CONNECTING, working));
		says("The requested item count must be positive.", CommandVoice.refusal("GOAL_REQUIRES_CLARIFICATION", "The requested item count must be positive.", working));
		says("That didn't work: agent time is odd.", CommandVoice.refusal("SOMETHING_NEW", "Agent time is odd", working));
		says("Rook 2 is on the way. You can give it a task as soon as it joins.", CommandVoice.creating(working));
		says("Rook 2 is on the way. When it joins, type /mineagen start Rook_2 and a task, or talk to it with /msg Rook_2.",
				CommandVoice.createdInChat(working, ""));
		says(CommandVoice.createdInChat(working, ""), CommandVoice.createdInChat(working, dev.agaminggod.mineagen.control.AgentControlSnapshot.STATUS_CONNECTING));
		says("Rook 2 is on the way, but it will only stand there. Your agents can't think right now, because Minecraft is set not to start their AI.",
				CommandVoice.createdInChat(working, "Automation is offline. Minecraft is set not to start the coordinator, and none is connected."));
		says("That AI isn't ready on the computer running this world. Press G to open the control center and sign in.",
				CommandVoice.refusal("UNSUPPORTED_MODEL_PROFILE", "Provider codex does not support x / low (provider profiles: 0)", null));
		says("You can't use that AI and thinking level here. Press Tab to see the AIs, or pick one in the control center.",
				CommandVoice.refusal("UNSUPPORTED_MODEL_PROFILE", "Provider codex does not support x / low (provider profiles: 10)", null));
		says("Rook 2 has started: Get 3 logs.", CommandVoice.taken("Rook 2", false, "Get 3 logs."));
		says("Rook 2 will do this next: Get 3 logs.", CommandVoice.taken("Rook 2", true, "Get 3 logs."));
		says("Rook couldn't go on. Type /mineagen start Rook and a task to get it going again.",
				CommandVoice.status(new CommandVoice.Who("Rook", "Rook", AgentLifecycleState.ERROR), "", 0, false));
		says("Rook stays dead until you bring it back. Type /mineagen respawn Rook.", CommandVoice.waitsDead(dead));
		says("Cheats are off for you in this world, so you can't create agents or give them tasks. Press G to see what to do.",
				CommandVoice.howToBegin(false, false, true));
		says("Only this server's operators can create agents and give them tasks. You can talk to an agent with /msg and its name.",
				CommandVoice.howToBegin(false, true, true));
		var luna = new dev.agaminggod.mineagen.control.AgentControlModelOption("codex", "gpt-6-luna", "Luna", List.of("medium", "high"), List.of());
		var sol = new dev.agaminggod.mineagen.control.AgentControlModelOption("codex", AgentCommands.defaultBrain(List.of()).model(), "Sol", List.of("low"), List.of());
		var opus = new dev.agaminggod.mineagen.control.AgentControlModelOption("claude", "claude-opus-5-5", "Opus", List.of("low", "high"), List.of());
		var usual = AgentCommands.defaultBrain(List.of());
		check(usual.equals(AgentCommands.defaultBrain(List.of(opus, luna, sol))), "the usual AI is kept whenever it can run");
		check(new AgentCommands.Brain("claude", "claude-opus-5-5", "low").equals(AgentCommands.defaultBrain(List.of(opus))),
				"with only Claude Code signed in, summon alone still makes an agent");
		says("Codex isn't ready here, so this agent uses Claude.", CommandVoice.otherBrain("claude"));
		check(new AgentCommands.Brain("codex", "gpt-6-luna", "medium").equals(AgentCommands.defaultBrain(List.of(opus, luna))),
				"another model of the usual AI comes before another AI");
		says("Rook 2 has your task and is working out where to start.", CommandVoice.transition("start", working, true, 0));
		says("That's on Rook 2's list now, with 2 tasks waiting.", CommandVoice.transition("queue", working, true, 2));
		says("Rook 2 is reading your task first, then it'll go on its list.", CommandVoice.reading("queue", working));
		says("Rook is dead. Its task: Beat the game! After that, 2 tasks are waiting.", CommandVoice.status(dead, "Beat the game!", 2, true));
		says("Rook 2 thinks it's done. Type /mineagen goal complete Rook_2 if you agree. Its task: Build a house.",
				CommandVoice.status(working, "Build a house.", 0, true));
		says("Rook is waking up.", CommandVoice.status(new CommandVoice.Who("Rook", "Rook", AgentLifecycleState.STARTING), "", 0, false));
		says("Rook is already paused.", CommandVoice.transition("stop", new CommandVoice.Who("Rook", "Rook", AgentLifecycleState.PAUSED), false, 0));
		says("You've agreed that Rook 2 is done. Its task only ends if nothing else is missing.", CommandVoice.confirmed(working));
	}

	/** Who is told that a dead agent lies there until somebody acts. */
	private static void waitingDead() {
		var registry = new dev.agaminggod.mineagen.agent.AgentRegistry(16, 8, () -> { }, ignored -> { });
		var id = registry.create("codex", "gpt-6.1-sol", "low", Optional.of("Rook"), 1_000L).agentId();
		check(!AgentManager.waitsForAPerson(registry.require(id), false, 90_000L), "a living agent isn't waiting to be brought back");
		var death = new dev.agaminggod.mineagen.agent.AgentDeathSnapshot("Rook fell", "minecraft:overworld", 0, 64, 0,
				Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), 2_000L);
		registry.die(id, death, 2_000L);
		check(!AgentManager.waitsForAPerson(registry.require(id), true, 31_999L), "a fresh death is left alone");
		check(AgentManager.waitsForAPerson(registry.require(id), true, 32_000L), "without a task nobody brings it back but a person");
		var busy = registry.create("codex", "gpt-6.1-sol", "low", Optional.of("Wren"), 1_000L).agentId();
		registry.start(busy, "Beat the game", 1_500L);
		registry.die(busy, death, 2_000L);
		check(!AgentManager.waitsForAPerson(registry.require(busy), true, 90_000L), "with a task its AI decides about the respawn");
		check(AgentManager.waitsForAPerson(registry.require(busy), false, 90_000L), "no AI, no decision");
	}

	private static void says(String expected, String actual) { check(expected.equals(actual), "expected: " + expected + "\n   heard: " + actual); }

	private static void same(String command, String asker, String expected, String heard) {
		check(expected.equals(heard), "/mineagen " + command + " typed by " + asker + "\nexpected: " + expected + "\n   heard: " + heard);
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
		assertions++;
	}

	private void set(Object target, Class<?> owner, String name, Object value) throws Exception {
		unsafe.putObject(target, unsafe.objectFieldOffset(owner.getDeclaredField(name)), value);
	}

	private interface Setup { void run(); }

	private static final class FixtureLevel extends TestServerLevelBase {
		MinecraftServer server;
		private FixtureLevel() { super(null, null, null, null, null, null, false, 0, List.of(), false); }
		@Override public MinecraftServer getServer() { return server; }
	}

	private static final class FixturePlayers extends DedicatedPlayerList {
		private FixturePlayers() { super(null, null, null); }
		@Override public ServerPlayer getPlayer(UUID id) { return null; }
		@Override public ServerPlayer getPlayerByName(String name) { return null; }
		@Override public List<ServerPlayer> getPlayers() { return List.of(); }
	}
}
