package dev.agaminggod.mineagen.server.perception;

import static dev.agaminggod.mineagen.verification.Verify.assertTrue;

import dev.agaminggod.mineagen.agent.AgentId;
import dev.agaminggod.mineagen.agent.AgentLifecycleState;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;

/** A bot counts as still only while its body is safe and nothing about it, near it or said to it has changed for a while. */
public final class IdleStillnessVerification {
	private static final AgentId BOT = AgentId.parse("00000000-0000-0000-0000-0000000000a1");
	private static final Object WORLD = new Object();
	private static int checks;

	private IdleStillnessVerification() {
	}

	public static int verify() {
		checks = 0;
		IdleStillness fresh = new IdleStillness();
		int firstStill = -1;
		for (int tick = 0; tick < 200 && firstStill < 0; tick++) {
			fresh.sample(BOT, body(), 1L, tick);
			if (fresh.still().contains(BOT)) firstStill = tick;
		}
		check(firstStill == IdleStillness.STILL_TICKS, "a new body is still after " + IdleStillness.STILL_TICKS + " ticks, not " + firstStill);

		change("hit", state(19, 20, 5, false, 0L, null));
		change("a hunger point lost", state(20, 19, 5, false, 0L, null));
		check(IdleStillness.steady(raw(20, 20, 5, false, 0L, null)).equals(IdleStillness.steady(raw(20, 20, 6, false, 0L, null))),
				"saturation creeping up on Peaceful is not a change");
		change("chat or a title heard", state(20, 20, 5, false, 1L, null));
		change("a drop ahead", state(20, 20, 5, false, 0L, "4"));
		change("moved", b -> copy(b, WORLD, 0.01D, 0.0F, 0, Set.of(), Set.of()));
		change("turned", b -> copy(b, WORLD, 0.0D, 1.0F, 0, Set.of(), Set.of()));
		change("another world", b -> copy(b, new Object(), 0.0D, 0.0F, 0, Set.of(), Set.of()));
		change("another item in hand", b -> copy(b, WORLD, 0.0D, 0.0F, 1, Set.of(), Set.of()));
		change("a new effect", b -> copy(b, WORLD, 0.0D, 0.0F, 0, Set.of("speed"), Set.of()));
		change("somebody walked up", b -> copy(b, WORLD, 0.0D, 0.0F, 0, Set.of(), Set.of(UUID.randomUUID())));

		IdleStillness ground = settled();
		ground.sample(BOT, body(), 2L, 1_000L);
		check(!ground.still().contains(BOT), "a block change near the body ends the rest the same tick");
		for (int tick = 1; tick < IdleStillness.GROUND_TICKS; tick++) ground.sample(BOT, body(), 2L, 1_000L + tick);
		check(!ground.still().contains(BOT), "and keeps it off for longer than one step of flowing lava");
		ground.sample(BOT, body(), 2L, 1_000L + IdleStillness.GROUND_TICKS);
		check(ground.still().contains(BOT), "then the bot is still again");

		IdleStillness unsafe = settled();
		unsafe.sample(BOT, null, 1L, 1_000L);
		check(!unsafe.still().contains(BOT), "an unsafe body is never still");
		unsafe.sample(BOT, body(), 1L, 1_001L);
		check(!unsafe.still().contains(BOT), "and starts its wait again once safe");

		IdleStillness spoken = settled();
		spoken.stir(BOT, IdleStillness.TALK_TICKS);
		check(!spoken.still().contains(BOT), "a message ends the rest at once, before the next tick");
		spoken.stir(BOT, IdleStillness.STILL_TICKS);
		for (int tick = 1_000; tick < 999 + IdleStillness.TALK_TICKS; tick++) spoken.sample(BOT, body(), 1L, tick);
		check(!spoken.still().contains(BOT), "a later, shorter reason does not cut the longer wait");
		spoken.sample(BOT, body(), 1L, 999L + IdleStillness.TALK_TICKS);
		check(spoken.still().contains(BOT), "the bot rests again after it");

		IdleStillness busy = settled();
		busy.stir(BOT, IdleStillness.TALK_TICKS);
		busy.sample(BOT, null, 0L, 1_000L);
		for (int tick = 1_001; tick < 1_200; tick++) busy.sample(BOT, body(), 1L, tick);
		check(!busy.still().contains(BOT), "danger in between does not cut short the wait after a message");

		for (AgentLifecycleState state : AgentLifecycleState.values()) {
			boolean parked = Set.of("IDLE", "PAUSED", "COMPLETED", "ERROR").contains(state.name());
			check(state.isParked() == parked, state + " has " + (parked ? "no task" : "work or no body"));
		}
		return checks;
	}

	private static void change(String what, UnaryOperator<IdleStillness.Body> edit) {
		IdleStillness stillness = settled();
		stillness.sample(BOT, edit.apply(body()), 1L, 1_000L);
		check(!stillness.still().contains(BOT), what + " ends the rest the same tick");
	}

	private static IdleStillness settled() {
		IdleStillness stillness = new IdleStillness();
		for (int tick = 0; tick < 1_000; tick++) stillness.sample(BOT, body(), 1L, tick);
		check(stillness.still().contains(BOT), "a body that stood still rests");
		return stillness;
	}

	private static IdleStillness.Body body() {
		return new IdleStillness.Body(raw(20, 20, 5, false, 0L, null), WORLD, 0.0D, 64.0D, 0.0D, 0.0F, 0.0F, 0, Set.of(), Set.of());
	}

	private static UnaryOperator<IdleStillness.Body> state(double health, int food, double saturation, boolean fire, long heard, String drop) {
		return b -> new IdleStillness.Body(raw(health, food, saturation, fire, heard, drop), b.level(), b.x(), b.y(), b.z(), b.yaw(), b.pitch(), b.slot(), b.effects(), b.people());
	}

	private static IdleStillness.Body copy(IdleStillness.Body b, Object level, double x, float yaw, int slot, Set<Object> effects, Set<UUID> people) {
		return new IdleStillness.Body(b.state(), level, x, b.y(), b.z(), yaw, b.pitch(), slot, effects, people);
	}

	private static ServerObservationCollector.RawPlayerState raw(double health, int food, double saturation, boolean fire, long heard, String drop) {
		return new ServerObservationCollector.RawPlayerState(health, food, saturation, fire, false, 300, false, true, 0.0D, null, heard, Set.of(), 0, drop);
	}

	private static void check(boolean ok, String message) {
		checks++;
		assertTrue(ok, message);
	}
}
