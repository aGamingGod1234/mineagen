package dev.agaminggod.mineagen.server.runtime.reflex;

import static dev.agaminggod.mineagen.verification.Verify.check;

/**
 * A reflex still building a wall-in round the body is not torn down by a reissued survival/walk order: the walls complete
 * first, then the owed walk is paid. In #395 the one new death came from a reissued walk dropping half-built walls three
 * times on the bridge; the body's shield then broke with no cover left. The build hold closes both paths that dropped them:
 * the immediate yield in {@code update} (now deferred) and the owed-yield payment in {@code tick} (now kept until whole).
 * WallIn ends its own build (done or failed), so the hold is self-bounded and needs no timer.
 */
public final class WallBuildHoldVerification {
	private WallBuildHoldVerification() {
	}

	public static int verify() {
		int checks = 0;

		// update(): a reissued walk arriving mid-build is deferred, not taken at once, even when neither the shelter hold nor
		// the run hold is on (the window the #395 death fell through: both false, so the else-if took the body and dropped the box).
		check(ReflexEngine.deferReissue(false, false, true), "a reissued walk is held off while the walls are still going up"); checks++;
		check(!ReflexEngine.deferReissue(false, false, false), "with nothing building and no hold on, the command takes the body at once"); checks++;
		check(ReflexEngine.deferReissue(true, false, false) && ReflexEngine.deferReissue(false, true, false),
				"the shelter hold and the run hold still defer as before"); checks++;

		// tick(): the owed-yield payment. buildKeeps keeps the owed walk until the box is whole.
		// The #395 death path: the firing is on, no run hold keeps it, the shelter hold has gone quiet (holding false), and the
		// reissue is a plain walk (nonWalkStarted false). owedPaid alone would pay it and drop the half-built box.
		check(ReflexEngine.owedPaid(true, false, false, false), "owedPaid alone would pay a reissued walk mid-build (the #395 drop)"); checks++;
		check(ReflexEngine.buildKeeps(true, true, true), "a defend firing still building its walls keeps the owed walk off"); checks++;
		check(!(ReflexEngine.owedPaid(true, false, false, false) && !ReflexEngine.buildKeeps(true, true, true)),
				"so with the build hold the owed walk is not paid while the walls go up: the box is not dropped"); checks++;

		// Once the walls are whole the build hold clears and the owed walk is paid, so the body moves on (box-exit takes it from there).
		check(!ReflexEngine.buildKeeps(true, true, false), "once the walls are whole (nothing building) the build hold clears"); checks++;
		check(ReflexEngine.owedPaid(true, false, false, false) && !ReflexEngine.buildKeeps(true, true, false),
				"then the owed walk is paid and the body resumes"); checks++;

		// The build hold is a build hold only: it never keeps a yield owed for some other reason, and a firing that is over always pays.
		check(!ReflexEngine.buildKeeps(false, true, true), "a yield that is not owed is not held by the build"); checks++;
		check(!ReflexEngine.buildKeeps(true, false, true), "a yield owed for another reason (shelter, run) is not a build hold"); checks++;
		check(ReflexEngine.owedPaid(false, false, false, false), "a firing that is over pays its owed walk whatever else holds"); checks++;

		return checks;
	}
}
