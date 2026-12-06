package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.LocalPathfinder;
import dev.agaminggod.mineagen.client.navigation.PathPlan;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

/**
 * A deck over a lava sea and a landing two blocks lower past its east lip (the Nether's lower-target room). From the
 * middle of the deck the eye sees the air past the lip but not the landing's floor under it. move_to stopped at its
 * start cell 3 of 3 times: no cell counted as bordering the unknown except one beside the body, so the planner walked
 * there and gave up. The edge over that open, floorless air is the way on.
 */
public final class StepDownFrontierVerification {
	private StepDownFrontierVerification() {
	}

	static final class Room implements BlockGetter, SeenTerrain.Source<BlockState> {
		final Map<BlockPos, BlockState> states = new HashMap<>();
		Predicate<BlockPos> seen = position -> true;

		Room fill(int x0, int y0, int z0, int x1, int y1, int z1, BlockState state) {
			for (int x = x0; x <= x1; x++) for (int y = y0; y <= y1; y++) for (int z = z0; z <= z1; z++) states.put(new BlockPos(x, y, z), state);
			return this;
		}

		@Override public BlockEntity getBlockEntity(BlockPos position) { return null; }
		@Override public BlockState getBlockState(BlockPos position) { return states.getOrDefault(position, Blocks.AIR.defaultBlockState()); }
		@Override public FluidState getFluidState(BlockPos position) { return getBlockState(position).getFluidState(); }
		@Override public int getHeight() { return 256; }
		@Override public int getMinY() { return 0; }
		@Override public BlockState live(int x, int y, int z) { return getBlockState(new BlockPos(x, y, z)); }
		@Override public boolean sees(int x, int y, int z) { return seen.test(new BlockPos(x, y, z)); }
		@Override public boolean touches(int x, int y, int z) { return x == 98 && z == 100 && y >= 133 && y <= 135; }
	}

	static Room stepDown() {
		return new Room()
				.fill(84, 128, 84, 116, 128, 116, Blocks.LAVA.defaultBlockState())
				.fill(94, 133, 98, 100, 133, 102, Blocks.NETHERRACK.defaultBlockState())
				.fill(101, 131, 99, 103, 131, 101, Blocks.NETHERRACK.defaultBlockState());
	}

	static PathPlan plan(Room room, GridPosition start, GridPosition goal, boolean[] unknownEnd) {
		MinecraftNavigationWorld view = new MinecraftNavigationWorld(room, new SeenTerrain.Reader<>(new SeenTerrain.Memory<>(), room, 1L, null));
		LocalPathfinder.Search search = new LocalPathfinder().beginSearch(start, Set.of(goal), goal, 48, Set.of());
		PathPlan plan;
		do {
			plan = search.advance(view, new LocalPathfinder.SearchBudget(8192, Long.MAX_VALUE, () -> 0L));
		} while (!search.finished());
		unknownEnd[0] = search.endedAtUnknown();
		return plan;
	}

	public static void main(String[] arguments) {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		System.out.println("PASS: " + verify() + " step-down frontier assertions");
	}

	public static int verify() {
		GridPosition start = new GridPosition(98, 134, 100);
		GridPosition landing = new GridPosition(102, 132, 100);
		boolean[] unknownEnd = new boolean[1];
		PathPlan all = plan(stepDown(), start, landing, unknownEnd);
		check(all.nodes().getLast().position().equals(landing) && !unknownEnd[0], "with the landing seen the route walks to the lip and drops onto it");
		// Seen: everything back to the lip, and the air past it down to y132; the landing (y131) is hidden under the lip.
		Room hidden = stepDown();
		hidden.seen = position -> position.getX() <= 100 || position.getY() >= 132;
		PathPlan toEdge = plan(hidden, start, landing, unknownEnd);
		check(toEdge.nodes().getLast().position().equals(new GridPosition(100, 134, 100)) && unknownEnd[0],
				"with the landing hidden under the lip the route ends at the lip, over the open air whose floor is unseen: "
						+ toEdge.nodes().getLast().position());
		// A ledge whose open air is seen all the way down to lava past a safe drop is no way on.
		Room deep = new Room()
				.fill(84, 128, 84, 116, 128, 116, Blocks.LAVA.defaultBlockState())
				.fill(94, 133, 98, 100, 133, 102, Blocks.NETHERRACK.defaultBlockState());
		deep.seen = position -> position.getX() <= 100 || position.getY() >= 128;
		PathPlan seenDeep = plan(deep, start, landing, unknownEnd);
		check((seenDeep.nodes().isEmpty() || seenDeep.nodes().getLast().position().x() < 101) && !unknownEnd[0],
				"air seen down past a safe drop is no unknown way on");
		return 3;
	}

	private static void check(boolean value, String reason) {
		if (!value) throw new AssertionError(reason);
	}
}
