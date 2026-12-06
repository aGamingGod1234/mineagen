package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;

/**
 * A retrace leg up the trip's own dug stairs: the body on the step at 6,21,1 jumps to the next footstep 6,22,0, one block
 * up and one across. The waypoint counts as reached only once the body stands on it, never mid-jump over the step below.
 */
public final class RetraceArrivalVerification {
	public static int verify() {
		int n = 0;
		// Vanilla jump physics: 0.42 up, then gravity 0.08 and drag 0.98 a tick; walking speed in the air about 0.1 a tick.
		double x = 6.5D, y = 21.0D, z = 1.3D, vy = 0.42D;
		double wx = 6.5D, wy = 22.0D, wz = 0.5D;
		boolean oldRuleFired = false, newRuleFired = false, landed = false;
		for (int tick = 0; tick < 20 && !landed; tick++) {
			y += vy;
			vy = (vy - 0.08D) * 0.98D;
			z = Math.max(wz, z - 0.1D);
			// Over the upper step (z below 1.0) the body lands on it once it comes back down to its height.
			if (z < 1.0D && y <= wy && vy < 0) { y = wy; landed = true; }
			double d = Math.sqrt(Math.pow(x - wx, 2) + Math.pow(y - wy, 2) + Math.pow(z - wz, 2));
			if (!landed && d <= 1.15D && Math.abs(y - wy) <= 0.6D) oldRuleFired = true;
			if (!landed && ServerRetraceController.reachedWaypoint(d, 1.15D, y - wy, false)) newRuleFired = true;
			if (landed) check(ServerRetraceController.reachedWaypoint(d, 1.15D, y - wy, true), "standing on the stair step reaches its waypoint");
		}
		check(landed, "the simulated jump lands on the step");
		n += 2;
		check(oldRuleFired, "the old near-and-level rule counts the waypoint mid-jump, over the step below");
		check(!newRuleFired, "a body in the air on its way up a stair step has not reached the step's waypoint");
		n += 2;
		check(ServerRetraceController.reachedWaypoint(0.3D, 1.15D, 0.0D, true), "standing on the waypoint reaches it");
		check(!ServerRetraceController.reachedWaypoint(0.99D, 1.15D, -0.58D, false), "two ticks into the jump (y 21.42 toward 22) is not arrival");
		check(!ServerRetraceController.reachedWaypoint(0.5D, 1.15D, -1.0D, true), "standing a step below is not arrival");
		check(!ServerRetraceController.reachedWaypoint(1.3D, 1.15D, 0.0D, true), "standing level but beyond the arrival distance is not arrival");
		n += 4;
		return n;
	}
}
