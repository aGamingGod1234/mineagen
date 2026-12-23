package dev.agaminggod.mineagen.server.runtime.reflex;

import dev.agaminggod.mineagen.server.perception.WaterAirFacts;
import java.util.HashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Under a submerged ledge with no seen way up, the swim-up reflex and the escape job's swim duck out into the open water
 * beside it, as travel's PEEK step does, instead of rising blind into the ceiling until the air runs out.
 */
public final class SwimUnderLedgeVerification {
	private SwimUnderLedgeVerification() {
	}

	public static int verify() {
		int checks = 0;
		checks += check(ReflexActions.swimUpStep(true, true, 0) == ReflexActions.SwimUpStep.ROUTE, "a seen route to air comes first, even with a peek cell");
		checks += check(ReflexActions.swimUpStep(false, true, 0) == ReflexActions.SwimUpStep.DUCK_OUT,
				"capped head, no seen air, open water beside: duck out, never rise blind into the ledge");
		checks += check(ReflexActions.swimUpStep(false, true, WaterAirFacts.PEEK_TICKS - 1) == ReflexActions.SwimUpStep.DUCK_OUT, "the duck-out runs its full budget");
		checks += check(ReflexActions.swimUpStep(false, true, WaterAirFacts.PEEK_TICKS) == ReflexActions.SwimUpStep.BLIND, "past the budget the swim rises blind again");
		checks += check(ReflexActions.swimUpStep(false, false, 0) == ReflexActions.SwimUpStep.BLIND, "open overhead or nothing open beside: rise blind");
		checks += check(EscapeMoves.madeWay(0.0D, 0.9D), "ducking out across a block is progress for escape's 2 s guard");
		checks += check(EscapeMoves.madeWay(0.6D, 0.0D), "rising half a block is progress");
		checks += check(!EscapeMoves.madeWay(0.2D, 0.2D), "pressed against the ceiling, barely moving: no progress, the move hands back");
		checks += check(EscapeMoves.BLIND_WINDOW_TICKS > WaterAirFacts.PEEK_TICKS, "the duck-out finishes inside escape's first progress window");
		checks += check(dev.agaminggod.mineagen.server.runtime.controller.SwimPlanning.SURFACING_PITCH > WaterAirFacts.PEEK_PITCH,
				"ducking out looks nearly straight up, steeper than the surfacing pitch");
		// The way back to the last breath (a sealed pocket past the seen-air search): taken while the breath left covers it.
		java.util.List<net.minecraft.core.BlockPos> back = new java.util.ArrayList<>();
		for (int x = 12; x >= 0; x--) back.add(new net.minecraft.core.BlockPos(x, 60, 0));
		for (int y = 61; y <= 64; y++) back.add(new net.minecraft.core.BlockPos(0, y, 0));
		var route = EscapeMoves.wayBack(back, 300);
		checks += check(route != null && route.x() == 0 && route.openY() == 64 && route.path().size() == 17, "full air, 16 cells back to the breath: swim back to it");
		checks += check(EscapeMoves.wayBack(back, 60) == null, "3 s of air left cannot cover 16 cells: no way back, the other moves");
		checks += check(EscapeMoves.wayBack(back.subList(0, 1), 300) == null, "no cell to swim to: no way back");
		checks += check(EscapeMoves.wayBack(back, 160) != null && EscapeMoves.wayBack(back, 159) == null,
				"16 cells back at 2 blocks/s with the reserve: taken from 160 ticks of air, not at 159");
		checks += check(EscapeMoves.wayBack(back, 20, true) != null, "already swimming back: it keeps going with little air left rather than turn to rise blind");
		checks += check(!EscapeMoves.rises(0.0D) && !EscapeMoves.sinks(0.0D), "a level next cell: neither jump nor sneak (jump floats the body off a tunnel's floor)");
		checks += check(EscapeMoves.rises(0.6D) && !EscapeMoves.sinks(0.6D), "a higher next cell: jump to rise to it");
		checks += check(EscapeMoves.sinks(-0.6D) && !EscapeMoves.rises(-0.6D), "a lower next cell: sneak to sink to it");
		return checks + waterfall();
	}

	private static int waterfall() {
		int checks = 0;
		var seen = new HashMap<BlockPos, BlockState>();
		var eye = new BlockPos(8, 50, 8);
		var fall = Blocks.WATER.defaultBlockState().setValue(LiquidBlock.LEVEL, 8);
		var rock = Blocks.STONE.defaultBlockState();
		var air = Blocks.AIR.defaultBlockState();
		seen.put(eye.below(2), rock);
		seen.put(eye.below(), fall);
		seen.put(eye, fall);
		seen.put(eye.above(), fall);
		checks += check(!ReflexActions.SwimUp.cappedFall(eye, seen::get), "unknown above: keep surfacing");
		seen.put(eye.above(2), air);
		checks += check(!ReflexActions.SwimUp.cappedFall(eye, seen::get), "the surface overhead is open");
		seen.put(eye.above(2), rock);
		checks += check(ReflexActions.SwimUp.cappedFall(eye, seen::get), "standing at the foot of a capped waterfall");
		for (var other : new BlockState[]{Blocks.WATER.defaultBlockState(), fall.setValue(LiquidBlock.LEVEL, 1), Blocks.BUBBLE_COLUMN.defaultBlockState(), null}) {
			seen.put(eye, other);
			checks += check(!ReflexActions.SwimUp.cappedFall(eye, seen::get), "only falling water triggers a look down");
		}
		seen.put(eye, fall);
		seen.remove(eye.below(2));
		checks += check(!ReflexActions.SwimUp.cappedFall(eye, seen::get), "no known starting floor");
		seen.put(eye.below(2), rock);
		for (Direction side : Direction.Plane.HORIZONTAL) {
			var path = new HashMap<>(seen);
			for (Direction other : Direction.Plane.HORIZONTAL) path.put(eye.relative(other), rock);
			var across = eye.relative(side);
			var door = across.relative(side).below();
			for (int i = 0; i <= 2; i++) path.put(across.below(i), fall);
			path.put(across.below(3), rock);
			path.put(door, air);
			var beyond = door.relative(side);
			path.put(beyond, rock);
			path.put(door.below(), fall.setValue(LiquidBlock.LEVEL, 1));
			path.put(door.below(2), rock);
			checks += check(door.equals(ReflexActions.SwimUp.lowerDoor(eye, path::get)), "seen air behind the curtain " + side);
			for (var pos : java.util.List.of(across, across.below(), across.below(2), across.below(3), door, door.below(), door.below(2))) {
				BlockState before = path.remove(pos);
				checks += check(ReflexActions.SwimUp.lowerDoor(eye, path::get) == null, "unknown " + pos);
				path.put(pos, Blocks.LAVA.defaultBlockState());
				checks += check(ReflexActions.SwimUp.lowerDoor(eye, path::get) == null, "lava at " + pos);
				path.put(pos, before);
			}
			for (var pos : java.util.List.of(across.below(3), door.below(2))) {
				path.put(pos, Blocks.MAGMA_BLOCK.defaultBlockState());
				checks += check(ReflexActions.SwimUp.lowerDoor(eye, path::get) == null, "hot floor");
				path.put(pos, air);
				checks += check(ReflexActions.SwimUp.lowerDoor(eye, path::get) == null, "open drop");
				path.put(pos, rock);
			}
			var beside = eye.relative(side.getClockWise());
			path.put(beside, air);
			checks += check(ReflexActions.SwimUp.lowerDoor(eye, path::get) == null, "look for air at eye level before diving");
			path.remove(beside);
			checks += check(ReflexActions.SwimUp.lowerDoor(eye, path::get) == null, "an unchecked side may lead straight out");
			path.put(beside, rock);
			path.remove(beyond);
			checks += check(ReflexActions.SwimUp.lowerDoor(eye, path::get) == null, "unknown beyond the current");
			path.put(beyond, air);
			path.put(beyond.below(), air);
			checks += check(ReflexActions.SwimUp.lowerDoor(eye, path::get) == null, "cannot coast into a drop");
			path.put(beyond.below(2), rock);
			checks += check(door.equals(ReflexActions.SwimUp.lowerDoor(eye, path::get)), "room to coast");
			checks += check(ReflexActions.SwimUp.onApproach(eye, door, across.below()), "sinking through the curtain");
			checks += check(!ReflexActions.SwimUp.onApproach(eye, door, eye.above()), "already rising");
			checks += check(!ReflexActions.SwimUp.onApproach(eye, door, across.relative(side.getClockWise())), "knocked sideways");
			path.put(door, fall);
			checks += check(ReflexActions.SwimUp.lowerDoor(eye, path::get) == null, "the doorway has flooded");
		}
		return checks;
	}

	private static int check(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
		return 1;
	}
}
