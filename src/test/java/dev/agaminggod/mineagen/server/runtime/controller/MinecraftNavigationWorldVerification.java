package dev.agaminggod.mineagen.server.runtime.controller;

import static dev.agaminggod.mineagen.verification.Verify.assertEquals;
import static dev.agaminggod.mineagen.verification.Verify.assertTrue;
import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.WalkabilityView;
import java.util.List;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.SlabType;

public final class MinecraftNavigationWorldVerification {
	private MinecraftNavigationWorldVerification() {
	}

	public static int verify() {
		assertEquals(WalkabilityView.Cell.SAFE_SUPPORT, classify(Blocks.STONE.defaultBlockState(), false),
				"full blocks remain safe support");
		assertEquals(WalkabilityView.Cell.SAFE_SUPPORT, classify(Blocks.STONE_SLAB.defaultBlockState(), false),
				"slabs are real walkable support");
		assertEquals(WalkabilityView.Cell.SAFE_SUPPORT, classify(Blocks.OAK_STAIRS.defaultBlockState(), false),
				"stairs are real walkable support");
		assertEquals(WalkabilityView.Cell.SAFE_SUPPORT, classify(Blocks.FARMLAND.defaultBlockState(), false),
				"farmland is real walkable support");
		assertEquals(WalkabilityView.Cell.SAFE_SUPPORT, classify(Blocks.DIRT_PATH.defaultBlockState(), false),
				"dirt paths are real walkable support");
		assertEquals(WalkabilityView.Cell.SAFE_SUPPORT, classify(dev.agaminggod.mineagen.compat.McBlocks.WHITE_CARPET.defaultBlockState(), false),
				"carpet support comes from actual collision instead of a block-name allowlist");
		assertEquals(WalkabilityView.Cell.SAFE_SUPPORT, classify(Blocks.SOUL_SAND.defaultBlockState(), false),
				"soul sand supports the player at its actual collision height");

		BlockState closedDoor = Blocks.OAK_DOOR.defaultBlockState().setValue(BlockStateProperties.OPEN, false);
		BlockState openDoor = closedDoor.setValue(BlockStateProperties.OPEN, true);
		assertEquals(WalkabilityView.Cell.BLOCKED, classify(closedDoor, false),
				"closed doors remain collision barriers");
		assertEquals(WalkabilityView.Cell.CLEAR, classify(openDoor, false),
				"open doors are clear navigation space");

		assertEquals(WalkabilityView.Cell.CLEAR, classify(Blocks.WATER.defaultBlockState(), true),
				"bounded one-block-deep water is crossable");
		assertEquals(WalkabilityView.Cell.WATER, classify(Blocks.WATER.defaultBlockState(), false),
				"open water is represented separately so breathing clearance can govern traversal");
		assertEquals(WalkabilityView.Cell.HAZARD, classify(Blocks.LAVA.defaultBlockState(), true),
				"lava never inherits shallow-water traversal");
		BlockState slab = Blocks.STONE_SLAB.defaultBlockState();
		assertEquals(classify(slab, false), classify(slab.setValue(BlockStateProperties.WATERLOGGED, true), false),
				"a waterlogged slab supports like a dry one instead of reading as a hazard");
		assertEquals(WalkabilityView.Cell.BLOCKED, classify(Blocks.OAK_FENCE.defaultBlockState().setValue(BlockStateProperties.WATERLOGGED, true), false),
				"a waterlogged fence is a barrier, not a hazard");
		assertEquals(WalkabilityView.Cell.WATER, classify(Blocks.SEAGRASS.defaultBlockState(), false),
				"seagrass is swimmable water");
		assertEquals(WalkabilityView.Cell.HAZARD, classify(Blocks.MAGMA_BLOCK.defaultBlockState(), false),
				"damaging support remains hazardous");
		assertEquals(WalkabilityView.Cell.BLOCKED, classify(Blocks.OAK_FENCE.defaultBlockState(), false),
				"other partial collision such as fences remains blocked");

		assertEquals(0.5D, collisionHeight(Blocks.STONE_SLAB.defaultBlockState(), 0.5D, 0.5D),
				"bottom slabs expose their half-block standing height");
		double lowStairHeight = Double.POSITIVE_INFINITY;
		double highStairHeight = Double.NEGATIVE_INFINITY;
		for (double x : new double[]{0.25D, 0.75D}) {
			for (double z : new double[]{0.25D, 0.75D}) {
				double height = collisionHeight(Blocks.OAK_STAIRS.defaultBlockState(), x, z);
				lowStairHeight = Math.min(lowStairHeight, height);
				highStairHeight = Math.max(highStairHeight, height);
			}
		}
		assertEquals(0.5D, lowStairHeight, "bottom stairs expose their lower collision surface");
		assertEquals(1.0D, highStairHeight, "bottom stairs retain their upper collision surface");
		assertTrue(Double.isNaN(collisionHeight(Blocks.AIR.defaultBlockState(), 0.5D, 0.5D)),
				"empty space never invents support across a hole or cliff");
		assertTrue(Double.isNaN(collisionHeight(Blocks.STONE.defaultBlockState(), 1.0D, 0.5D)),
				"support from the adjacent block cannot complete a waypoint early");
		double slabTop = 63.0D + collisionHeight(Blocks.STONE_SLAB.defaultBlockState(), 0.5D, 0.5D);
		double stoneTop = 64.0D + collisionHeight(Blocks.STONE.defaultBlockState(), 0.5D, 0.5D);
		assertTrue(!MinecraftNavigationWorld.jumpRiseFeasible(slabTop, stoneTop, MinecraftNavigationWorld.UNBOOSTED_JUMP_RISE),
				"a bottom slab to a full block one level up (1.5 rise) is not an unboosted jump");
		assertTrue(MinecraftNavigationWorld.jumpRiseFeasible(64.0D, 65.0D, MinecraftNavigationWorld.UNBOOSTED_JUMP_RISE),
				"an ordinary one-block step stays a jump");
		assertTrue(MinecraftNavigationWorld.jumpRiseFeasible(stoneTop - 1.0D, slabTop + 1.0D, MinecraftNavigationWorld.UNBOOSTED_JUMP_RISE),
				"full block onto a slab one level up (0.5 rise) stays a jump");
		assertTrue(MinecraftNavigationWorld.jumpRiseFeasible(Double.NaN, 65.0D, MinecraftNavigationWorld.UNBOOSTED_JUMP_RISE),
				"unknown support keeps the grid decision");
		assertTrue(MinecraftNavigationWorld.crouchClearance(Blocks.STONE_SLAB.defaultBlockState()
				.setValue(BlockStateProperties.SLAB_TYPE, SlabType.TOP)
				.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)), "a top slab leaves real clearance for a crouching player");
		assertTrue(!MinecraftNavigationWorld.crouchClearance(Blocks.STONE_SLAB.defaultBlockState()
				.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)), "a bottom slab does not invent a crouch passage through solid collision");
		return 24 + verifyLevelPickupRoute() + verifyRodStep();
	}

	private static int verifyLevelPickupRoute() {
		var terrain = new SeenNavigationVerification.World();
		for (int z = -2; z <= 3; z++) {
			terrain.states.put(new BlockPos(1, 63, z), Blocks.AIR.defaultBlockState());
			terrain.states.put(new BlockPos(1, 62, z), Blocks.STONE.defaultBlockState());
		}
		var start = new dev.agaminggod.mineagen.client.navigation.GridPosition(0, 64, 0);
		var goal = new dev.agaminggod.mineagen.client.navigation.GridPosition(2, 64, 0);
		var planner = new dev.agaminggod.mineagen.client.navigation.LocalPathfinder();
		// A fixed clock: the default 40 ms wall-clock budget can run out on a cold JIT on a slow CI runner, which would test
		// the runner's speed instead of the route rule.
		java.util.function.Function<WalkabilityView, dev.agaminggod.mineagen.client.navigation.PathOutcome> route =
				view -> planner.findPath(view, start, goal, dev.agaminggod.mineagen.client.navigation.LocalPathfinder.MAX_EXPANDED_NODES,
						dev.agaminggod.mineagen.client.navigation.LocalPathfinder.MAX_PLANNING_TIME_NANOS, () -> 0L).outcome();
		var normal = SeenNavigationVerification.sweptView(terrain);
		assertEquals(dev.agaminggod.mineagen.client.navigation.PathOutcome.FOUND,
				route.apply(normal), "ordinary navigation can cross the lower connection");
		var deck = SeenNavigationVerification.sweptView(terrain).onLevel(64);
		assertTrue(route.apply(deck) != dev.agaminggod.mineagen.client.navigation.PathOutcome.FOUND,
				"a deck pickup refuses a route that drops or jumps off its level");
		assertTrue(deck.isStandable(start), "the starting deck stays traversable");
		assertTrue(!deck.canJumpFrom(start), "a deck pickup never plans a gap jump");
		assertEquals(WalkabilityView.Cell.SAFE_SUPPORT, deck.cellAt(new dev.agaminggod.mineagen.client.navigation.GridPosition(1, 62, 0)),
				"refusing a lower route preserves the acquired lower floor fact");
		return 5;
	}

	private static int verifyRodStep() {
		var start = new Vec3(0.5D, 64, 0.5D);
		assertTrue(RodPickupStep.inRange(start, new Vec3(4.25D, 63, -1.5D)), "a nearby lower rod may be approached");
		assertTrue(!RodPickupStep.inRange(start, new Vec3(4.25D, 62, -1.5D)), "a second block down stays off limits");
		assertTrue(!RodPickupStep.inRange(start, new Vec3(9.5D, 63, 0.5D)), "no long deck changes for a rod");
		assertTrue(!RodPickupStep.inRange(start, new Vec3(3.5D, 63.5D, 0.5D)), "a half landing is outside this exception");

		var terrain = new SeenNavigationVerification.World();
		for (int x = 2; x <= 3; x++) {
			terrain.states.put(new BlockPos(x, 63, 0), Blocks.AIR.defaultBlockState());
			terrain.states.put(new BlockPos(x, 62, 0), Blocks.STONE.defaultBlockState());
		}
		var world = SeenNavigationVerification.sweptView(terrain);
		var here = new GridPosition(0, 64, 0);
		var lip = here.offset(1, 0, 0);
		var landing = lip.offset(1, -1, 0);
		var end = landing.offset(1, 0, 0);
		var route = List.of(landing, end);
		assertEquals(new Vec3(1.5D, 64, 0.5D), RodPickupStep.lookout(world, here, end.above()), "observe from the last supported deck tile");
		assertTrue(RodPickupStep.lookout(world, lip, end.above()) == null, "no extra approach when already at the edge");
		assertTrue(RodPickupStep.safeRoute(world, here, List.of(lip), 64, ignored -> false), "approach stays on known upper deck");
		assertTrue(!RodPickupStep.safeRoute(world, here, List.of(lip, landing), 63, ignored -> true), "no sidestepping to bypass a bad descent");
		assertTrue(!RodPickupStep.safeRoute(world, lip, route, 63, landing::equals), "verify the whole lower leg before leaving the deck");
		assertTrue(RodPickupStep.safeRoute(world, lip, route, 63, ignored -> true), "one seen step down and a level walk");
		assertTrue(!RodPickupStep.safeRoute(world, lip, route, 63, ignored -> false), "remembered support alone cannot authorize the drop");
		assertTrue(!RodPickupStep.safeRoute(world, lip, List.of(end), 63, ignored -> true), "never jump a gap for a lower rod");
		assertTrue(!RodPickupStep.safeRoute(world, lip, List.of(landing, lip), 63, ignored -> true), "no lower detour and climb");
		assertTrue(!RodPickupStep.safeRoute(SeenNavigationVerification.view(terrain, new dev.agaminggod.mineagen.server.perception.SeenTerrain.Memory<>(), 1L),
				lip, route, 63, ignored -> true), "an unknown floor is not support");
		terrain.states.put(new BlockPos(2, 63, 1), Blocks.LAVA.defaultBlockState());
		assertTrue(!RodPickupStep.safeRoute(SeenNavigationVerification.sweptView(terrain), lip, route, 63, ignored -> true), "lava beside the step");
		terrain.states.remove(new BlockPos(2, 63, 1));
		terrain.states.put(new BlockPos(2, 65, 0), Blocks.STONE.defaultBlockState());
		assertTrue(!RodPickupStep.safeRoute(SeenNavigationVerification.sweptView(terrain), lip, route, 63, ignored -> true), "headroom through the step");
		terrain.states.remove(new BlockPos(2, 65, 0));
		terrain.states.put(new BlockPos(2, 62, 0), Blocks.AIR.defaultBlockState());
		assertTrue(!RodPickupStep.safeRoute(SeenNavigationVerification.sweptView(terrain), lip, route, 63, ignored -> true), "lost landing invalidates the walk");
		return 17 + verifyAngledPickup();
	}

	private static int verifyAngledPickup() {
		var terrain = new SeenNavigationVerification.World();
		for (int x = -1; x <= 2; x++) {
			terrain.states.put(new BlockPos(x, 63, 2), Blocks.AIR.defaultBlockState());
			terrain.states.put(new BlockPos(x, 62, 2), Blocks.STONE.defaultBlockState());
		}
		var world = SeenNavigationVerification.sweptView(terrain);
		var start = new Vec3(0.4D, 64, -0.4D);
		var rod = new Vec3(1.75D, 63, 4.6D);
		var reach = ServerItemPickupController.pickupStandingRegion(new AABB(0.1D, 64, -0.7D, 0.7D, 65.8D, -0.1D),
				start, new AABB(1.625D, 63, 4.475D, 1.875D, 63.25D, 4.725D));
		var step = new RodPickupStep(start, rod, world, reach);
		assertEquals(new Vec3(0.5D, 64, 1.5D), step.target(), "approach the lip without an unnecessary sideways waypoint");
		assertTrue(step.pickupRegion() == null, "the approach must reach the lookout");
		step.reachedLookout();
		assertEquals(rod, step.target(), "track the real drop after approaching");
		assertTrue(step.pickupRegion().contains(0.5D, 63, 3.5D), "a straight descent can reach the angled rod");
		assertTrue(!step.pickupRegion().contains(1.5D, 63, 3.5D), "do not invite a sidestep along the lip");
		assertTrue(!step.pickupRegion().contains(0.1D, 63, 3.5D), "the selected strip never expands vanilla reach");
		var lip = new GridPosition(0, 64, 1);
		var landing = lip.offset(0, -1, 1);
		assertTrue(!RodPickupStep.safeRoute(world, lip, List.of(landing.offset(1, 0, 0)), 63, ignored -> true), "no diagonal drop");
		assertTrue(!RodPickupStep.safeRoute(world, lip, List.of(landing), 63, ignored -> false), "alignment never substitutes for seeing support");
		assertTrue(!RodPickupStep.safeRoute(world, lip, List.of(lip.offset(1, 0, -2)), 64, ignored -> true), "a stale distant waypoint stays forbidden");
		var east = new RodPickupStep(new Vec3(0.5D, 64, -0.5D), new Vec3(6.5D, 63, 0.75D), world,
				new AABB(5.075D, 60, -0.675D, 7.925D, 63.75D, 2.175D));
		east.reachedLookout();
		assertTrue(east.pickupRegion().contains(5.5D, 63, -0.5D), "eastward approach retains the negative row");
		assertTrue(!east.pickupRegion().contains(5.5D, 63, 0.5D), "eastward approach also excludes the sidestep");
		return 11;
	}

	private static WalkabilityView.Cell classify(BlockState state, boolean boundedShallowWater) {
		return MinecraftNavigationWorld.classifyCell(
				state,
				state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO),
				boundedShallowWater
		);
	}

	private static double collisionHeight(BlockState state, double localX, double localZ) {
		return MinecraftNavigationWorld.collisionHeightAt(
				state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO),
				localX,
				localZ
		);
	}

}
