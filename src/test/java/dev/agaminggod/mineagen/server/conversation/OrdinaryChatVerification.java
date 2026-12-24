package dev.agaminggod.mineagen.server.conversation;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentGoal;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentLifecycleState;
import dev.agaminggod.mineagen.agent.goal.GoalPredicate;
import dev.agaminggod.mineagen.agent.goal.GoalSpec;
import dev.agaminggod.mineagen.server.conversation.ModelTaskAdoption.Change;
import dev.agaminggod.mineagen.server.conversation.ModelTaskAdoption.Operation;
import dev.agaminggod.mineagen.server.goal.DraftIntent;
import dev.agaminggod.mineagen.server.goal.PendingGoalDraft;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** chat.hearsName and chat.sideJobs: who a line in ordinary chat is for, and what an operator may do to a running task. */
public final class OrdinaryChatVerification {
	private static final AgentId BOT = new AgentId(UUID.fromString("00000000-0000-0000-0000-0000000000a1"));
	private static final Set<List<String>> SOL = Set.of(List.of("gpt", "6", "1", "sol"), List.of("sol"));
	private static final Set<List<String>> ROOK = Set.of(List.of("rook"));

	private OrdinaryChatVerification() {
	}

	public static int verify() {
		return verifyNames() + verifyMeantFor() + verifyChanges() + verifyCorrection() + verifyWaitingJobs();
	}

	private static int verifyNames() {
		assertEquals(true, HeardName.says("yo SOL, come here", SOL, ROOK), "a name counts in any case");
		assertEquals(true, HeardName.says("where is GPT-6.1 Sol?", SOL, ROOK), "so does the whole name as shown");
		assertEquals(false, HeardName.says("the solution is water", SOL, ROOK), "part of another word does not");
		assertEquals("get wood", HeardName.withoutName("hey Rook, get wood", ROOK), "the task is what follows the name");
		assertEquals("get wood for rook", HeardName.withoutName("get wood for rook", ROOK), "a name inside the sentence stays");
		assertEquals("rook", HeardName.withoutName("rook", ROOK), "a name alone stays");
		assertEquals("i need wood", HeardName.withoutSpeaker("<Alex> i need wood"), "chat loses its speaker");
		Set<List<String>> second = Set.of(List.of("gpt", "6", "1", "sol", "2"));
		assertEquals(false, HeardName.says("GPT-6.1 Sol 2, get wood", SOL, second), "a longer name is the other bot's");
		assertEquals(true, HeardName.says("GPT-6.1 Sol 2, get wood", second, SOL), "and that bot's own");
		assertEquals(true, HeardName.says("GPT-6.1 Sol 2 help GPT-6.1 Sol", SOL, second), "both when both are named");
		return 10;
	}

	private static int verifyMeantFor() {
		OrdinaryChat chat = new OrdinaryChat();
		assertEquals(false, chat.meantFor(BOT, "alex", "nice base", SOL, ROOK, false, 0L), "talk between others is not for the bot");
		assertEquals(true, chat.meantFor(BOT, "alex", "sol come here", SOL, ROOK, false, 0L), "its name is");
		assertEquals(true, chat.meantFor(BOT, "alex", "and bring food", SOL, ROOK, false, 30_000L), "the same player goes on without the name");
		assertEquals(false, chat.meantFor(BOT, "steve", "and bring food", SOL, ROOK, false, 30_000L), "another player does not");
		assertEquals(false, chat.meantFor(BOT, "alex", "rook you too", SOL, ROOK, true, 40_000L), "another bot's name is that bot's");
		assertEquals(false, chat.meantFor(BOT, "alex", "ok thanks", SOL, ROOK, false, 41_000L), "and the talk moved there");
		assertEquals(true, chat.meantFor(BOT, "steve", "put the fire out", SOL, ROOK, true, 50_000L), "a player beside the bot needs no name");
		assertEquals(false, chat.meantFor(BOT, "steve", "lol", SOL, ROOK, false, 50_000L + OrdinaryChat.GOING_ON_MS), "a minute of quiet ends the talk");
		return 8;
	}

	private static int verifyChanges() {
		int assertions = 0;
		for (AgentLifecycleState state : List.of(AgentLifecycleState.STARTING, AgentLifecycleState.PLANNING, AgentLifecycleState.ACTING)) {
			assertEquals(Operation.REPLACE, ModelTaskAdoption.operation(state, false, Change.REPLACE, true, false), "an operator may swap the task");
			assertEquals(Operation.QUEUE, ModelTaskAdoption.operation(state, false, Change.AFTER, true, false), "or put one after it");
			assertEquals(Operation.CORRECT, ModelTaskAdoption.operation(state, false, Change.CORRECT, true, false), "or change a detail of it");
			assertEquals(Operation.STOP, ModelTaskAdoption.operation(state, false, Change.STOP, true, false), "or stop it");
			for (Change change : Change.values()) {
				refused("NOT_OPERATOR", state, change, false, false);
				refused("AGENT_TAKEN_OVER", state, change, true, true);
			}
			refused("AGENT_BUSY", state, Change.NONE, true, false);
			assertions += 15;
		}
		assertEquals(Operation.START, ModelTaskAdoption.operation(AgentLifecycleState.IDLE, false, Change.REPLACE, true, false), "with no task it is simply the task");
		refused("NOTHING_TO_STOP", AgentLifecycleState.IDLE, Change.STOP, true, false);
		refused("NOTHING_TO_STOP", AgentLifecycleState.IDLE, Change.CORRECT, true, false);
		assertEquals(Operation.CORRECT, ModelTaskAdoption.operation(AgentLifecycleState.PAUSED, false, Change.CORRECT, true, false), "a paused task is corrected, not replaced");
		assertEquals(Operation.QUEUE, ModelTaskAdoption.operation(AgentLifecycleState.PAUSED, false, Change.AFTER, true, false), "and another can wait behind it");
		refused("NOTHING_TO_STOP", AgentLifecycleState.PAUSED, Change.STOP, true, false);
		return assertions + 6;
	}

	private static int verifyCorrection() {
		GoalPredicate sand = new GoalPredicate.InventoryContains("minecraft:sand", 64);
		AgentGoal goal = AgentGoal.create("collect a stack of sand", GoalSpec.create("collect a stack of sand", sand, 5L), 1_000L);
		AgentGoal corrected = goal.correct("make it 2 stacks instead", 2_000L);
		assertEquals(goal.goalId(), corrected.goalId(), "it is still the same goal");
		assertEquals(true, corrected.plannerPrompt().startsWith("collect a stack of sand"), "with its own words");
		assertEquals(List.of("make it 2 stacks instead"), corrected.steeringInstructions(), "and the correction");
		assertEquals(new GoalPredicate.OperatorConfirmed(), corrected.spec().completion(), "one stack no longer ends it");
		assertEquals(sand, goal.steer("dig faster", 2_000L).spec().completion(), "a plain steer keeps the check");
		GoalPredicate dragon = new GoalPredicate.EntityKilledByAgent("minecraft:ender_dragon", true);
		AgentGoal game = AgentGoal.create("beat the game", GoalSpec.create("beat the game", dragon, 5L), 1_000L);
		assertEquals(dragon, game.correct("no beds, use a bow", 2_000L).spec().completion(), "beating the game still ends at the dragon");
		return 6;
	}

	private static int verifyWaitingJobs() {
		ModelTaskAdoption.SpokenRequests spoken = new ModelTaskAdoption.SpokenRequests();
		UUID alex = new UUID(0L, 7L);
		spoken.record(new ConversationEvent(BOT, alex.toString(), BOT.toString(), ConversationAudience.DIRECT, ConversationKind.PLAYER_MESSAGE,
				"after that build a hut", 3L, 1_000L, 5L, "minecraft:overworld", "", true, ConversationEvent.Wake.USUAL));
		spoken.carry(BOT, 3L, 4L);
		ModelTaskAdoption.requireSpokenBy(spoken.find(BOT, 5L), alex, 4L, "after that build a hut");
		spoken.carry(BOT, 3L, 9L);
		assertEquals(4L, spoken.find(BOT, 5L).orElseThrow().goalRevision(), "only words about the changed task move with it");
		PendingGoalDraft hut = draft(1L, DraftIntent.TRANSLATE_QUEUE);
		PendingGoalDraft farm = draft(2L, DraftIntent.TRANSLATE_QUEUE);
		assertEquals(true, hut.replacedBy(farm), "as before while the switch is off");
		String saved = System.getProperty("mineagen.chat.sideJobs");
		try {
			System.setProperty("mineagen.chat.sideJobs", "true");
			assertEquals(false, hut.replacedBy(farm), "a second waiting job leaves the first one alone");
			assertEquals(false, draft(3L, DraftIntent.TRANSLATE_START).replacedBy(farm), "and the job it waits for");
			assertEquals(true, draft(3L, DraftIntent.TRANSLATE_START).replacedBy(draft(4L, DraftIntent.TRANSLATE_START)), "a new task still takes the place of an unready one");
		} finally {
			if (saved == null) System.clearProperty("mineagen.chat.sideJobs");
			else System.setProperty("mineagen.chat.sideJobs", saved);
		}
		return 6;
	}

	private static PendingGoalDraft draft(long id, DraftIntent intent) {
		return new PendingGoalDraft(new UUID(1L, id), BOT, new UUID(0L, 7L), "build a hut", Optional.empty(), intent, 1L, 3L, Optional.empty());
	}

	private static void refused(String code, AgentLifecycleState state, Change change, boolean operator, boolean reserved) {
		try {
			ModelTaskAdoption.operation(state, false, change, operator, reserved);
		} catch (AgentDomainException exception) {
			assertEquals(code, exception.code(), "refusal code");
			return;
		}
		throw new AssertionError("expected " + code);
	}
}
