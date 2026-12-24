package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;

import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;

/** Which steps of a dig are walked into without slowing down. */
public final class DigPaceVerification {
	private static final BlockPos FEET = new BlockPos(0, 40, 0);

	private DigPaceVerification() { }

	public static int verify() {
		check(!DigPace.enabled(), "off by default");
		check(walled(FEET.east(), Set.of()), "level, rock behind");
		check(!walled(FEET.east(), Set.of(FEET.east(2))), "level, open behind");
		check(walled(FEET.east().below(), Set.of()), "a step down, rock behind");
		check(!walled(FEET.east().below(), Set.of(FEET.east(2).below())), "open at the landing's height");
		check(!walled(FEET.east().below(), Set.of(FEET.east(2))), "open where the body comes off the lip");
		check(!walled(FEET.east().below(2), Set.of(FEET.east(2).below())), "a steep step asks every height it passes");
		check(walled(FEET.east().above(), Set.of(FEET.east(2))), "a step up asks only where it lands");
		check(!walled(FEET.east(2), Set.of()), "no single step");
		return 9;
	}

	private static boolean walled(BlockPos next, Set<BlockPos> open) {
		return DigPace.walled(FEET, next, Direction.EAST, at -> !open.contains(at));
	}
}
