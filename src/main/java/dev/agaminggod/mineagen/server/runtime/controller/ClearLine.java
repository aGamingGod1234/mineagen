package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.Switches;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * Whether an eye would have a line to a cell not in sight, judged only from the blocks the body knows: a known full block
 * or lava hides what is behind it, and a cell it does not know may be open or not.
 */
public final class ClearLine {
	/** From this near a cell is looked at; further off the next look is a walk nearer. */
	public static final double SEE_FROM = 8.0D;
	/** Walks to look at one cell, and blocks taken out of the way of it. */
	public static final int MAX_LOOKS = 4, MAX_DIGS = 3;
	private static final double UNKNOWN_LINE = 0.4D;

	private ClearLine() {
	}

	/** Switch frame.clearLine: an unseen frame cell is looked at along a clear line, or one block in the way is dug out. */
	public static boolean enabled() {
		return Boolean.TRUE.equals(Switches.get("frame.clearLine"));
	}

	/** 0 with a known block on every line to the cell, up to 1 with all lines known open; a line through unknown cells counts less. */
	public static double open(BlockGetter level, Function<BlockPos, BlockState> known, Vec3 eye, BlockPos cell) {
		double sum = 0.0D;
		List<Vec3> points = points(cell);
		for (Vec3 point : points) {
			boolean[] unknown = new boolean[1];
			boolean clear = BlockGetter.traverseBlocks(eye, point, level, (getter, at) -> {
				if (at.equals(cell)) return Boolean.TRUE;
				BlockState state = known.apply(at.immutable());
				if (state == null) unknown[0] = true;
				return state != null && hides(state, getter, at) ? Boolean.FALSE : null;
			}, getter -> Boolean.TRUE);
			if (clear) sum += unknown[0] ? UNKNOWN_LINE : 1.0D;
		}
		return sum / points.size();
	}

	/** The first known block hiding the cell on a line to it that {@code minable} allows, the line to its middle first; null when none. */
	public static BlockPos inTheWay(BlockGetter level, Function<BlockPos, BlockState> known, Vec3 eye, BlockPos cell, Predicate<BlockPos> minable) {
		for (Vec3 point : points(cell)) {
			BlockPos first = BlockGetter.traverseBlocks(eye, point, level, (getter, at) -> {
				if (at.equals(cell)) return cell;
				BlockState state = known.apply(at.immutable());
				return state != null && hides(state, getter, at) ? at.immutable() : null;
			}, getter -> cell);
			if (!first.equals(cell) && minable.test(first)) return first;
		}
		return null;
	}

	private static boolean hides(BlockState state, BlockGetter level, BlockPos at) {
		return state.canOcclude() && state.isCollisionShapeFullBlock(level, at) || TravelBuilder.lava(state);
	}

	/** The middle of the cell, then a point near each of its faces. */
	private static List<Vec3> points(BlockPos cell) {
		Vec3 middle = Vec3.atCenterOf(cell);
		List<Vec3> points = new ArrayList<>(List.of(middle));
		for (Direction side : Direction.values()) points.add(middle.add(side.getStepX() * 0.4D, side.getStepY() * 0.4D, side.getStepZ() * 0.4D));
		return points;
	}
}
