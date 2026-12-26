package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** The body.holdInWater rule on a bridge one block wide (x 0, z 0 and less, top y 64) over ground, water flowing off its end. */
public final class HoldInWaterVerification {
	private static final Vec3 SOUTH = new Vec3(0.0D, 0.0D, 1.0D);
	private static int assertions;

	private HoldInWaterVerification() {
	}

	public static int verify() {
		assertions = 0;
		check(!HoldInWater.ON, "body.holdInWater is off by default");
		check(carried(64, 31, 0.5D, SOUTH, 20.0D) != null && carried(64, 31, 0.5D, SOUTH, 20.0D).at() == 1.05D,
				"water that has not started down the drop carries the body to a deadly fall");
		check(!HoldInWater.near(carried(64, 31, 0.5D, SOUTH, 20.0D)) && HoldInWater.near(carried(64, 31, 0.9D, SOUTH, 20.0D)),
				"the body crouches only near the lip");
		check(carried(60, 31, 0.5D, SOUTH, 20.0D) != null, "nor does water only 4 of 32 blocks down reach far enough to ride");
		check(carried(40, 31, 0.5D, SOUTH, 20.0D) == null, "water that reaches 24 of the 32 blocks down is ridden, not fought");
		check(carried(64, 31, 0.5D, new Vec3(0.0D, 0.0D, -1.0D), 20.0D) == null, "a current back along the bridge carries the body nowhere bad");
		check(carried(64, 50, 0.5D, SOUTH, 20.0D) != null, "a fall of 13 costs half the health and is held against");
		check(carried(64, 58, 0.5D, SOUTH, 20.0D) == null, "a fall of 5 costs little and is let be");
		check(carried(64, 58, 0.5D, SOUTH, 3.0D) != null, "but not at 3 health");
		return assertions;
	}

	/** The pull on a body at {@code z} with ground at {@code ground} and water off the end down to {@code reached}. */
	private static HoldInWater.Pull carried(int reached, int ground, double z, Vec3 flow, double health) {
		WalkabilityView world = at -> {
			if (at.x() == 0 && at.z() <= 0 && at.y() == 63 || at.y() <= ground) return WalkabilityView.Cell.SAFE_SUPPORT;
			return at.z() == 1 && at.y() < 64 && at.y() >= reached ? WalkabilityView.Cell.WATER : WalkabilityView.Cell.CLEAR;
		};
		AABB body = new AABB(0.2D, 64.0D, z - 0.3D, 0.8D, 65.8D, z + 0.3D);
		return HoldInWater.pull(body, flow, shifted -> false, shifted -> shifted.minZ >= 1.0D,
				shifted -> HoldInWater.below(world, shifted, -64, (x, y, zz) -> false, health * HoldInWater.COSTLY_PART));
	}

	private static void check(boolean condition, String message) {
		assertions++;
		if (!condition) throw new AssertionError(message);
	}
}
