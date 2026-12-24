package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;

import java.util.Set;
import net.minecraft.core.BlockPos;

/** Where a shelter goes when nobody can stand in the asked cell (build.shelterHere). */
public final class ShelterHereVerification {
	private ShelterHereVerification() {
	}

	public static int verify() {
		int assertions = 0;
		BlockPos own = new BlockPos(-333, 57, 33), over = new BlockPos(-333, 58, 33);
		// Flat ground at 57, the asked cell one too high: the cell the body stands in.
		check(own.equals(ShelterHere.cell(over, -332.4D, 57.0D, 33.5D, at -> at.getY() < 57, at -> at.getY() >= 57)), "the body's own cell"); assertions++;
		// Hanging on the lip of a block: its middle is over the drop, the block that carries it is the next one.
		BlockPos lip = new BlockPos(488, 100, 388), carried = new BlockPos(488, 100, 387);
		check(carried.equals(ShelterHere.cell(lip, 488.49D, 100.0D, 388.26D, at -> at.equals(carried.below()), at -> at.getY() >= 100)), "the block that carries it"); assertions++;
		check(ShelterHere.cell(lip, 488.49D, 100.0D, 388.26D, at -> false, at -> true) == null, "no floor anywhere near"); assertions++;
		check(ShelterHere.cell(lip, 488.49D, 100.0D, 388.26D, at -> at.getY() < 100, at -> at.getY() == 100) == null, "no room for the head"); assertions++;
		check(ShelterHere.cell(new BlockPos(0, 60, 0), 13.0D, 60.0D, 0.0D, at -> true, at -> true) == null, "another place is not here"); assertions++;
		// The asked cell itself is where it could not go, however good it looks.
		Set<BlockPos> floors = Set.of(lip.below());
		check(ShelterHere.cell(lip, 488.5D, 100.0D, 388.5D, floors::contains, at -> true) == null, "never the asked cell again"); assertions++;
		check(ShelterHere.noWay("NO_STANDABLE_PATH") && !ShelterHere.noWay("NAVIGATION_DAMAGED") && !ShelterHere.noWay("SHELTER_TIMEOUT"), "a hit on the way is not a missing way"); assertions++;
		return assertions;
	}
}
