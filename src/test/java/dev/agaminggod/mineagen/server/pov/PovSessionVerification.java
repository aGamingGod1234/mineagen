package dev.agaminggod.mineagen.server.pov;

import static dev.agaminggod.mineagen.verification.Verify.check;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.agaminggod.mineagen.agent.AgentConstants;
import dev.agaminggod.mineagen.agent.AgentDeathSnapshot;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentGoal;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentLifecycleReducer;
import dev.agaminggod.mineagen.agent.AgentLifecycleState;
import dev.agaminggod.mineagen.agent.AgentProfile;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.agent.AgentRegistry;
import dev.agaminggod.mineagen.agent.AgentRegistrySnapshotCodec;
import dev.agaminggod.mineagen.agent.goal.GoalStatus;
import dev.agaminggod.mineagen.pov.PovMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.RegistryAccess;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.SavedDataStorage;
import net.minecraft.world.phys.Vec3;

/** Headless checks for the POV session rules: command grammar, reservations, exits, body damage and lifecycle. */
public final class PovSessionVerification {
	private static int passed;

	private PovSessionVerification() {
	}

	public static int verify() {
		passed = 0;
		verifyCommandGrammar();
		verifyReservationTable();
		verifyTakeoverExclusion();
		verifyStartDecisions();
		verifyExitSelection();
		verifyDimensionFollow();
		verifyParkedHomeSurvivesCrash();
		verifyParkedBodyEarnsNoAdvancements();
		verifyBodyDamage();
		verifyLifecycleTable();
		verifyExitLifecycle();
		verifyReportBounds();
		verifyRepeatedOfflineTakeovers();
		passed += PovReportOutboxVerification.verify();
		verifyPickupTally();
		verifyShutdownPersistsRespawnResumes();
		return passed;
	}

	// The tree is built with a plain source type, so this is the exact Brigadier shape without a server.
	private static void verifyCommandGrammar() {
		CommandDispatcher<Object> dispatcher = new CommandDispatcher<>();
		Object operator = new Object();
		Object stranger = new Object();
		List<String> log = new ArrayList<>();
		Command<Object> start = context -> { log.add("start " + StringArgumentType.getString(context, PovCommands.ARGUMENT_AGENT)); return 1; };
		Command<Object> exitAgent = context -> { log.add("exit " + StringArgumentType.getString(context, PovCommands.ARGUMENT_AGENT)); return 2; };
		Command<Object> exitAny = context -> { log.add("exit"); return 3; };
		dispatcher.register(PovCommands.grammar("spectate",
				() -> RequiredArgumentBuilder.argument(PovCommands.ARGUMENT_AGENT, StringArgumentType.word()),
				source -> source == operator, start, exitAgent, exitAny));
		check(run(dispatcher, "spectate Alex", operator) == 1 && log.getLast().equals("start Alex"), "an agent name alone starts");
		check(run(dispatcher, "spectate Alex start", operator) == 1 && log.getLast().equals("start Alex"), "'start' after the agent starts");
		check(run(dispatcher, "spectate Alex stop", operator) == 2 && log.getLast().equals("exit Alex"), "'stop' after the agent ends that agent's session");
		check(run(dispatcher, "spectate Alex exit", operator) < 0, "only start and stop follow the agent");
		check(run(dispatcher, "spectate exit", operator) == 3 && log.getLast().equals("exit"), "a bare 'exit' ends any session");
		check(run(dispatcher, "spectate stop", operator) == 3 && log.getLast().equals("exit"), "a bare 'stop' ends any session");
		check(run(dispatcher, "spectate STOP", operator) == 3 && log.getLast().equals("exit"), "bare exit words ignore case");
		List<String> rootSuggestions = dispatcher.getCompletionSuggestions(dispatcher.parse("spectate ", operator)).join()
				.getList().stream().map(suggestion -> suggestion.getText()).toList();
		check(rootSuggestions.isEmpty(), "no exit/stop literals compete with agent names in suggestions: " + rootSuggestions);
		List<String> afterAgent = dispatcher.getCompletionSuggestions(dispatcher.parse("spectate Alex ", operator)).join()
				.getList().stream().map(suggestion -> suggestion.getText()).toList();
		check(afterAgent.equals(List.of("start", "stop")), "only start and stop are suggested after the agent: " + afterAgent);
		check(run(dispatcher, "spectate", operator) < 0, "the command needs an agent or exit");
		check(run(dispatcher, "spectate Alex restart", operator) < 0, "unknown words after the agent are rejected");
		check(run(dispatcher, "spectate Alex", stranger) < 0, "the permission gate covers the whole tree");
		check(PovCommands.exitCommand(PovMode.SPECTATE).equals("/mineagen spectate exit")
				&& PovCommands.exitCommand(PovMode.TAKEOVER).equals("/mineagen takeover exit"),
				"exit hints name /mineagen spectate and /mineagen takeover");
		check(PovCommands.startMessage(PovMode.SPECTATE, "Alex", false).equals("You're watching Alex now. Type /mineagen spectate exit to go back."),
				"spectate start message");
		check(PovCommands.startMessage(PovMode.TAKEOVER, "Alex", false).equals("You're playing as Alex now, and its AI waits until you type"
				+ " /mineagen takeover exit. Your own body stays here, so if it loses 2 hearts you go back to it."), "takeover start message");
		check(PovCommands.startMessage(PovMode.TAKEOVER, "Alex", true).equals("You're already playing as Alex. Type /mineagen takeover exit to go back."),
				"repeat start message");
		check(PovCommands.refusal("AGENT_NOT_FOUND", "Unknown agent: Rock").equals("There's no agent called Rock. Press Tab to see who's here."),
				"a refusal from outside this package loses its code");
		check(PovCommands.refusal("POV_NOT_ACTIVE", "You're already in your own body.").equals("You're already in your own body."),
				"this package's own refusals show as written");
		for (PovExitReason reason : PovExitReason.values()) {
			check(!reason.message().matches(".*(?:[a-z]_|[A-Z]_|:[a-z]|session|scenario).*") && reason.message().endsWith("."), "plain exit reason: " + reason);
		}
		check(PovCommands.viewRangeWarning("Alex", true).isEmpty(), "a view that follows the agent carries no range warning");
		check(PovCommands.viewRangeWarning("Alex", false).contains("stay near Alex"), "a view another mod keeps on the body says to stay near");
		check(!PovCommands.startMessage(PovMode.SPECTATE, "Alex", false).contains("vanilla"), "the start message carries no vanilla disclaimer");
	}

	private static int run(CommandDispatcher<Object> dispatcher, String command, Object source) {
		try {
			return dispatcher.execute(command, source);
		} catch (CommandSyntaxException rejected) {
			return -1;
		}
	}

	private static void verifyReservationTable() {
		AgentControlReservations.Table table = new AgentControlReservations.Table();
		AgentId agent = AgentId.random();
		AgentId other = AgentId.random();
		UUID first = UUID.randomUUID();
		UUID second = UUID.randomUUID();
		table.reserve(agent, first);
		check(table.owner(agent).equals(Optional.of(first)), "takeover reserves the agent for its operator");
		expectReserved(() -> table.requireUnreserved(agent), "reserved agent refuses normal control");
		table.requireUnreserved(other);
		pass("unreserved agents keep normal control");
		table.reserve(agent, first);
		pass("the owner may re-reserve its own agent");
		expectReserved(() -> table.reserve(agent, second), "second operator's takeover is rejected");
		check(table.owner(agent).equals(Optional.of(first)), "rejected takeover leaves the first owner in place");
		check(!table.release(agent, second), "another operator cannot release the reservation");
		check(table.release(agent, first) && table.isEmpty(), "owner release frees the agent");
		table.requireUnreserved(agent);
		pass("released agent accepts normal control again");
		AgentControlReservations.requireUnreserved(null, agent);
		check(!AgentControlReservations.isReserved(null, agent), "missing server never reports a reservation");
	}

	private static void verifyTakeoverExclusion() {
		MinecraftServer server = allocateServer();
		AgentId agent = AgentId.random();
		try {
			AgentControlReservations.reserve(server, agent, UUID.randomUUID());
			expectReserved(() -> AgentControlReservations.requireUnreserved(server, agent),
					"normal control gate refuses a taken-over agent");
			AgentControlReservations.requireUnreserved(server, AgentId.random());
			pass("other agents stay controllable during a takeover");
		} finally {
			AgentControlReservations.releaseAll(server);
		}
		AgentControlReservations.requireUnreserved(server, agent);
		pass("server release clears every takeover reservation");
	}

	private static void verifyStartDecisions() {
		UUID operator = UUID.randomUUID();
		UUID other = UUID.randomUUID();
		AgentId a = AgentId.random();
		AgentId b = AgentId.random();
		check(plan(operator, a, PovMode.TAKEOVER, null, null) == PovSessionRuntime.StartDecision.START,
				"first takeover starts");
		check(plan(operator, a, PovMode.TAKEOVER, null, other) == PovSessionRuntime.StartDecision.REJECT_RESERVED,
				"takeover of an agent owned by another operator is rejected");
		check(plan(operator, a, PovMode.SPECTATE, null, other) == PovSessionRuntime.StartDecision.START,
				"several operators may spectate a taken-over agent");
		check(plan(operator, a, PovMode.TAKEOVER, new PovSessionRuntime.ActiveView(a, PovMode.TAKEOVER), operator)
				== PovSessionRuntime.StartDecision.ALREADY_ACTIVE, "repeating the same takeover keeps the session");
		check(plan(operator, a, PovMode.TAKEOVER, new PovSessionRuntime.ActiveView(a, PovMode.SPECTATE), null)
				== PovSessionRuntime.StartDecision.REPLACE, "spectate to takeover replaces the session");
		check(plan(operator, b, PovMode.SPECTATE, new PovSessionRuntime.ActiveView(a, PovMode.TAKEOVER), operator)
				== PovSessionRuntime.StartDecision.REPLACE, "a new agent replaces the operator's takeover");
		check(plan(operator, b, PovMode.TAKEOVER, new PovSessionRuntime.ActiveView(a, PovMode.SPECTATE), other)
				== PovSessionRuntime.StartDecision.REJECT_RESERVED, "a rejected start leaves the current session alone");
	}

	private static PovSessionRuntime.StartDecision plan(UUID operator, AgentId agent, PovMode mode,
			PovSessionRuntime.ActiveView current, UUID owner) {
		return PovSessionRuntime.planStart(operator, agent, mode, Optional.ofNullable(current), Optional.ofNullable(owner));
	}

	private static void verifyExitSelection() {
		check(stays(observe(PovMode.TAKEOVER)), "healthy takeover keeps running");
		expectExit(observe(PovMode.TAKEOVER).offline(), PovExitReason.OPERATOR_DISCONNECTED, "disconnect ends the session");
		expectExit(observe(PovMode.TAKEOVER).offline().removed(), PovExitReason.OPERATOR_DISCONNECTED,
				"disconnect outranks every other reason");
		expectExit(observe(PovMode.SPECTATE).removed().noPermission(), PovExitReason.AGENT_REMOVED, "removed agent ends spectating");
		expectExit(observe(PovMode.SPECTATE).noPermission(), PovExitReason.PERMISSION_LOST, "lost permission ends the session");
		expectExit(observe(PovMode.TAKEOVER).dead().damaged(6.0D), PovExitReason.OPERATOR_DIED, "body death ends a takeover");
		expectExit(observe(PovMode.SPECTATE).dead(), PovExitReason.OPERATOR_DIED, "operator death ends spectating");
		expectExit(observe(PovMode.TAKEOVER).damaged(4.0D), PovExitReason.BODY_DAMAGED, "two hearts of damage end a takeover");
		check(stays(observe(PovMode.TAKEOVER).damaged(3.9D)), "3.9 damage keeps the takeover");
		check(stays(observe(PovMode.SPECTATE).damaged(12.0D)), "spectating never exits on body damage");
		expectExit(observe(PovMode.SPECTATE).operatorDimensionChanged(), PovExitReason.OPERATOR_DIMENSION_CHANGED,
				"operator dimension change ends the session");
		check(stays(observe(PovMode.TAKEOVER).moved(32.0D)), "32 blocks is still not a teleport");
		expectExit(observe(PovMode.TAKEOVER).moved(32.5D), PovExitReason.OPERATOR_TELEPORTED, "a long jump is a teleport");
		expectExit(observe(PovMode.TAKEOVER).agentElsewhere(), PovExitReason.AGENT_DIMENSION_CHANGED,
				"agent dimension change ends a takeover");
		check(stays(observe(PovMode.SPECTATE).agentElsewhere()),
				"agent dimension change keeps spectating: the body follows it (#343)");
		check(stays(observe(PovMode.TAKEOVER).agentElsewhere().agentAbsent()),
				"an absent agent is not judged by dimension");
		expectExit(observe(PovMode.SPECTATE).agentElsewhere().operatorDimensionChanged(), PovExitReason.OPERATOR_DIMENSION_CHANGED,
				"a spectator's own unplanned dimension change still ends the session");
		check(PovExitReason.agentDimensionMessage("minecraft:the_nether", PovMode.TAKEOVER, "Rook 2", "Rook_2").equals(
				"Rook 2 went to the Nether. Go there too, then type /mineagen takeover Rook_2 again."),
				"dimension message shows the agent's name and the command to re-run");
		check(PovExitReason.place("twilightforest:twilight_forest").equals("the twilight forest"), "a modded dimension reads as words");
		check(PovExitReason.agentDimensionMessage("minecraft:the_end", PovMode.SPECTATE, "Alex", "Alex").contains("/mineagen spectate Alex"),
				"spectate hint names /mineagen spectate");
		expectThrows(() -> new PovExitReason.Observation(PovMode.TAKEOVER, true, true, true, false, Double.NaN,
				true, true, false, 0.0D), "observation rejects non-finite movement");
	}

	/** A spectator's body goes where the agent is and back; the session's own moves are not exits. */
	private static void verifyDimensionFollow() {
		double far = PovSessionRuntime.HIDDEN_BODY_RELOCATE_BLOCKS + 1.0D;
		check(PovSessionRuntime.planBodyMove(PovMode.SPECTATE, true, false, false, false, 0.0D) == PovSessionRuntime.BodyMove.HIDE,
				"an agent entering the Nether takes the spectator's body there");
		check(PovSessionRuntime.planBodyMove(PovMode.SPECTATE, true, false, true, true, 0.0D) == PovSessionRuntime.BodyMove.RETURN_HOME,
				"an agent back in the home level (portal, End exit or respawn) brings the body home");
		check(PovSessionRuntime.planBodyMove(PovMode.SPECTATE, true, false, false, true, 0.0D) == PovSessionRuntime.BodyMove.HIDE,
				"an agent moving on to a third level takes the hidden body along");
		check(PovSessionRuntime.planBodyMove(PovMode.SPECTATE, true, true, false, true, far) == PovSessionRuntime.BodyMove.HIDE,
				"a hidden body far from the agent moves over it again");
		check(PovSessionRuntime.planBodyMove(PovMode.SPECTATE, true, true, false, true, 10.0D) == PovSessionRuntime.BodyMove.STAY,
				"a hidden body near the agent stays put");
		check(PovSessionRuntime.planBodyMove(PovMode.SPECTATE, true, true, true, false, far) == PovSessionRuntime.BodyMove.STAY,
				"a body at home never chases the agent around its own level");
		check(PovSessionRuntime.planBodyMove(PovMode.SPECTATE, false, false, true, true, 0.0D) == PovSessionRuntime.BodyMove.STAY,
				"a dead or offline agent leaves the body where it is");
		check(PovSessionRuntime.planBodyMove(PovMode.TAKEOVER, true, false, false, false, 0.0D) == PovSessionRuntime.BodyMove.STAY,
				"a takeover never moves the operator's body");

		UUID operator = UUID.randomUUID();
		PovSession session = new PovSession(7L, operator, AgentId.random(), UUID.randomUUID(), "Agent", "Agent",
				PovMode.SPECTATE, Level.OVERWORLD, new Vec3(10.0D, 64.0D, 10.0D), System.currentTimeMillis(),
				new PovStatePublisher(7L, PovMode.SPECTATE, UUID.randomUUID(), "Agent"), null, false);
		check(!session.following() && session.bodyDimension() == Level.OVERWORLD, "a new session's body is at home");
		PovSession.Home home = new PovSession.Home(new Vec3(10.0D, 64.0D, 10.0D), 90.0F, 5.0F, false, false, false);
		session.leaveHome(home);
		session.bodyMovedBySession(Level.NETHER, new Vec3(1000.0D, 272.0D, -40.0D));
		check(session.following() && session.bodyDimension() == Level.NETHER && session.homeDimension() == Level.OVERWORLD,
				"following moves the body baseline, never home");
		check(session.operatorMoved(new Vec3(1000.0D, 272.0D, -40.0D)) == 0.0D, "the session's own teleport is not a jump");
		check(!PovExitReason.select(new PovExitReason.Observation(PovMode.SPECTATE, true, true, true,
				!Level.NETHER.equals(session.bodyDimension()), 0.0D, true, true, false, 0.0D)).isPresent(),
				"the body in the level the session moved it to is not an operator dimension change");
		session.leaveHome(new PovSession.Home(Vec3.ZERO, 0.0F, 0.0F, true, true, true));
		session.bodyMovedBySession(Level.END, new Vec3(0.0D, 272.0D, 0.0D));
		check(session.takeHome() == home, "hopping on to the End keeps the first departure as home");
		check(!session.following() && session.takeHome() == null, "home is handed back once");
	}

	/** A crash while the body waits above the agent must not strand the watcher there on the next login. */
	private static void verifyParkedHomeSurvivesCrash() {
		UUID watcher = UUID.randomUUID();
		PovSession.Home home = new PovSession.Home(new Vec3(10.5D, 64.0D, -3.5D), 90.0F, 5.0F, false, false, false);
		try {
			Path path = Files.createTempDirectory("arena-pov-parked-");
			try (var storage = new SavedDataStorage(path, DataFixers.getDataFixer(), RegistryAccess.EMPTY)) {
				PovParkedHomes homes = storage.computeIfAbsent(PovParkedHomes.TYPE);
				homes.park(new PovParkedHomes.Parked(watcher, "minecraft:overworld", home));
				homes.park(new PovParkedHomes.Parked(watcher, "minecraft:the_nether",
						new PovSession.Home(new Vec3(1000.0D, 272.0D, -40.0D), 0.0F, 0.0F, true, true, true)));
				// The autosave before the crash; nothing after it reaches disk.
				storage.saveAndJoin();
			}
			try (var storage = new SavedDataStorage(path, DataFixers.getDataFixer(), RegistryAccess.EMPTY)) {
				PovParkedHomes homes = storage.computeIfAbsent(PovParkedHomes.TYPE);
				PovParkedHomes.Parked parked = homes.get(watcher).orElse(null);
				check(parked != null, "a parked watcher's home survives a crash and restart");
				check(parked.home().equals(home) && parked.homeLevel().orElseThrow().equals(Level.OVERWORLD),
						"the first departure is the home kept: re-centres and hops never overwrite it");
				homes.clear(watcher);
				check(!homes.contains(watcher), "the login that brings the watcher home clears the entry");
				storage.saveAndJoin();
			}
			try (var storage = new SavedDataStorage(path, DataFixers.getDataFixer(), RegistryAccess.EMPTY)) {
				check(storage.computeIfAbsent(PovParkedHomes.TYPE).get(watcher).isEmpty(), "a cleared entry stays cleared on disk");
			}
		} catch (java.io.IOException failure) {
			throw new AssertionError("parked-home storage", failure);
		}
		check(PovSessionRuntime.restoresOnJoin(true, false, 271.0D, 255),
				"a body still above the Nether roof after a crash is brought home on login");
		check(PovSessionRuntime.restoresOnJoin(true, false, 271.5D, 255),
				"a body still above the End after a crash is brought home on login");
		check(!PovSessionRuntime.restoresOnJoin(true, true, 64.0D, 320),
				"a stale entry for a body already home is dropped, not replayed");
		check(!PovSessionRuntime.restoresOnJoin(true, false, 70.0D, 255),
				"a watcher who later walked into the Nether on foot is not yanked home by a stale entry");
		check(!PovSessionRuntime.restoresOnJoin(false, false, 271.0D, 255), "a dead body is left to respawn");
	}

	/** A body carried into the Nether or End only to watch earns none of the advancements for going there. */
	private static void verifyParkedBodyEarnsNoAdvancements() {
		UUID watcher = UUID.randomUUID();
		UUID other = UUID.randomUUID();
		PovParkedHomes homes = new PovParkedHomes();
		check(!PovSessionRuntime.blocksAdvancements(homes, watcher), "a player at home earns advancements");
		homes.park(new PovParkedHomes.Parked(watcher, "minecraft:overworld",
				new PovSession.Home(Vec3.ZERO, 0.0F, 0.0F, false, false, false)));
		check(PovSessionRuntime.blocksAdvancements(homes, watcher), "a body parked over the agent earns no advancements");
		check(!PovSessionRuntime.blocksAdvancements(homes, other), "other players keep earning advancements");
		homes.clear(watcher);
		check(!PovSessionRuntime.blocksAdvancements(homes, watcher), "a body back home earns advancements again");
	}

	private static void verifyBodyDamage() {
		float health = 20.0F;
		float absorption = 4.0F;
		PovSession.BodyDamage damage = new PovSession.BodyDamage();
		float afterFirstHit = absorption - 3.9F;
		damage.before(health + absorption);
		damage.after(health + afterFirstHit);
		check(!damage.exceeded(), "3.9 damage absorbed by absorption hearts does not end the takeover");
		damage.before(health + afterFirstHit);
		damage.after(health + Math.max(0.0F, afterFirstHit - 0.1F));
		check(damage.exceeded(), "absorption loss counts toward the 4.0 total");

		PovSession.BodyDamage exact = new PovSession.BodyDamage();
		exact.before(20.0F);
		exact.after(16.0F);
		check(exact.exceeded() && exact.total() == 4.0D, "exactly 4.0 HP ends the takeover");

		PovSession.BodyDamage healing = new PovSession.BodyDamage();
		healing.before(20.0F);
		healing.after(19.0F);
		healing.before(20.0F);
		healing.after(18.0F);
		check(healing.total() == 3.0D && !healing.exceeded(), "healing between hits never cancels earlier damage");
		healing.after(10.0F);
		check(healing.total() == 3.0D, "an after-damage event without its before event is ignored");
		healing.before(18.0F);
		healing.after(18.5F);
		check(healing.total() == 3.0D, "a hit that heals counts as zero damage");
		check(!PovSession.BodyDamage.reachesExit(3.9D) && PovSession.BodyDamage.reachesExit(4.0D),
				"threshold boundary sits at 4.0");
	}

	private static void verifyLifecycleTable() {
		for (AgentLifecycleState state : new AgentLifecycleState[] {
				AgentLifecycleState.STARTING, AgentLifecycleState.PLANNING, AgentLifecycleState.ACTING, AgentLifecycleState.DISCONNECTED }) {
			check(PovSession.LifecyclePlan.forTakeover(state, false).equals(new PovSession.LifecyclePlan(true, true)),
					state + " is stopped at start and resumed on exit");
		}
		for (AgentLifecycleState state : new AgentLifecycleState[] {
				AgentLifecycleState.PAUSED, AgentLifecycleState.IDLE, AgentLifecycleState.COMPLETED, AgentLifecycleState.ERROR }) {
			check(PovSession.LifecyclePlan.forTakeover(state, false).equals(new PovSession.LifecyclePlan(false, false)),
					state + " is only reserved");
		}
		check(PovSession.LifecyclePlan.forTakeover(AgentLifecycleState.DEAD, true).equals(new PovSession.LifecyclePlan(true, true)),
				"dead agent that meant to continue resumes after the takeover");
		check(PovSession.LifecyclePlan.forTakeover(AgentLifecycleState.DEAD, false).equals(new PovSession.LifecyclePlan(false, false)),
				"dead agent without continuation stays paused");
	}

	private static void verifyExitLifecycle() {
		check(PovSession.ExitLifecycle.decide(true, AgentLifecycleState.PAUSED, true, true) == PovSession.ExitLifecycle.RESUME,
				"stopped agent resumes its unfinished goal");
		check(PovSession.ExitLifecycle.decide(false, AgentLifecycleState.PAUSED, true, true) == PovSession.ExitLifecycle.NONE,
				"an agent paused before the takeover stays paused");
		check(PovSession.ExitLifecycle.decide(true, AgentLifecycleState.DEAD, true, true) == PovSession.ExitLifecycle.RESUME_AFTER_RESPAWN,
				"an agent left dead resumes once it respawns");
		check(PovSession.ExitLifecycle.decide(true, AgentLifecycleState.PAUSED, true, false) == PovSession.ExitLifecycle.NONE,
				"a goal changed by someone else during the takeover is not resumed");
		check(PovSession.ExitLifecycle.decide(true, AgentLifecycleState.PAUSED, false, true) == PovSession.ExitLifecycle.NONE,
				"a finished goal is never resumed");
		check(PovSession.ExitLifecycle.decide(true, AgentLifecycleState.IDLE, true, true) == PovSession.ExitLifecycle.NONE,
				"an idle agent is left idle");
	}

	private static void verifyRepeatedOfflineTakeovers() {
		try {
			Class<?> stateType = Class.forName(PovSessionRuntime.class.getName() + "$State");
			var constructor = stateType.getDeclaredConstructor();
			constructor.setAccessible(true);
			Object state = constructor.newInstance();
			var queue = PovSessionRuntime.class.getDeclaredMethod("queueReport", MinecraftServer.class,
					stateType, PovSession.class, net.minecraft.server.level.ServerPlayer.class);
			queue.setAccessible(true);
			AgentId agent = AgentId.random();
			UUID operator = UUID.randomUUID();
			for (long id = 1; id <= 2; id++) {
				PovSession session = new PovSession(id, operator, agent, UUID.randomUUID(), "Agent", "Agent",
						PovMode.TAKEOVER, net.minecraft.world.level.Level.OVERWORLD, net.minecraft.world.phys.Vec3.ZERO,
						System.currentTimeMillis(), new PovStatePublisher(id, PovMode.TAKEOVER, UUID.randomUUID(), "Agent"),
						(dev.agaminggod.mineagen.pov.OperatorBodyController) java.lang.reflect.Proxy.newProxyInstance(
								PovSessionVerification.class.getClassLoader(),
								new Class<?>[] { dev.agaminggod.mineagen.pov.OperatorBodyController.class },
								(proxy, method, args) -> null), false);
				queue.invoke(null, allocateServer(), state, session, null);
			}
			var reports = stateType.getDeclaredField("reports");
			reports.setAccessible(true);
			check(((PovReportOutbox) reports.get(state)).reports().size() == 2,
					"two disconnected takeover reports for one agent must both survive");
		} catch (ReflectiveOperationException failure) {
			throw new AssertionError(failure);
		}
	}

	private static void verifyReportBounds() {
		String shortReport = PovSessionRuntime.report("  moved 37 blocks.  ");
		check(shortReport.equals("Operator takeover report: moved 37 blocks."), "report carries the operator prefix");
		String longReport = PovSessionRuntime.report(Character.toString(0x1F600).repeat(600));
		check(longReport.codePointCount(0, longReport.length()) == PovSessionRuntime.MAX_REPORT_CODE_POINTS
				&& longReport.endsWith("..."), "long reports are cut to the 512 code point conversation limit");
		check(!Character.isHighSurrogate(longReport.charAt(longReport.length() - 4)), "truncation never splits a surrogate pair");
	}

	private static void verifyPickupTally() {
		PovSession.PickupTally tally = new PovSession.PickupTally();
		tally.observe(Map.of("oak_log", 10, "dirt", 4));
		check(tally.describe(4).isEmpty(), "the first sample is only a baseline");
		tally.observe(Map.of("oak_log", 13, "dirt", 4, "cobblestone", 5));
		tally.observe(Map.of("oak_log", 2, "cobblestone", 5));
		tally.observe(Map.of("oak_log", 3, "cobblestone", 5));
		check(tally.gained().equals(Map.of("oak_log", 4, "cobblestone", 5)), "only increases count as pickups");
		check(tally.describe(4).equals(Optional.of("picked up 5 cobblestone, 4 oak_log")), "pickups list the largest first");
		check(tally.describe(1).equals(Optional.of("picked up 5 cobblestone and 1 more")), "long pickup lists are summarized");
		check(PovSession.shortDimension("minecraft:the_nether").equals("the_nether"), "vanilla dimensions are shortened");
	}

	/** Shutdown moves the in-memory "resume after respawn" ledger onto the durable record. */
	private static void verifyShutdownPersistsRespawnResumes() {
		long now = 1_800_000_000_000L;
		AgentId id = AgentId.parse("00000000-0000-4000-8000-000000000031");
		UUID body = UUID.fromString("00000000-0000-4000-8000-000000000032");
		AgentDeathSnapshot death = new AgentDeathSnapshot("fall", "minecraft:overworld", 0.5, 64, 0.5,
				Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(),
				Optional.empty(), Optional.empty(), Optional.empty(), "survival", now + 2);
		AgentRecord live = AgentLifecycleReducer.start(AgentRecord.create(id,
				new AgentProfile("codex", "gpt-6-astra", "high", Optional.empty(), 0), now), "Find diamonds", now + 1).after();
		AgentRecord dead = AgentLifecycleReducer.die(live, death, now + 3).after();
		// The takeover stops the dead agent, clearing durable intent; its exit leaves only the in-memory ledger entry.
		AgentRecord takenOver = AgentLifecycleReducer.stop(dead, now + 4).after();
		check(takenOver.state() == AgentLifecycleState.DEAD && !takenOver.resumeAfterRespawn(),
				"a takeover of a dead agent clears its durable continuation");

		check(respawnAfterRestart(takenOver, Map.of()) == AgentLifecycleState.PAUSED,
				"without a ledger entry a restarted dead agent respawns paused");
		check(respawnAfterRestart(takenOver, Map.of(id, takenOver.goalRevision())) == AgentLifecycleState.STARTING,
				"a pending respawn resume survives shutdown and the agent continues after respawn");
		check(respawnAfterRestart(takenOver, Map.of(id, takenOver.goalRevision() - 1)) == AgentLifecycleState.PAUSED,
				"a goal revised since the takeover ended is not resumed after restart");
		AgentGoal cancelled = takenOver.currentGoal().orElseThrow().withStatus(GoalStatus.CANCELLED, Optional.empty(), now + 5);
		AgentRecord terminal = takenOver.withLifecycle(AgentLifecycleState.DEAD, Optional.of(cancelled),
				takenOver.goalRevision(), takenOver.queuedGoals(), now + 5, "");
		check(respawnAfterRestart(terminal, Map.of(id, terminal.goalRevision())) == AgentLifecycleState.PAUSED,
				"a finished goal is never resumed after restart");
		AgentRegistry respawned = registryWith(AgentLifecycleReducer.respawn(takenOver, body, now + 5).after());
		check(PovSessionRuntime.persistRespawnResumes(respawned, Map.of(id, takenOver.goalRevision()), now + 6) == 0,
				"only still-dead agents take the durable continuation");
	}

	private static AgentLifecycleState respawnAfterRestart(AgentRecord record, Map<AgentId, Long> ledger) {
		AgentRegistry registry = registryWith(record);
		PovSessionRuntime.persistRespawnResumes(registry, ledger, 1_800_000_000_100L);
		AgentRegistrySnapshotCodec codec = new AgentRegistrySnapshotCodec();
		AgentRegistry restarted = AgentRegistry.restore(codec.decode(codec.encode(registry.snapshot())),
				() -> { }, transition -> { }, 1_800_000_000_200L);
		return restarted.respawn(record.agentId(), UUID.fromString("00000000-0000-4000-8000-000000000033"),
				1_800_000_000_300L).after().state();
	}

	private static AgentRegistry registryWith(AgentRecord record) {
		return AgentRegistry.restore(new AgentRegistry.Snapshot(AgentConstants.SCHEMA_VERSION,
				AgentConstants.DEFAULT_AGENT_LIMIT, AgentConstants.DEFAULT_QUEUE_LIMIT, List.of(record)),
				() -> { }, transition -> { }, 1_800_000_000_050L);
	}

	private static Observed observe(PovMode mode) {
		return new Observed(mode, true, true, true, false, 0.0D, true, true, false, 0.0D);
	}

	/** Fluent builder over the healthy baseline, changing one fact per call. */
	private record Observed(PovMode mode, boolean online, boolean alive, boolean mayControl, boolean dimensionChanged,
			double moved, boolean registered, boolean present, boolean elsewhere, double damage) {
		Observed offline() { return new Observed(mode, false, alive, mayControl, dimensionChanged, moved, registered, present, elsewhere, damage); }
		Observed dead() { return new Observed(mode, online, false, mayControl, dimensionChanged, moved, registered, present, elsewhere, damage); }
		Observed noPermission() { return new Observed(mode, online, alive, false, dimensionChanged, moved, registered, present, elsewhere, damage); }
		Observed operatorDimensionChanged() { return new Observed(mode, online, alive, mayControl, true, moved, registered, present, elsewhere, damage); }
		Observed moved(double blocks) { return new Observed(mode, online, alive, mayControl, dimensionChanged, blocks, registered, present, elsewhere, damage); }
		Observed removed() { return new Observed(mode, online, alive, mayControl, dimensionChanged, moved, false, present, elsewhere, damage); }
		Observed agentAbsent() { return new Observed(mode, online, alive, mayControl, dimensionChanged, moved, registered, false, elsewhere, damage); }
		Observed agentElsewhere() { return new Observed(mode, online, alive, mayControl, dimensionChanged, moved, registered, present, true, damage); }
		Observed damaged(double amount) { return new Observed(mode, online, alive, mayControl, dimensionChanged, moved, registered, present, elsewhere, amount); }

		PovExitReason.Observation build() {
			return new PovExitReason.Observation(mode, online, alive, mayControl, dimensionChanged, moved,
					registered, present, elsewhere, damage);
		}
	}

	private static boolean stays(Observed observed) {
		return PovExitReason.select(observed.build()).isEmpty();
	}

	private static void expectExit(Observed observed, PovExitReason expected, String label) {
		Optional<PovExitReason> selected = PovExitReason.select(observed.build());
		if (!selected.equals(Optional.of(expected))) {
			throw new AssertionError(label + ": expected " + expected + " but was " + selected);
		}
		pass(label);
	}

	private static void expectReserved(Runnable action, String label) {
		try {
			action.run();
		} catch (AgentDomainException exception) {
			if (!AgentControlReservations.RESERVED_CODE.equals(exception.code())) {
				throw new AssertionError(label + ": unexpected code " + exception.code(), exception);
			}
			pass(label);
			return;
		}
		throw new AssertionError(label + ": no reservation error");
	}

	private static void expectThrows(Runnable action, String label) {
		try {
			action.run();
		} catch (IllegalArgumentException expected) {
			pass(label);
			return;
		}
		throw new AssertionError(label + ": no exception");
	}

	private static void pass(String label) {
		passed++;
		System.out.println("PASS: " + label);
	}

	private static MinecraftServer allocateServer() {
		try {
			var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			field.setAccessible(true);
			return (MinecraftServer) ((sun.misc.Unsafe) field.get(null))
					.allocateInstance(net.minecraft.server.dedicated.DedicatedServer.class);
		} catch (ReflectiveOperationException error) {
			throw new AssertionError(error);
		}
	}
}
