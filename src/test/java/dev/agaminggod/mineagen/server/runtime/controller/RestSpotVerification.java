package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.check;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BedPart;

public final class RestSpotVerification {
	private RestSpotVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " rest spot assertions");
	}

	public static int verify() {
		int assertions = 0;
		List<int[]> offsets = ServerRestController.bedOffsets();
		check(offsets.size() == 16, "bed foot offsets: 4 adjacent, 4 two out, 8 at (2, 1) = 16, got " + offsets.size());
		assertions++;
		int[] first = offsets.get(0);
		check(Math.abs(first[0]) + Math.abs(first[1]) == 1, "the nearest foot cells (right beside the feet) come first");
		assertions++;
		int last = offsets.get(offsets.size() - 1)[0] * offsets.get(offsets.size() - 1)[0] + offsets.get(offsets.size() - 1)[1] * offsets.get(offsets.size() - 1)[1];
		check(last == 5, "the (2, 1) cells come last");
		assertions++;
		for (int[] offset : offsets) {
			check(Math.abs(offset[0]) != Math.abs(offset[1]), "no diagonal offset: the facing there is ambiguous");
			Direction side = ServerRestController.sideOf(offset[0], offset[1]);
			check(side.getStepX() * offset[0] + side.getStepZ() * offset[1] == Math.max(Math.abs(offset[0]), Math.abs(offset[1])),
					"the bed's head points along the offset's larger axis, away from the body");
			assertions += 2;
		}
		check(ServerRestController.softDiggable(true, false) && ServerRestController.softDiggable(false, true) && !ServerRestController.softDiggable(false, false),
				"rest digs through mud and through sand or gravel");
		assertions++;
		check(ServerRestController.sideOf(2, -1) == Direction.EAST && ServerRestController.sideOf(-1, -2) == Direction.NORTH,
				"(2, -1) faces east and (-1, -2) faces north");
		assertions++;
		return assertions + standingBeds();
	}

	/** Either half names the same bed; one with someone in it is no bed to use. Beds open a little after the sun is down. */
	private static int standingBeds() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		BlockPos foot = new BlockPos(10, 64, -5);
		BlockState east = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getValue(net.minecraft.resources.Identifier.parse("minecraft:red_bed")).defaultBlockState()
				.setValue(BedBlock.FACING, Direction.EAST);
		var spot = new ServerRestController.BedSpot(foot, Direction.EAST);
		check(spot.equals(ServerRestController.bedAt(east.setValue(BedBlock.PART, BedPart.FOOT), foot)), "the foot half names its bed");
		check(spot.equals(ServerRestController.bedAt(east.setValue(BedBlock.PART, BedPart.HEAD), foot.east())), "the head half names the same bed");
		check(ServerRestController.bedAt(east.setValue(BedBlock.OCCUPIED, true), foot) == null, "a bed someone lies in is left alone");
		check(ServerRestController.bedAt(net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(), foot) == null && ServerRestController.bedAt(null, foot) == null,
				"stone and unseen cells are no beds");
		check(ServerRestController.tooEarlyForBed(false, 12_000L) && ServerRestController.tooEarlyForBed(false, 12_541L), "at sundown the body waits by the bed");
		check(!ServerRestController.tooEarlyForBed(true, 12_010L), "in rain beds open sooner");
		check(!ServerRestController.tooEarlyForBed(false, 12_600L) && !ServerRestController.tooEarlyForBed(false, 6_000L), "the wait has an end, and there is none by day");
		return 7;
	}

}
