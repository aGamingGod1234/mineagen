package dev.agaminggod.mineagen.server.runtime.input;

import static dev.agaminggod.mineagen.verification.Verify.check;

/** Only a block that breaks at the first touch starts without the pause after the last one. */
public final class DigPauseVerification {
	private DigPauseVerification() { }

	public static int verify() {
		check(!DigPause.enabled(), "off by default");
		check(!DigPause.firstTouch(0.99F), "a block that takes two ticks waits out the pause");
		check(DigPause.firstTouch(1.0F), "a block that breaks at once does not");
		return 3;
	}
}
