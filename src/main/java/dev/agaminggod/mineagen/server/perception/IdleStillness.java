package dev.agaminggod.mineagen.server.perception;

import dev.agaminggod.mineagen.agent.AgentId;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectCategory;

/**
 * Which bodies are safe and have stood still for a while, so a bot with nothing to do can be looked at less often.
 * Checked every tick against the body itself: the first tick anything differs, the bot is no longer still.
 */
public final class IdleStillness {
	/** Five seconds after the body last changed, or anything was asked of the bot. */
	public static final int STILL_TICKS = 100;
	/** Longer than one step of flowing lava (30 ticks), so a flow coming closer keeps the bot looking all the way. */
	public static final int GROUND_TICKS = 40;
	/** A bot that was spoken to may think for a while, and is spoken to again. */
	public static final int TALK_TICKS = 600;
	/** Under 16, so only a block change in the chunks this close counts. */
	static final int GROUND_RADIUS = 15;
	static final double PEOPLE_RADIUS = 32.0D;

	/** Everything about a body that a look reports and that can change without the bot doing anything. */
	record Body(ServerObservationCollector.RawPlayerState state, Object level, double x, double y, double z, float yaw, float pitch,
			int slot, Set<Object> effects, Set<UUID> people) {}

	private static final class Track {
		private Body body;
		private long ground;
		private long stillFrom;
	}

	private final Map<AgentId, Track> tracks = new HashMap<>();
	private final Set<AgentId> still = new HashSet<>();
	private long tick;

	/** One tick of one bot; {@code body} is null while it has a task, is unsafe or is not there, {@code ground} changes with every block change near it. */
	synchronized void sample(AgentId agentId, Body body, long ground, long now) {
		tick = now;
		Track track = tracks.computeIfAbsent(agentId, ignored -> new Track());
		if (body == null || !body.equals(track.body)) wait(track, STILL_TICKS);
		else if (ground != track.ground) wait(track, GROUND_TICKS);
		track.body = body;
		track.ground = ground;
		if (body != null && now >= track.stillFrom) still.add(agentId);
		else still.remove(agentId);
	}

	/** Something happened to the bot that its body does not show: a message, an order, a question from the coordinator. */
	public synchronized void stir(AgentId agentId, int ticks) {
		still.remove(agentId);
		wait(tracks.computeIfAbsent(agentId, ignored -> new Track()), ticks);
	}

	private void wait(Track track, int ticks) {
		track.stillFrom = Math.max(track.stillFrom, tick + ticks);
	}

	synchronized void retain(Collection<AgentId> agents) {
		tracks.keySet().retainAll(agents);
		still.retainAll(agents);
	}

	public synchronized Set<AgentId> still() {
		return still.isEmpty() ? Set.of() : Set.copyOf(still);
	}

	/** The body to compare, or null while anything about it could turn into danger, hunger or a fall. */
	static Body body(ServerPlayer agent, ServerObservationCollector.RawPlayerState state) {
		Objects.requireNonNull(state, "state must not be null");
		if (agent.getHealth() < agent.getMaxHealth() || AttentionSignalPolicy.criticalFood(state.foodLevel())
				|| state.onFire() || state.inWater() || agent.isInLava() || state.air() < agent.getMaxAirSupply() || state.suffocating()
				|| !state.onGround() || agent.getTicksFrozen() > 0 || agent.isPassenger() || agent.isSleeping()) return null;
		Set<Object> effects = Set.of();
		if (!agent.getActiveEffects().isEmpty()) {
			effects = new HashSet<>();
			for (var effect : agent.getActiveEffects()) {
				MobEffect kind = effect.getEffect().value();
				if (kind.getCategory() == MobEffectCategory.HARMFUL) return null;
				effects.add(kind);
			}
		}
		Set<UUID> people = Set.of();
		for (ServerPlayer other : agent.level().players()) {
			// Somebody coming into view or leaving is news; other bots standing around are not.
			if (other instanceof carpet.patches.EntityPlayerMPFake || other.distanceToSqr(agent) > PEOPLE_RADIUS * PEOPLE_RADIUS) continue;
			if (people.isEmpty()) people = new HashSet<>();
			people.add(other.getUUID());
		}
		return new Body(steady(state), agent.level(), agent.getX(), agent.getY(), agent.getZ(), agent.getYRot(), agent.getXRot(),
				agent.getInventory().getSelectedSlot(), effects, people);
	}

	/** Saturation only decides how fast a hurt body heals, and a hurt body is never still; on Peaceful it creeps up by itself. */
	static ServerObservationCollector.RawPlayerState steady(ServerObservationCollector.RawPlayerState state) {
		return new ServerObservationCollector.RawPlayerState(state.health(), state.foodLevel(), 0.0D, state.onFire(), state.inWater(), state.air(),
				state.suffocating(), state.onGround(), state.fallDistance(), state.lastAttacker(), state.perceptionSequence(), state.threatSignals(),
				state.fallDamage(), state.dropAhead());
	}
}
