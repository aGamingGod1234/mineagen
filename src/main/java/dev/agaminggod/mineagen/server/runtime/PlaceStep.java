package dev.agaminggod.mineagen.server.runtime;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentDomainException;
import dev.agaminggod.mineagen.server.Switches;
import dev.agaminggod.mineagen.server.perception.SeenTerrain;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.server.runtime.BlockPlacementGeometry.Cause;
import dev.agaminggod.mineagen.server.runtime.controller.ServerController;
import dev.agaminggod.mineagen.server.runtime.controller.ServerNavigationController;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * place_block that cannot be done from where the body stands goes to where it can, as a player does: aside when the body is
 * in the way, nearer, round to the side that shows a face to click, or crouched out over the edge of the block it stands
 * on. Spots come only from terrain the player has seen; the real click has the last word. With no such spot the order fails
 * as before. Switch body.placeStep.
 */
final class PlaceStep {
	/** The game's keys, held under the action's own lease. */
	interface Keys {
		void press(AgentInputState state);

		void let();
	}

	/** Where to stand: the middle of a cell, or from there {@link #OUT} toward {@code lean}, crouched. */
	record Spot(BlockPos cell, double floor, Direction lean, double cost) {
		double x() { return cell.getX() + 0.5D + (lean == null ? 0.0D : OUT * lean.getStepX()); }
		double z() { return cell.getZ() + 0.5D + (lean == null ? 0.0D : OUT * lean.getStepZ()); }
		Vec3 eye() { return new Vec3(x(), floor + (lean == null ? EYE : CROUCHED_EYE), z()); }
		AABB body() { return new AABB(x() - HALF, floor, z() - HALF, x() + HALF, floor + (lean == null ? 1.8D : 1.5D), z() + HALF); }
	}

	private record Node(BlockPos cell, double floor, double cost) {
	}

	private enum Stage { ASK, LOOK, HOME, WALK, STEP, LEAN, SETTLE, DONE }

	/** Game time an order may spend getting to its spot, on top of the placing itself. */
	static final long MAX_MS = 15_000L;
	/** The value of faceMode a helper's own order carries: it picks another cell itself, so the body stays. */
	static final String HERE = "here";
	/** Past the lip by this much the block's side shows, with 0.08 of the body still held up. */
	static final double OUT = 0.72D;
	private static final Set<Cause> ELSEWHERE = java.util.EnumSet.of(Cause.SUPPORT_FACE_HIDDEN, Cause.SUPPORT_NOT_OBSERVED, Cause.OUT_OF_REACH,
			Cause.BODY_IN_DESTINATION, Cause.PLACEMENT_STATE_MISMATCH);
	private static final double EYE = 1.62D, CROUCHED_EYE = 1.27D, HALF = 0.3D;
	private static final double MAX_COST = 12.0D, LEAN_COST = 0.6D;
	private static final double STEP_UP = 0.6D, JUMP_UP = 1.25D, STEP_DOWN = 1.01D;
	private static final double MIDDLE = 0.12D, OFF_MIDDLE = 0.25D, OUT_ENOUGH = 0.55D;
	/** A fall this deep hurts, and a hit could push a leaning body into it. */
	private static final int DEEP = 4;
	private static final int SPOTS = 4, LOOK_TICKS = 12, SETTLE_TICKS = 3, MOVE_TICKS = 60, BACK_TICKS = 40, AIR_TICKS = 20;
	private static final long WALK_MS = 8_000L;

	private final BlockPos block;
	private final Direction requested;
	private final AABB shape;
	private final Set<String> tried = new HashSet<>();
	private boolean strict, looked, approached, near;
	private Stage stage = Stage.ASK;
	private int ticks, stageTicks, backTicks;
	private float health = Float.NaN;
	private Spot spot;
	private Direction leaning;
	/** The block it leans out from, and where it stood when the order came. */
	private BlockPos ledge, from;
	private ServerNavigationController walk;
	private AgentInputStates.MotorState motor;

	/** {@code shape}: the placed block's collision box in its own cell, or null when a body can stand in it. */
	PlaceStep(BlockPos block, Direction requested, boolean strict, AABB shape) {
		this.block = block.immutable();
		this.requested = requested;
		this.strict = strict;
		this.shape = shape;
	}

	/** Null when the switch is off or the order asks to be done from here. */
	static PlaceStep of(JsonObject arguments, BlockPos block, Direction requested, boolean strict, BlockState placed) {
		if (!Switches.get("body.placeStep") || arguments.has("faceMode") && HERE.equals(arguments.get("faceMode").getAsString())) return null;
		VoxelShape collision = placed.getCollisionShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
		return new PlaceStep(block, requested, strict, collision.isEmpty() ? null : collision.bounds());
	}

	/** Whether standing somewhere else can lift this refusal. */
	static boolean liftable(AgentDomainException refusal) {
		return refusal.causeCode() != null && ELSEWHERE.stream().anyMatch(cause -> cause.name().equals(refusal.causeCode()));
	}

	boolean crouched() {
		return leaning != null;
	}

	long spentMs() {
		return ticks * 50L;
	}

	/** For the result, so that the player knows it stands somewhere else now. */
	String note() {
		if (spot == null) return near ? "; walked nearer to place it" : "";
		String at = spot.cell().getX() + "," + spot.cell().getY() + "," + spot.cell().getZ();
		return spot.lean() != null ? "; leaned out over the " + spot.lean().getSerializedName() + " edge of " + at + " to place it"
				: "; stepped from " + from.getX() + "," + from.getY() + "," + from.getZ() + " to " + at + " to place it";
	}

	/** One tick of getting there; false once the block can be placed from here or nothing better is known. */
	boolean steps(ServerPlayer player, long now, Keys keys, Supplier<AgentDomainException> refusal) {
		if (stage == Stage.DONE) return false;
		if (Float.isNaN(health)) health = player.getHealth();
		// Hit on the way: the order ends as it would have, and the player decides.
		if (player.getHealth() < health || ticks * 50L >= MAX_MS) return done(player);
		boolean going = switch (stage) {
			case ASK -> ask(player, now, keys, refusal);
			case LOOK -> look(player, keys);
			case HOME -> home(player, now, keys);
			case WALK -> walk(player, now);
			case STEP -> step(player, now, keys);
			case LEAN -> lean(player, now, keys);
			case SETTLE -> settle(player, now, keys);
			case DONE -> false;
		};
		if (going) ticks++;
		return going;
	}

	/** One tick back to the middle of its block after leaning out, also while a hit has it in the air; false once that is over. */
	boolean back(ServerPlayer player, long now, Keys keys) {
		if (leaning == null) return false;
		if (backOver(player.onGround(), off(player, ledge), player.getY() - ledge.getY(), ++backTicks)) {
			leaning = null;
			return false;
		}
		toward(player, ledge.getX() + 0.5D, ledge.getZ() + 0.5D, now, keys);
		return true;
	}

	/** Back is over in the middle of the block, on ground lower down, or when it has taken too long; never just for being in the air. */
	static boolean backOver(boolean onGround, double off, double above, int ticks) {
		return ticks > BACK_TICKS || onGround && (off <= MIDDLE || above < -STEP_DOWN);
	}

	/** What a stopped order answers: how the placing ended when only the way back from the edge was cut short, else the stop. */
	static <T> T kept(T placed, Supplier<T> stopped) {
		return placed != null ? placed : stopped.get();
	}

	/** The action was cancelled or paused on the way. */
	void cancel(ServerPlayer player) {
		motor = null;
		if (walk != null) walk.cancel(player);
		walk = null;
	}

	/** A reflex moved the body meanwhile: look again from where it stands now. */
	void resumed(ServerPlayer player) {
		cancel(player);
		if (leaning != null && off(player, ledge) > 1.0D) leaning = null;
		health = player.getHealth();
		to(Stage.ASK);
	}

	private boolean done(ServerPlayer player) {
		cancel(player);
		stage = Stage.DONE;
		return false;
	}

	private void to(Stage next) {
		stage = next;
		stageTicks = 0;
	}

	private boolean ask(ServerPlayer player, long now, Keys keys, Supplier<AgentDomainException> refusal) {
		AgentDomainException refused = refusal.get();
		if (refused == null || !liftable(refused)) return done(player);
		if (player.isInWater() || player.onClimbable() || player.isPassenger()) return done(player);
		if (!player.onGround()) return ++stageTicks <= AIR_TICKS || done(player);
		// Seen from here only by another face that would turn the block: only the face asked for will do.
		if (Cause.PLACEMENT_STATE_MISMATCH.name().equals(refused.causeCode())) strict = true;
		SeenTerrain.Reader<BlockState> seen = SeenTerrain.of(player);
		BlockState there = seen.known(block.getX(), block.getY(), block.getZ());
		if (there != null && !there.canBeReplaced() || tried.size() >= SPOTS) return done(player);
		BreakSightline.SeenWorld world = world(player, seen);
		BlockPos feet = footing(world, player.getBoundingBox());
		if (feet == null) return done(player);
		if (from == null) from = feet;
		Spot next = next(world, feet, off(player, feet) > OFF_MIDDLE, player.blockInteractionRange(), threatened(player));
		if (next != null) {
			tried.add(key(next));
			spot = next;
			if (leaning != null) to(Stage.HOME);
			else set(player, world, feet, now, keys);
			return true;
		}
		if (!looked) {
			looked = true;
			to(Stage.LOOK);
			return true;
		}
		double away = Math.sqrt(new AABB(block).distanceToSqr(player.getEyePosition()));
		if (!approached && leaning == null && away > player.blockInteractionRange() && away <= MAX_COST) {
			approached = true;
			spot = null;
			walkTo(Vec3.atBottomCenterOf(block), 2.5D, now, keys);
			return true;
		}
		return done(player);
	}

	private void set(ServerPlayer player, BreakSightline.SeenWorld world, BlockPos feet, long now, Keys keys) {
		if (beside(world, feet, spot)) to(Stage.STEP);
		else walkTo(new Vec3(spot.cell().getX() + 0.5D, spot.floor(), spot.cell().getZ() + 0.5D), 0.4D, now, keys);
	}

	/** In from the edge before it goes to another spot. */
	private boolean home(ServerPlayer player, long now, Keys keys) {
		if (back(player, now, keys)) return true;
		backTicks = 0;
		BreakSightline.SeenWorld world = world(player, SeenTerrain.of(player));
		BlockPos feet = footing(world, player.getBoundingBox());
		if (feet == null) return done(player);
		set(player, world, feet, now, keys);
		return true;
	}

	private boolean look(ServerPlayer player, Keys keys) {
		AgentInputState at = AgentInputStates.lookingAt(player, Vec3.atCenterOf(block), 0.0F, 0.0F, false, crouched(), false, false, false, InteractionHand.MAIN_HAND);
		keys.press(new AgentInputState(0.0F, 0.0F, false, crouched(), false, false, false, AgentInputStates.turnYaw(player.getYRot(), at.yaw()),
				AgentInputStates.turnPitch(player.getXRot(), at.pitch()), player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
		if (++stageTicks >= LOOK_TICKS) to(Stage.ASK);
		return true;
	}

	private void walkTo(Vec3 place, double tolerance, long now, Keys keys) {
		keys.let();
		motor = null;
		walk = new ServerNavigationController(place, tolerance, false, now, WALK_MS);
		to(Stage.WALK);
	}

	private boolean walk(ServerPlayer player, long now) {
		ServerController.TickResult result = walk.tick(player, now);
		if (result.state() == ServerController.State.RUNNING) return true;
		walk.cancel(player);
		walk = null;
		boolean there = result.state() == ServerController.State.SUCCEEDED;
		if (there && spot == null) {
			near = true;
			looked = false;
		}
		to(there && spot != null ? Stage.STEP : Stage.ASK);
		return true;
	}

	private boolean step(ServerPlayer player, long now, Keys keys) {
		if (off(player, spot.cell()) <= MIDDLE) {
			leaning = spot.lean();
			ledge = spot.cell();
			to(leaning == null ? Stage.SETTLE : Stage.LEAN);
			hold(player, now, keys, true);
			return true;
		}
		if (++stageTicks > MOVE_TICKS) to(Stage.ASK);
		toward(player, spot.cell().getX() + 0.5D, spot.cell().getZ() + 0.5D, now, keys);
		return true;
	}

	private boolean lean(ServerPlayer player, long now, Keys keys) {
		double out = (player.getX() - spot.cell().getX() - 0.5D) * leaning.getStepX() + (player.getZ() - spot.cell().getZ() - 0.5D) * leaning.getStepZ();
		if (out >= OUT || ++stageTicks > MOVE_TICKS) {
			to(out >= OUT_ENOUGH ? Stage.SETTLE : Stage.ASK);
			hold(player, now, keys, true);
			return true;
		}
		// Aimed a little farther than it goes, so that it does not slow down before it is there.
		toward(player, spot.x() + 0.2D * leaning.getStepX(), spot.z() + 0.2D * leaning.getStepZ(), now, keys);
		return true;
	}

	/** Standing up or stopping changes where the eye is: judged only once that is over. */
	private boolean settle(ServerPlayer player, long now, Keys keys) {
		hold(player, now, keys, crouched());
		if (++stageTicks >= SETTLE_TICKS) to(Stage.ASK);
		return true;
	}

	private void hold(ServerPlayer player, long now, Keys keys, boolean sneak) {
		press(player, new AgentInputStates.MotorTarget(player.getYRot(), player.getXRot(), false, false, false), sneak, now, keys);
	}

	/** Crouched, so that no edge on the way is walked off, with the eyes on the block's cell. */
	private void toward(ServerPlayer player, double x, double z, long now, Keys keys) {
		double dx = x - player.getX(), dz = z - player.getZ();
		AgentInputState at = AgentInputStates.lookingAt(player, Vec3.atCenterOf(block), 0.0F, 0.0F, false, true, false, false, false, InteractionHand.MAIN_HAND);
		press(player, new AgentInputStates.MotorTarget(at.yaw(), at.pitch(), true, false, false, (float) Math.toDegrees(Math.atan2(-dx, dz))), true, now, keys);
	}

	private void press(ServerPlayer player, AgentInputStates.MotorTarget target, boolean sneak, long now, Keys keys) {
		if (motor == null) motor = AgentInputStates.MotorState.initial(player.getYRot(), player.getXRot());
		AgentInputStates.MotorStep step = AgentInputStates.stepMotor(motor, target, now);
		motor = step.state();
		keys.press(new AgentInputState(step.forward(), step.strafe(), false, sneak, false, false, false,
				step.state().yaw(), step.state().pitch(), player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
	}

	private static double off(ServerPlayer player, BlockPos cell) {
		return Math.max(Math.abs(player.getX() - cell.getX() - 0.5D), Math.abs(player.getZ() - cell.getZ() - 0.5D));
	}

	private static boolean threatened(ServerPlayer player) {
		return !player.level().getEntitiesOfClass(LivingEntity.class, player.getBoundingBox().inflate(ThreatPerception.RANGE),
				entity -> entity != player && ThreatPerception.isSensedThreat(player, entity)).isEmpty();
	}

	private static BreakSightline.SeenWorld world(ServerPlayer player, SeenTerrain.Reader<BlockState> seen) {
		return new BreakSightline.SeenWorld(player.level().getMinY(), player.level().getHeight()) {
			@Override
			BlockState knownState(BlockPos position) {
				return seen.known(position.getX(), position.getY(), position.getZ());
			}
		};
	}

	private static String key(Spot spot) {
		return spot.cell().asLong() + ":" + spot.lean();
	}

	/** The nearest untried spot, by the steps to it, from which the block can be clicked into its cell; null when none is known. */
	Spot next(BreakSightline.SeenWorld world, BlockPos feet, boolean offMiddle, double reach, boolean threatened) {
		List<Spot> spots = new ArrayList<>();
		for (Node node : around(world, feet)) {
			if (!node.cell().equals(feet) || offMiddle) spots.add(new Spot(node.cell(), node.floor(), null, node.cost()));
			for (Direction way : Direction.Plane.HORIZONTAL) {
				if (overhangs(world, node, way, threatened)) spots.add(new Spot(node.cell(), node.floor(), way, node.cost() + LEAN_COST));
			}
		}
		spots.sort(Comparator.comparingDouble(Spot::cost));
		AABB placed = shape == null ? null : shape.move(block).deflate(1.0E-4D);
		for (Spot candidate : spots) {
			if (tried.contains(key(candidate)) || placed != null && placed.intersects(candidate.body())) continue;
			if (shows(world, candidate.eye(), reach)) return candidate;
		}
		return null;
	}

	/** Whether some face that places into the cell can be clicked from this eye, by what has been seen. */
	private boolean shows(BreakSightline.SeenWorld world, Vec3 eye, double reach) {
		if (new AABB(block).distanceToSqr(eye) > (reach + 1.0D) * (reach + 1.0D)) return false;
		CollisionContext context = CollisionContext.empty();
		BlockState there = world.knownState(block);
		boolean covered = there != null && !there.isAir() && there.canBeReplaced();
		for (Direction face : Direction.values()) {
			if (strict && face != requested) continue;
			BlockPos support = ServerActionExecutor.placementSupport(block, face);
			BlockState state = world.knownState(support);
			if (state == null || state.canBeReplaced()) continue;
			if (TargetSightline.block(world, context, eye, support, reach, face) != null) return true;
			if (covered && TargetSightline.block(world, context, eye, block, reach, face) != null) return true;
		}
		return false;
	}

	/** Every seen cell a few steps away, each with what it costs to get there; never through the block's own cell. */
	private List<Node> around(BreakSightline.SeenWorld world, BlockPos feet) {
		Map<BlockPos, Double> best = new HashMap<>();
		PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingDouble(Node::cost));
		List<Node> found = new ArrayList<>();
		double floor = floor(world, feet);
		if (Double.isNaN(floor)) return found;
		open.add(new Node(feet, floor, 0.0D));
		best.put(feet, 0.0D);
		while (!open.isEmpty()) {
			Node node = open.poll();
			if (node.cost() > best.get(node.cell())) continue;
			found.add(node);
			for (Direction way : Direction.Plane.HORIZONTAL) {
				for (int dy = -1; dy <= 1; dy++) {
					BlockPos cell = node.cell().relative(way).above(dy);
					if (cell.equals(block) || cell.above().equals(block)) continue;
					double to = floor(world, cell);
					if (Double.isNaN(to)) continue;
					double rise = to - node.floor();
					if (rise > JUMP_UP || rise < -STEP_DOWN) continue;
					if (rise > STEP_UP && !open(world, node.cell().above(2)) || rise < -STEP_UP && !open(world, cell.above(2))) continue;
					double cost = node.cost() + (Math.abs(rise) > STEP_UP ? 2.0D : 1.0D) + (lavaBeside(world, cell) ? 2.0D : 0.0D);
					if (cost > MAX_COST || best.getOrDefault(cell, Double.MAX_VALUE) <= cost) continue;
					best.put(cell, cost);
					open.add(new Node(cell, to, cost));
				}
			}
		}
		return found;
	}

	/** An edge the crouched body is held at: free beside it at feet and head, nothing to step onto, no lava seen anywhere below. */
	private static boolean overhangs(BreakSightline.SeenWorld world, Node node, Direction way, boolean threatened) {
		BlockPos beside = node.cell().relative(way);
		if (!open(world, beside) || !open(world, beside.above())) return false;
		BlockState under = world.knownState(beside.below());
		if (under == null || node.floor() - (beside.getY() - 1 + top(world, beside.below(), under)) <= STEP_UP) return false;
		for (int down = 1; beside.getY() - down >= world.getMinY(); down++) {
			BlockPos below = beside.below(down);
			BlockState state = world.knownState(below);
			if (state == null) return !threatened;
			if (burns(state)) return false;
			if (!state.getCollisionShape(world, below).isEmpty() || !state.getFluidState().isEmpty()) return down <= DEEP || !threatened;
		}
		return !threatened;
	}

	/** Next to where it stands with no jump between: shifted over crouched, without a route. */
	private static boolean beside(BreakSightline.SeenWorld world, BlockPos feet, Spot spot) {
		int steps = Math.abs(feet.getX() - spot.cell().getX()) + Math.abs(feet.getZ() - spot.cell().getZ());
		return steps <= 1 && Math.abs(spot.floor() - floor(world, feet)) < STEP_UP;
	}

	/** The cell whose floor carries the body: under its middle, else the nearest one under its edge. */
	static BlockPos footing(BreakSightline.SeenWorld world, AABB body) {
		double x = (body.minX + body.maxX) / 2.0D, z = (body.minZ + body.maxZ) / 2.0D;
		BlockPos best = null;
		double nearest = Double.MAX_VALUE;
		for (int cx = (int) Math.floor(body.minX); cx <= (int) Math.floor(body.maxX - 1.0E-6D); cx++) {
			for (int cz = (int) Math.floor(body.minZ); cz <= (int) Math.floor(body.maxZ - 1.0E-6D); cz++) {
				for (int cy = (int) Math.floor(body.minY + 1.0E-3D); cy <= (int) Math.floor(body.minY + 0.2D); cy++) {
					BlockPos cell = new BlockPos(cx, cy, cz);
					double floor = floor(world, cell);
					if (Double.isNaN(floor) || Math.abs(floor - body.minY) > 0.1D) continue;
					double away = Math.max(Math.abs(x - cx - 0.5D), Math.abs(z - cz - 0.5D));
					if (away < nearest) {
						nearest = away;
						best = cell;
					}
				}
			}
		}
		return best;
	}

	/** How high the feet are in this cell, or NaN when nobody should stand there. */
	static double floor(BreakSightline.SeenWorld world, BlockPos cell) {
		BlockState in = world.knownState(cell), under = world.knownState(cell.below());
		if (in == null || under == null || !open(world, cell.above()) || harms(in) || harms(under) || !in.getFluidState().isEmpty()) return Double.NaN;
		double low = top(world, cell, in);
		if (low > 0.0D) {
			if (low > 0.5D || !wide(world, cell, in) || low > 0.2D && !open(world, cell.above(2))) return Double.NaN;
			return cell.getY() + low;
		}
		double high = top(world, cell.below(), under);
		return high < 0.85D || high > 1.0D || !wide(world, cell.below(), under) ? Double.NaN : cell.getY() - 1 + high;
	}

	private static double top(BreakSightline.SeenWorld world, BlockPos cell, BlockState state) {
		VoxelShape collision = state.getCollisionShape(world, cell);
		return collision.isEmpty() ? 0.0D : collision.max(Direction.Axis.Y);
	}

	private static boolean wide(BreakSightline.SeenWorld world, BlockPos cell, BlockState state) {
		AABB box = state.getCollisionShape(world, cell).bounds();
		return box.getXsize() >= 0.85D && box.getZsize() >= 0.85D;
	}

	private static boolean open(BreakSightline.SeenWorld world, BlockPos cell) {
		BlockState state = world.knownState(cell);
		return state != null && state.getCollisionShape(world, cell).isEmpty() && state.getFluidState().isEmpty() && !harms(state);
	}

	private static boolean lavaBeside(BreakSightline.SeenWorld world, BlockPos cell) {
		for (Direction way : Direction.Plane.HORIZONTAL) {
			for (int dy = -1; dy <= 0; dy++) {
				BlockState state = world.knownState(cell.relative(way).above(dy));
				if (state != null && burns(state)) return true;
			}
		}
		return false;
	}

	private static boolean burns(BlockState state) {
		return state.getFluidState().getType().isSame(Fluids.LAVA) || state.is(Blocks.FIRE) || state.is(Blocks.SOUL_FIRE);
	}

	private static boolean harms(BlockState state) {
		return burns(state) || state.is(BlockTags.CAMPFIRES) || state.is(Blocks.MAGMA_BLOCK) || state.is(Blocks.CACTUS) || state.is(Blocks.COBWEB)
				|| state.is(Blocks.SWEET_BERRY_BUSH) || state.is(Blocks.POWDER_SNOW) || state.is(Blocks.WITHER_ROSE)
				|| state.is(Blocks.NETHER_PORTAL) || state.is(Blocks.END_PORTAL) || state.is(Blocks.END_GATEWAY);
	}
}
