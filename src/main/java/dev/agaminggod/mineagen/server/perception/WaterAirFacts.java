package dev.agaminggod.mineagen.server.perception;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.server.runtime.controller.SwimPlanning;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.FluidTags;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;

/** Breath and acquired swim geometry, with no movement or survival policy installed. */
public final class WaterAirFacts {
	private WaterAirFacts() { }

	private static final java.util.Map<ServerPlayer, SurfaceCache> SURFACES = new java.util.WeakHashMap<>();
	public record SurfaceLookup(SwimPlanning.Surface surface, boolean searching) { }

	/** One search per eye cell and air second; a pending slice survives one-cell drift to avoid starvation. */
	public static SurfaceLookup surface(ServerPlayer agent) {
		var eye = agent.getEyePosition();
		var origin = BlockPos.containing(eye);
		var cache = SURFACES.computeIfAbsent(agent, ignored -> new SurfaceCache());
		return cache.lookup(view(agent), origin, agent.getAirSupply(), agent.level().getGameTime(), agent.level());
	}

	static final class SurfaceCache {
		private BlockPos origin;
		private Object world;
		private int airSecond;
		private long worldSecond;
		private long lastTick = Long.MIN_VALUE;
		private SwimPlanning.SurfaceSearch search;
		SurfaceLookup lookup(SwimPlanning.ColumnView view, BlockPos cell, int air, long tick, Object level) {
			int second = Math.max(0, air) / SwimPlanning.AIR_TICKS_PER_SECOND;
			if (search == null || world != level || !cell.equals(origin) && (search.complete() || cell.distManhattan(origin) > 1)
					|| search.complete() && (second != airSecond || tick / 20 != worldSecond)) {
				origin = cell; world = level; airSecond = second; worldSecond = tick / 20;
				search = new SwimPlanning.SurfaceSearch(cell.getX(), cell.getY(), cell.getZ());
			}
			if (lastTick != tick) {
				boolean wasComplete = search.complete();
				search.advance(view, SwimPlanning.SURFACE_CELLS_PER_TICK);
				if (!wasComplete && search.complete()) { airSecond = second; worldSecond = tick / 20; }
				lastTick = tick;
			}
			var found = search.result();
			if (found != null && !cell.equals(origin)) {
				int onPath = found.path().indexOf(cell);
				var path = new java.util.ArrayList<BlockPos>();
				if (onPath >= 0) path.addAll(found.path().subList(onPath, found.path().size()));
				else { path.add(cell); path.addAll(found.path()); }
				found = new SwimPlanning.Surface(found.x(), found.openY(), found.z(), path.size() - 1,
						found.breathOnly(), java.util.List.copyOf(path));
			}
			return new SurfaceLookup(found, !search.complete());
		}
	}

	/**
	 * Where to duck out from under a ceiling when no way up is known: a seen open-water (or air) cell beside the eye cell,
	 * taken only when the cell over the eye is a seen solid block. A player stuck under a ledge swims out beside it and
	 * looks up; from inside the eye's own capped column no amount of turning shows the way up. A neighbour whose cell
	 * above is seen open comes first, then one whose cell above is not seen yet; null when the head is not capped or no
	 * neighbour qualifies. The neighbour must be open just below eye level too, so the body fits through.
	 */
	public static BlockPos peekCell(ServerPlayer agent) {
		if (!agent.isUnderWater()) return null;
		var eye = agent.getEyePosition();
		return peekCell(view(agent), Mth.floor(eye.x), Mth.floor(eye.y), Mth.floor(eye.z));
	}

	/** The view while ducking out from under a ceiling: nearly straight up, so the open column above comes into view. */
	public static final float PEEK_PITCH = -80.0F;
	/** Ticks one swim may spend ducking out (about 1.5 s): one block across costs well under a second of air. */
	public static final int PEEK_TICKS = 30;

	/** The yaw from the body toward the middle of {@code peek}, the cell it ducks out into. */
	public static float peekYaw(ServerPlayer agent, BlockPos peek) {
		double dx = peek.getX() + 0.5D - agent.getX(), dz = peek.getZ() + 0.5D - agent.getZ();
		return (float) Math.toDegrees(Math.atan2(-dx, dz));
	}

	// Break ties the same way for an adjacent ledge and a wider roof.
	private static final int[][] PEEK_SIDES = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

	static BlockPos peekCell(SwimPlanning.ColumnView view, int x, int eyeY, int z) {
		if (view.at(x, eyeY + 1, z) != SwimPlanning.Cell.SOLID) return null;
		BlockPos best = null;
		int bestRank = Integer.MAX_VALUE;
		for (int[] side : PEEK_SIDES) {
			// The body's own height must fit: open at eye level and just below it, as the surface search asks of each cell.
			if (!swimmable(view.at(x + side[0], eyeY, z + side[1])) || !swimmable(view.at(x + side[0], eyeY - 1, z + side[1]))) continue;
			var above = view.at(x + side[0], eyeY + 1, z + side[1]);
			int rank = swimmable(above) ? 0 : above == SwimPlanning.Cell.UNKNOWN ? 1 : -1;
			if (rank >= 0 && rank < bestRank) { bestRank = rank; best = new BlockPos(x + side[0], eyeY, z + side[1]); }
		}
		return best;
	}

	/** At the flooded end of the return trail, keep sinking toward a known dry doorway beside it. */
	public static BlockPos dryEntry(ServerPlayer player) {
		BlockPos door = LastBreath.entry(player);
		if (door == null) return null;
		var eye = BlockPos.containing(player.getEyePosition());
		var view = view(player);
		if (view.at(eye.getX(), door.getY(), eye.getZ()) != SwimPlanning.Cell.WATER
				|| view.at(eye.getX(), door.getY() + 1, eye.getZ()) != SwimPlanning.Cell.WATER) return null;
		var seen = SeenTerrain.of(player);
		for (var pos : java.util.List.of(door, door.below())) {
			var state = seen.known(pos.getX(), pos.getY(), pos.getZ());
			if (state == null || !state.getFluidState().isEmpty() || state.is(net.minecraft.tags.BlockTags.FIRE)
					|| !state.getCollisionShape(player.level(), pos).isEmpty()) return null;
		}
		return door;
	}

	/** Don't dive back a block to a remembered breath that is now under a full column of water. */
	public static boolean floodedBelow(ServerPlayer player, SwimPlanning.Surface back) {
		return floodedBelow(view(player), back.path());
	}

	static boolean floodedBelow(SwimPlanning.ColumnView view, java.util.List<BlockPos> path) {
		// A longer trail may lead down and out of a pocket. Only reject the final vertical step.
		if (path.size() != 2 || !path.getFirst().below().equals(path.getLast())) return false;
		BlockPos eye = path.getFirst();
		int x = eye.getX(), y = eye.getY(), z = eye.getZ();
		if (view.at(x, y, z) != SwimPlanning.Cell.WATER || view.at(x, y - 1, z) != SwimPlanning.Cell.WATER) return false;
		// The return can start one block before the player reaches the roof.
		var above = view.at(x, y + 1, z);
		return above == SwimPlanning.Cell.SOLID
				|| (above == SwimPlanning.Cell.WATER && view.at(x, y + 2, z) == SwimPlanning.Cell.SOLID);
	}

	/**
	 * A wider roof can hide the top of a shaft. Search sideways along it through seen, two-high
	 * water. Prefer a thin layer of air above a current to a higher column that could still be
	 * flooded. Return the eye cell itself to stay and rise in place above that current.
	 */
	public static BlockPos ceilingStep(ServerPlayer player) {
		var seen = SeenTerrain.of(player);
		return ceilingStep(view(player), BlockPos.containing(player.getEyePosition()), pos -> {
			var state = seen.known(pos.getX(), pos.getY(), pos.getZ());
			// A standing player's eyes reach 0.82 under a full block. Flow reaches at most 7/9,
			// while a source or falling column reaches 8/9.
			if (state == null || state.getFluidState().getAmount() >= 8) return false;
			var roof = seen.known(pos.getX(), pos.getY() + 1, pos.getZ());
			return roof != null && roof.getFluidState().isEmpty();
		});
	}

	static BlockPos ceilingStep(SwimPlanning.ColumnView view, BlockPos eye, Predicate<BlockPos> shallow) {
		int y = eye.getY();
		if (view.at(eye.getX(), y + 1, eye.getZ()) != SwimPlanning.Cell.SOLID
				|| view.at(eye.getX(), y, eye.getZ()) != SwimPlanning.Cell.WATER) return null;
		if (shallow.test(eye) && swimmable(view.at(eye.getX(), y - 1, eye.getZ()))) return eye;
		record Step(BlockPos pos, BlockPos first, int distance) { }
		var queue = new ArrayDeque<Step>();
		var visited = new HashSet<BlockPos>();
		queue.add(new Step(eye, null, 0));
		visited.add(eye);
		BlockPos higher = null, unseenRoof = null;
		while (!queue.isEmpty()) {
			var current = queue.removeFirst();
			if (current.distance() >= SwimPlanning.SURFACE_SEARCH_RADIUS) continue;
			for (int[] side : PEEK_SIDES) {
				BlockPos next = current.pos().offset(side[0], 0, side[1]);
				int x = next.getX(), z = next.getZ();
				if (!visited.add(next) || !SwimPlanning.swimmable(view.at(x, y, z))
						|| !swimmable(view.at(x, y - 1, z))) continue;
				BlockPos first = current.first() == null ? next : current.first();
				var above = view.at(x, y + 1, z);
				if (above == SwimPlanning.Cell.SOLID && shallow.test(next)) return first;
				if (swimmable(above) && higher == null) higher = first;
				if (above == SwimPlanning.Cell.UNKNOWN && unseenRoof == null) unseenRoof = first;
				if (above == SwimPlanning.Cell.SOLID) queue.addLast(new Step(next, first, current.distance() + 1));
			}
		}
		return higher != null ? higher : unseenRoof;
	}

	private static boolean swimmable(SwimPlanning.Cell cell) {
		return cell == SwimPlanning.Cell.WATER || cell == SwimPlanning.Cell.RISING_WATER || cell == SwimPlanning.Cell.OPEN;
	}

	private static SwimPlanning.ColumnView view(ServerPlayer agent) {
		var seen = SeenTerrain.of(agent);
		return (x, y, z) -> {
			var state = seen.known(x, y, z);
			if (state == null) return SwimPlanning.Cell.UNKNOWN;
			return cell(state, !state.getCollisionShape(agent.level(), new BlockPos(x, y, z)).isEmpty());
		};
	}

	static void add(ServerPlayer agent, JsonObject player) {
		if (!agent.isUnderWater()) { SURFACES.remove(agent); return; }
		var eye = agent.getEyePosition();
		var lookup = surface(agent);
		var surface = lookup.surface() == null && !lookup.searching() ? wayBack(agent) : lookup.surface();
		add(player, view(agent), Mth.floor(eye.x), Mth.floor(eye.y), Mth.floor(eye.z), agent.getAirSupply(),
				agent.getDeltaMovement().y, agent.isSwimming(), surface);
	}

	/**
	 * The way the eyes swam from their last breath (LastBreath), as a route to that air: a player who has lost sight of the
	 * air swims back the way they came. The seen-air search reaches 8 blocks across through seen two-high water only, so
	 * a dive past it, or through a one-high gap under ice or a ledge, knew of no air and the swim rose blind into the
	 * ceiling until it drowned (5 of 30 Overworld deaths in the 8 fresh-world games of 25 Nov, each a few seconds of
	 * swimming from its last breath). Null when no way back is kept.
	 */
	public static SwimPlanning.Surface wayBack(ServerPlayer agent) {
		var back = LastBreath.wayBack(agent);
		if (back.size() < 2) return null;
		BlockPos breath = back.get(back.size() - 1);
		return new SwimPlanning.Surface(breath.getX(), breath.getY(), breath.getZ(), back.size() - 1, true, back);
	}

	public static SwimPlanning.Cell cell(net.minecraft.world.level.block.state.BlockState state, boolean collision) {
		if (state == null) return SwimPlanning.Cell.UNKNOWN;
		if (collision) return SwimPlanning.Cell.SOLID;
		if (state.is(net.minecraft.world.level.block.Blocks.BUBBLE_COLUMN)) {
			return state.getValue(net.minecraft.world.level.block.BubbleColumnBlock.DRAG_DOWN)
					? SwimPlanning.Cell.SINKING_WATER : SwimPlanning.Cell.RISING_WATER;
		}
		if (state.getFluidState().is(FluidTags.WATER) || state.getFluidState().getType() == net.minecraft.world.level.material.Fluids.WATER
				|| state.getFluidState().getType() == net.minecraft.world.level.material.Fluids.FLOWING_WATER) return SwimPlanning.Cell.WATER;
		return state.isAir() ? SwimPlanning.Cell.OPEN : SwimPlanning.Cell.SOLID;
	}

	public static void add(JsonObject player, SwimPlanning.ColumnView view, int x, int eyeY, int z,
			int air, double velocityY, boolean swimming) {
		add(player, view, x, eyeY, z, air, velocityY, swimming, SwimPlanning.nearestSurface(view, x, eyeY, z));
	}

	private static void add(JsonObject player, SwimPlanning.ColumnView view, int x, int eyeY, int z,
			int air, double velocityY, boolean swimming, SwimPlanning.Surface surface) {
		player.addProperty("airSecondsLeft", round(SwimPlanning.airSecondsLeft(air)));
		var current = view.at(x, eyeY, z);
		player.addProperty("waterMotion", current == SwimPlanning.Cell.SINKING_WATER ? "sinking"
				: current == SwimPlanning.Cell.RISING_WATER ? "rising" : velocityY < -0.01 ? "sinking" : velocityY > 0.01 ? "rising" : swimming ? "swimming" : "level");
		String above = "unknown";
		for (int dy = 1; dy <= SwimPlanning.SURFACE_SEARCH_DEPTH; dy++) {
			var cell = view.at(x, eyeY + dy, z);
			if (cell == SwimPlanning.Cell.UNKNOWN) break;
			if (cell == SwimPlanning.Cell.SOLID || cell == SwimPlanning.Cell.SINKING_WATER) { above = "blocked"; break; }
			if (cell == SwimPlanning.Cell.OPEN) { above = "open_water"; break; }
		}
		player.addProperty("waterAbove", above);
		if (surface == null) { player.add("breathable", com.google.gson.JsonNull.INSTANCE); return; }
		JsonObject target = new JsonObject();
		target.addProperty("x", surface.x() + 0.5);
		// A sprint-swimming eye is only 0.4 blocks above the feet; aim high enough to breathe in either pose.
		target.addProperty("y", surface.openY() - 0.25);
		target.addProperty("z", surface.z() + 0.5);
		target.addProperty("distance", surface.distance());
		target.addProperty("kind", surface.breathOnly() ? "breath_only" : "surface");
		String direction = (surface.z() < z ? "north" : surface.z() > z ? "south" : "")
				+ (surface.x() < x ? "west" : surface.x() > x ? "east" : "");
		if (surface.openY() > eyeY) direction = direction.isEmpty() ? "up" : "up_" + direction;
		target.addProperty("direction", direction.isEmpty() ? "here" : direction);
		target.addProperty("seconds", round(surface.distance() / SwimPlanning.SURFACING_BLOCKS_PER_SECOND));
		player.add("breathable", target);
	}

	public static boolean urgent(JsonObject player) {
		if (player == null || !player.has("underWater") || !player.get("underWater").getAsBoolean()) return false;
		double seconds = player.has("air") ? SwimPlanning.airSecondsLeft(player.get("air").getAsInt())
				: player.has("airSecondsLeft") ? player.get("airSecondsLeft").getAsDouble() : 15;
		var value = player.get("breathable");
		var target = value != null && value.isJsonObject() ? value.getAsJsonObject() : null;
		return seconds < (target != null && target.has("seconds") ? target.get("seconds").getAsDouble() : 0) + 15;
	}

	private static double round(double value) { return Math.round(value * 10) / 10.0; }
}
