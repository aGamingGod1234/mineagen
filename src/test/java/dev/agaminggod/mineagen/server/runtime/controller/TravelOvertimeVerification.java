package dev.agaminggod.mineagen.server.runtime.controller;

/** When a trip out of time goes on: near and still closing in, never when it stands, turns away or is too far off. */
public final class TravelOvertimeVerification {
	private static int assertions;

	private TravelOvertimeVerification() {
	}

	public static int verify() {
		assertions = 0;
		check(goesOn(30_000L, 30.0D, 0.6D), "12 blocks to go at 0.6 a second are 20 s, inside the 30 s again");
		check(!goesOn(30_000L, 60.0D, 0.6D), "42 blocks to go at that pace are not");
		check(!goesOn(30_000L, 4.0D, 0.0D), "a trip standing 4 blocks off stops at its limit");
		check(!goesOn(30_000L, 4.0D, -0.5D), "and so does one going away");
		check(goesOn(30_000L, 8.0D, 0.07D) && !goesOn(30_000L, 12.0D, 0.07D), "the last 6 blocks of a tunnel may be slow, farther off not");
		check(goesOn(10_000L, 20.0D, 1.0D), "a 10 s limit gets 20 s more");
		check(!goesOn(300_000L, 350.0D, 1.0D), "a long limit gets no more than 40 s");
		TravelOvertime trip = new TravelOvertime(0L, 10_000L);
		for (long now = 0L; now <= 29_000L; now += 50L) trip.observe(now, 30.0D - now / 1_000.0D);
		check(trip.goesOn(29_000L, 1.0D, 0.5D) && !trip.goesOn(30_000L, 0.5D, 0.1D), "the extra time ends");
		TravelOvertime rest = new TravelOvertime(20_000L, 63_000L, 29_500L);
		for (long now = 20_000L; now <= 112_000L; now += 50L) rest.observe(now, 200.0D - now / 1_000.0D);
		check(rest.goesOn(112_000L, 88.0D, 0.5D) && !rest.goesOn(112_500L, 87.5D, 0.1D), "what is left of an order ends no later than the whole order would");
		TravelOvertime stuck = new TravelOvertime(0L, 60_000L);
		for (long now = 0L; now <= 60_000L; now += 50L) stuck.observe(now, now < 40_000L ? 50.0D - now / 1_000.0D : 10.0D);
		check(!stuck.goesOn(60_000L, 10.0D, 8.0D), "only the last 15 s count, not a good start");
		for (long requested : new long[] {1_000L, 10_000L, 60_000L, 80_000L, 83_000L, 90_000L, 120_000L, 300_000L, 600_000L})
			check(TravelOvertime.extraMs(requested) >= 20_000L && (requested + TravelOvertime.extraMs(requested)) * 1.1D < Math.max(125_000L, requested + Math.max(30_000L, requested / 2)), "with a tenth to spare inside the coordinator's wait for " + requested);
		String property = "mineagen.travel.overtime", before = System.getProperty(property);
		try {
			System.setProperty(property, "true");
			check(!walk().takesLonger(), "a walk inside a rest or an escape keeps to its limit");
			check(walk().mayTakeLonger().takesLonger(), "a travel_to may take longer");
			System.setProperty(property, "false");
			check(!walk().mayTakeLonger().takesLonger(), "off: none may");
		} finally {
			if (before == null) System.clearProperty(property);
			else System.setProperty(property, before);
		}
		return assertions;
	}

	private static ServerTravelController walk() {
		return new ServerTravelController(40.5D, Double.NaN, 0.5D, 1.0D, 5_000L, false, null, null, (body, at) -> true, 0L);
	}

	/** A trip of {@code timeoutMs} that comes {@code pace} blocks a second closer and is asked at its limit, {@code from} blocks off at the start. */
	private static boolean goesOn(long timeoutMs, double from, double pace) {
		TravelOvertime trip = new TravelOvertime(0L, timeoutMs);
		double left = from;
		for (long now = 0L; now <= timeoutMs; now += 50L) trip.observe(now, left = from - pace * now / 1_000.0D);
		return trip.goesOn(timeoutMs, left, left);
	}

	private static void check(boolean condition, String message) {
		assertions++;
		if (!condition) throw new AssertionError(message);
	}
}
