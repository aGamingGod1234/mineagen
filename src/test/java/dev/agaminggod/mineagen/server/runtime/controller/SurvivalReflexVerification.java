package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;
public final class SurvivalReflexVerification {
	private SurvivalReflexVerification() {
	}

	public static int verify() {
		assertTrue(classIsAbsent("dev.agaminggod.mineagen.server.runtime.controller.DamageReplanSignal"),
				"health changes must not expose a server-side replan or stop classifier");
		return 1;
	}

	private static boolean classIsAbsent(String name) {
		try {
			Class.forName(name);
			return false;
		} catch (ClassNotFoundException expected) {
			return true;
		}
	}

}
