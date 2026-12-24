package dev.agaminggod.mineagen.server.runtime.reflex;

/** body.tridentBeat without a server: when in a drowned's throwing beat the shield is up. */
public final class TridentBeatVerification {
	private static int assertions;

	private TridentBeatVerification() {
	}

	public static int verify() {
		assertions = 0;
		check(!dev.agaminggod.mineagen.server.Switches.get("body.tridentBeat"), "off by default");
		for (int ticks = 0; ticks < TridentBeat.BEAT - TridentBeat.RAISE_BEFORE; ticks++) check(!TridentBeat.due(ticks), "a trident just lifted leaves the hands free, tick " + ticks);
		// Vanilla: the goal's first tick sets the count to 40, so the throws come 41, 81, 121 ticks after the lift.
		for (int thrown : new int[]{41, 81, 121}) {
			for (int before = 0; before <= 10; before++) check(TridentBeat.due(thrown - before), "up and turned before the throw at " + thrown);
			check(!TridentBeat.due(thrown + 10) && !TridentBeat.due(thrown + 20), "down between two throws");
		}
		check(TridentBeat.due(3 * 41) && TridentBeat.due(3 * 41 - 10), "two throws missed for want of sight shift the beat by two ticks");
		int up = 0, longest = 0;
		for (int ticks = 0; ticks < 400; ticks++) longest = Math.max(longest, up = TridentBeat.due(ticks) ? up + 1 : 0);
		check(longest <= 17, "one thrower always leaves a gap, so the shield never nears its 200-tick limit; longest " + longest);
		check(TridentBeat.RAISE_BEFORE >= 5 + 5, "time to raise the shield and to turn");
		return assertions;
	}

	private static void check(boolean condition, String message) {
		assertions++;
		if (!condition) throw new AssertionError(message);
	}
}
