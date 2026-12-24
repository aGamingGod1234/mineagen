package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.server.Switches;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * What a pillar does before each step up: it stands in the middle of its block, so the head meets no block of the next
 * column, and it opens the block over the head, looks into the opening and only then jumps. A block it leaves alone ends
 * the pillar as before, with the reason. Only for a pillar the AI ordered: helper pillars keep to open air.
 * Switch build.pillarThrough.
 */
final class PillarThrough {
	/** The body is 0.6 wide: up to 0.2 off the middle it stays inside its own column. */
	static final double OFF_MIDDLE = 0.15D;
	/** Crouched steps to the middle; a body that cannot get there jumps from where it is, as before. */
	static final int STEP_TICKS = 30;
	static final int LOOK_TICKS = 15;
	/** Lava spreads every 30 ticks in the Overworld (10 in the Nether): how long an opening with an unseen side is watched. */
	static final int WATCH_TICKS = 40;
	static final int PLUG_TICKS = 40;

	/** The block opened last. */
	BlockPos opened;
	/** A fluid seen in or beside the opening: it is closed again, then the pillar ends. */
	String fluid;
	int steps, looks, watched, plugs;
	private int level = Integer.MIN_VALUE;

	private PillarThrough() {
	}

	/** Null with build.pillarThrough off. */
	static PillarThrough of() {
		return Switches.get("build.pillarThrough") ? new PillarThrough() : null;
	}

	/** A jump is on its way until the body stands one higher: what is over the head by then is the next step's to open. */
	static boolean midStep(int moveStage, boolean onGround) {
		return moveStage != 0 || !onGround;
	}

	/** Each height has its own steps and looks. */
	void at(int y) {
		if (y == level) return;
		level = y;
		steps = looks = watched = plugs = 0;
	}

	static boolean offMiddle(double dx, double dz) {
		return Math.abs(dx) > OFF_MIDDLE || Math.abs(dz) > OFF_MIDDLE;
	}

	/**
	 * Why the block over the head stays, or null when it may go. {@code above} and {@code beside} are the cells round it as
	 * seen, null where unseen; {@code built} says somebody's building shows in it (a roof); {@code ticks} is the time the best tool in the bag takes.
	 */
	static String keeps(BlockState over, BlockState above, List<BlockState> beside, boolean built, double ticks) {
		if (!over.getFluidState().isEmpty()) return "it holds water";
		String unmineable = TravelBuilder.unmineable(over);
		if (unmineable != null) return unmineable;
		if (built) return "it is part of something built";
		if (wet(above)) return "a fluid stands on it";
		for (BlockState side : beside) if (wet(side)) return "a fluid stands beside it";
		if (falls(above)) return "what lies on it falls";
		// Sand lies in heaps: one block of it is dug only when the eye sees that nothing falls after it.
		if (falls(over) && above == null) return "more of it may fall after it";
		if (ticks > TravelBuilder.MAX_MINE_TICKS) return "no tool in the bag digs it in " + TravelBuilder.MAX_MINE_TICKS / 20 + " s";
		return null;
	}

	/** Whether a fluid shows in the opening ({@code within}) or beside or above it. */
	static boolean flows(BlockState within, BlockState above, List<BlockState> beside) {
		return wet(within) || wet(above) || beside.stream().anyMatch(PillarThrough::wet);
	}

	static boolean seenAll(BlockState above, List<BlockState> beside) {
		return above != null && !beside.contains(null);
	}

	private static boolean wet(BlockState state) {
		return state != null && !state.getFluidState().isEmpty();
	}

	private static boolean falls(BlockState state) {
		return state != null && state.getBlock() instanceof FallingBlock;
	}
}
