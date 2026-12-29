package dev.agaminggod.mineagen.server.runtime.controller;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

public interface ServerController {
	/** {@code nowEpochMs} is game time from {@link dev.agaminggod.mineagen.server.runtime.GameClock} (50 ms per tick). */
	TickResult tick(ServerPlayer player, long nowEpochMs);

	default void cancel(ServerPlayer player) {
	}

	/** Resumed after a reflex paused it: damage, knockback and turns meanwhile were the reflex's, so refresh baselines. */
	default void resumed(ServerPlayer player) {
	}

	/** Begun again with what is left of the same order ({@link CarryOnController}): takes over what {@code before} learnt on it. */
	default void goesOnFrom(ServerController before) {
	}

	enum State {
		RUNNING,
		SUCCEEDED,
		FAILED,
		/** The requested duration ran out before the controller's goal; reported as a TIMED_OUT action. */
		TIMED_OUT
	}

	/** {@code nextWaypoint}: the cell the controller was heading for when it stopped, or null. */
	record TickResult(State state, String reasonCode, String message, double progress, BlockPos nextWaypoint) {
		public TickResult(State state, String reasonCode, String message, double progress) {
			this(state, reasonCode, message, progress, null);
		}

		public TickResult {
			if (state == null || reasonCode == null || message == null) {
				throw new IllegalArgumentException("controller result fields must not be null");
			}
			if (!Double.isFinite(progress) || progress < 0.0D || progress > 1.0D) {
				throw new IllegalArgumentException("controller progress must be in [0, 1]");
			}
			if (nextWaypoint != null) nextWaypoint = nextWaypoint.immutable();
		}

		public TickResult withNextWaypoint(BlockPos waypoint) {
			return new TickResult(state, reasonCode, message, progress, waypoint);
		}

		public static TickResult running(double progress) {
			return new TickResult(State.RUNNING, "ACTION_RUNNING", "Action is running", progress);
		}

		public static TickResult succeeded(String reasonCode, String message) {
			return new TickResult(State.SUCCEEDED, reasonCode, message, 1.0D);
		}

		public static TickResult failed(String reasonCode, String message, double progress) {
			return new TickResult(State.FAILED, reasonCode, message, progress);
		}

		public static TickResult timedOut(String reasonCode, String message, double progress) {
			return new TickResult(State.TIMED_OUT, reasonCode, message, progress);
		}
	}
}
