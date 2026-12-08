package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.client.navigation.GridPosition;
import dev.agaminggod.mineagen.client.navigation.LocalPathfinder;
import dev.agaminggod.mineagen.client.navigation.PathNode;
import dev.agaminggod.mineagen.client.navigation.PathOutcome;
import dev.agaminggod.mineagen.client.navigation.PathPlan;
import dev.agaminggod.mineagen.client.navigation.TraversalType;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

/**
 * The mine_vein ore collect never jumps a one-wide lava gap for a drop (L16 lava-moat, 6 Dec: the pickup walk jumped a
 * lava moat to a raw-iron drop in 3 of 5 trials). The guard lives at edge generation in
 * {@link MinecraftNavigationWorld#canJumpGap}, turned on by the drop-collecting pickup walk, so the planner routes round
 * the lava when a dry way exists and leaves the drop when none does. Dry gap jumps are untouched.
 *
 * <p>Plans run through the real {@link LocalPathfinder} over a {@link MinecraftNavigationWorld} built on a synthetic block
 * world: a stone deck at y 63 with a one-block moat across it at x 2, the body at x 0 and the drop at x 4.
 */
public final class VeinPickupLavaGapVerification {
	private static int assertions;
	private static final BlockState AIR = Blocks.AIR.defaultBlockState();
	private static final BlockState STONE = Blocks.STONE.defaultBlockState();
	private static final BlockState LAVA = Blocks.LAVA.defaultBlockState();
	private static final GridPosition START = new GridPosition(0, 64, 0);
	private static final GridPosition DROP = new GridPosition(4, 64, 0);

	private VeinPickupLavaGapVerification() {
	}

	public static void main(String[] arguments) {
		System.out.println("PASS: " + verify() + " vein pickup lava-gap assertions");
	}

	public static int verify() {
		net.minecraft.SharedConstants.tryDetectVersion();
		net.minecraft.server.Bootstrap.bootStrap();
		assertions = 0;
		verifyMoatJumpedWithoutGuard();
		verifyMoatRefusedWithGuard();
		verifyDryDetourTakenWithGuard();
		verifyDryGapStillJumpedWithGuard();
		return assertions;
	}

	/** Without the guard the only way to the drop is over the lava, so the walk plans the gap jump: the reported bug. */
	private static void verifyMoatJumpedWithoutGuard() {
		PathPlan plan = new LocalPathfinder().findPath(moat(false), START, DROP);
		check(plan.outcome() == PathOutcome.FOUND, "with no guard a route to the drop is found");
		check(jumpsGap(plan), "with no guard the walk jumps the one-wide lava moat (reproduces the moat bug)");
	}

	/** With the guard and no dry way, the lava gap edge is never generated, so no route is found and the drop is left. */
	private static void verifyMoatRefusedWithGuard() {
		PathPlan plan = new LocalPathfinder().findPath(moat(false).refusesLavaGapJumps(), START, DROP);
		check(plan.outcome() != PathOutcome.FOUND, "the guard refuses the lava-gap jump: no route, so the drop is forfeited");
		check(plan.nodes().isEmpty(), "a refused plan carries no route");
	}

	/** With the guard and a dry walkway round the moat, a route is still found and it crosses no lava. */
	private static void verifyDryDetourTakenWithGuard() {
		MinecraftNavigationWorld world = moat(true).refusesLavaGapJumps();
		PathPlan plan = new LocalPathfinder().findPath(world, START, DROP);
		check(plan.outcome() == PathOutcome.FOUND, "with a dry detour the drop is still reachable under the guard");
		check(!jumpsGap(plan), "the found route takes the dry detour, never the lava gap");
		boolean usesDetour = plan.nodes().stream().anyMatch(node -> node.position().z() == 1);
		check(usesDetour, "the route walks round the moat on the dry z+1 bank");
		for (PathNode node : plan.nodes()) {
			check(!(node.position().x() == 2 && node.position().z() == 0 && node.position().y() <= 63),
					"the route never stands on the lava column");
		}
	}

	/** A dry one-wide gap (a deep trench, no lava) is still jumped under the guard: only lava is refused, not every gap. */
	private static void verifyDryGapStillJumpedWithGuard() {
		PathPlan plan = new LocalPathfinder().findPath(dryTrench().refusesLavaGapJumps(), START, DROP);
		check(plan.outcome() == PathOutcome.FOUND, "a dry trench is still crossable under the guard");
		check(jumpsGap(plan), "the guard leaves a dry one-wide gap jump alone");
	}

	private static boolean jumpsGap(PathPlan plan) {
		return plan.nodes().stream().anyMatch(node -> node.traversal() == TraversalType.JUMP_GAP);
	}

	/** The deck at y 63 from x 0..4, a one-block lava moat at x 2; {@code detour} adds a dry stone bank at z 1 round it. */
	private static MinecraftNavigationWorld moat(boolean detour) {
		World world = new World();
		for (int x = 0; x <= 4; x++) world.set(x, 63, 0, STONE);
		world.set(2, 63, 0, LAVA);
		if (detour) for (int x = 1; x <= 3; x++) world.set(x, 63, 1, STONE);
		return build(world);
	}

	/** The deck at y 63 from x 0..4 with a one-block dry gap at x 2, its floor six blocks down (too deep to drop into). */
	private static MinecraftNavigationWorld dryTrench() {
		World world = new World();
		for (int x = 0; x <= 4; x++) if (x != 2) world.set(x, 63, 0, STONE);
		world.set(2, 57, 0, STONE);
		return build(world);
	}

	private static MinecraftNavigationWorld build(World world) {
		return new MinecraftNavigationWorld(world, new SeenTerrain.Reader<>(new SeenTerrain.Memory<>(), world, 1L, null));
	}

	/** A synthetic block world the body has seen everywhere in reach: explicit blocks, deep stone below, air elsewhere. */
	static final class World implements BlockGetter, SeenTerrain.Source<BlockState> {
		private final Map<Long, BlockState> states = new HashMap<>();

		void set(int x, int y, int z, BlockState state) {
			states.put(BlockPos.asLong(x, y, z), state);
		}

		@Override public BlockState getBlockState(BlockPos position) {
			BlockState explicit = states.get(BlockPos.asLong(position.getX(), position.getY(), position.getZ()));
			if (explicit != null) return explicit;
			return position.getY() <= 55 ? STONE : AIR;
		}

		@Override public FluidState getFluidState(BlockPos position) { return getBlockState(position).getFluidState(); }
		@Override public BlockEntity getBlockEntity(BlockPos position) { return null; }
		@Override public int getHeight() { return 384; }
		@Override public int getMinY() { return -64; }
		@Override public BlockState live(int x, int y, int z) { return getBlockState(new BlockPos(x, y, z)); }
		@Override public boolean sees(int x, int y, int z) {
			return x >= -2 && x <= 6 && z >= -2 && z <= 3 && y >= 54 && y <= 67;
		}
		@Override public boolean touches(int x, int y, int z) { return x == 0 && z == 0 && y >= 63 && y <= 65; }
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
		assertions++;
	}
}
