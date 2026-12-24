package dev.agaminggod.mineagen.server.runtime.reflex;

import dev.agaminggod.mineagen.protocol.ActionType;
import java.util.List;
import java.util.Map;

/** body.outOfShot without a server: when an idle body leaves a shooter's sight, and how its rule starts again under 11 health. */
public final class OutOfShotVerification {
	private static int assertions;

	private OutOfShotVerification() {
	}

	public static int verify() {
		assertions = 0;
		check(!dev.agaminggod.mineagen.server.Switches.get("body.outOfShot"), "off by default");
		check(!OutOfShot.judge(0, false, 0, true) && !OutOfShot.judge(0, true, 0, true), "no shot, nothing to leave");
		check(!OutOfShot.judge(1, false, 0, true), "one blocked shot is the shield's work");
		check(OutOfShot.judge(1, true, 0, true), "one that hurt is enough");
		check(OutOfShot.judge(2, false, 0, true), "so is the second, blocked or not");
		check(!OutOfShot.judge(5, true, OutOfShot.GOES, true), "ground without lasting cover is not asked for ever");
		check(!OutOfShot.judge(5, true, 0, false), "an order that answers for itself keeps the body");
		check(OutOfShot.freeToGo(null) && OutOfShot.freeToGo(ActionType.CONTROL), "between orders and under hand steering");
		for (ActionType busy : List.of(ActionType.TRAVEL_TO, ActionType.DIG_TO, ActionType.FIGHT_TARGET, ActionType.FIGHT_UNTIL, ActionType.FLEE_FROM,
				ActionType.ESCAPE)) check(!OutOfShot.freeToGo(busy), busy + " is left alone");
		startsAnew();
		return assertions;
	}

	/** Below 11 health in a shooter's sight the rule is true all along: one false tick starts it again. */
	private static void startsAnew() {
		List<ReflexSpec.Rule> rules = CoverRuleVerification.rules("[{\"id\":\"" + OutOfShot.RULE + "\",\"kind\":\"trigger\",\"priority\":6,"
				+ "\"when\":{\"type\":\"health_below\",\"value\":11},\"do\":{\"type\":\"take_cover\",\"within\":8},\"maxMs\":8000,\"cooldownMs\":5000}]");
		check(!OutOfShot.Call.NONE.decides(rules.get(0)), "with nobody shooting the rule reads its own conditions");
		ReflexScheduler scheduler = new ReflexScheduler();
		scheduler.replace(rules, 0);
		Map<String, ReflexScheduler.Sense> on = Map.of(OutOfShot.RULE, new ReflexScheduler.Sense(true, false));
		Map<String, ReflexScheduler.Sense> pause = Map.of(OutOfShot.RULE, new ReflexScheduler.Sense(false, false));
		long tick = 1;
		check(OutOfShot.RULE.equals(scheduler.step(tick, on, ReflexScheduler.ActionStatus.RUNNING, "", false).started()), "it goes on the sighting");
		scheduler.step(++tick, on, ReflexScheduler.ActionStatus.DONE, "in cover", false);
		for (int i = 0; i < 200; i++) check(scheduler.step(++tick, on, ReflexScheduler.ActionStatus.RUNNING, "", false).started() == null, "true all along, it stays put");
		scheduler.step(++tick, pause, ReflexScheduler.ActionStatus.RUNNING, "", false);
		check(OutOfShot.RULE.equals(scheduler.step(++tick, on, ReflexScheduler.ActionStatus.RUNNING, "", false).started()), "after the pause it goes again");
	}

	private static void check(boolean condition, String message) {
		assertions++;
		if (!condition) throw new AssertionError("OutOfShotVerification: " + message);
	}
}
