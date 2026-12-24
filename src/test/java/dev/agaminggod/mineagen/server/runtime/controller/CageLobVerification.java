package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;

import dev.agaminggod.mineagen.server.runtime.controller.CageLob.Lob;
import java.util.List;
import net.minecraft.world.phys.Vec3;

/** end.cageLob: arrows shot steeply from the ground come down through a caged crystal's barred top. */
public final class CageLobVerification {
	private CageLobVerification() { }

	public static int verify() {
		int n = 0;
		// Straight down, about the crystal's feet: bars run through the middle of every block of the top, holes between them.
		n += holds(CageLob.falls(new Vec3(0.5D, 10.0D, 0.5D), new Vec3(0.0D, -12.0D, 0.0D)), "an arrow into a hole of the top meets the crystal");
		n += holds(!CageLob.falls(new Vec3(0.0D, 10.0D, 0.5D), new Vec3(0.0D, -12.0D, 0.0D)), "an arrow onto a bar of the top sticks");
		n += holds(!CageLob.falls(new Vec3(1.6D, 10.0D, 0.5D), new Vec3(0.0D, -12.0D, 0.0D)), "an arrow into a hole beside the crystal misses it");
		n += holds(!CageLob.falls(new Vec3(-8.0D, 0.8D, 0.3D), new Vec3(12.0D, 0.0D, 0.0D)), "an arrow from the side sticks in the wall");

		// The two caged crystals stand 17 to 22 blocks above the island. A port of this apart from this code gave these shares.
		n += lands(16.0D, 18.0D, 0.46D);
		n += lands(20.0D, 20.0D, 0.43D);
		n += lands(20.0D, 30.0D, 0.35D);
		n += lands(20.0D, 40.0D, 0.30D);
		n += lands(24.0D, 45.0D, 0.25D);
		n += holds(CageLob.lobs(new Vec3(130.0D, -20.0D, 0.0D)).isEmpty(), "no shot from beyond the bow's reach");
		Lob near = CageLob.lobs(new Vec3(20.0D, -20.0D, 0.0D)).getFirst(), far = CageLob.lobs(new Vec3(75.0D, -20.0D, 0.0D)).getFirst();
		n += holds(near.drawTicks() < CageLob.FULL && near.drawTicks() < far.drawTicks(), "a softer draw from nearer: " + near + " and " + far);

		// The look point sends the middle arrow down onto the crystal's top.
		Vec3 eye = new Vec3(24.0D, 63.62D, -10.0D), crystal = new Vec3(0.5D, 83.0D, 0.5D);
		for (int ticks : new int[] {15, 17, 20}) {
			Vec3 aim = CageLob.aim(eye, crystal, ticks), look = aim.subtract(eye).normalize();
			double range = Math.hypot(crystal.x - eye.x, crystal.z - eye.z);
			double[] fall = CageLob.fall(BowBallistics.speed(ticks), Math.asin(look.y), crystal.y + 2.3D - (eye.y - BowBallistics.LAUNCH_DROP));
			n += holds(fall != null && Math.abs(fall[0] - range) < 0.05D, "a draw of " + ticks + " comes down over the crystal");
			n += holds(look.y > 0.85D, "it is shot steeply up");
			n += holds(Math.abs(look.x * (crystal.z - eye.z) - look.z * (crystal.x - eye.x)) < 1.0E-6D, "and toward the crystal");
		}
		n += holds(CageLob.aim(eye, new Vec3(0.5D, 140.0D, 0.5D), CageLob.SOFTEST) == null, "a draw too soft for the height has no look point");
		return n;
	}

	private static int lands(double below, double out, double atLeast) {
		// From four sides, straight and slanting to the bars.
		for (double turn : new double[] {0.0D, 0.4D, 0.785D, 2.0D}) {
			List<Lob> lobs = CageLob.lobs(new Vec3(Math.cos(turn) * out, -below, Math.sin(turn) * out));
			check(!lobs.isEmpty() && lobs.getFirst().share() >= atLeast && lobs.getFirst().share() <= 0.8D,
					"enough arrows come down on it from " + out + " blocks out: " + lobs);
			check(lobs.getFirst().flightTicks() > 40.0D && lobs.getFirst().flightTicks() < 90.0D, "an arrow is 2 to 4.5 seconds in the air");
		}
		return 8;
	}

	private static int holds(boolean condition, String message) {
		check(condition, message);
		return 1;
	}
}
