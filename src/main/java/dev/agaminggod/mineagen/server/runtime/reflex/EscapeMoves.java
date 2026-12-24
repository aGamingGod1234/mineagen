package dev.agaminggod.mineagen.server.runtime.reflex;

import dev.agaminggod.mineagen.server.perception.LastBreath;
import dev.agaminggod.mineagen.server.perception.ThreatPerception;
import dev.agaminggod.mineagen.server.runtime.controller.SwimPlanning;
import dev.agaminggod.mineagen.server.runtime.input.AgentInputState;
import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Mob;

/**
 * The reflex moves the escape job runs as its own steps (swim to seen air, walk into cover), on the same code the swim-up
 * and cover reflexes fire, so they never disagree about where air or cover is.
 */
public final class EscapeMoves {
	private EscapeMoves() {
	}

	public enum Status { RUNNING, DONE, FAILED }

	public record Result(Status status, String detail) { }

	/** One move: applies this tick's input through {@code input} (at most once) and reports how it stands. */
	public interface Move {
		Result tick(ServerPlayer player, Consumer<AgentInputState> input);
	}

	public static boolean canDouse(ServerPlayer player) {
		return player.onGround() && ReflexActions.LeaveFire.canDouse(player);
	}

	/** Use the same bucket aim and source recovery as the lava reflex. */
	public static Move douse(BiPredicate<ServerPlayer, BlockPos> allowed) {
		ReflexActions.Place water = new ReflexActions.Place(ReflexActions.LeaveFire.WATER_BUCKET, "below");
		return adapt((context, input) -> water.douse(context, input, allowed), null);
	}

	/**
	 * Swim to the nearest seen breathable cell; with none, back to where it last breathed when the breath left covers it
	 * (LastBreath); under a seen ceiling with neither, duck out beside it (travel's PEEK); else rise holding jump.
	 */
	public static Move swimUp() {
		Move swim = adapt(new ReflexActions.SwimUp(false), null);
		// The reflex's blind rise has no progress check: here the eyes must rise or move across half a block every 2 s, or
		// the move hands the choice back.
		double[] mark = {Double.NaN, 0.0D, 0.0D};
		int[] ticks = {0};
		// Swimming back to the last breath can lead down: there a sink counts as way made too.
		boolean[] backing = {false};
		return (player, input) -> {
			double eye = player.getEyeY();
			if (Double.isNaN(mark[0])) { mark[0] = eye; mark[1] = player.getX(); mark[2] = player.getZ(); }
			if (++ticks[0] % BLIND_WINDOW_TICKS == 0) {
				if (!madeWay(backing[0] ? Math.abs(eye - mark[0]) : eye - mark[0], Math.hypot(player.getX() - mark[1], player.getZ() - mark[2])) && ReflexActions.airRoute(player) == null) {
					return new Result(Status.FAILED, "not getting toward air (no seen air route, under 0.5 blocks up or across in 2 s)");
				}
				mark[0] = eye; mark[1] = player.getX(); mark[2] = player.getZ();
			}
			// Back where it breathed (the breath cell can be on dry ground): done, not handed to the rising swim that never ran.
			if (backing[0] && !player.isUnderWater()) return new Result(Status.DONE, "back where it last breathed");
			// Once swimming back it keeps going: the breath estimate shrinks as the swim goes, so a recheck would drop it to a
			// blind rise halfway.
			var back = wayBack(player, false, backing[0]);
			backing[0] = back != null;
			if (back != null) {
				input.accept(swimBack(player, back.path().get(1)));
				return new Result(Status.RUNNING, "swimming back to where it last breathed at " + back.x() + "," + back.openY() + "," + back.z()
						+ ", " + back.path().size() + " cells");
			}
			return swim.tick(player, input);
		};
	}

	/**
	 * One tick toward eye cell {@code next} on the way back: jump to rise, sneak to sink, neither when level (jump there
	 * floats the body into the rock over a tunnel's mouth).
	 */
	static AgentInputState swimBack(ServerPlayer player, BlockPos next) {
		var eye = player.getEyePosition();
		double dx = next.getX() + 0.5D - eye.x, dz = next.getZ() + 0.5D - eye.z, dy = next.getY() + 0.5D - eye.y;
		boolean across = dx * dx + dz * dz > 0.04D;
		float heading = across ? net.minecraft.util.Mth.wrapDegrees((float) Math.toDegrees(Math.atan2(-dx, dz))) : player.getYRot();
		float yaw = dev.agaminggod.mineagen.server.runtime.input.AgentInputStates.turnYaw(player.getYRot(), heading);
		float pitch = dev.agaminggod.mineagen.server.runtime.input.AgentInputStates.turnPitch(player.getXRot(), dy > 0.3D ? SwimPlanning.SURFACING_PITCH : dy < -0.3D ? 30.0F : 0.0F);
		float forward = across ? dev.agaminggod.mineagen.server.runtime.controller.CombatPlanning.alignedForward(1.0F,
				dev.agaminggod.mineagen.server.runtime.input.AgentInputStates.shortestAngleDelta(yaw, heading)) : 0.0F;
		return new AgentInputState(forward, 0.0F, rises(dy), sinks(dy), false, false, false, yaw, pitch,
				player.getInventory().getSelectedSlot(), net.minecraft.world.InteractionHand.MAIN_HAND);
	}

	/** Eyes under water, the seen-air search done with no route, and the way back to the last breath within the breath left. */
	public static boolean knowsWayBack(ServerPlayer player) {
		return wayBack(player, true, false) != null;
	}

	/**
	 * A way back is known but the seen-air search is still running: the escape waits for its answer, or a restart
	 * mid-search reads as air seen and sends it to a bank it cannot reach.
	 */
	public static boolean awaitsAirSearch(ServerPlayer player) {
		if (!player.isUnderWater() || wayBack(LastBreath.wayBack(player), player.getAirSupply(), false) == null) return false;
		return dev.agaminggod.mineagen.server.perception.WaterAirFacts.surface(player).searching();
	}

	/**
	 * {@code settled}: only once the seen-air search ended with no route. Inside the swim the way back is taken while the
	 * search runs: it leads to known air, and a seen route takes over once found.
	 */
	private static SwimPlanning.Surface wayBack(ServerPlayer player, boolean settled, boolean underway) {
		if (!player.isUnderWater()) return null;
		var lookup = dev.agaminggod.mineagen.server.perception.WaterAirFacts.surface(player);
		if (settled && lookup.searching() || lookup.surface() != null && lookup.surface().path().size() >= 2) return null;
		return wayBack(LastBreath.wayBack(player), player.getAirSupply(), underway);
	}

	/** The way back to the last breath as a swim route (breath cell last), when the breath left covers it with the reserve. */
	static SwimPlanning.Surface wayBack(List<BlockPos> back, int air) {
		return wayBack(back, air, false);
	}

	/** {@code underway}: already swimming back, so the way is taken whatever the breath left (turning back again is worse). */
	static SwimPlanning.Surface wayBack(List<BlockPos> back, int air, boolean underway) {
		if (back.size() < 2 || !underway && !SwimPlanning.breathCovers(air + SwimPlanning.AIR_RESERVE_TICKS, back.size() - 1)) return null;
		BlockPos breath = back.get(back.size() - 1);
		return new SwimPlanning.Surface(breath.getX(), breath.getY(), breath.getZ(), back.size() - 1, true, back);
	}

	/** Jump on the way back only to rise to the next cell, sneak only to sink to it, neither when it is level. */
	static boolean rises(double dy) {
		return dy > 0.3D;
	}

	static boolean sinks(double dy) {
		return dy < -0.3D;
	}

	/** A blind swim's 2 s window made way: the eyes rose, or the body moved across (out from under a ledge), half a block. */
	static boolean madeWay(double rise, double across) {
		return rise >= BLIND_MIN_RISE || across >= BLIND_MIN_RISE;
	}

	static final int BLIND_WINDOW_TICKS = 40;
	static final double BLIND_MIN_RISE = 0.5D;

	/** Walk to the nearest reachable cell that hides from every shooter in sight, blocking shots with a held shield. */
	public static Move takeCover(int within) {
		return adapt(new ReflexActions.TakeCover(within, false, true), null);
	}

	/** Sprint away from the shooter over safe footing for {@code blocks}: the retreat reflex's move. */
	public static Move sprintAway(double blocks, Mob shooter) {
		return adapt(new ReflexActions.SprintAway(blocks), shooter);
	}

	/** Hostile mobs with a ranged attack that see the player within {@link ReflexActions#WATCHER_RANGE}, nearest first. */
	public static List<Mob> shooters(ServerPlayer player) {
		return ReflexActions.watchers(player).stream().filter(ThreatPerception::isRanged).toList();
	}

	private static Move adapt(ReflexActions.Behaviour behaviour, Mob focus) {
		ReflexSensors.Memory memory = new ReflexSensors.Memory();
		return (player, input) -> {
			ReflexActions.Step step = behaviour.tick(new ReflexActions.Context(player, focus, false, memory), input);
			Status status = switch (step.status()) {
				case RUNNING -> Status.RUNNING;
				case DONE -> Status.DONE;
				default -> Status.FAILED;
			};
			if (status != Status.RUNNING) behaviour.end(player);
			return new Result(status, step.detail());
		};
	}
}
