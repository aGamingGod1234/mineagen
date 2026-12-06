package dev.agaminggod.mineagen.server.goal;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.agent.AgentGameMode;
import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentRecord;
import dev.agaminggod.mineagen.agent.AgentRegistry;
import dev.agaminggod.mineagen.agent.goal.GoalPredicate;
import dev.agaminggod.mineagen.agent.goal.GoalSpec;
import dev.agaminggod.mineagen.server.AgentManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.core.RegistryAccess;

/**
 * #327: a short request that names nothing ("get two more", "get my gear back") is grounded in the current goal and the
 * items carried at the last death, so its translation can be a factual goal instead of one the operator must confirm.
 */
public final class GoalReferBackVerification {
	private static final String PEARL = "minecraft:ender_pearl";
	private static final String PICK = "minecraft:iron_pickaxe";
	private static int checks;

	private static void check(boolean value, String message) {
		if (!value) throw new AssertionError(message);
		checks++;
	}

	private static void reject(Runnable action, String code, String message) {
		try {
			action.run();
		} catch (AgentDomainException expected) {
			check(expected.code().equals(code), message + " (got " + expected.code() + ")");
			return;
		}
		throw new AssertionError(message);
	}

	private static AgentRecord pearlGoal() {
		var registry = new AgentRegistry(16, 8, () -> { }, ignored -> { });
		var idle = registry.create("codex", "gpt-6-astra", "high", "priority", Optional.empty(), AgentGameMode.SURVIVAL, 1000);
		registry.start(idle.agentId(), GoalSpec.create("Get 12 ender pearls", new GoalPredicate.InventoryContains(PEARL, 12), 100), 1001);
		return registry.require(idle.agentId());
	}

	private static AgentManager manager() {
		try {
			var field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			field.setAccessible(true);
			return (AgentManager) ((sun.misc.Unsafe) field.get(null)).allocateInstance(AgentManager.class);
		} catch (ReflectiveOperationException exception) {
			throw new AssertionError(exception);
		}
	}

	private static PendingGoalDraft draft(AgentRecord record, String request, List<String> candidates) {
		var compiler = new GoalCompiler();
		return new PendingGoalDraft(UUID.randomUUID(), record.agentId(), UUID.randomUUID(), request, GoalPredicate.DEFAULT_DIMENSION,
				candidates, compiler.supportedTranslationConstraintFor(request, RegistryAccess.EMPTY), Optional.empty(),
				DraftIntent.TRANSLATE_REPLACE, 100, record.goalRevision(), PendingGoalDraft.expectedGoalIdFor(record));
	}

	public static int verify() {
		int before = checks;
		var compiler = new GoalCompiler();
		var manager = manager();
		AgentRecord record = pearlGoal();

		String more = "get two more";
		List<String> spoken = compiler.candidateIdsFor(more, RegistryAccess.EMPTY);
		check(spoken.isEmpty(), "the words 'get two more' name no item");
		// What main offered: the words' own identifiers only. The translator cannot name the pearls, and Minecraft refuses
		// a factual pearl goal without an operator check.
		PendingGoalDraft wordsOnly = draft(record, more, spoken);
		reject(() -> manager.validateGoalDraftTranslation(wordsOnly, new GoalPredicate.InventoryContains(PEARL, 14)),
				"GOAL_TRANSLATION_REQUIRES_CONFIRMATION", "a words-only draft still needs the operator");

		List<String> grounded = manager.draftCandidateIds(record, more, spoken);
		check(grounded.equals(List.of(PEARL)), "a request naming nothing is offered the current goal's pearls: " + grounded);
		PendingGoalDraft groundedDraft = draft(record, more, grounded);
		manager.validateGoalDraftTranslation(groundedDraft, new GoalPredicate.InventoryContains(PEARL, 14));
		checks++;
		check(!compiler.translationRequiresOperatorConfirmation(more, RegistryAccess.EMPTY, grounded),
				"a grounded refer-back request is factual");

		// The words' own identifiers win: "beat the game" keeps its single dragon candidate during a pearl goal.
		List<String> dragon = compiler.candidateIdsFor("beat the game", RegistryAccess.EMPTY);
		check(manager.draftCandidateIds(record, "beat the game", dragon).equals(dragon), "a request that names its object keeps its own identifiers");

		// Items carried at the last death follow the goal's identifiers.
		String gear = "get my gear back";
		check(compiler.candidateIdsFor(gear, RegistryAccess.EMPTY).isEmpty(), "the words 'get my gear back' name no item");
		List<String> afterDeath = GoalDraftCandidates.ground(List.of(), record.currentGoal(), List.of(PICK, "minecraft:cobblestone", PEARL));
		check(afterDeath.equals(List.of(PEARL, PICK, "minecraft:cobblestone")), "goal identifiers first, then items lost, no duplicates: " + afterDeath);
		PendingGoalDraft gearDraft = draft(record, gear, afterDeath);
		manager.validateGoalDraftTranslation(gearDraft, new GoalPredicate.InventoryContains(PICK, 1));
		checks++;

		// An unknown item name is not a refer-back: it is offered nothing, and even a draft that somehow carries the
		// current goal's identifiers still needs the operator (main accepted it as factual).
		String unknown = "get a flux capacitor";
		check(compiler.candidateIdsFor(unknown, RegistryAccess.EMPTY).isEmpty(), "the words 'flux capacitor' name no known item");
		check(!GoalCompiler.refersBack(unknown), "an unknown item name does not refer back");
		check(manager.draftCandidateIds(record, unknown, List.of()).isEmpty(), "an unknown item name is not grounded in the current goal");
		check(compiler.translationRequiresOperatorConfirmation(unknown, RegistryAccess.EMPTY, List.of(PEARL)),
				"an unknown item name keeps server confirmation even with offered identifiers");
		PendingGoalDraft unknownDraft = draft(record, unknown, List.of(PEARL));
		reject(() -> manager.validateGoalDraftTranslation(unknownDraft, new GoalPredicate.InventoryContains(PEARL, 1)),
				"GOAL_TRANSLATION_REQUIRES_CONFIRMATION", "an unknown item name cannot become a factual pearl goal");
		for (String back : List.of("get two more", "get a few more", "get another", "get my gear back", "get everything back", "two more")) {
			check(GoalCompiler.refersBack(back), "'" + back + "' refers back");
		}
		for (String named : List.of("get a flux capacitor", "get some stuff", "get more pearls", "beat the game")) {
			check(!GoalCompiler.refersBack(named), "'" + named + "' does not only refer back");
		}

		// The draft schema allows 64 identifiers.
		List<String> many = new ArrayList<>();
		for (int index = 0; index < 100; index++) many.add("minecraft:item_" + index);
		List<String> capped = GoalDraftCandidates.ground(List.of(), record.currentGoal(), many);
		check(capped.size() == GoalDraftCandidates.MAX_CANDIDATES && capped.getFirst().equals(PEARL), "at most 64 identifiers, goal first");
		new PendingGoalDraft(UUID.randomUUID(), AgentId.parse(UUID.randomUUID().toString()), UUID.randomUUID(), gear,
				GoalPredicate.DEFAULT_DIMENSION, capped, GoalTranslationConstraint.none(), Optional.empty(),
				DraftIntent.TRANSLATE_START, 100, 0, Optional.empty());
		checks++;
		check(GoalDraftCandidates.ground(List.of(), Optional.empty(), List.of()).isEmpty(), "nothing to refer back to offers nothing");
		return checks - before;
	}
}
