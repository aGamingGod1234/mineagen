package dev.agaminggod.mineagen.server.runtime.controller;

import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.perception.PoolMemory;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.runtime.ElapsedTimeAccumulator;
import dev.agaminggod.mineagen.server.runtime.ServerCastObsidianController;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Looks again at lava the body remembers ({@link PoolMemory}) before an order gives up on it: turns to it, walks nearer,
 * opens the blocks in the line of sight and, with the lava in view, those in the body's way. Succeeds only with a source in
 * view; it takes no lava itself.
 */
public final class PoolRevisit implements ServerController {
	/** One break through the ordinary gates; lava under the block is no bar. Refusals are thrown as {@link AgentDomainException}. */
	public interface Opener {
		ServerController open(ServerPlayer body, BlockPos at, long timeoutMs);
	}

	public static final long TIMEOUT_MS = 90_000L;
	static final int MAX_TARGETS = 3, MAX_WALKS = 5, MAX_OPENS = 8;
	/** From this near a bucket reaches the lava: no walk nearer. */
	static final double OPEN_FROM = 4.0D;

	private final List<BlockPos> sources;
	private final Predicate<BlockPos> keep;
	private final Opener opener;
	private final ElapsedTimeAccumulator elapsed;
	private final long timeoutMs;
	private final Set<BlockPos> givenUp = new HashSet<>();
	private BlockPos target;
	private int targets, walks, opens, pause;
	private boolean noWay;
	/** The source seen at the last look. */
	private BlockPos inView;
	private ServerController child;
	private String why = "";

	/** {@code sources}: where to look, nearest first. {@code keep}: cells never opened. */
	public PoolRevisit(List<BlockPos> sources, Predicate<BlockPos> keep, Opener opener, long now, long timeoutMs) {
		this.sources = List.copyOf(sources);
		this.keep = keep;
		this.opener = opener;
		this.elapsed = new ElapsedTimeAccumulator(now);
		this.timeoutMs = Math.min(TIMEOUT_MS, Math.max(1L, timeoutMs));
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		long left = timeoutMs - elapsed.advance(now);
		if (left <= 0L) return inView != null ? seenAgain() : failed("time ran out");
		if (child != null) {
			TickResult result = child.tick(player, now);
			if (result.state() == State.RUNNING) return TickResult.running(0.0D);
			child.cancel(player);
			child = null;
			if (result.state() != State.SUCCEEDED) { noWay = true; why = result.reasonCode() + " " + result.message(); }
			pause = 4;
		}
		if (pause > 0) { pause--; return TickResult.running(0.0D); }
		if (target == null) {
			target = targets >= MAX_TARGETS ? null : sources.stream().filter(at -> givenUp.stream().noneMatch(old -> old.closerThan(at, 3.0D))).findFirst().orElse(null);
			if (target == null) return failed(why.isEmpty() ? "no spot left to look at" : why);
			targets++;
			walks = 0;
			opens = 0;
			noWay = false;
		}
		Vec3 aim = Vec3.atBottomCenterOf(target).add(0.0D, 0.85D, 0.0D);
		if (!ServerLookController.turnToward(player, aim)) return TickResult.running(0.0D);
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		boolean first = inView == null;
		inView = null;
		for (BlockPos at : sources) {
			if (!at.closerThan(target, 8.0D) || !seen.seesNow(at.getX(), at.getY(), at.getZ()) || !source(seen.known(at.getX(), at.getY(), at.getZ()))) continue;
			PoolMemory.saw(player, at);
			inView = at;
			// The ground by the pool is in view with it: a walk that found no way before may find one now.
			if (first) noWay = false;
			break;
		}
		double away = player.getEyePosition().distanceTo(aim);
		if (inView != null && away <= OPEN_FROM) return seenAgain();
		if (inView == null && seen.seesNow(target.getX(), target.getY(), target.getZ())) {
			PoolMemory.forget(player, target);
			return next(target.toShortString() + " holds no lava source now");
		}
		if (!noWay && walks < MAX_WALKS && away > OPEN_FROM) {
			walks++;
			child = new ServerNavigationController(standNear(player, seen), 2.0D, false, now, Math.min(30_000L, left));
			return TickResult.running(0.0D);
		}
		BlockPos cell = inView == null ? hit(player, player.getEyePosition(), aim, ClipContext.Block.OUTLINE, ClipContext.Fluid.ANY) : inBodysWay(player, aim);
		String refused = cell == null ? "nothing seen in the way" : opens >= MAX_OPENS ? opens + " blocks opened"
				: refusal(cell, player.blockPosition(), at -> seen.known(at.getX(), at.getY(), at.getZ()), lavaBeside(player, cell), keep);
		if (refused == null && ServerBuildController.clearTicks(player, player.level(), cell, player.level().getBlockState(cell)) > ServerBuildController.MAX_CLEAR_TICKS)
			refused = "no carried tool mines the block at " + cell.toShortString() + " in time";
		if (refused != null) return inView != null ? seenAgain() : next(refused);
		try {
			child = opener.open(player, cell, Math.min(15_000L, left));
			opens++;
			if (inView != null) noWay = false;
			return TickResult.running(0.0D);
		} catch (AgentDomainException blocked) {
			return inView != null ? seenAgain() : next(blocked.getMessage());
		}
	}

	/** The lava to look for, and any other remembered right beside {@code cell}: a pocket the caller passes over still runs out. */
	private Set<BlockPos> lavaBeside(ServerPlayer player, BlockPos cell) {
		Set<BlockPos> lava = new HashSet<>(sources);
		lava.addAll(PoolMemory.near(player, cell, 1, 1, 1));
		return lava;
	}

	private static BlockPos hit(ServerPlayer player, Vec3 from, Vec3 to, ClipContext.Block shape, ClipContext.Fluid fluid) {
		BlockHitResult hit = player.level().clip(new ClipContext(from, to, shape, fluid, player));
		return hit.getType() == HitResult.Type.BLOCK ? hit.getBlockPos().immutable() : null;
	}

	/** The first block at head height, then at foot height, straight ahead toward the target within reach; null when both are open. */
	private static BlockPos inBodysWay(ServerPlayer player, Vec3 aim) {
		double dx = aim.x - player.getX(), dz = aim.z - player.getZ();
		boolean alongX = Math.abs(dx) >= Math.abs(dz);
		double ahead = Math.min(4.0D, Math.max(Math.abs(dx), Math.abs(dz)));
		Vec3 step = new Vec3(alongX ? Math.copySign(ahead, dx) : 0.0D, 0.0D, alongX ? 0.0D : Math.copySign(ahead, dz));
		for (double height : new double[] { 1.5D, 0.5D }) {
			Vec3 from = player.position().add(0.0D, height, 0.0D);
			BlockPos cell = hit(player, from, from.add(step), ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE);
			if (cell != null) return cell;
		}
		return null;
	}

	private TickResult seenAgain() {
		return TickResult.succeeded("POOL_SEEN", "Lava seen again at " + inView.toShortString());
	}

	private TickResult next(String reason) {
		givenUp.add(target);
		target = null;
		why = reason;
		return TickResult.running(0.0D);
	}

	private static TickResult failed(String reason) {
		return TickResult.failed("POOL_NOT_SEEN", reason, 0.0D);
	}

	/**
	 * Why {@code cell} is left closed, or null: the body's own cells and floor, a kept cell, and any cell with lava remembered
	 * or fluid known beside or over it (it would run out through the hole; under the block it stays) or sand resting on it.
	 */
	public static String refusal(BlockPos cell, BlockPos feet, Function<BlockPos, BlockState> known, Set<BlockPos> lava, Predicate<BlockPos> keep) {
		if (cell.equals(feet) || cell.equals(feet.above()) || cell.equals(feet.below())) return "the body stands on or in the block in the way";
		if (keep.test(cell)) return "the block in the way at " + cell.toShortString() + " is part of the frame";
		BlockState state = known.apply(cell);
		if (state != null && !state.getFluidState().isEmpty()) return "fluid is in the way at " + cell.toShortString();
		for (Direction side : Direction.values()) {
			if (side == Direction.DOWN) continue;
			BlockPos beside = cell.relative(side);
			BlockState next = known.apply(beside);
			if (lava.contains(beside) && (next == null || source(next)) || next != null && !next.getFluidState().isEmpty())
				return "lava or water lies beside the block in the way at " + cell.toShortString();
		}
		BlockState over = known.apply(cell.above());
		return over != null && over.getBlock() instanceof FallingBlock ? "a falling block rests on the one in the way at " + cell.toShortString() : null;
	}

	/** Known dry standing ground in sight range of the target, nearest it, else a point 3 blocks short of it. */
	private Vec3 standNear(ServerPlayer player, SeenTerrain.Reader<BlockState> seen) {
		BlockPos best = null;
		double bestCost = Double.MAX_VALUE;
		for (BlockPos at : BlockPos.betweenClosed(target.offset(-4, -2, -4), target.offset(4, 4, 4))) {
			double cost = Math.sqrt(at.distSqr(target)) + 0.3D * Math.sqrt(at.distSqr(player.blockPosition()));
			if (cost >= bestCost || !ServerCastObsidianController.standable(cell -> seen.known(cell.getX(), cell.getY(), cell.getZ()), player.level(), at)) continue;
			bestCost = cost;
			best = at.immutable();
		}
		if (best != null) return Vec3.atBottomCenterOf(best);
		double dx = player.getX() - (target.getX() + 0.5D), dz = player.getZ() - (target.getZ() + 0.5D), length = Math.max(1.0D, Math.sqrt(dx * dx + dz * dz));
		return Vec3.atBottomCenterOf(BlockPos.containing(target.getX() + 0.5D + dx / length * 3.0D, target.getY() + 1, target.getZ() + 0.5D + dz / length * 3.0D));
	}

	private static boolean source(BlockState state) {
		return PoolMemory.lavaSource(state);
	}

	@Override
	public void cancel(ServerPlayer player) {
		if (child != null) child.cancel(player);
		child = null;
	}

	@Override
	public void resumed(ServerPlayer player) {
		if (child != null) child.resumed(player);
	}
}
