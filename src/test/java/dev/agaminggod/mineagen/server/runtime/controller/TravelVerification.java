package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.PathNode;
import dev.agaminggod.mineagen.client.navigation.TraversalType;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.DoublePlantBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** travel_to's pure choices: seen checkpoints, build moves, and navigation's line-up before a step into a notch. */
public final class TravelVerification {
	private static int assertions;

	private TravelVerification() {
	}

	public static int verify() {
		assertions = 0;
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		verifyCheckpoints();
		verifyNarrowRidge();
		verifyBuildMoves();
		verifyDirectAscent();
		verifyPillarGrass();
		verifyJumpLineUp();
		verifyFeetCell();
		verifyColumnStanding();
		verifyBuildingBlocks();
		verifyCarriedSupplies();
		verifyDescent();
		return assertions;
	}

	/** A target below with nothing seen that gets closer: the trip digs a dig_to staircase down. */
	private static void verifyDescent() {
		check(ServerTravelController.digsDown(70.0D, -40.0D, 3.0D), "a target 110 blocks below digs down");
		check(ServerTravelController.digsDown(70.0D, 65.9D, 3.0D), "a target four blocks below the band digs down");
		check(!ServerTravelController.digsDown(70.0D, 66.0D, 3.0D), "a target within the band plus a block is walked or built to");
		check(!ServerTravelController.digsDown(70.0D, 90.0D, 3.0D), "a target above never digs down");
		check(ServerTravelController.digsDown(70.0D, 66.0D, 3.0D, true) && !ServerTravelController.digsDown(70.0D, 66.0D, 3.0D, false)
				&& !ServerTravelController.digsDown(70.0D, 67.0D, 3.0D, true) && !ServerTravelController.digsDown(70.0D, 69.0D, 0.6D, true)
				&& !ServerTravelController.digsDown(70.0D, 90.0D, 3.0D, true), "with the switch a loose trip digs just past its band; a route leg does not");
		check(!ServerTravelController.digsDown(70.0D, Double.NaN, 3.0D), "a trip without a target y never digs down");
		check(!ServerTravelController.digsDown(70.0D, 69.0D, 0.6D), "a route leg's next shaft level one block down is not a staircase");
		check(ServerTravelController.MAX_DIGS == 3, "a trip digs at most three staircases before it hands back");
		check(dev.agaminggod.mineagen.client.navigation.LocalPathfinder.MAX_WATER_DROP_BLOCKS == 12
				&& dev.agaminggod.mineagen.client.navigation.LocalPathfinder.MAX_DROP_BLOCKS == 3,
				"dry drops stay at three blocks; drops into water two deep reach twelve");
	}

	private static void verifyDirectAscent() {
		GridPosition feet = new GridPosition(-3, 64, 4);
		check(ServerTravelController.directlyAbove(feet, 64, -3, 69, 4, 1), "integer corner of the standing column is in range after centring");
		check(ServerTravelController.directlyAbove(feet, 64, -1.9, 66, 4.5, 1), "a small offset across a cell boundary can still be reached vertically");
		check(!ServerTravelController.directlyAbove(feet, 64, -1.4, 69, 4.5, 1), "a distant ledge needs directional travel");
		check(!ServerTravelController.directlyAbove(feet, 64, -2.5, 65, 4.5, 1)
				&& !ServerTravelController.directlyAbove(feet, 64, -2.5, 67, 4.5, 3)
				&& !ServerTravelController.directlyAbove(feet, 64, -2.5, Double.NaN, 4.5, 1), "within the height band or no height specified: no pillar");

		Grid flat = new Grid();
		flat.floor(-8, 8, -8, 8, 63);
		Map<GridPosition, BlockState> states = new HashMap<>();
		states.put(feet.below(), Blocks.STONE.defaultBlockState());
		for (int h = 0; h <= 2; h++) states.put(feet.above(h), Blocks.AIR.defaultBlockState());
		check(TravelCheckpoints.beginWalkingPick(flat, -2.5, 64, 4.5, -2.5, 69, 4.5, 48, p -> false, List.of(), 1) == null,
				"a clear floor under the target is not an uphill checkpoint");
		TravelBuilder.Plan up = TravelBuilder.directPillar(flat, states::get, feet);
		check(up.kind() == TravelBuilder.Kind.PILLAR && up.direction() == Direction.UP && up.count() == 1,
				"one pillar level then replan instead of a level step");
		states.put(feet, Blocks.SHORT_GRASS.defaultBlockState());
		check(TravelBuilder.directPillar(flat, states::get, feet).possible(), "replaceable cover permits the jump");
		states.put(feet, Blocks.TORCH.defaultBlockState());
		check(!TravelBuilder.directPillar(flat, states::get, feet).possible(), "a torch is not replaced or broken");
		check(ServerTravelController.stairsInstead(TravelBuilder.directPillar(flat, states::get, feet), true, true),
				"a torch at the feet sends the trip to the staircase, not to a failure");
		check(!ServerTravelController.stairsInstead(up, true, true) && ServerTravelController.stairsInstead(up, false, true)
				&& ServerTravelController.stairsInstead(up, true, false), "a clear column is pillared; no blocks or a protected cell means stairs");
		states.put(feet, Blocks.AIR.defaultBlockState());
		states.remove(feet.above(2));
		check(!TravelBuilder.directPillar(flat, states::get, feet).possible(), "unseen jump space refuses");
		states.put(feet.above(2), Blocks.WATER.defaultBlockState());
		check(!TravelBuilder.directPillar(flat, states::get, feet).possible(), "water in a body-clear cell is still unsafe");
		states.put(feet.above(2), Blocks.STONE.defaultBlockState());
		flat.solid.add(feet.above(2));
		check("ceiling".equals(TravelBuilder.directPillar(flat, states::get, feet).refusalCode()),
				"a mineable ceiling leaves excavation to the guarded staircase");
		states.put(feet.above(2), Blocks.BEDROCK.defaultBlockState());
		check("unmineable".equals(TravelBuilder.directPillar(flat, states::get, feet).refusalCode()),
				"bedrock overhead forbids building and excavation");
		states.put(feet.above(2), Blocks.AIR.defaultBlockState());
		flat.solid.remove(feet.above(2));
		flat.exposed.add(feet.above());
		check(!TravelBuilder.directPillar(flat, states::get, feet).possible(), "the new level must also be safe");
		flat.exposed.clear();
		states.put(feet.below(), Blocks.SOUL_SAND.defaultBlockState());
		check(!TravelBuilder.directPillar(flat, states::get, feet).possible(), "partial support does not anchor a vertical jump");
		states.put(feet.below(), Blocks.MAGMA_BLOCK.defaultBlockState());
		flat.hazard.add(feet.below());
		check(!TravelBuilder.directPillar(flat, states::get, feet).possible(), "a full but hazardous anchor refuses");
		flat.hazard.clear();
		states.remove(feet.below());
		check(!TravelBuilder.directPillar(flat, states::get, feet).possible(), "missing footing refuses");

		flat.solid.add(feet.offset(0, 0, 1));
		var walking = TravelCheckpoints.beginWalkingPick(flat, -2.5, 64, 4.5, -2.5, 66, 4.95, 48, p -> false, List.of(), 1);
		check(walking != null, "a step inside arrival tolerance is considered before building");
		TravelCheckpoints.Checkpoint landing;
		do { landing = walking.advance(flat); } while (!walking.finished());
		check(landing != null && landing.feet().equals(feet.offset(0, 1, 1)) && !landing.stairsOnly(),
				"the connected step reaches the goal without a block");
		flat.floor(-2, -2, 5, 5, 65);
		flat.floor(-2, -2, 4, 4, 66);
		walking = TravelCheckpoints.beginWalkingPick(flat, -2.5, 64, 4.5, -2.05, 68, 4.5, 48, p -> false, List.of(), 1);
		check(walking != null, "the last landing of a returning stair is considered");
		do { landing = walking.advance(flat); } while (!walking.finished());
		check(landing != null && landing.stairsOnly() && landing.feet().equals(feet.offset(1, 3, 0)),
				"the walk around three uphill turns can hold sneak to stop on the last step");
		check(!TravelCheckpoints.stairsOnly(List.of(new PathNode(feet, TraversalType.START),
				new PathNode(feet.above(), TraversalType.JUMP_UP), new PathNode(feet.above(2), TraversalType.JUMP_UP),
				new PathNode(feet.offset(2, 2, 0), TraversalType.JUMP_GAP))), "a gap still needs a running jump");
	}

	private static void verifyPillarGrass() {
		Grid flat = new Grid();
		GridPosition feet = new GridPosition(-3, 64, 4);
		flat.solid.add(feet.below());
		BlockPos lower = new BlockPos(feet.x(), feet.y(), feet.z()), upper = lower.above();
		BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(upper), Direction.UP, upper, false);
		BlockState grass = Blocks.TALL_GRASS.defaultBlockState();
		Map<GridPosition, BlockState> states = new HashMap<>();
		states.put(feet.below(), Blocks.GRASS_BLOCK.defaultBlockState());
		states.put(feet, grass.setValue(DoublePlantBlock.HALF, DoubleBlockHalf.LOWER));
		states.put(feet.above(), grass.setValue(DoublePlantBlock.HALF, DoubleBlockHalf.UPPER));
		states.put(feet.above(2), Blocks.AIR.defaultBlockState());
		check(TravelBuilder.canClearPillarGrass(flat, states::get, feet, hit, p -> true), "the upper grass half intercepts the pillar");
		for (BlockPos denied : List.of(lower, upper))
			check(!TravelBuilder.canClearPillarGrass(flat, states::get, feet, hit, p -> !p.equals(denied)), "either protected half prevents a punch");
		for (BlockHitResult other : List.of(hit.withPosition(lower), hit.withPosition(upper.east()), hit.withDirection(Direction.WEST),
				BlockHitResult.miss(hit.getLocation(), Direction.UP, upper)))
			check(!TravelBuilder.canClearPillarGrass(flat, states::get, feet, other, p -> true), "only the upper half under the crosshair");
		for (GridPosition part : List.of(feet, feet.above())) {
			BlockState expected = states.remove(part);
			check(!TravelBuilder.canClearPillarGrass(flat, states::get, feet, hit, p -> true), "missing plant sight refuses");
			for (BlockState other : List.of(expected.cycle(DoublePlantBlock.HALF), Blocks.SHORT_GRASS.defaultBlockState(),
					Blocks.LARGE_FERN.defaultBlockState(), Blocks.SUNFLOWER.defaultBlockState(), Blocks.WHEAT.defaultBlockState(),
					Blocks.CHEST.defaultBlockState(), Blocks.FIRE.defaultBlockState(), Blocks.LAVA.defaultBlockState())) {
				states.put(part, other);
				check(!TravelBuilder.canClearPillarGrass(flat, states::get, feet, hit, p -> true), "no substitute for either half: " + other);
			}
			states.put(part, expected);
		}
		flat.exposed.add(feet.above());
		check(!TravelBuilder.canClearPillarGrass(flat, states::get, feet, hit, p -> true), "new exposure cancels the punch");
		flat.exposed.clear();
		flat.solid.remove(feet.below());
		check(!TravelBuilder.canClearPillarGrass(flat, states::get, feet, hit, p -> true), "lost support cancels the punch");
		flat.solid.add(feet.below());
		states.remove(feet.above(2));
		check(!TravelBuilder.canClearPillarGrass(flat, states::get, feet, hit, p -> true), "unknown overhead cancels the punch");
	}

	private static void verifyCheckpoints() {
		GridPosition start = new GridPosition(0, 64, 0);
		int marched = 0;
		for (int z = 4; z <= 12; z += 4) {
			GridPosition end = new GridPosition(0, 64, z);
			marched += ServerTravelController.marchedCells(start, end);
			start = end;
		}
		check(marched == 12 && marched >= ServerTravelController.BUILD_RUN,
				"three four-cell tunnel strides must reach the ten-cell replanning budget, not count as three moves");
		check(ServerTravelController.marchedCells(start, start) == 0,
				"mining or clearing fire without moving does not consume or subtract travelled cells");
		check(ServerTravelController.marchedCells(start, start.offset(-4, 0, 0)) == 4
				&& ServerTravelController.marchedCells(start, start.above(2)) == 2,
				"westward strides and pillars use the same physical-cell budget");
		Grid uphill = new Grid();
		uphill.seenUpTo = 64;
		for (int z = 0; z <= 40; z++) uphill.floor(-1, 1, z, z, 63 + z);
		var uphillLeg = TravelCheckpoints.walkingPick(uphill, 0.5, 64, 0.5, 0.5, Double.NaN, 40.5, 48,
				cell -> false, java.util.List.of());
		check(uphillLeg != null && uphillLeg.feet().y() > 64,
				"long travel legs retain a nearby acquired uphill checkpoint inside the height scan: " + uphillLeg);
		Grid flat = new Grid();
		flat.floor(-40, 40, -40, 40, 63);
		flat.seenUpTo = 30;
		TravelCheckpoints.Checkpoint east = TravelCheckpoints.pick(flat, 0.5, 64, 0.5, 200.5, Double.NaN, 0.5, 26, cell -> false);
		check(east != null && east.feet().y() == 64 && east.feet().x() >= 24 && Math.abs(east.feet().z()) <= 1,
				"open seen ground: the checkpoint is a full leg straight toward the target: " + east);
		TravelCheckpoints.Checkpoint near = TravelCheckpoints.pick(flat, 0.5, 64, 0.5, 10.5, Double.NaN, 3.5, 26, cell -> false);
		check(near != null && near.finalApproach() && near.feet().x() == 10 && near.feet().z() == 3, "a target within a leg is stood on directly: " + near);
		var shortFinal = TravelCheckpoints.walkingPick(flat, 0.5, 64, 2.1, 0.5, 64, 0.5, 48,
				cell -> false, java.util.List.of());
		check(shortFinal != null && shortFinal.finalApproach() && shortFinal.feet().equals(new GridPosition(0, 64, 0)),
				"a connected 1.6-block final retrace leg is allowed below the intermediate minimum gain: " + shortFinal);
		check(ServerTravelController.heightTolerance(true, 1.0D) == 0.6D && ServerTravelController.heightTolerance(false, 1.0D) == 1.0D
				&& ServerTravelController.heightTolerance(false, 0.5D) == 1.0D && ServerTravelController.heightTolerance(false, 2.0D) == 2.0D
				&& ServerTravelController.heightTolerance(false, 3.0D) == 3.0D && ServerTravelController.heightTolerance(false, 8.0D) == 8.0D
				&& ServerTravelController.heightTolerance(false, 2.5D) == 3.0D,
				"a trip aimed at a cell (tolerance 2 or less) ends within its own tolerance of the target y, at least a block; looser trips keep 3");
		check(ServerTravelController.digsDown(64.0D, 62.0D, ServerTravelController.heightTolerance(false, 1.0D)) && !ServerTravelController.digsDown(64.0D, 63.0D, ServerTravelController.heightTolerance(false, 1.0D))
				&& ServerTravelController.digsDown(64.0D, 61.0D, ServerTravelController.heightTolerance(false, 2.0D)) && !ServerTravelController.digsDown(64.0D, 62.0D, ServerTravelController.heightTolerance(false, 2.0D))
				&& !ServerTravelController.digsDown(64.0D, 60.0D, 3.0D) && ServerTravelController.digsDown(64.0D, 59.0D, 3.0D)
				&& !ServerTravelController.digsDown(64.0D, 63.0D, 0.6D),
				"a cell-aimed trip digs down once the target is past its own band (2 below at tolerance 1, 3 below at 2); the loose band keeps its extra block");
		TravelCheckpoints.Checkpoint refused = TravelCheckpoints.pick(flat, 0.5, 64, 0.5, 200.5, Double.NaN, 0.5, 26,
				cell -> cell.x() >= 20 && Math.abs(cell.z()) <= 8);
		check(refused != null && !(refused.feet().x() >= 20 && Math.abs(refused.feet().z()) <= 8), "a refused leg is not picked again: " + refused);
		Grid wall = new Grid();
		wall.floor(-40, 40, -40, 40, 63);
		wall.seenUpTo = 30;
		for (int z = -40; z <= 40; z++) for (int y = 64; y <= 80; y++) for (int x = 3; x <= 40; x++) wall.solid.add(new GridPosition(x, y, z));
		check(TravelCheckpoints.pick(wall, 0.5, 64, 0.5, 200.5, Double.NaN, 0.5, 26, cell -> false) == null,
				"no seen spot gets closer behind a wall: no checkpoint, so the body builds");
		GridPosition side = TravelCheckpoints.detour(wall, 0.5, 64, 0.5, 200.5, 0.5, cell -> false);
		check(side != null && side.x() < 3 && Math.abs(side.z()) >= 4, "a blocked bearing tries a seen sideways leg before NO_ROUTE");
		check(TravelCheckpoints.detour(wall, 0.5, 64, 0.5, 200.5, 0.5, cell -> true) == null,
				"refused detours are never retried");
		Grid islands = new Grid();
		islands.floor(-2, 17, -2, 2, 63);
		islands.floor(24, 31, -2, 2, 63);
		islands.seenUpTo = 64;
		TravelCheckpoints.Checkpoint connected = TravelCheckpoints.walkingPick(islands, 0.5, 64, 0.5,
				200.5, Double.NaN, 0.5, 48, cell -> false, java.util.List.of());
		check(connected != null && connected.feet().x() <= 17 && connected.feet().x() >= 10,
				"prefer a connected walking leg over the farther disconnected island: " + connected);
		Grid disconnected = new Grid();
		disconnected.floor(-2, 2, -2, 2, 63);
		disconnected.floor(24, 31, -2, 2, 63);
		disconnected.seenUpTo = 64;
		var frontier = TravelCheckpoints.walkingPick(disconnected, 0.5, 64, 0.5, 200.5, Double.NaN, 0.5,
				48, cell -> false, java.util.List.of());
		check(frontier == null || frontier.feet().x() <= 2, "an unreachable island is never substituted for the acquired near frontier");
		Grid bowl = new Grid();
		bowl.floor(-10, 31, -11, 11, 63);
		bowl.seenUpTo = 64;
		for (int by = 64; by <= 65; by++) {
			for (int bz = -8; bz <= 8; bz++) bowl.solid.add(new GridPosition(1, by, bz));
			for (int bx = -6; bx <= 1; bx++) for (int bz : new int[] {-8, 8}) bowl.solid.add(new GridPosition(bx, by, bz));
		}
		TravelCheckpoints.Checkpoint escape = TravelCheckpoints.walkingPick(bowl, 0.5, 64, 0.5,
				200.5, Double.NaN, 0.5, 48, cell -> false, java.util.List.of());
		check(escape != null && escape.backtrack() > ServerTravelController.BACKTRACK,
				"a connected route out of a bowl retains its necessary temporary retreat: " + escape);
		Grid longDetour = new Grid();
		longDetour.floor(-52, 52, -52, 52, 63);
		longDetour.seenUpTo = 64;
		for (int y = 64; y <= 65; y++) for (int z = -30; z <= 30; z++) longDetour.solid.add(new GridPosition(1, y, z));
		var pending = TravelCheckpoints.beginWalkingPick(longDetour, 0.5, 64, 0.5, 200.5, Double.NaN, 0.5, 48,
				cell -> false, java.util.List.of());
		check(pending != null, "the detour has acquired candidate endpoints");
		var firstSlice = pending.advance(longDetour);
		check(firstSlice == null && !pending.finished(), "one search slice cannot yet establish the long detour");
		TravelCheckpoints.Checkpoint detourRoute = null;
		int slices = 1;
		while (!pending.finished() && slices++ < 100) detourRoute = pending.advance(longDetour);
		check(pending.finished() && detourRoute != null, "retaining the search finds the connected route after " + slices + " slices");
		verifySearchesShareTheTick(longDetour, detourRoute);
		Grid unseen = new Grid();
		unseen.floor(-40, 40, -40, 40, 63);
		unseen.seenUpTo = 2;
		check(TravelCheckpoints.pick(unseen, 0.5, 64, 0.5, 200.5, Double.NaN, 0.5, 26, cell -> false) == null,
				"unseen ground is never a checkpoint");
		check(TravelCheckpoints.detour(unseen, 0.5, 64, 0.5, 200.5, 0.5, cell -> false) == null,
				"a detour never uses unseen standing ground");
		Grid ridge = new Grid();
		ridge.floor(-40, 40, -40, 40, 63);
		ridge.seenUpTo = 30;
		for (int x = 10; x <= 40; x++) for (int z = -40; z <= 40; z++) if (Math.abs(z) < 12) ridge.solid.add(new GridPosition(x, 64, z));
		TravelCheckpoints.Checkpoint around = TravelCheckpoints.pick(ridge, 0.5, 64, 0.5, 200.5, Double.NaN, 0.5, 26, cell -> false);
		check(around != null && around.feet().y() == 64 + 1 || around != null && Math.abs(around.feet().z()) >= 12,
				"a raised block field ahead is climbed onto or passed beside: " + around);
		Grid cave = new Grid();
		cave.floor(-1, 1, -1, 1, 63);
		cave.floor(2, 14, -3, 3, 55);
		TravelCheckpoints.Checkpoint down = TravelCheckpoints.pick(cave, 0.5, 64, 0.5, 0.5, 45.0, 0.5, 26, cell -> false);
		check(down != null && down.feet().y() == 56, "a target below the body counts the descent: the seen cave floor below is the checkpoint: " + down);
		Grid underStep = new Grid();
		underStep.floor(0, 0, 0, 0, 63);
		underStep.floor(0, 0, 2, 2, 57);
		TravelCheckpoints.Checkpoint step = TravelCheckpoints.pick(underStep, 0.5, 64, 0.5, 0.5, 66.0, 2.5, 26, cell -> false);
		check(step == null || step.feet().y() >= 64, "a step overhead is never approached from the cave floor under it: " + step);
		Grid pit = new Grid();
		pit.floor(0, 0, 0, 0, 63);
		pit.floor(0, 0, 2, 2, 59);
		TravelCheckpoints.Checkpoint level = TravelCheckpoints.pick(pit, 0.5, 64, 0.5, 0.5, 64.0, 2.5, 26, cell -> false);
		check(level != null && level.feet().y() == 60, "a target level with the body still takes the seen ground lower in its column: " + level);
	}

	private static void verifyNarrowRidge() {
		// A one-wide ridge at z = 3, running east, over open air: the sparse columns miss it, sight lines along it do not.
		Grid ridge = new Grid();
		ridge.seenUpTo = 40;
		for (int x = -2; x <= 40; x++) ridge.solid.add(new GridPosition(x, 63, 3));
		java.util.List<GridPosition> sighted = new java.util.ArrayList<>();
		for (int x = 4; x <= 30; x += 2) sighted.add(new GridPosition(x, 64, 3));
		TravelCheckpoints.Checkpoint along = TravelCheckpoints.pick(ridge, 0.5, 64, 3.5, 200.5, Double.NaN, 40.5, 26, cell -> false, sighted);
		check(along != null && along.feet().z() == 3 && along.feet().x() >= 20, "a sighted spot along a one-wide ridge is the checkpoint: " + along);
		java.util.List<GridPosition> far = java.util.List.of(new GridPosition(36, 64, 3));
		TravelCheckpoints.Checkpoint tooFar = TravelCheckpoints.pick(ridge, 0.5, 64, 3.5, 200.5, Double.NaN, 40.5, 26, cell -> false, far);
		check(tooFar == null || tooFar.feet().x() <= 26, "a sighted spot beyond a leg's reach is never the checkpoint: " + tooFar);
	}

	private static void verifyBuildMoves() {
		var retreatTrail = java.util.stream.IntStream.range(0, 14).mapToObj(i -> new GridPosition(i, i < 4 ? 34 : 32, 62)).toList();
		GridPosition oldBank = ServerTravelController.retreatAlong(retreatTrail, retreatTrail.getLast(), cell -> cell.y() == 34);
		check(oldBank != null && oldBank.y() == 34, "a lava-exposed recent trail retreats farther to the older dry bank");
		check(ServerTravelController.retreatAlong(retreatTrail, retreatTrail.getLast(), cell -> true).equals(retreatTrail.get(5)),
				"an already dry trail keeps the normal eight-cell retreat");

		GridPosition belowLip = new GridPosition(10, 33, 60);
		check(!ServerTravelController.stepArrived(new Vec3(10.7, 33.875, 60.5), new GridPosition(11, 34, 60), belowLip, true),
				"overhanging the old support is not a completed descent onto the next column");
		check(ServerTravelController.stepArrived(new Vec3(10.5, 32.875, 60.5), belowLip, belowLip, true),
				"a descent landed on partial-height support is complete");

		Vec3 eye = new Vec3(0.5D, 65.27D, 0.5D);
		Vec3 footAim = TravelBuilder.miningAim(eye, new net.minecraft.core.BlockPos(0, 64, 1));
		Vec3 headAim = TravelBuilder.miningAim(eye, new net.minecraft.core.BlockPos(0, 65, 1));
		check(footAim.y > 64.9D && footAim.y < 65.0D, "feet mining aims inside the upper face, not at the block centre");
		check(headAim.y == eye.y, "head mining keeps eye height inside the head block");
		check(Math.abs(TravelBuilder.lookAt(eye, footAim)[1]) < 17.0D, "a crouched tunnel miner needs less than 17 degrees pitch to mine the feet cell");

		Map<GridPosition, BlockState> states = new HashMap<>();
		Grid ground = new Grid();
		ground.floor(-5, 0, -5, 5, 63);
		ground.seenUpTo = 30;
		GridPosition feet = new GridPosition(0, 64, 0);
		check(TravelBuilder.decide(ground, states::get, feet, Direction.EAST, true, 0).kind() == TravelBuilder.Kind.BRIDGE,
				"open air below the next cell is bridged");
		Grid hole = new Grid();
		hole.floor(-5, 5, -5, 5, 62);
		hole.floor(-5, 0, -5, 5, 63);
		hole.floor(2, 5, -5, 5, 63);
		hole.seenUpTo = 30;
		check(TravelBuilder.decide(hole, states::get, feet, Direction.EAST, true, 0).count() == -1,
				"a plain one-deep dip is walked down into");
		hole.exposed.add(new GridPosition(1, 63, 0));
		check(TravelBuilder.decide(hole, states::get, feet, Direction.EAST, true, 0).kind() == TravelBuilder.Kind.FILL,
				"a one-deep hole with lava beside it is filled from behind it, never stepped into");
		states.put(feet.below(), Blocks.SOUL_SAND.defaultBlockState());
		check(TravelBuilder.decide(ground, states::get, feet, Direction.EAST, true, 0).kind() == TravelBuilder.Kind.PILLAR,
				"no sneak-bridge off soul sand (the new block would overlap the body): pillar one full block first");
		states.put(feet.below(), Blocks.AIR.defaultBlockState());
		TravelBuilder.Plan lip = TravelBuilder.decide(ground, states::get, feet, Direction.EAST, true, 0);
		check(!lip.possible() && "no-footing".equals(lip.refusalCode()),
				"open air under the feet cell (the body's middle over a bridge's gap) is no partial block to pillar from: " + lip.refusalCode());
		states.clear();
		TravelBuilder.Plan noBlocks = TravelBuilder.decide(ground, states::get, feet, Direction.EAST, false, 0);
		check(!noBlocks.possible() && "out-of-blocks".equals(noBlocks.refusalCode()), "a needed bridge without blocks is OUT_OF_BLOCKS");
		check(TravelBuilder.decide(ground, states::get, feet, Direction.WEST, true, 0).kind() == TravelBuilder.Kind.STEP, "seen ground ahead is a step");
		Grid lavaSea = new Grid();
		lavaSea.floor(-5, 0, -5, 5, 63);
		lavaSea.seenUpTo = 30;
		GridPosition lava = new GridPosition(1, 64, 0);
		lavaSea.hazard.add(lava);
		states.put(lava, Blocks.LAVA.defaultBlockState());
		TravelBuilder.Plan overLava = TravelBuilder.decide(lavaSea, states::get, feet, Direction.EAST, true, 0);
		check(overLava.kind() == TravelBuilder.Kind.PILLAR && overLava.count() == 1, "lava level with the feet: climb one and bridge over it");
		lavaSea.solid.add(feet.above(2));
		check(TravelBuilder.decide(lavaSea, states::get, feet, Direction.EAST, true, 0).kind() == TravelBuilder.Kind.CLEAR_UP,
				"under a low ceiling the block over the head is mined before climbing over the lava");
		states.clear();
		// A retrace standing in a later tunnel under its own stair's step: the step is one mined block from the way up.
		Grid underStep = new Grid();
		underStep.floor(-5, 5, -5, 5, 63);
		underStep.seenUpTo = 30;
		GridPosition step = feet.above(2);
		check(TravelBuilder.shaftHeadroom(underStep, states::get, feet) == null, "clear headroom over a remembered shaft is pillared at once");
		underStep.solid.add(step);
		states.put(step, Blocks.DEEPSLATE.defaultBlockState());
		states.put(feet.above(3), Blocks.AIR.defaultBlockState());
		check(TravelBuilder.shaftHeadroom(underStep, states::get, feet).kind() == TravelBuilder.Kind.CLEAR_UP,
				"a seen step over the head with open air above it is mined to reopen the stair");
		states.put(feet.above(3), Blocks.GRAVEL.defaultBlockState());
		check("falling".equals(TravelBuilder.shaftHeadroom(underStep, states::get, feet).refusalCode()), "gravel above the headroom would fall on the head: refused");
		states.put(feet.above(3), Blocks.WATER.defaultBlockState());
		check("hazard".equals(TravelBuilder.shaftHeadroom(underStep, states::get, feet).refusalCode()), "water above the headroom would pour in: refused");
		states.put(feet.above(3), Blocks.AIR.defaultBlockState());
		states.put(step.offset(1, 0, 0), Blocks.LAVA.defaultBlockState());
		check("hazard".equals(TravelBuilder.shaftHeadroom(underStep, states::get, feet).refusalCode()), "seen lava beside the headroom: refused");
		states.remove(step.offset(1, 0, 0));
		states.remove(feet.above(3));
		check(TravelBuilder.shaftHeadroom(underStep, states::get, feet).kind() == TravelBuilder.Kind.CLEAR_UP,
				"the cell above the headroom is hidden behind it (the stair's own step): mined, as a low ceiling over lava is");
		states.put(step, Blocks.BEDROCK.defaultBlockState());
		states.put(feet.above(3), Blocks.AIR.defaultBlockState());
		check("unmineable".equals(TravelBuilder.shaftHeadroom(underStep, states::get, feet).refusalCode()), "bedrock headroom: refused");
		states.clear();
		Grid magma = new Grid();
		magma.floor(-5, 0, -5, 5, 63);
		magma.floor(2, 5, -5, 5, 63);
		magma.seenUpTo = 30;
		GridPosition hot = new GridPosition(1, 63, 0);
		magma.hazard.add(hot);
		states.put(hot, Blocks.MAGMA_BLOCK.defaultBlockState());
		check(TravelBuilder.decide(magma, states::get, feet, Direction.EAST, true, 0).kind() == TravelBuilder.Kind.CROSS,
				"a magma floor is crossed crouched, never bridged");
		states.clear();
		Grid fire = new Grid();
		fire.floor(-5, 5, -5, 5, 63);
		fire.seenUpTo = 30;
		GridPosition flame = new GridPosition(1, 64, 0);
		fire.hazard.add(flame);
		states.put(flame, Blocks.FIRE.defaultBlockState());
		check(TravelBuilder.decide(fire, states::get, feet, Direction.EAST, true, 0).kind() == TravelBuilder.Kind.EXTINGUISH, "fire ahead is put out, never walked through");
		states.clear();
		Grid ledge = new Grid();
		ledge.floor(-5, 5, -5, 5, 63);
		ledge.seenUpTo = 30;
		for (int y = 64; y <= 65; y++) ledge.solid.add(new GridPosition(1, y, 0));
		TravelBuilder.Plan climb = TravelBuilder.decide(ledge, states::get, feet, Direction.EAST, true, 2);
		check(climb.kind() == TravelBuilder.Kind.PILLAR && climb.count() == 1, "a two-block ledge is pillared once, then stepped onto");
		Grid wall = new Grid();
		wall.floor(-5, 5, -5, 5, 63);
		wall.seenUpTo = 30;
		for (int y = 64; y <= 70; y++) wall.solid.add(new GridPosition(1, y, 0));
		check(TravelBuilder.decide(wall, states::get, feet, Direction.EAST, true, 0).kind() == TravelBuilder.Kind.TUNNEL, "a tall wall is tunnelled");
		// A raised shore reached by a level bridge, its top 7 up and the way on 9 up: pillar beside it, never tunnel in low.
		TravelBuilder.Plan shore = TravelBuilder.decide(wall, states::get, feet, Direction.EAST, true, 9);
		check(shore.kind() == TravelBuilder.Kind.PILLAR && shore.count() == 1, "a cliff with the way on above it is pillared beside a block at a time");
		check(TravelBuilder.decide(wall, states::get, feet, Direction.EAST, true, 3).kind() == TravelBuilder.Kind.TUNNEL, "the way on within three up still tunnels in");
		check(TravelBuilder.decide(wall, states::get, feet, Direction.EAST, false, 9).kind() == TravelBuilder.Kind.TUNNEL, "with no blocks to pillar it tunnels as before");
		TravelBuilder.Plan nearTop = TravelBuilder.decide(wall, states::get, new GridPosition(0, 68, 0), Direction.EAST, true, 5);
		check(nearTop.kind() == TravelBuilder.Kind.PILLAR && nearTop.count() == 2, "pillared up to three below the top, the ledge is climbed: " + nearTop);
		for (int y = 64; y <= 70; y++) states.put(new GridPosition(1, y, 0), Blocks.OBSIDIAN.defaultBlockState());
		check(TravelBuilder.decide(wall, states::get, feet, Direction.EAST, true, 3).kind() == TravelBuilder.Kind.PILLAR, "an obsidian face with the way on three up is pillared beside, never tunnelled");
		check(TravelBuilder.decide(wall, states::get, feet, Direction.EAST, true, 0).kind() == TravelBuilder.Kind.TUNNEL, "an obsidian face with the way on level is left to the tunnel's own refusal");
		states.clear();
		wall.solid.add(feet.above(2));
		check(TravelBuilder.decide(wall, states::get, feet, Direction.EAST, true, 9).kind() == TravelBuilder.Kind.TUNNEL, "no headroom to pillar: tunnel as before");
		wall.solid.remove(feet.above(2));
		Grid longDetour = new Grid();
		longDetour.floor(-52, 52, -52, 52, 63);
		longDetour.seenUpTo = 64;
		for (int y = 64; y <= 65; y++) for (int z = -30; z <= 30; z++) longDetour.solid.add(new GridPosition(1, y, z));
		var pending = TravelCheckpoints.beginWalkingPick(longDetour, 0.5, 64, 0.5, 200.5, Double.NaN, 0.5, 48,
				cell -> false, java.util.List.of());
		check(pending != null, "the detour has acquired candidate endpoints");
		var firstSlice = pending.advance(longDetour);
		check(firstSlice == null && !pending.finished(), "one search slice cannot yet establish the long detour");
		TravelCheckpoints.Checkpoint detourRoute = null;
		int slices = 1;
		while (!pending.finished() && slices++ < 100) detourRoute = pending.advance(longDetour);
		check(pending.finished() && detourRoute != null, "retaining the search finds the connected route after " + slices + " slices");
		Grid unseen = new Grid();
		unseen.floor(-5, 5, -5, 5, 63);
		unseen.seenUpTo = 0;
		check("unseen".equals(TravelBuilder.decide(unseen, states::get, feet, Direction.EAST, true, 0).refusalCode()), "an unseen cell ahead is looked at, never built into");
		Grid slope = new Grid();
		slope.floor(-5, 0, -5, 5, 63);
		slope.floor(1, 5, -5, 5, 62);
		slope.seenUpTo = 30;
		check(TravelBuilder.decide(slope, states::get, feet, Direction.EAST, true, 0).kind() == TravelBuilder.Kind.STEP
				&& TravelBuilder.decide(slope, states::get, feet, Direction.EAST, true, 0).count() == -1, "a step down onto plain ground is walked");
		slope.exposed.add(new GridPosition(1, 63, 0));
		check(TravelBuilder.decide(slope, states::get, feet, Direction.EAST, true, 0).kind() != TravelBuilder.Kind.STEP,
				"never step down to a cell with lava beside it: the line stays on its level and bridges");
	}

	/** Bots that set off together search from one allowance a tick, not one each; every one still finds the way it finds alone. */
	private static void verifySearchesShareTheTick(Grid ground, TravelCheckpoints.Checkpoint alone) {
		TravelCheckpoints.WalkingSearch[] bots = new TravelCheckpoints.WalkingSearch[16];
		for (int i = 0; i < bots.length; i++) bots[i] = TravelCheckpoints.beginWalkingPick(ground, 0.5, 64, 0.5, 200.5, Double.NaN, 0.5, 48, cell -> false, java.util.List.of());
		int perTick = 1_000, ticks = 0, found = 0;
		for (; found < bots.length && ticks < 1_000; ticks++) {
			try (ServerPathPlanner.TickScope scope = ServerPathPlanner.beginServerTick(perTick, 1L, () -> 0L)) {
				for (int k = 0; k < bots.length; k++) {
					TravelCheckpoints.WalkingSearch bot = bots[(ticks + k) % bots.length];
					if (bot.finished()) continue;
					TravelCheckpoints.Checkpoint route = bot.advance(ground);
					if (!bot.finished()) continue;
					found++;
					check(alone.equals(route), "a shared tick changes when a route is found, not which: " + route + ", alone " + alone);
				}
				if (ticks == 0) check(scope.budget().expandedNodes() == perTick && ServerPathPlanner.tickSpent(),
						"sixteen searches in one tick together take one allowance: " + scope.budget().expandedNodes());
			}
		}
		check(found == bots.length, "every one of sixteen searches ends: " + found + " in " + ticks + " ticks");
		check(!ServerPathPlanner.tickSpent(), "outside a server tick nothing is used up");
	}

	private static void verifyJumpLineUp() {
		Grid notch = new Grid();
		notch.floor(-5, 5, -5, 5, 63);
		notch.seenUpTo = 30;
		for (int z = -5; z <= 5; z++) notch.solid.add(new GridPosition(1, 64, z));
		notch.solid.add(new GridPosition(1, 65, -1));
		notch.solid.add(new GridPosition(1, 65, 1));
		List<PathNode> nodes = List.of(new PathNode(new GridPosition(0, 64, 0), TraversalType.WALK), new PathNode(new GridPosition(1, 65, 0), TraversalType.JUMP_UP));
		Vec3 off = ServerNavigationController.jumpLineUp(notch, new Vec3(0.6, 64, 0.85), Vec3.ZERO, nodes, 1);
		check(off != null && Math.abs(off.z - 0.5) < 1.0E-9 && Math.abs(off.x - 0.5) < 1.0E-9, "off the notch's centreline: line up on the takeoff cell first");
		check(ServerNavigationController.jumpLineUp(notch, new Vec3(0.6, 64, 0.55), Vec3.ZERO, nodes, 1) == null, "lined up: jump at once");
		check(ServerNavigationController.jumpLineUp(notch, new Vec3(0.6, 64, 0.55), new Vec3(0.05, 0, -0.14), nodes, 1) != null,
				"centred but still moving along the wall: line up (stop the drift) before jumping");
		check(!ServerNavigationController.turningIntoNotch(notch, nodes, 1, -85.0F), "facing the notch: jump");
		check(ServerNavigationController.turningIntoNotch(notch, nodes, 1, -40.0F), "mid-turn into a notch: hold the jump");
		// After a pillar the body stood below a notch's step facing away from it, and the jump waited for a view that never
		// turned. On the ground below the step the view faces the notch.
		float notchView = ServerNavigationController.notchViewYaw(notch, nodes, 1, 64.0D, true);
		check(Math.abs(net.minecraft.util.Mth.wrapDegrees(notchView + 90.0F)) < 1.0E-3F
				&& !ServerNavigationController.turningIntoNotch(notch, nodes, 1, notchView), "below a notch's step: the view faces the notch, so the jump is pressed");
		check(Float.isNaN(ServerNavigationController.notchViewYaw(notch, nodes, 1, 65.0D, true)), "landed on the step: the view is free again (no spin on an overshoot)");
		check(Float.isNaN(ServerNavigationController.notchViewYaw(notch, nodes, 1, 64.4D, false)), "in the air: the view is left alone");
		List<PathNode> bend = List.of(nodes.get(0), nodes.get(1), new PathNode(new GridPosition(2, 65, 0), TraversalType.WALK),
				new PathNode(new GridPosition(2, 65, 1), TraversalType.WALK), new PathNode(new GridPosition(2, 65, 2), TraversalType.WALK));
		check(Math.abs(net.minecraft.util.Mth.wrapDegrees(ServerNavigationController.notchViewYaw(notch, bend, 1, 64.0D, true) + 90.0F)) < 1.0E-3F,
				"a notch mid-route with a bend after it: the view faces the notch, not the gaze down the bend");
		Grid open = new Grid();
		open.floor(-5, 5, -5, 5, 63);
		open.seenUpTo = 30;
		for (int z = -5; z <= 5; z++) open.solid.add(new GridPosition(1, 64, z));
		check(ServerNavigationController.jumpLineUp(open, new Vec3(0.6, 64, 0.95), Vec3.ZERO, nodes, 1) == null, "an open step is jumped from wherever the body is");
		check(!ServerNavigationController.turningIntoNotch(open, nodes, 1, 0.0F), "an open step is jumped at any facing");
		check(Float.isNaN(ServerNavigationController.notchViewYaw(open, nodes, 1, 64.0D, true)), "an open step leaves the view alone");
		// Braking short of fire presses against the motion in vanilla's input frame: facing +z (yaw 0) and moving +z is back;
		// facing +z and moving +x (the body's left) is a right strafe.
		float[] back = ServerNavigationController.brakeInput(new Vec3(0, 0, 0.2), 0.0F);
		check(Math.abs(back[0] + 1.0F) < 1.0E-5F && Math.abs(back[1]) < 1.0E-5F, "brake: moving forward presses back");
		float[] right = ServerNavigationController.brakeInput(new Vec3(0.2, 0, 0), 0.0F);
		check(Math.abs(right[0]) < 1.0E-5F && Math.abs(right[1] + 1.0F) < 1.0E-5F, "brake: drifting left presses right");
		float[] turned = ServerNavigationController.brakeInput(new Vec3(0.2, 0, 0), -90.0F);
		check(Math.abs(turned[0] + 1.0F) < 1.0E-5F, "brake: facing +x (yaw -90) and moving +x presses back");
		// Seen lava beside the route brakes a body whose motion would carry its box into it, as fire does; lava under the
		// floor (the box never meets its fluid) does not.
		Map<net.minecraft.core.BlockPos, BlockState> lava = new HashMap<>();
		lava.put(new net.minecraft.core.BlockPos(1, 64, 0), Blocks.LAVA.defaultBlockState());
		net.minecraft.world.phys.AABB box = new net.minecraft.world.phys.AABB(0.2, 64, 0.2, 0.8, 65.8, 0.8);
		check(ServerNavigationController.fireAhead(lava::get, box, new Vec3(0.15, 0, 0)), "lava beside the line: brake before the box meets it");
		check(!ServerNavigationController.fireAhead(lava::get, box, new Vec3(-0.15, 0, 0)), "moving away from lava: no brake");
		Map<net.minecraft.core.BlockPos, BlockState> corner = new HashMap<>();
		corner.put(new net.minecraft.core.BlockPos(7, 35, 70), Blocks.FIRE.defaultBlockState());
		var cornerBox = new net.minecraft.world.phys.AABB(7.948, 35, 69.332, 8.548, 36.8, 69.932);
		Vec3 reversed = new Vec3(-0.004984, -0.0784, -0.017406);
		check(!ServerNavigationController.fireAhead(corner::get, cornerBox, reversed), "reverse momentum alone misses the fire-corner regression");
		check(ServerNavigationController.fireAhead(corner::get, cornerBox,
				ServerNavigationController.inputMotion(reversed, 0.98F, 0.22F, -3.7F, true)),
				"forward acceleration after braking must not resume into the fire corner");
		Map<net.minecraft.core.BlockPos, BlockState> arriving = new HashMap<>();
		arriving.put(new net.minecraft.core.BlockPos(-14, 41, 174), Blocks.LAVA.defaultBlockState());
		var lip = new net.minecraft.world.phys.AABB(-13.8, 41, 173.4, -13.2, 42.8, 174);
		check(!ServerNavigationController.fireAhead(arriving::get, lip, Vec3.ZERO), "touching a lava cell boundary is not fluid contact");
		check(!ServerNavigationController.fireAhead(arriving::get, lip, new Vec3(0, 0, -0.13)), "retreat from arriving lava must not brake at the shared boundary");
		check(ServerNavigationController.fireAhead(arriving::get, lip, new Vec3(0, 0, 0.13)), "forward across that same boundary still brakes");
		Map<net.minecraft.core.BlockPos, BlockState> under = new HashMap<>();
		under.put(new net.minecraft.core.BlockPos(1, 63, 0), Blocks.LAVA.defaultBlockState());
		check(!ServerNavigationController.fireAhead(under::get, box, new Vec3(0.15, 0, 0)), "lava below the floor: no brake on the ground");
	}

	private static void verifyColumnStanding() {
		Grid ground = new Grid();
		ground.floor(-5, 5, -5, 5, 63);
		ground.seenUpTo = 30;
		Vec3 onTop = ServerNavigationController.standingInColumn(ground, new Vec3(2, 63, -3));
		check(onTop != null && onTop.y == 64 && onTop.x == 2.5 && onTop.z == -2.5, "a solid block named by block coordinates is stood on: " + onTop);
		Vec3 above = ServerNavigationController.standingInColumn(ground, new Vec3(2.5, 65, -2.5));
		check(above != null && above.y == 64 && above.x == 2.5, "an open cell over seen ground is that ground: " + above);
		check(ServerNavigationController.standingInColumn(ground, new Vec3(2.5, 64, -2.5)) == null, "a standable request is kept");
		check(ServerNavigationController.standingInColumn(ground, new Vec3(2.5, 67, -2.5)) == null, "a request far above ground is kept (the planner reports it)");
		ground.seenUpTo = 1;
		check(ServerNavigationController.standingInColumn(ground, new Vec3(2, 63, -3)) == null, "unseen cells never move a request");
	}

	private static void verifyBuildingBlocks() {
		var wart = Blocks.NETHER_WART_BLOCK.defaultBlockState();
		var rack = Blocks.NETHERRACK.defaultBlockState();
		check(TravelBuilder.mineTicks(net.minecraft.world.item.ItemStack.EMPTY, wart, 1.0F) <= TravelBuilder.maximumTunnelMineTicks(wart),
				"wart can be cleared by hand rather than falsely ending an otherwise viable trip");
		check(TravelBuilder.mineTicks(net.minecraft.world.item.ItemStack.EMPTY, rack, 0.4F) > TravelBuilder.maximumTunnelMineTicks(rack),
				"losing every pick still hands tool-dependent netherrack tunnelling back to the model");
		check(TravelBuilder.mineTicks(net.minecraft.world.item.ItemStack.EMPTY, Blocks.OAK_LOG.defaultBlockState(), 2.0F) > TravelBuilder.maximumTunnelMineTicks(Blocks.OAK_LOG.defaultBlockState()),
				"slow hand mining still stops rather than consuming a trip on hard tool-free blocks");
		check(TravelBuilder.buildingBlock(Blocks.COBBLESTONE), "cobblestone builds a bridge");
		check(TravelBuilder.buildingBlock(Blocks.NETHERRACK), "netherrack builds a bridge");
		check(!TravelBuilder.buildingBlock(Blocks.OAK_PLANKS), "planks never: lava sets them alight");
		check(!TravelBuilder.buildingBlock(dev.agaminggod.mineagen.compat.McBlocks.WHITE_WOOL), "wool never: lava sets it alight");
		check(!TravelBuilder.buildingBlock(Blocks.GRAVEL), "gravel never: it falls");
		check(!TravelBuilder.buildingBlock(Blocks.OBSIDIAN), "obsidian is kept for portals");
	}

	private static void verifyFeetCell() {
		check(ServerTravelController.standingCellY(64.0D) == 64, "on a full block the feet cell is the one the feet are in");
		check(ServerTravelController.standingCellY(63.875D) == 64, "on soul sand (top 0.875) the feet cell is the open one above the sand");
		check(ServerTravelController.standingCellY(63.5D) == 64, "on a bottom slab the feet cell is the open one above the slab");
	}

	private static void verifyCarriedSupplies() {
		var bindings = new java.util.LinkedHashMap<net.minecraft.core.Holder.Reference<net.minecraft.world.item.Item>, net.minecraft.core.component.DataComponentMap>();
		try {
			var access = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
			access.setAccessible(true);
			var unsafe = (sun.misc.Unsafe) access.get(null);
			var player = (net.minecraft.server.level.ServerPlayer) unsafe.allocateInstance(net.minecraft.server.level.ServerPlayer.class);
			player.setId(1016); // 26.3 assigns entity IDs in the constructor, which Unsafe allocation skips.
			var inventory = new net.minecraft.world.entity.player.Inventory(player, new net.minecraft.world.entity.EntityEquipment());
			var field = net.minecraft.world.entity.player.Player.class.getDeclaredField("inventory");
			field.setAccessible(true);
			field.set(player, inventory);
			inventory.setItem(0, carriedStack(net.minecraft.world.item.Items.STONE_PICKAXE, 4.0F, bindings));
			inventory.setItem(17, carriedStack(net.minecraft.world.item.Items.IRON_PICKAXE, 6.0F, bindings));
			check(TravelBuilder.toolSlot(player, Blocks.NETHER_QUARTZ_ORE.defaultBlockState()) == 17,
					"the carried iron pickaxe outranks a hotbar stone pickaxe for quartz");
			inventory.setItem(35, carriedStack(net.minecraft.world.item.Items.DIAMOND_PICKAXE, 8.0F, bindings));
			check(TravelBuilder.toolSlot(player, Blocks.NETHER_QUARTZ_ORE.defaultBlockState()) == 35,
					"the last carried slot participates in fastest tool selection");
			// Tool facts are datapack-bound fixture properties, not a physical world claim.
			inventory.clearContent();
			var blackstone = Blocks.BLACKSTONE.defaultBlockState();
			var basalt = Blocks.BASALT.defaultBlockState();
			for (var state : List.of(blackstone, basalt)) {
				check("NO_TOOL".equals(TravelBuilder.toolRefusal(player, state).code()), "no pick is typed for " + state);
			}
			var iron = carriedStack(net.minecraft.world.item.Items.IRON_PICKAXE, 6.0F, bindings);
			inventory.setItem(17, iron);
			check(TravelBuilder.toolRefusal(player, blackstone) == null, "usable iron off hotbar is not missing");
			check(TravelBuilder.mineTicks(player, blackstone, 1.5F)[1] == 8, "inventory-wide iron price remains eight ticks");
			iron.setDamageValue(248);
			check(TravelBuilder.toolRefusal(player, basalt) == null, "two remaining uses are usable under the native guard");
			iron.setDamageValue(249);
			check(TravelBuilder.toolRefusal(player, blackstone) == null, "a one-use pick is spent, not refused as worn (one wear rule, issue #348)");
			check(TravelBuilder.mineTicks(player, blackstone, 1.5F)[1] == 8, "a worn iron pick is priced like any other");
			inventory.setItem(0, iron);
			inventory.setItem(17, net.minecraft.world.item.ItemStack.EMPTY);
			inventory.setItem(35, carriedStack(net.minecraft.world.item.Items.STONE_PICKAXE, 4.0F, bindings));
			check(TravelBuilder.toolRefusal(player, basalt) == null && TravelBuilder.toolSlot(player, basalt) == 0, "the worn selected pick is spent before a sound carried spare");
			inventory.setItem(0, net.minecraft.world.item.ItemStack.EMPTY);
			inventory.setItem(17, iron);
			check(TravelBuilder.toolSlot(player, basalt) == 17, "a worn pick off the hotbar is still spent first");
			check(TravelBuilder.toolRefusal(player, Blocks.OBSIDIAN.defaultBlockState()) != null, "a wrong-tier tool is not harvesting equipment");
			check(TravelBuilder.toolRefusal(player, Blocks.NETHER_WART_BLOCK.defaultBlockState()) == null, "non-tool blocks never get NO_TOOL");
			check(TravelBuilder.maximumTunnelMineTicks(blackstone) == 30, "entry policy remains thirty ticks");
			inventory.clearContent();
			inventory.setItem(17, carriedStack(net.minecraft.world.item.Items.IRON_PICKAXE, 1.1F, bindings));
			check(TravelBuilder.toolRefusal(player, blackstone) == null && TravelBuilder.mineTicks(player, blackstone, 1.5F)[1] > 30, "slow harvesting tool keeps ordinary route refusal");
			inventory.setItem(23, carriedStack(net.minecraft.world.item.Items.NETHERRACK, 1.0F, bindings).copyWithCount(64));
			check(TravelBuilder.blockSlot(player) == 23 && TravelBuilder.blocksOnHotbar(player) == 0,
					"a main-inventory stack is available for building with an empty block hotbar");
			check(TravelBuilder.blocksOffHotbar(player) == 64, "carried block count includes the main inventory");
			inventory.setItem(4, carriedStack(net.minecraft.world.item.Items.COBBLESTONE, 1.0F, bindings).copyWithCount(10));
			check(TravelBuilder.blockSlot(player) == 23, "a bigger main-inventory stack of another block still beats a small hotbar one");
			inventory.setItem(3, carriedStack(net.minecraft.world.item.Items.NETHERRACK, 1.0F, bindings).copyWithCount(20));
			check(TravelBuilder.blockSlot(player) == 3, "a part-used hotbar stack of the same block is built from before a full main-inventory one");
		} catch (ReflectiveOperationException failure) {
			throw new AssertionError("travel carried-supply fixture failed", failure);
		} finally {
			for (var entry : bindings.entrySet()) {
				try {
					var field = net.minecraft.core.Holder.Reference.class.getDeclaredField("components");
					field.setAccessible(true);
					field.set(entry.getKey(), entry.getValue());
				} catch (ReflectiveOperationException failure) { throw new AssertionError("restore travel item fixture", failure); }
			}
		}
	}

	/** Bind just this fixture's mining properties; verifyCore does not load a world's item datapack. */
	private static net.minecraft.world.item.ItemStack carriedStack(net.minecraft.world.item.Item item, float speed,
			java.util.Map<net.minecraft.core.Holder.Reference<net.minecraft.world.item.Item>, net.minecraft.core.component.DataComponentMap> bindings) {
		var holder = item.builtInRegistryHolder();
		if (!bindings.containsKey(holder)) bindings.put(holder, holder.areComponentsBound() ? holder.components() : null);
		var components = net.minecraft.core.component.DataComponentMap.builder()
				.set(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE, speed > 1 ? 1 : 64);
		if (speed > 1) components.set(net.minecraft.core.component.DataComponents.MAX_DAMAGE, 250)
				.set(net.minecraft.core.component.DataComponents.DAMAGE, 0)
				.set(net.minecraft.core.component.DataComponents.TOOL, new net.minecraft.world.item.component.Tool(
						List.of(net.minecraft.world.item.component.Tool.Rule.minesAndDrops(net.minecraft.core.HolderSet.direct(Blocks.NETHER_QUARTZ_ORE.builtInRegistryHolder(), Blocks.BLACKSTONE.builtInRegistryHolder(), Blocks.BASALT.builtInRegistryHolder()), speed)), 1.0F, 1, true));
		holder.bindComponents(components.build());
		return new net.minecraft.world.item.ItemStack(item);
	}

	private static void check(boolean passed, String label) {
		assertions++;
		if (!passed) throw new AssertionError(label);
	}

	/** Air everywhere but the floors and blocks set; cells farther than {@code seenUpTo} from the origin are unseen. */
	private static final class Grid implements WalkabilityView {
		final java.util.Set<GridPosition> solid = new java.util.HashSet<>();
		final java.util.Set<GridPosition> hazard = new java.util.HashSet<>();
		final java.util.Set<GridPosition> exposed = new java.util.HashSet<>();
		int seenUpTo = 30;

		void floor(int x0, int x1, int z0, int z1, int y) {
			for (int x = x0; x <= x1; x++) for (int z = z0; z <= z1; z++) solid.add(new GridPosition(x, y, z));
		}

		@Override
		public Cell cellAt(GridPosition p) {
			if (Math.max(Math.abs(p.x()), Math.abs(p.z())) > seenUpTo) return Cell.UNLOADED;
			if (hazard.contains(p)) return Cell.HAZARD;
			return solid.contains(p) ? Cell.SAFE_SUPPORT : Cell.CLEAR;
		}

		@Override
		public int exposureCost(GridPosition p) {
			return exposed.contains(p) ? 12 : 0;
		}

		@Override
		public boolean lavaFillsNext(GridPosition p) {
			return false;
		}
	}
}
