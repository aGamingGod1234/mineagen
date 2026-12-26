package dev.agaminggod.mineagen.server.runtime.reflex;

import dev.agaminggod.mineagen.server.WorldMemory;
import dev.agaminggod.mineagen.server.perception.WaterAirFacts;
import dev.agaminggod.mineagen.server.runtime.controller.SwimPlanning;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputStates;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.phys.Vec3;

/**
 * reflex.airSwimOn: out of breath under a roof with no known way to air, a body rose against the rock until it drowned,
 * beside water it had never looked at. Now it looks round once, then swims on through the water it sees to the nearest
 * place it has not seen round, and looks again there.
 */
final class AirSwimOn {
	static boolean ON = dev.agaminggod.mineagen.server.Switches.get("reflex.airSwimOn");
	/** Ticks the blind rise may stand still before the head counts as against a roof. */
	static final int STILL_TICKS = 4;
	/** A tick that moves the body less than this is standing still (blocks). */
	static final double STILL = 0.03D;
	/** One turn of the view, a full circle in steps the body can turn. */
	static final int TURN_TICKS = (int) Math.ceil(360.0D / AgentInputStates.MAX_TURN_STEP_DEGREES);
	/** Level first: it shows the most. Down and up only when level showed nowhere to go. */
	static final float[] LOOK_PITCHES = {0.0F, 40.0F, -50.0F};
	/** Ticks without closing a quarter block before a place is given up. */
	static final int STALL_TICKS = 30;
	/** The slowest a swim round corners goes, a cell. */
	static final int TICKS_PER_CELL = 10;
	/** After a look all round showed nothing, it is worth looking again only after this long. */
	static final int AGAIN_TICKS = 60;
	/** Memory of a swim this long ago is of another dive. */
	static final int FORGET_TICKS = 100;
	/** Cells one search may read: the same slice the search for air takes in a tick. */
	static final int SEARCH_CELLS = SwimPlanning.SURFACE_CELLS_PER_TICK;
	/** A place up to this many cells further is taken when it lies higher. */
	static final int HIGHER_WITHIN = 2;

	private static final int[][] WAYS = {{0, 1, 0}, {1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, -1, 0}};
	private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("mineagen");
	/** Kept past one firing: the rule's 4 s limit ends a firing in mid-swim. */
	private static final Map<ServerPlayer, AirSwimOn> BODIES = WorldMemory.perBody();

	private final Set<BlockPos> been = new HashSet<>();
	private Vec3 last;
	private int still;
	private int usedAt = Integer.MIN_VALUE / 2;
	private int looks = -1;
	private int lookTicks;
	private List<BlockPos> path = List.of();
	private double closest;
	private int closestAt;
	/** The swim to this place ends here at the latest, however often a current takes the body off its line. */
	private int swimUntil;
	private int restUntil = Integer.MIN_VALUE / 2;

	/** The memory of this dive; a new one after a breath or a long pause. */
	static AirSwimOn of(ServerPlayer player) {
		AirSwimOn memory = BODIES.get(player);
		if (memory == null || player.tickCount < memory.usedAt || player.tickCount - memory.usedAt > FORGET_TICKS) BODIES.put(player, memory = new AirSwimOn());
		memory.usedAt = player.tickCount;
		return memory;
	}

	/** The eyes are out: the dive is over. */
	static void breathed(ServerPlayer player) {
		AirSwimOn memory = BODIES.remove(player);
		if (memory != null && !memory.been.isEmpty()) log(player, "breathed after " + memory.been.size() + " looks");
	}

	private static void log(ServerPlayer player, String what) {
		LOGGER.info("AIR_SWIM_ON {} {} at={} air={} health={}", player.getName().getString(), what, BlockPos.containing(player.getEyePosition()).toShortString(),
				player.getAirSupply(), Math.round(player.getHealth()));
	}

	/** A look or a swim under way goes on; null when there is none, or when it has just ended and the other moves may use what it showed. */
	String goOn(ServerPlayer player, Consumer<AgentInputState> input) {
		if (looks >= 0) return look(player, input);
		if (path.isEmpty()) return null;
		BlockPos eye = BlockPos.containing(player.getEyePosition()), to = path.getLast();
		if (eye.equals(to)) {
			path = List.of();
			return begin(player, input);
		}
		int at = path.indexOf(eye);
		if (at < 0) {
			// Off the line (a current, a corner): the way there from here, or the place is given up.
			path = way(WaterAirFacts.view(player), eye, to);
			if (path.isEmpty()) {
				been.add(to);
				return null;
			}
			at = 0;
			closest = Double.POSITIVE_INFINITY;
		}
		double left = SwimAirProgress.remaining(player.getEyePosition(), path.subList(at, path.size()));
		if (left < closest - 0.25D) {
			closest = left;
			closestAt = player.tickCount;
		} else if (player.tickCount - closestAt >= STALL_TICKS || player.tickCount >= swimUntil) {
			been.add(to);
			path = List.of();
			return null;
		}
		input.accept(EscapeMoves.swimBack(player, path.get(at + 1)));
		return "swimming on under the roof to look round at " + to.toShortString();
	}

	/** The blind rise is all that is left: once the head is against the roof, look round, and after that swim on. */
	String pressed(ServerPlayer player, Consumer<AgentInputState> input) {
		Vec3 now = player.position();
		still = last != null && last.distanceTo(now) < STILL ? still + 1 : 0;
		last = now;
		if (still < STILL_TICKS || player.tickCount < restUntil) return null;
		BlockPos eye = BlockPos.containing(player.getEyePosition());
		if (!lookedAt(been, eye)) return begin(player, input);
		path = next(WaterAirFacts.view(player), eye, been);
		if (path.isEmpty()) {
			restUntil = player.tickCount + AGAIN_TICKS;
			been.removeIf(old -> old.distManhattan(eye) <= 1);
			log(player, "nowhere to go");
			return null;
		}
		closest = Double.POSITIVE_INFINITY;
		closestAt = player.tickCount;
		swimUntil = player.tickCount + STALL_TICKS + TICKS_PER_CELL * path.size();
		still = 0;
		log(player, "swims on to " + path.getLast().toShortString());
		return goOn(player, input);
	}

	private String begin(ServerPlayer player, Consumer<AgentInputState> input) {
		looks = 0;
		lookTicks = 0;
		still = 0;
		log(player, "looks round");
		return look(player, input);
	}

	private String look(ServerPlayer player, Consumer<AgentInputState> input) {
		if (lookTicks >= TURN_TICKS) {
			lookTicks = 0;
			BlockPos eye = BlockPos.containing(player.getEyePosition());
			been.add(eye);
			if (++looks >= LOOK_PITCHES.length || !next(WaterAirFacts.view(player), eye, been).isEmpty()) {
				looks = -1;
				// Already against the roof: no need to stand there again to know it.
				still = STILL_TICKS;
				last = player.position();
				return null;
			}
		}
		lookTicks++;
		input.accept(new AgentInputState(0.0F, 0.0F, true, false, false, false, false,
				net.minecraft.util.Mth.wrapDegrees(player.getYRot() + AgentInputStates.MAX_TURN_STEP_DEGREES),
				AgentInputStates.turnPitch(player.getXRot(), LOOK_PITCHES[looks]), player.getInventory().getSelectedSlot(), InteractionHand.MAIN_HAND));
		return "looking round for water that leads on";
	}

	/** Whether the eyes can be in this cell with the body under them. */
	private static boolean fits(SwimPlanning.ColumnView view, BlockPos eye) {
		return open(view.at(eye.getX(), eye.getY(), eye.getZ())) && open(view.at(eye.getX(), eye.getY() - 1, eye.getZ()));
	}

	private static boolean open(SwimPlanning.Cell cell) {
		return SwimPlanning.swimmable(cell) || cell == SwimPlanning.Cell.OPEN;
	}

	/** It looked round here or one cell from here: the same view. */
	private static boolean lookedAt(Set<BlockPos> been, BlockPos cell) {
		return been.stream().anyMatch(old -> old.distManhattan(cell) <= 1);
	}

	/** Something beside or over this cell has not been seen yet. */
	private static boolean unseenRound(SwimPlanning.ColumnView view, BlockPos cell) {
		for (int[] way : WAYS) {
			if (way[1] >= 0 && view.at(cell.getX() + way[0], cell.getY() + way[1], cell.getZ() + way[2]) == SwimPlanning.Cell.UNKNOWN) return true;
		}
		return false;
	}

	/**
	 * The eye cells from {@code eye} through seen water to the nearest place with something unseen round it that the body
	 * has not looked round at ({@code been}, or a cell beside one); the highest among the nearest few. Empty when there is none.
	 */
	static List<BlockPos> next(SwimPlanning.ColumnView view, BlockPos eye, Set<BlockPos> been) {
		return search(view, eye, cell -> !lookedAt(been, cell) && unseenRound(view, cell));
	}

	/** The eye cells from {@code eye} through seen water to {@code to}; empty when no such way is known. */
	static List<BlockPos> way(SwimPlanning.ColumnView view, BlockPos eye, BlockPos to) {
		return search(view, eye, to::equals);
	}

	private static List<BlockPos> search(SwimPlanning.ColumnView view, BlockPos eye, java.util.function.Predicate<BlockPos> wanted) {
		record Step(BlockPos at, Step from, int distance) { }
		var queue = new ArrayDeque<Step>();
		var visited = new HashSet<BlockPos>();
		queue.add(new Step(eye, null, 0));
		visited.add(eye);
		Step best = null;
		for (int read = 0; read < SEARCH_CELLS && !queue.isEmpty(); read++) {
			Step step = queue.removeFirst();
			if (best != null && step.distance() > best.distance() + HIGHER_WITHIN) break;
			if (step.distance() > 0 && (best == null || step.at().getY() > best.at().getY()) && wanted.test(step.at())) best = step;
			for (int[] way : WAYS) {
				BlockPos to = step.at().offset(way[0], way[1], way[2]);
				if (Math.abs(to.getX() - eye.getX()) > SwimPlanning.SURFACE_SEARCH_RADIUS || Math.abs(to.getZ() - eye.getZ()) > SwimPlanning.SURFACE_SEARCH_RADIUS
						|| Math.abs(to.getY() - eye.getY()) > SwimPlanning.SURFACE_SEARCH_RADIUS || !visited.add(to) || !fits(view, to)) continue;
				queue.addLast(new Step(to, step, step.distance() + 1));
			}
		}
		if (best == null) return List.of();
		var path = new ArrayList<BlockPos>();
		for (Step step = best; step != null; step = step.from()) path.add(step.at());
		Collections.reverse(path);
		return List.copyOf(path);
	}
}
