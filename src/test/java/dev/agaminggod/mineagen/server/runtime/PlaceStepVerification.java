package dev.agaminggod.mineagen.server.runtime;

import static dev.agaminggod.mineagen.verification.Verify.check;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

/** Where a player would go to place a block it cannot place from here (body.placeStep), judged on seen cells only. */
public final class PlaceStepVerification {
	private static final AABB CUBE = new AABB(0.0D, 0.0D, 0.0D, 1.0D, 1.0D, 1.0D);
	private static final BlockPos FEET = new BlockPos(0, 64, 0);
	private static final double REACH = 4.5D;

	private PlaceStepVerification() {
	}

	public static int verify() {
		int assertions = 0;

		// The next block of a bridge: the side of the block underfoot shows only from out over the edge.
		Fixture ledge = new Fixture(position -> true);
		ledge.floor(63, -3, 0, -3, 3);
		BlockPos bridge = new BlockPos(1, 63, 0);
		PlaceStep.Spot lean = spot(ledge, bridge, Direction.EAST, false, false);
		check(lean != null && lean.cell().equals(FEET) && lean.lean() == Direction.EAST, "leans out over the edge it stands at: " + lean); assertions++;
		check(spot(ledge, bridge, Direction.EAST, false, true) == null, "does not lean over a deep drop with a mob after it"); assertions++;
		ledge.put(new BlockPos(1, 61, 0), Blocks.STONE.defaultBlockState());
		check(spot(ledge, bridge, Direction.EAST, false, true) != null, "a shallow drop is leaned over even then"); assertions++;
		for (int z = -4; z <= 4; z++) ledge.put(new BlockPos(1, 62, z), Blocks.LAVA.defaultBlockState());
		PlaceStep.Spot overLava = spot(ledge, bridge, Direction.EAST, false, false);
		check(overLava == null || overLava.lean() == null, "never leans over lava: " + overLava); assertions++;

		// The same far below, past the depth that only hurts.
		Fixture high = new Fixture(position -> true);
		high.floor(63, -3, 0, -3, 3);
		check(spot(high, bridge, Direction.EAST, false, false) != null, "leans out over a deep drop with nothing in it"); assertions++;
		for (int z = -4; z <= 4; z++) high.put(new BlockPos(1, 50, z), Blocks.LAVA.defaultBlockState());
		PlaceStep.Spot farLava = spot(high, bridge, Direction.EAST, false, false);
		check(farLava == null || farLava.lean() == null, "nor over lava thirteen blocks down: " + farLava); assertions++;

		// Back from the edge: a hit into the air does not end it, only the middle of the block, ground lower down or too long.
		check(!PlaceStep.backOver(false, 0.05D, 0.4D, 5), "in the air it is still on its way back"); assertions++;
		check(!PlaceStep.backOver(true, 0.6D, 0.0D, 5), "on the lip too"); assertions++;
		check(PlaceStep.backOver(true, 0.05D, 0.0D, 5), "over in the middle of the block"); assertions++;
		check(PlaceStep.backOver(true, 0.9D, -3.0D, 5), "over on ground lower down"); assertions++;
		check(PlaceStep.backOver(false, 0.6D, 0.0D, 1000), "and never without end"); assertions++;

		// Stopped on the way back: the block stands, so that is the answer.
		check("placed".equals(PlaceStep.kept("placed", () -> "cancelled")), "a stop after the placing keeps its answer"); assertions++;
		check("cancelled".equals(PlaceStep.kept(null, () -> "cancelled")), "a stop before it is a stop"); assertions++;

		// Asked for the cell the body is in: one step aside.
		Fixture plain = new Fixture(position -> true);
		plain.floor(63, -12, 12, -12, 12);
		PlaceStep.Spot aside = spot(plain, FEET, Direction.UP, false, false);
		check(aside != null && aside.lean() == null && aside.cell().distManhattan(FEET) == 1, "steps one cell aside: " + aside); assertions++;
		check(!aside.body().intersects(CUBE.move(FEET)), "and is clear of the cell there"); assertions++;

		// Too far to reach: nearer, and no nearer than needed.
		BlockPos far = new BlockPos(8, 64, 0);
		PlaceStep.Spot nearer = spot(plain, far, Direction.UP, false, false);
		check(nearer != null && nearer.cell().getX() >= 3 && nearer.cell().getX() <= 5, "walks until the ground there is in reach: " + nearer); assertions++;
		check(spot(plain, new BlockPos(40, 64, 0), Direction.UP, false, false) == null, "a place far off is left to the walks"); assertions++;

		// Only the far side of a block will do: round it.
		plain.put(new BlockPos(1, 64, 0), Blocks.STONE.defaultBlockState());
		plain.put(new BlockPos(1, 65, 0), Blocks.STONE.defaultBlockState());
		BlockPos behind = new BlockPos(2, 64, 0);
		PlaceStep.Spot round = spot(plain, behind, Direction.EAST, true, false);
		check(round != null && round.x() > 2.0D && !round.cell().equals(behind), "goes round to the side asked for: " + round); assertions++;

		// Never by what was not seen.
		Fixture dark = new Fixture(position -> position.getX() <= 2);
		dark.floor(63, -12, 12, -12, 12);
		check(spot(dark, far, Direction.UP, false, false) == null, "no spot is made up in ground it has not seen"); assertions++;

		// The body's middle may be past the lip: the block that carries it counts.
		AABB leaning = new AABB(0.92D, 64.0D, 0.2D, 1.52D, 65.5D, 0.8D);
		check(FEET.equals(PlaceStep.footing(ledge, leaning)), "leaned out it still stands on the same block"); assertions++;
		check(PlaceStep.footing(ledge, leaning.move(0.0D, 0.5D, 0.0D)) == null, "in the air it stands on nothing"); assertions++;

		Fixture shapes = new Fixture(position -> true);
		shapes.floor(63, -1, 1, -1, 1);
		shapes.put(FEET.below(), Blocks.FARMLAND.defaultBlockState());
		check(Math.abs(PlaceStep.floor(shapes, FEET) - 63.9375D) < 1.0E-6D, "farmland carries it a little lower"); assertions++;
		shapes.put(FEET.below(), Blocks.MAGMA_BLOCK.defaultBlockState());
		check(Double.isNaN(PlaceStep.floor(shapes, FEET)), "magma is no place to stand"); assertions++;
		shapes.put(FEET.below(), Blocks.OAK_FENCE.defaultBlockState());
		check(Double.isNaN(PlaceStep.floor(shapes, FEET)), "nor is a fence"); assertions++;

		for (String cause : new String[] { "SUPPORT_FACE_HIDDEN", "SUPPORT_NOT_OBSERVED", "OUT_OF_REACH", "BODY_IN_DESTINATION" }) {
			check(PlaceStep.liftable(new AgentDomainException("NO_PLACEMENT_SUPPORT", "x", cause)), cause + " can be lifted by standing elsewhere"); assertions++;
		}
		for (String cause : new String[] { "NO_SUPPORT", "DESTINATION_OCCUPIED" }) {
			check(!PlaceStep.liftable(new AgentDomainException("NO_PLACEMENT_SUPPORT", "x", cause)), cause + " cannot"); assertions++;
		}
		check(!PlaceStep.liftable(new AgentDomainException("ITEM_NOT_FOUND", "x")), "nor can a missing block"); assertions++;
		return assertions;
	}

	private static PlaceStep.Spot spot(Fixture world, BlockPos block, Direction face, boolean strict, boolean threatened) {
		return new PlaceStep(block, face, strict, CUBE).next(world, FEET, false, REACH, threatened);
	}

	private static final class Fixture extends BreakSightline.SeenWorld {
		private final Map<BlockPos, BlockState> states = new HashMap<>();
		private final Predicate<BlockPos> known;

		Fixture(Predicate<BlockPos> known) {
			super(-64, 384);
			this.known = known;
		}

		void put(BlockPos position, BlockState state) {
			states.put(position.immutable(), state);
		}

		void floor(int y, int minX, int maxX, int minZ, int maxZ) {
			for (int x = minX; x <= maxX; x++) {
				for (int z = minZ; z <= maxZ; z++) put(new BlockPos(x, y, z), Blocks.STONE.defaultBlockState());
			}
		}

		@Override
		BlockState knownState(BlockPos position) {
			return known.test(position) ? states.getOrDefault(position, Blocks.AIR.defaultBlockState()) : null;
		}
	}
}
