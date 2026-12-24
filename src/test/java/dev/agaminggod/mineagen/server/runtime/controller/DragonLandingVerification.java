package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import dev.agaminggod.mineagen.server.runtime.controller.DragonLanding.Flight;
import dev.agaminggod.mineagen.server.runtime.controller.DragonLanding.Seat;
import net.minecraft.world.phys.Vec3;

/** end.meetLanding: where a landing dragon's head comes down, where to stand for it, and the way there. */
public final class DragonLandingVerification {
	private static final Vec3 FOUNTAIN = new Vec3(0.5D, 67.0D, 0.5D);

	private DragonLandingVerification() { }

	public static int verify() {
		int n = 0;
		// The same three flights worked out apart from this code (a second port of vanilla's flight, checked on recorded landings).
		n += lands(new Flight(12.5D, 78.0D, 0.5D, -0.5D, -0.1D, 0.0D, -90.0D, 0.0D), 110, 0.118D, 67.028D, 0.012D, 104.25D);
		n += lands(new Flight(-8.5D, 72.0D, 6.5D, 0.4D, -0.2D, -0.35D, 135.0D, 3.0D), 48, 1.314D, 67.406D, 0.232D, -127.08D);
		n += lands(new Flight(0.5D, 80.0D, 9.5D, 0.0D, -0.2D, 0.6D, 180.0D, 0.0D), 133, -0.036D, 66.910D, -0.278D, 161.11D);
		check(DragonLanding.fly(new Flight(0.5D, 5000.0D, 0.5D, 0.0D, 0.0D, 0.0D, 0.0D, 0.0D), FOUNTAIN) == null, "a flight that does not come down has no seat");
		n++;

		// Head to +x: yaw 90 (it faces against its yaw).
		Seat seat = new Seat(0.5D, 67.0D, 0.5D, 90.0D, 60);
		Vec3 front = DragonLanding.out(seat, DragonLanding.STRIKE_OUT);
		check(Math.abs(front.x - 9.5D) < 1.0E-6D && Math.abs(front.z - 0.5D) < 1.0E-6D, "the spot lies straight out before the head");
		n++;
		check(DragonLanding.strikes(seat, 9.5D, 64.0D, 0.5D), "from there the head is in reach and its body is not touched");
		check(!DragonLanding.strikes(seat, 8.5D, 64.0D, 0.5D), "a block nearer the head pushes the body away");
		check(!DragonLanding.strikes(seat, 11.5D, 64.0D, 0.5D), "two blocks further the sword does not reach");
		check(!DragonLanding.strikes(seat, -8.5D, 64.0D, 0.5D), "behind it there is nothing to hit");
		n += 4;

		WalkabilityView island = flat(64);
		GridPosition strike = DragonLanding.ground(island, front, 4.0D, seat, true);
		check(strike != null && strike.y() == 64 && DragonLanding.strikes(seat, strike.x() + 0.5D, 64.0D, strike.z() + 0.5D), "it finds the ground to hit from");
		n++;
		GridPosition hold = DragonLanding.ground(island, DragonLanding.out(seat, DragonLanding.HOLD_OUT), 4.0D, seat, false);
		check(hold != null && hold.x() + 0.5D - 0.5D > 10.0D, "until it sits it waits further out, clear of the wings");
		n++;
		check(DragonLanding.ground(flat(40), front, 4.0D, seat, false) == null, "ground far below the dragon is no place to wait");
		n++;

		// From the far side: under it while it is still high, round it once it is low.
		Vec3 behind = new Vec3(-14.5D, 64.0D, 0.5D);
		check(DragonLanding.wayTo(behind, front, new Seat(0.5D, 67.0D, 0.5D, 90.0D, 200)).next().equals(front), "with time left the straight way passes before the dragon is down");
		n++;
		var round = DragonLanding.wayTo(behind, front, seat);
		check(!round.next().equals(front) && Math.abs(Math.hypot(round.next().x - 0.5D, round.next().z - 0.5D) - DragonLanding.ROUND) < 1.0E-6D && round.blocks() > 24.0D,
				"short of time it goes round the fountain, not under the dragon");
		n++;
		Vec3 at = behind;
		int legs = 0;
		for (; legs < 6 && Math.hypot(at.x - front.x, at.z - front.z) > 0.1D; legs++) {
			Vec3 next = DragonLanding.wayTo(at, front, new Seat(0.5D, 67.0D, 0.5D, 90.0D, 10)).next();
			for (int i = 0; i <= 10; i++)
				check(Math.hypot(at.x + (next.x - at.x) * i / 10.0D - 0.5D, at.z + (next.z - at.z) * i / 10.0D - 0.5D) >= DragonLanding.UNDER, "no leg of the way round passes under the dragon");
			at = next;
		}
		check(legs <= 4 && at.equals(front), "the way round ends at the spot");
		n++;
		check(DragonLanding.wayTo(new Vec3(14.5D, 64.0D, 3.5D), front, seat).next().equals(front), "on the right side already it walks straight there");
		n++;
		return n;
	}

	private static int lands(Flight from, int ticks, double x, double y, double z, double yaw) {
		Seat seat = DragonLanding.fly(from, FOUNTAIN);
		check(seat != null && Math.abs(seat.ticks() - ticks) <= 1 && Math.abs(seat.x() - x) < 0.02D && Math.abs(seat.y() - y) < 0.02D && Math.abs(seat.z() - z) < 0.02D
				&& Math.abs(seat.yaw() - yaw) < 0.2D, "the dragon lands where its flight takes it: " + seat);
		return 1;
	}

	private static WalkabilityView flat(int feet) {
		return position -> position.y() < feet ? WalkabilityView.Cell.SAFE_SUPPORT : WalkabilityView.Cell.CLEAR;
	}
}
