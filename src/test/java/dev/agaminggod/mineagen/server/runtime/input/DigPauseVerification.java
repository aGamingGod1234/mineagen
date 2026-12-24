package dev.agaminggod.mineagen.server.runtime.input;

import static dev.agaminggod.mineagen.verification.Verify.check;

/** Only a block that breaks at the first touch starts without the pause after the last one. */
public final class DigPauseVerification {
	private DigPauseVerification() { }

	public static int verify() {
		check(!DigPause.enabled(), "off by default");
		check(!DigPause.dropped(false, 0.99F), "a block that takes two ticks waits out the pause");
		check(DigPause.dropped(false, 1.0F), "a block that breaks at once does not");
		check(DigPause.dropped(true, 0.01F), "in creative every block breaks at once");
		return 4;
	}
}
