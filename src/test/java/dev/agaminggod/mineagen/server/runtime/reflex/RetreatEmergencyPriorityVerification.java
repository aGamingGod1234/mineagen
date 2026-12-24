package dev.agaminggod.mineagen.server.runtime.reflex;

import static dev.agaminggod.mineagen.verification.Verify.check;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Exercises the shipping scheduler with the coordinator's shared default payload, without a server. */
public final class RetreatEmergencyPriorityVerification {
	private static final ReflexScheduler.Sense TRUE = new ReflexScheduler.Sense(true, false);
	private static final ReflexScheduler.ActionStatus RUNNING = ReflexScheduler.ActionStatus.RUNNING;

	private RetreatEmergencyPriorityVerification() {
	}

	public static void main(String[] args) throws IOException {
		System.out.println("Retreat emergency priority: " + verify() + " scenarios passed");
	}

	public static int verify() throws IOException {
		List<ReflexSpec.Rule> rules = ReflexSpec.parseRules(JsonParser.parseString(Files.readString(
				Path.of("src/test/resources/default-reflex-rules.json"))).getAsJsonArray());
		int scenarios = 0;
		for (ReflexSpec.Rule rule : rules) {
			check(ReflexActions.guardsArrowsOnRetreat(rule) == "default-retreat".equals(rule.id()),
					"only the default low health retreat can open behind a shield: " + rule.id());
			scenarios++;
		}
		var custom = JsonParser.parseString(Files.readString(Path.of("src/test/resources/default-reflex-rules.json"))).getAsJsonArray();
		for (var rule : custom) rule.getAsJsonObject().remove("coordinatorDefault");
		check(ReflexSpec.parseRules(custom).stream().noneMatch(ReflexActions::guardsArrowsOnRetreat),
				"a player-defined sprint is never slowed by a shield, even with the same rule name");
		check(ReflexActions.SprintAway.volleyDue(0, -1, true, false), "face a nearby archer before it draws");
		check(!ReflexActions.SprintAway.volleyDue(0, -1, false, false), "do not guard an unseen archer");
		check(ReflexActions.SprintAway.volleyDue(23, -1, true, false), "allow an archer to acquire its target");
		check(!ReflexActions.SprintAway.volleyDue(30, -1, true, false), "start running if the archer never draws");
		check(ReflexActions.SprintAway.volleyDue(26, 20, false, false), "turning to block can hide the shooter");
		check(!ReflexActions.SprintAway.volleyDue(30, 20, true, false), "sprint once the flight window ends");
		check(ReflexActions.SprintAway.volleyDue(30, 20, false, true), "keep blocking a tracked arrow");
		check(ReflexActions.SprintAway.volleyDue(45, 39, true, false), "a second visible archer can still have an arrow in flight");
		check(!ReflexActions.SprintAway.volleyDue(60, 60, true, true), "a fresh volley cannot keep a retreat standing indefinitely");
		scenarios += 10;
		for (String emergency : List.of("default-air", "default-fire", "default-creeper", "default-suffocate")) {
			for (long dangerTick : new long[] { 1L, 40L }) {
				var scheduler = new ReflexScheduler();
				scheduler.replace(rules, 0L);
				check("default-retreat".equals(step(scheduler, 0L, Map.of("default-retreat", TRUE)).started()), "retreat starts alone");
				for (long tick = 1L; tick < dangerTick; tick++) {
					check(!step(scheduler, tick, Map.of("default-retreat", TRUE)).changed(), "retreat keeps running before danger");
				}
				var decision = step(scheduler, dangerTick, Map.of("default-retreat", TRUE, emergency, TRUE));
				check(emergency.equals(decision.started()), emergency + " must interrupt retreat at tick " + dangerTick);
				check(decision.ended() != null && "default-retreat".equals(decision.ended().ruleId())
						&& decision.endOutcome() == ReflexScheduler.Outcome.PREEMPTED, "retreat ends by preemption");
				check(emergency.equals(scheduler.current().ruleId()), "emergency owns the body immediately");
				scenarios++;
			}
			var scheduler = new ReflexScheduler();
			scheduler.replace(rules, 0L);
			check(emergency.equals(step(scheduler, 0L, Map.of(emergency, TRUE)).started()), "emergency starts alone");
			check(!step(scheduler, 1L, Map.of(emergency, TRUE, "default-retreat", TRUE)).changed(), "later retreat cannot preempt emergency");
			check(emergency.equals(scheduler.current().ruleId()), "emergency retains the body");
			scenarios++;
		}
		return scenarios;
	}

	private static ReflexScheduler.Decision step(ReflexScheduler scheduler, long tick, Map<String, ReflexScheduler.Sense> senses) {
		return scheduler.step(tick, senses, RUNNING, "", false);
	}

}
