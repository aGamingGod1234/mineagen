package dev.agaminggod.mineagen.server.goal;

import dev.agaminggod.mineagen.agent.AgentGoal;
import dev.agaminggod.mineagen.agent.goal.GoalPredicate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The identifiers a goal translation may use. A request that names its object keeps the identifiers its own words give.
 * A request that names none ("get two more", "get my gear back") refers back, so the server offers what it knows the
 * request can refer to: the identifiers of the current goal, then the items carried at the last death.
 */
public final class GoalDraftCandidates {
	public static final int MAX_CANDIDATES = 64;

	private GoalDraftCandidates() { }

	public static List<String> ground(List<String> spoken, Optional<AgentGoal> currentGoal, List<String> lostAtLastDeath) {
		Objects.requireNonNull(spoken, "spoken must not be null");
		Objects.requireNonNull(currentGoal, "currentGoal must not be null");
		Objects.requireNonNull(lostAtLastDeath, "lostAtLastDeath must not be null");
		if (!spoken.isEmpty()) return spoken;
		Set<String> grounded = new LinkedHashSet<>();
		currentGoal.ifPresent(goal -> collect(goal.spec().completion(), grounded));
		for (String itemId : lostAtLastDeath) {
			if (grounded.size() >= MAX_CANDIDATES) break;
			grounded.add(itemId);
		}
		return grounded.stream().limit(MAX_CANDIDATES).toList();
	}

	private static void collect(GoalPredicate predicate, Set<String> into) {
		switch (predicate) {
			case GoalPredicate.InventoryContains value -> into.add(value.itemId());
			case GoalPredicate.InventoryContainsAny value -> into.addAll(value.itemIds());
			case GoalPredicate.AdvancementGranted value -> into.add(value.advancementId());
			case GoalPredicate.EntityKilledByAgent value -> into.add(value.entityType());
			case GoalPredicate.BlockMatches value -> into.add(value.blockId());
			case GoalPredicate.AllOf value -> value.predicates().forEach(child -> collect(child, into));
			case GoalPredicate.AnyOf value -> value.predicates().forEach(child -> collect(child, into));
			default -> { }
		}
	}
}
