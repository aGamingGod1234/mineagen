package dev.agaminggod.mineagen.server.runtime;

import dev.agaminggod.mineagen.server.runtime.controller.ServerBuildController;
import dev.agaminggod.mineagen.server.runtime.controller.ServerController;
import net.minecraft.server.level.ServerPlayer;

/** cast_obsidian's frame, lit by the same call as build lights its own (build.castInstead). */
final class CastThenLight implements ServerController {
	/** Time a light needs at least: a walk to a spot that sees an inner face, and the click. */
	private static final long LIGHT_MS = 10_000L;
	private static final java.util.Set<String> DANGERS = java.util.Set.of("DAMAGE_TAKEN", "HOSTILE_NEAR", "IN_LAVA", "ON_FIRE", "AGENT_DEAD", "ACTION_DIMENSION_CHANGED");
	private final ServerCastObsidianController cast;
	private final long deadline;
	private final ServerBuildController.Environment environment;
	private ServerBuildController light;
	private TickResult frame;

	CastThenLight(ServerCastObsidianController cast, long timeoutMs, long now, ServerBuildController.Environment environment) {
		this.cast = cast;
		this.deadline = now + timeoutMs;
		this.environment = environment;
	}

	@Override
	public TickResult tick(ServerPlayer player, long now) {
		if (light == null) {
			TickResult result = cast.tick(player, now);
			if (result.state() != State.SUCCEEDED || !ServerBuildController.carriesLighter(player) || deadline - now < LIGHT_MS) return result;
			frame = result;
			cast.cancel(player);
			light = ServerBuildController.lighting(cast.frameSite(), cast.frameAxis(), deadline - now, now, environment);
			return TickResult.running(result.progress());
		}
		TickResult lit = light.tick(player, now);
		if (lit.state() == State.RUNNING || lit.state() == State.SUCCEEDED) return lit;
		// Hurt or in danger is never a success, whatever stands.
		if (DANGERS.contains(lit.reasonCode())) return TickResult.failed(lit.reasonCode(), lit.message() + "; the frame is whole, NOT LIT YET: " + frame.message(), lit.progress());
		// The frame stands whatever stopped the light: its own result says how to light it.
		return TickResult.succeeded(frame.reasonCode(), "NOT LIT YET (" + lit.reasonCode() + ": " + lit.message() + "): " + frame.message());
	}

	@Override
	public void cancel(ServerPlayer player) {
		cast.cancel(player);
		if (light != null) light.cancel(player);
	}
}
