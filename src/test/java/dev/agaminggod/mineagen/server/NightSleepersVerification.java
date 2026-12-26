package dev.agaminggod.mineagen.server;

import static dev.agaminggod.mineagen.verification.Verify.check;

import java.util.List;

/** Names stand for players: bots begin with "bot", spectators with "watcher". */
public final class NightSleepersVerification {
	private NightSleepersVerification() {
	}

	public static int verify() {
		check(Switches.get("players.nightIsPeoples"), "the rule is on as shipped");
		check(people("ann", "bot-1", "ben", "bot-2").equals(List.of("ann", "ben")), "bots are not waited for, people are, in the same order");
		check(people("ann", "watcher").equals(List.of("ann", "watcher")), "without a bot nothing changes");
		check(people("bot-1", "bot-2").equals(List.of("bot-1", "bot-2")), "bots alone in a world count as before");
		check(people("watcher", "bot-1").equals(List.of("watcher", "bot-1")), "a spectator is nobody who could sleep");
		check(people().isEmpty(), "an empty world stays empty");
		return 6;
	}

	private static List<String> people(String... players) {
		return NightSleepers.people(List.of(players), name -> name.startsWith("bot"), name -> name.startsWith("watcher"));
	}
}
