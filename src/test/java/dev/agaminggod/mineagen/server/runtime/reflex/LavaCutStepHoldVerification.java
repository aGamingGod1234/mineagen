package dev.agaminggod.mineagen.server.runtime.reflex;

import com.google.gson.JsonParser;
import java.util.List;
import java.util.Map;

/**
 * reflex.lavaCutStep's hold: a model order that arrives while the lava escape runs waits until the run ends, also on the
 * ticks a swimming body bobs clear of the lava (in the recorded portal-pool deaths that one-tick bob let the order take the
 * body back into the pool). With the switch off (its A/B arm) the bob still hands the order the body, as on main before it.
 */
public final class LavaCutStepHoldVerification {
	private static final ReflexScheduler.ActionStatus RUNNING = ReflexScheduler.ActionStatus.RUNNING;
	private static final String LAVA = "default-lava";
	private static final String PROPERTY = "mineagen.reflex.lavaCutStep";
	private static int assertions;

	private LavaCutStepHoldVerification() {
	}

	public static void main(String[] args) {
		System.out.println("PASS: " + verify() + " lava cut-step hold assertions");
	}

	public static int verify() {
		assertions = 0;
		String before = System.getProperty(PROPERTY);
		try {
			System.clearProperty(PROPERTY);
			if (System.getenv("MINEAGEN_REFLEX_LAVA_CUT_STEP") == null) {
				check(ReflexActions.LeaveFire.cutStepEnabled(), "the switch is on by default");
				orderWaitsThroughABobUntilTheRunEnds();
				orderWaitsThroughATimeoutStillInLava();
				System.setProperty(PROPERTY, "false");
				check(!ReflexActions.LeaveFire.cutStepEnabled(), "the switch reads off from its property");
				bobHandsTheOrderTheBodyWithTheSwitchOff();
			}
		} finally {
			if (before == null) System.clearProperty(PROPERTY);
			else System.setProperty(PROPERTY, before);
		}
		return assertions;
	}

	/** Main's behaviour: the body bobs clear for a tick and an order arriving then takes it. */
	private static void bobHandsTheOrderTheBodyWithTheSwitchOff() {
		ReflexScheduler scheduler = lavaScheduler();
		check(LAVA.equals(step(scheduler, 1L, true, RUNNING).started()), "off: the lava escape fires");
		check(scheduler.yield(2L).ended() == null, "off: an order waits while the body is in lava");
		ReflexScheduler.Decision bob = step(scheduler, 3L, false, RUNNING);
		check(bob.endOutcome() == ReflexScheduler.Outcome.YIELDED && scheduler.deferredYielded(), "off: a bob clear of the lava hands the waiting order the body");
	}

	private static void orderWaitsThroughABobUntilTheRunEnds() {
		ReflexScheduler scheduler = lavaScheduler();
		check(LAVA.equals(step(scheduler, 1L, true, RUNNING).started()), "on: the lava escape fires");
		check(scheduler.yield(2L).ended() == null, "on: an order waits while the body is in lava");
		for (long tick = 3L; tick < 12L; tick++) {
			boolean bob = tick % 3L == 0L;
			check(!step(scheduler, tick, !bob, RUNNING).changed() && !scheduler.deferredYielded(), "on: tick " + tick + (bob ? " (bob)" : "") + ": the run keeps the body");
			check(scheduler.yield(tick).ended() == null && scheduler.current() != null, "on: tick " + tick + ": a fresh order still waits");
		}
		ReflexScheduler.Decision out = step(scheduler, 12L, false, ReflexScheduler.ActionStatus.DONE, "out of lava at 0,70,0");
		check(out.endOutcome() == ReflexScheduler.Outcome.DONE && scheduler.deferredYielded(), "on: out of the lava and done, the waiting order takes the body");
	}

	/** A run timed out still in lava refires; the order keeps waiting across the refire. */
	private static void orderWaitsThroughATimeoutStillInLava() {
		ReflexScheduler scheduler = lavaScheduler();
		step(scheduler, 1L, true, RUNNING);
		check(scheduler.yield(2L).ended() == null, "on: the order waits");
		long max = scheduler.current().maxTicks();
		ReflexScheduler.Decision timeout = step(scheduler, 1L + max, true, RUNNING);
		check(timeout.endOutcome() == ReflexScheduler.Outcome.TIMEOUT && !scheduler.deferredYielded(), "on: a timeout still in lava does not hand the order the body");
		check(scheduler.current() != null || LAVA.equals(timeout.started())
				|| LAVA.equals(step(scheduler, 2L + max, true, RUNNING).started()), "on: the escape fires again while in lava");
		check(scheduler.yield(3L + max).ended() == null, "on: and the order still waits");
	}

	private static ReflexScheduler lavaScheduler() {
		List<ReflexSpec.Rule> defaults;
		try {
			defaults = ReflexSpec.parseRules(JsonParser.parseString(java.nio.file.Files.readString(
					java.nio.file.Path.of("src/test/resources/default-reflex-rules.json"))).getAsJsonArray());
		} catch (java.io.IOException failure) {
			throw new java.io.UncheckedIOException(failure);
		}
		ReflexSpec.Rule lava = defaults.stream().filter(rule -> rule.id().equals(LAVA)).findFirst().orElseThrow();
		check(ReflexScheduler.floor(lava), "default-lava is a floor");
		ReflexScheduler scheduler = new ReflexScheduler();
		scheduler.replace(List.of(lava), 0L);
		return scheduler;
	}

	private static ReflexScheduler.Decision step(ReflexScheduler scheduler, long now, boolean inLava, ReflexScheduler.ActionStatus status) {
		return step(scheduler, now, inLava, status, "");
	}

	private static ReflexScheduler.Decision step(ReflexScheduler scheduler, long now, boolean inLava, ReflexScheduler.ActionStatus status, String detail) {
		return scheduler.step(now, Map.of(LAVA, new ReflexScheduler.Sense(inLava, false)), status, detail, false);
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError("LavaCutStepHoldVerification: " + message);
		assertions++;
	}
}
