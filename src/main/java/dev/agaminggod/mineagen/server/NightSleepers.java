package dev.agaminggod.mineagen.server;

import java.util.List;
import java.util.function.Predicate;

/**
 * Who the world waits for before a night is slept through. Minecraft counts every player in it, and a bot is one to
 * Minecraft, so one bot at work kept the night for everybody. With players.nightIsPeoples only the people count, awake or
 * asleep, by the server's own rule (playersSleepingPercentage). Where there is no person the bots count as before.
 */
public final class NightSleepers {
	private NightSleepers() {
	}

	public static boolean on() {
		return Switches.get("players.nightIsPeoples");
	}

	/** The players without the bots; the list itself when nobody else is in it. */
	public static <P> List<P> people(List<P> players, Predicate<P> bot, Predicate<P> spectator) {
		List<P> people = players.stream().filter(player -> !bot.test(player)).toList();
		return people.stream().allMatch(spectator) ? players : people;
	}
}
