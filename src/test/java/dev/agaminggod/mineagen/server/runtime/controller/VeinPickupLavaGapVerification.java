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
		verifyUnseenFallLavaRefusedWithGuard();
		verifyDeepSeenLavaRefusedWithGuard();
		return assertions;
	}

	/** Without the guard the only way to the drop is over the lava, so the walk plans the gap jump: the reported bug. */
	private static void verifyMoatJumpedWithoutGuard() {
		PathPlan plan = plan(moat(false));
		check(plan.outcome() == PathOutcome.FOUND, "with no guard a route to the drop is found: " + plan.outcome());
		check(jumpsGap(plan), "with no guard the walk jumps the one-wide lava moat (reproduces the moat bug)");
	}

	/** With the guard and no dry way, the lava gap edge is never generated, so no route is found and the drop is left. */
	private static void verifyMoatRefusedWithGuard() {
		PathPlan plan = plan(moat(false).refusesLavaGapJumps());
		check(plan.outcome() == PathOutcome.NO_PATH, "the guard refuses the lava-gap jump: no route, so the drop is forfeited: " + plan.outcome());
		check(plan.nodes().isEmpty(), "a refused plan carries no route");
	}

	/** With the guard and a dry walkway round the moat, a route is still found and it crosses no lava. */
	private static void verifyDryDetourTakenWithGuard() {
		MinecraftNavigationWorld world = moat(true).refusesLavaGapJumps();
		PathPlan plan = plan(world);
		check(plan.outcome() == PathOutcome.FOUND, "with a dry detour the drop is still reachable under the guard: " + plan.outcome());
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
		PathPlan plan = plan(dryTrench().refusesLavaGapJumps());
		check(plan.outcome() == PathOutcome.FOUND, "a dry trench is still crossable under the guard: " + plan.outcome());
		check(jumpsGap(plan), "the guard leaves a dry one-wide gap jump alone");
	}

	/**
	 * A gap the body would clear whose fall it has not mapped and that hides lava below the rim. The gap floor itself is
	 * seen clear, so the swept-jump arc is decided and the unguarded walk jumps the gap (the fall only charges exposure
	 * cost). With the guard, a fall the body cannot read to the bottom as lava-free is refused, so the drop over the
	 * unmapped shaft is left rather than risked. This is the case the swept-jump check does not already cover (it reads
	 * only the rim, {@code from.y()-1}), and the one that would fail open if the guard only refused lava it had seen.
	 */
	private static void verifyUnseenFallLavaRefusedWithGuard() {
		PathPlan unguarded = plan(deepGapHidingLava());
		check(unguarded.outcome() == PathOutcome.FOUND, "with no guard a route over the unmapped-fall gap is found: " + unguarded.outcome());
		check(jumpsGap(unguarded), "with no guard the walk jumps a gap whose fall hides lava it has not seen");

		PathPlan guarded = plan(deepGapHidingLava().refusesLavaGapJumps());
		check(guarded.outcome() == PathOutcome.NO_PATH, "the guard refuses a gap whose fall it cannot prove lava-free: no route: " + guarded.outcome());
		check(guarded.nodes().isEmpty(), "a refused unmapped-fall plan carries no route");
	}

	/**
	 * A gap the body would clear whose fall drops onto seen lava six blocks down, past a short slip's reach. The rim is
	 * seen clear so the unguarded walk jumps it; the guard reads the fall to the lava and refuses, leaving the drop. This
	 * is the case a guard that looked only a few blocks under the rim would miss.
	 */
	private static void verifyDeepSeenLavaRefusedWithGuard() {
		PathPlan unguarded = plan(deepLavaPit());
		check(unguarded.outcome() == PathOutcome.FOUND, "with no guard a route over the deep-lava pit is found: " + unguarded.outcome());
		check(jumpsGap(unguarded), "with no guard the walk jumps a gap whose fall lands in lava six blocks down");

		PathPlan guarded = plan(deepLavaPit().refusesLavaGapJumps());
		check(guarded.outcome() == PathOutcome.NO_PATH, "the guard reads the whole fall and refuses the deep-lava gap: no route: " + guarded.outcome());
		check(guarded.nodes().isEmpty(), "a refused deep-lava plan carries no route");
	}

	/**
	 * Isolate route choice from scheduler delays. A real deadline can stop the search before it examines the
	 * gap and used to pass as a refusal. Keep the node bound. LocalPathfinderVerification tests the deadline.
	 */
	private static PathPlan plan(MinecraftNavigationWorld world) {
		return new LocalPathfinder().findPath(world, START, DROP, LocalPathfinder.MAX_EXPANDED_NODES,
				LocalPathfinder.MAX_PLANNING_TIME_NANOS, () -> 0L);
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

	/**
	 * The deck at y 63 from x 0..4 with a one-block gap at x 2. The gap rim (y 63) is seen clear so the body will jump,
	 * but the shaft below is unmapped (unseen) and hides lava two blocks down, within a slip's reach.
	 */
	private static MinecraftNavigationWorld deepGapHidingLava() {
		World world = new World();
		for (int x = 0; x <= 4; x++) if (x != 2) world.set(x, 63, 0, STONE);
		world.set(2, 61, 0, LAVA);
		for (int y = 62; y >= 59; y--) world.hide(2, y, 0);
		return build(world);
	}

	/**
	 * The deck at y 63 from x 0..4 with a one-block gap at x 2; the whole fall is seen, dry down to lava six blocks below
	 * the body (y 58), well past the few blocks under the rim a short-sighted guard would read.
	 */
	private static MinecraftNavigationWorld deepLavaPit() {
		World world = new World();
		for (int x = 0; x <= 4; x++) if (x != 2) world.set(x, 63, 0, STONE);
		world.set(2, 58, 0, LAVA);
		return build(world);
	}

	private static MinecraftNavigationWorld build(World world) {
		return new MinecraftNavigationWorld(world, new SeenTerrain.Reader<>(new SeenTerrain.Memory<>(), world, 1L, null));
	}

	/** A synthetic block world the body has seen everywhere in reach: explicit blocks, deep stone below, air elsewhere. */
	static final class World implements BlockGetter, SeenTerrain.Source<BlockState> {
		private final Map<Long, BlockState> states = new HashMap<>();
		private final java.util.Set<Long> hidden = new java.util.HashSet<>();

		void set(int x, int y, int z, BlockState state) {
			states.put(BlockPos.asLong(x, y, z), state);
		}

		/** Marks a cell the body has not yet seen: {@link #sees} returns false for it though the block is set. */
		void hide(int x, int y, int z) {
			hidden.add(BlockPos.asLong(x, y, z));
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
			if (hidden.contains(BlockPos.asLong(x, y, z))) return false;
			return x >= -2 && x <= 6 && z >= -2 && z <= 3 && y >= 54 && y <= 67;
		}
		@Override public boolean touches(int x, int y, int z) { return x == 0 && z == 0 && y >= 63 && y <= 65; }
	}

	private static void check(boolean condition, String message) {
		if (!condition) throw new AssertionError(message);
		assertions++;
	}
}
