package dev.agaminggod.mineagen.server.runtime.controller;

/** dig.longTime and body.timeBack: which digs go on past their limit, and what a stop on the way gives back. */
public final class ExtraTimeVerification {
	private static int assertions;

	private ExtraTimeVerification() {
	}

	public static int verify() {
		assertions = 0;
		check(goesOn(300_000L, 100, 60, 10), "10 levels at 3 s a level are 30 s: it goes on");
		check(!goesOn(300_000L, 130, 60, 40), "40 levels at that pace are 120 s: it stops at its limit");
		check(!goesOn(60_000L, 20, 0, 20), "a dig that came no closer stops");
		check(!goesOn(5_000L, 9, 40, 5), "too short a look at its pace is no pace");

		DigOvertime slowed = new DigOvertime(0L, 100_000L);
		for (int tick = 0; tick < 2_000; tick++) slowed.digs(tick < 1_000 ? 50 - tick / 20 : 1);
		check(!slowed.goesOn(100_000L, true), "only the last 45 s of digging count, not a good start");

		DigOvertime dig = dug(100_000L, 33, 60, 1_980);
		check(dig.remaining(92_000L, 8_000L) == 98_000L, "a way out of water begun just before the limit has the extra time too");
		check(dig.goesOn(100_000L, true), "one level to go");
		check(new DigOvertime(0L, 12_000L).remaining(12_000L, 0L) == 36_000L, "a short limit gets three times itself, not 90 s");
		for (int tick = 0; tick < 300; tick++) dig.digs(1);
		check(dig.goesOn(115_000L, true), "a hard last block may take longer than the pace said");
		check(dig.goesOn(150_000L, true), "time out of the digging is not a stall");
		for (int tick = 0; tick < 200; tick++) dig.digs(1);
		check(!dig.goesOn(160_000L, true), "20 s of digging without coming closer end it");
		DigOvertime late = dug(100_000L, 33, 60, 1_980);
		check(late.goesOn(100_000L, true) && late.goesOn(189_999L, true) && !late.goesOn(190_000L, true), "never more than 90 s past the limit");

		DigOvertime flooded = dug(100_000L, 40, 60, 1_980);
		check(flooded.goesOn(100_000L, true) && flooded.goesOn(189_000L, false), "in its extra time a dig is not cut off on its way out of water");
		check(!flooded.goesOn(190_000L, false), "but the end holds there too");
		DigOvertime climbed = dug(100_000L, 40, 60, 1_980);
		check(climbed.goesOn(100_000L, false) && climbed.goesOn(110_000L, true), "how far the body climbed to get out does not count: the pace is judged by where it last dug");
		DigOvertime given = new DigOvertime(5_000L, 52_000L);
		given.goesOnFrom(new DigOvertime(0L, 12_000L));
		check(given.remaining(50_000L, 7_000L) == 7_000L, "a short order's time given back is there for the way out of water too");

		DigOvertime broke = dug(100_000L, 160, 20, 2_000);
		check(broke.goesOn(100_000L, true), "60 to go at one a second");
		int second = 0;
		while (second < 90 && broke.goesOn(100_000L + second * 1_000L, true)) {
			for (int tick = 0; tick < 20; tick++) broke.digs(60 - second / 19);
			second++;
		}
		check(second >= 10 && second <= 30, "its pickaxe broke and the pace fell to one in 19 s: it ends soon, not after 90 s, was " + second);

		check(CarryOnRules.meetsMob(0, 3_000L, true) && !CarryOnRules.meetsMob(0, 2_999L, true) && !CarryOnRules.meetsMob(0, -40_000L, true),
				"in its extra time a dig lets no mob come that nobody will fight");
		check(CarryOnRules.meetsMob(0, 0L, false) && !CarryOnRules.meetsMob(CarryOnRules.MAX_FIGHTS, 60_000L, true), "without dig.longTime only the fights count");

		DigOvertime before = dug(100_000L, 38, 60, 1_800), after = new DigOvertime(100_000L, 60_000L);
		check(!after.goesOn(160_000L, true), "begun again with nothing dug yet it knows no pace");
		after.goesOnFrom(before);
		check(after.goesOn(160_000L, true) && !after.goesOn(190_000L, true), "begun again it keeps its pace, and the minute it got back is not given twice");

		TimeBack off = new TimeBack(false);
		off.stops(1_000L);
		check(off.given(50_000L) == 0L && off.most() == 0L, "off: a stop costs the order its time");
		TimeBack back = new TimeBack(true);
		check(back.given(5_000L) == 0L, "nothing to give back before a stop");
		back.stops(10_000L);
		back.stops(20_000L);
		check(back.given(30_000L) == 20_000L, "a second danger during a stop does not start the clock again");
		back.goesOn(35_000L);
		check(back.given(90_000L) == 25_000L, "once the order goes on its own time runs");
		back.stops(100_000L);
		check(back.given(110_000L) == 35_000L && back.given(300_000L) == TimeBack.MOST_MS, "stops add up, to 60 s an order");
		back.goesOn(300_000L);
		check(back.given(400_000L) == TimeBack.MOST_MS, "and stay there");
		return assertions;
	}

	/** Asked at its limit: a dig that came one closer every {@code ticksEach} ticks (never at 0), with {@code toGo} left. */
	private static boolean goesOn(long timeoutMs, int from, int ticksEach, int toGo) {
		DigOvertime dig = new DigOvertime(0L, timeoutMs);
		int ticks = (int) (timeoutMs / 50L);
		for (int tick = 0; tick < ticks; tick++) dig.digs(ticksEach == 0 ? toGo : toGo + (ticks - 1 - tick) / ticksEach);
		check(ticksEach == 0 || from >= toGo, "the case is sane");
		return dig.goesOn(timeoutMs, true);
	}

	private static DigOvertime dug(long limitAt, int from, int ticksEach, int ticks) {
		DigOvertime dig = new DigOvertime(0L, limitAt);
		for (int tick = 0; tick < ticks; tick++) dig.digs(from - tick / ticksEach);
		return dig;
	}

	private static void check(boolean condition, String label) {
		if (!condition) throw new AssertionError(label);
		assertions++;
	}
}
