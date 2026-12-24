package dev.agaminggod.mineagen.server.runtime.reflex;

import com.google.gson.JsonParser;
import dev.agaminggod.mineagen.protocol.ActionType;
import java.util.List;
import net.minecraft.world.phys.Vec3;

/**
 * With no shield in hand the dodge strafes across a drawn bow's shot line, alternates sides per draw, refuses unsafe
 * footing, sleeps with a shield in hand and stands aside for cover, escape, flight and fights.
 */
public final class ArrowDodgeVerification {
	private static int assertions;

	private ArrowDodgeVerification() {
	}

	public static void main(String[] args) {
		System.out.println("PASS: " + verify() + " arrow dodge assertions");
	}

	public static int verify() {
		assertions = 0;
		headingIsSquareAcrossTheShotLine();
		newDrawKeepsTheRunningSide();
		sidesAlternatePerDraw();
		unsafeFootingIsRefused();
		sleepsWithAShieldInHand();
		defaultRuleIsAHold();
		standsAsideForWhatMovesTheBody();
		givesWayToEmergencyCover();
		shelterHoldsTheBackOffRules();
		airComesBeforeTheStand();
		return assertions;
	}

	/** reflex.airFirst: under water with air running down the body goes up; a swim on a walk is not held for a mob out of reach. */
	private static void airComesBeforeTheStand() {
		AirFirst.Call low = AirFirst.judge(true, false, () -> true);
		check(low.up() && low.aside(), "attacked under water, short of air and a way up known: up, even from a mob in reach and off a dig");
		check(!AirFirst.judge(false, false, () -> true).aside(), "air enough, or no way up known: the stand stays");
		check(AirFirst.judge(false, true, () -> false).aside() && !AirFirst.judge(false, true, () -> false).up(), "a swimming walk is not held for a drowned out of reach");
		check(!AirFirst.judge(false, true, () -> true).aside(), "one in sword reach is fought");
		check(!AirFirst.judge(false, false, () -> false).aside(), "standing in shallow water, or no walk: as before");
		check(!AirFirst.walks(null), "between orders there is no walk, and asking must not fail: a failure here stops every reflex");
		check(AirFirst.walks(dev.agaminggod.mineagen.protocol.ActionType.TRAVEL_TO) && !AirFirst.walks(dev.agaminggod.mineagen.protocol.ActionType.DIG_TO), "a walk is one, a dig is not");
	}

	private static void headingIsSquareAcrossTheShotLine() {
		Vec3 body = Vec3.ZERO;
		// Shooter due south (+z): facing it is yaw 0; the steps across are due west (90) and due east (-90).
		check(near(ReflexActions.Dodge.sideYaw(body, new Vec3(0.0D, 0.0D, 10.0D), 1), 90.0F), "side +1 of a shooter to the south is west");
		check(near(ReflexActions.Dodge.sideYaw(body, new Vec3(0.0D, 0.0D, 10.0D), -1), -90.0F), "side -1 is east");
		for (double angle = 0.0D; angle < 360.0D; angle += 37.0D) {
			Vec3 shooter = new Vec3(Math.cos(Math.toRadians(angle)) * 10.0D, 0.0D, Math.sin(Math.toRadians(angle)) * 10.0D);
			for (int side : new int[]{1, -1}) {
				double yaw = Math.toRadians(ReflexActions.Dodge.sideYaw(body, shooter, side));
				Vec3 step = new Vec3(-Math.sin(yaw), 0.0D, Math.cos(yaw));
				check(Math.abs(step.dot(shooter.normalize())) < 1.0E-4D, "the step is perpendicular to the shooter line at " + angle);
			}
		}
	}

	private static void newDrawKeepsTheRunningSide() {
		Vec3 body = Vec3.ZERO, south = new Vec3(0.0D, 0.0D, 10.0D);
		// Shooter due south: side +1 steps west (-x), side -1 east (+x).
		check(ReflexActions.Dodge.continuingSide(body, south, new Vec3(-0.12D, 0.0D, 0.0D), -1) == 1, "running west: the new draw keeps west");
		check(ReflexActions.Dodge.continuingSide(body, south, new Vec3(0.12D, 0.0D, 0.0D), 1) == -1, "running east: the new draw keeps east");
		check(ReflexActions.Dodge.continuingSide(body, south, new Vec3(-0.09D, 0.0D, 0.09D), -1) == 1, "running south-west: the side nearer that run");
		check(ReflexActions.Dodge.continuingSide(body, south, new Vec3(0.01D, 0.0D, 0.0D), -1) == -1, "standing: the alternating side");
	}

	private static void sidesAlternatePerDraw() {
		check(ReflexActions.Dodge.nextSide(0) == 1 && ReflexActions.Dodge.nextSide(1) == -1 && ReflexActions.Dodge.nextSide(-1) == 1,
				"each draw takes the other side");
		ReflexActions.Dodge.Answer first = ReflexActions.Dodge.answer(null, 7, 100L);
		check(first.side() == 1, "the first draw takes side +1");
		check(ReflexActions.Dodge.answer(first, 7, 100L) == first && ReflexActions.Dodge.answer(first, 7, 101L) == first,
				"the same draw keeps its side, however many dodges (the rule's, defend's) read it");
		ReflexActions.Dodge.Answer again = ReflexActions.Dodge.answer(first, 7, 160L);
		check(again.side() == -1, "the same skeleton drawing again is met on the other side");
		check(ReflexActions.Dodge.answer(again, 8, 162L).side() == 1, "a second skeleton's draw is a new draw too");
		// A loaded crossbow has no draw start: its hold keeps the side while a shot was seen coming in the last moments.
		ReflexActions.Dodge.Answer bolt = ReflexActions.Dodge.held(again, 9, 300L, Long.MIN_VALUE / 2);
		check(bolt.side() == 1 && bolt.shooterId() == 9, "a crossbow's loaded hold first seen is a new shot");
		check(ReflexActions.Dodge.held(bolt, 9, 310L, 309L) == bolt, "the same hold keeps its side tick to tick");
		check(ReflexActions.Dodge.held(bolt, 9, 345L, 320L).side() == -1, "after the reload gap the next loaded hold takes the other side");
	}

	private static void unsafeFootingIsRefused() {
		check(ReflexActions.Dodge.chooseSide(1, side -> true) == 1, "both sides safe: the chosen one");
		check(ReflexActions.Dodge.chooseSide(1, side -> side == -1) == -1, "a drop or lava on the chosen side: the other side");
		check(ReflexActions.Dodge.chooseSide(-1, side -> false) == 0, "neither side safe: stand");
		check(ReflexActions.Dodge.chooseSide(1, side -> side == -1, side -> true) == -1,
				"a side that keeps the knockback margin beats one along a lava edge or drop");
		check(ReflexActions.Dodge.chooseSide(1, side -> false, side -> side == 1) == 1, "with no margin either way, plain safe footing");
		check(ReflexActions.Dodge.MAX_DROP == 1, "a dodge never steps down more than one block");
	}

	private static void sleepsWithAShieldInHand() {
		ReflexSpec.Rule dodge = rule("default-arrow-dodge");
		ReflexActions.Held shield = new ReflexActions.Held("minecraft:shield", false, false);
		ReflexActions.Held sword = new ReflexActions.Held("minecraft:iron_sword", false, false);
		java.util.function.IntFunction<ReflexActions.Held> empty = slot -> ReflexActions.Held.EMPTY;
		check(ReflexActions.lacks(dodge.action(), empty, 0, shield) != null && dodge.sleepsWithoutItem(ReflexActions.lacks(dodge.action(), empty, 0, shield)),
				"an offhand shield puts the dodge to sleep");
		check(ReflexActions.lacks(dodge.action(), slot -> slot == 0 ? shield : ReflexActions.Held.EMPTY, 0, ReflexActions.Held.EMPTY) != null,
				"a shield in the main hand puts it to sleep");
		check(ReflexActions.lacks(dodge.action(), slot -> sword, 0, ReflexActions.Held.EMPTY) == null, "no shield in either hand: it is armed");
		check(ReflexActions.lacks(rule("default-arrow").action(), slot -> sword, 0, ReflexActions.Held.EMPTY) != null,
				"and the arrow shield sleeps then, so exactly one of the two answers a draw");
	}

	private static void defaultRuleIsAHold() {
		ReflexSpec.Rule dodge = rule("default-arrow-dodge");
		ReflexSpec.Condition when = dodge.when().getFirst();
		check("incoming_projectile".equals(when.type()) && when.flag("drawn") && when.number("withinS", 0.0D) == 0.6D,
				"it answers the same drawn bow as the arrow shield");
		check(dodge.priority() == 6 && dodge.maxMs() == 10_000L, "priority 6 with a 10 s hold");
		check(dodge.priority() < rule("default-retreat").priority(), "the low-health retreat preempts a dodge mid-volley");
		check(dodge.priority() > rule("default-defend").priority(), "a draw takes the body from defend's stand");
		ReflexActions.Dodge behaviour = new ReflexActions.Dodge();
		check(behaviour.holdsWhileTrue() && behaviour.doneAtMaxS(), "it holds through a volley and its maxS ends it done, not failed");
		check(!behaviour.settled(), "a dodge starts unsettled: only its between-shots watch lets a lower rule in");
		// Skeletons draw 20 ticks after a 20-40 tick interval: a 30-tick grace joins a volley into one firing, so two of them
		// fire it at most about once per 2 s, under the 40-a-minute limit that would switch it off.
		check(ReflexActions.Dodge.GRACE_TICKS >= 20L && 60.0D * 20.0D / (ReflexActions.Dodge.GRACE_TICKS + ReflexSensors.DRAW_RAISE_TICKS) < ReflexScheduler.MAX_FIRINGS_PER_MINUTE,
				"a volley cannot cross the firing-rate limit");
		// The draw holds the condition (and the strafe) to release at tick 20; the strafe then runs on through the arrow's
		// flight, about half a second at a skeleton's 10-15 blocks.
		check(ReflexActions.Dodge.MOVE_AFTER_TICKS >= 10, "the strafe runs past the release");
	}

	private static void standsAsideForWhatMovesTheBody() {
		ReflexSpec.Rule dodge = rule("default-arrow-dodge");
		ReflexSpec.Rule arrow = rule("default-arrow");
		for (ActionType fight : new ActionType[]{ActionType.FIGHT_TARGET, ActionType.FIGHT_UNTIL, ActionType.FLEE_FROM, ActionType.USE_RANGED}) {
			check(ReflexEngine.dodgeStandsAside(dodge, fight, false, false), "it stands aside for " + fight.wireName());
		}
		check(ReflexEngine.dodgeStandsAside(dodge, ActionType.ESCAPE, true, false), "for an escape walking to cover from a shooter");
		check(ReflexEngine.dodgeStandsAside(dodge, null, false, true), "for a firing that runs or hides");
		check(!ReflexEngine.dodgeStandsAside(dodge, null, false, false), "an idle body dodges");
		check(!ReflexEngine.dodgeStandsAside(arrow, ActionType.FIGHT_TARGET, true, true), "the gate is the dodge's alone");
		check(ReflexEngine.firingMovesBody(new ReflexActions.TakeCover(8, true)), "take_cover moves the body");
		check(ReflexEngine.firingMovesBody(new ReflexActions.SprintAway(8.0D)), "sprint_away moves the body");
		check(!ReflexEngine.firingMovesBody(new ReflexActions.Defend()), "a defend standing its ground does not");
		check(ReflexActions.Dodge.MOVE_AFTER_TICKS < 25, "a crossbow's 25-tick reload ends one loaded hold before the next");
		check(!ReflexEngine.firingMovesBody(null), "nothing running does not");
	}

	private static void givesWayToEmergencyCover() {
		List<ReflexSpec.Rule> rules;
		try {
			rules = ReflexSpec.parseRules(JsonParser.parseString(java.nio.file.Files.readString(
					java.nio.file.Path.of("src/test/resources/default-reflex-rules.json"))).getAsJsonArray());
		} catch (java.io.IOException failure) {
			throw new java.io.UncheckedIOException(failure);
		}
		ReflexScheduler.Sense on = new ReflexScheduler.Sense(true, false);
		ReflexScheduler.ActionStatus running = ReflexScheduler.ActionStatus.RUNNING;
		for (String cover : List.of("default-cover", "default-blaze-cover")) {
			ReflexScheduler scheduler = new ReflexScheduler();
			scheduler.replace(rules, 0L);
			check("default-arrow-dodge".equals(scheduler.step(0L, java.util.Map.of("default-arrow-dodge", on), running, "", true).started()), "a draw starts the dodge");
			java.util.Map<String, ReflexScheduler.Sense> both = java.util.Map.of("default-arrow-dodge", on, cover, on);
			check(!scheduler.step(1L, both, running, "", true).changed(), cover + " at the dodge's own priority cannot preempt it alone");
			check(scheduler.anyReady("take_cover", 2L), cover + "'s edge is still pending");
			ReflexActions.Dodge dodge = new ReflexActions.Dodge();
			scheduler.settled(ReflexEngine.dodgeGivesWayToCover(dodge, scheduler.anyReady("take_cover", 2L)));
			ReflexScheduler.Decision decision = scheduler.step(2L, both, running, "", true);
			check(cover.equals(decision.started()) && decision.endOutcome() == ReflexScheduler.Outcome.PREEMPTED,
					"the dodge gives way to " + cover + " once it is due");
		}
		check(!ReflexEngine.dodgeGivesWayToCover(new ReflexActions.Defend(), true), "only a dodge gives way this way");
		check(!ReflexEngine.dodgeGivesWayToCover(new ReflexActions.Dodge(), false), "with no cover due the dodge keeps its draw");
	}

	private static boolean near(float a, float b) {
		return Math.abs(net.minecraft.util.Mth.wrapDegrees(a - b)) < 1.0E-3F;
	}

	private static ReflexSpec.Rule rule(String id) {
		try {
			List<ReflexSpec.Rule> rules = ReflexSpec.parseRules(JsonParser.parseString(java.nio.file.Files.readString(
					java.nio.file.Path.of("src/test/resources/default-reflex-rules.json"))).getAsJsonArray());
			return rules.stream().filter(rule -> rule.id().equals(id)).findFirst().orElseThrow();
		} catch (java.io.IOException failure) {
			throw new java.io.UncheckedIOException(failure);
		}
	}

	/**
	 * In its own walls against a shooter, the low-health retreat and cover rules, the dodge and the arrow shield do not take
	 * the body; hazard flinches and defend (which roofs the cell) still do.
	 */
	private static void shelterHoldsTheBackOffRules() {
		ReflexScheduler scheduler = new ReflexScheduler();
		for (String id : List.of("default-retreat", "default-cover", "default-blaze-cover", "default-arrow-dodge", "default-arrow")) {
			check(!ReflexEngine.shelterGate(scheduler, rule(id), true, true), id + " waits while the body is in its own walls");
			check(ReflexEngine.shelterGate(scheduler, rule(id), true, false), id + " fires as before outside them");
		}
		for (String id : List.of("default-defend", "default-creeper", "default-lava", "default-air", "default-fire")) {
			check(ReflexEngine.shelterGate(scheduler, rule(id), true, true), id + " still fires in the walls");
		}
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError("ArrowDodgeVerification: " + message);
		assertions++;
	}
}
