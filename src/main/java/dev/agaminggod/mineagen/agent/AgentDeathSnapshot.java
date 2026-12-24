package dev.agaminggod.mineagen.agent;

import java.util.Objects;
import java.util.Optional;

public record AgentDeathSnapshot(
		String cause, String dimensionId, double x, double y, double z,
		Optional<String> respawnDimensionId, Optional<Double> respawnX, Optional<Double> respawnY, Optional<Double> respawnZ,
		Optional<Float> respawnYaw, Optional<Float> respawnPitch, Optional<Boolean> respawnForced, String gameMode,
		long diedAtEpochMs, java.util.OptionalInt score, Optional<Detail> detail
) {
	/** Room for any ordinary death message; the coordinator accepts 2,048. */
	public static final int MAX_CAUSE_LENGTH = 512;

	/** What killed the body (damage type, killer and projectile entity types) and its hunger and armour then. */
	public record Detail(String damageType, Optional<String> attacker, Optional<String> directAttacker, int foodLevel, float saturation, int armor) {
		public Detail {
			damageType = text(damageType, "damageType");
			attacker = Objects.requireNonNull(attacker, "attacker must not be null").map(value -> text(value, "attacker"));
			directAttacker = Objects.requireNonNull(directAttacker, "directAttacker must not be null").map(value -> text(value, "directAttacker"));
			if (foodLevel < 0) throw new AgentDomainException("INVALID_DEATH_SNAPSHOT", "foodLevel must not be negative");
			finite(saturation, "saturation");
			if (armor < 0) throw new AgentDomainException("INVALID_DEATH_SNAPSHOT", "armor must not be negative");
		}
	}

	public AgentDeathSnapshot {
		score = Objects.requireNonNull(score, "score must not be null");
		detail = Objects.requireNonNull(detail, "detail must not be null");
		cause = shortened(text(cause, "cause"));
		dimensionId = text(dimensionId, "dimensionId");
		finite(x, "x"); finite(y, "y"); finite(z, "z");
		respawnDimensionId = Objects.requireNonNull(respawnDimensionId, "respawnDimensionId must not be null");
		respawnX = Objects.requireNonNull(respawnX, "respawnX must not be null");
		respawnY = Objects.requireNonNull(respawnY, "respawnY must not be null");
		respawnZ = Objects.requireNonNull(respawnZ, "respawnZ must not be null");
		respawnYaw = Objects.requireNonNull(respawnYaw, "respawnYaw must not be null");
		respawnPitch = Objects.requireNonNull(respawnPitch, "respawnPitch must not be null");
		respawnForced = Objects.requireNonNull(respawnForced, "respawnForced must not be null");
		boolean present = respawnDimensionId.isPresent();
		if (present != respawnX.isPresent() || present != respawnY.isPresent() || present != respawnZ.isPresent()
				|| present != respawnYaw.isPresent() || present != respawnPitch.isPresent() || present != respawnForced.isPresent()) {
			throw new AgentDomainException("INVALID_DEATH_SNAPSHOT", "Vanilla respawn configuration must be present together");
		}
		respawnDimensionId.ifPresent(value -> text(value, "respawnDimensionId"));
		respawnX.ifPresent(value -> finite(value, "respawnX"));
		respawnY.ifPresent(value -> finite(value, "respawnY"));
		respawnZ.ifPresent(value -> finite(value, "respawnZ"));
		respawnYaw.ifPresent(value -> finite(value, "respawnYaw"));
		respawnPitch.ifPresent(value -> finite(value, "respawnPitch"));
		gameMode = text(gameMode, "gameMode");
		if (!java.util.Set.of("survival", "creative", "adventure", "spectator").contains(gameMode)) {
			throw new AgentDomainException("INVALID_DEATH_SNAPSHOT", "gameMode must be a vanilla game mode");
		}
		if (diedAtEpochMs <= 0L) throw new AgentDomainException("INVALID_DEATH_SNAPSHOT", "diedAtEpochMs must be positive");
	}

	public AgentDeathSnapshot(
			String cause, String dimensionId, double x, double y, double z,
			Optional<String> respawnDimensionId, Optional<Double> respawnX, Optional<Double> respawnY, Optional<Double> respawnZ,
			Optional<Float> respawnYaw, Optional<Float> respawnPitch, Optional<Boolean> respawnForced, String gameMode,
			long diedAtEpochMs, java.util.OptionalInt score
	) {
		this(cause, dimensionId, x, y, z, respawnDimensionId, respawnX, respawnY, respawnZ,
				respawnYaw, respawnPitch, respawnForced, gameMode, diedAtEpochMs, score, Optional.empty());
	}

	public AgentDeathSnapshot(
			String cause, String dimensionId, double x, double y, double z,
			Optional<String> respawnDimensionId, Optional<Double> respawnX, Optional<Double> respawnY, Optional<Double> respawnZ,
			Optional<Float> respawnYaw, Optional<Float> respawnPitch, Optional<Boolean> respawnForced, String gameMode,
			long diedAtEpochMs
	) {
		this(cause, dimensionId, x, y, z, respawnDimensionId, respawnX, respawnY, respawnZ,
				respawnYaw, respawnPitch, respawnForced, gameMode, diedAtEpochMs, java.util.OptionalInt.empty());
	}

	public AgentDeathSnapshot(
			String cause, String dimensionId, double x, double y, double z,
			Optional<String> respawnDimensionId, Optional<Double> respawnX, Optional<Double> respawnY, Optional<Double> respawnZ,
			long diedAtEpochMs
	) {
		this(cause, dimensionId, x, y, z, respawnDimensionId, respawnX, respawnY, respawnZ,
				Objects.requireNonNull(respawnDimensionId, "respawnDimensionId must not be null").isPresent() ? Optional.of(0.0F) : Optional.empty(),
				Objects.requireNonNull(respawnDimensionId, "respawnDimensionId must not be null").isPresent() ? Optional.of(0.0F) : Optional.empty(),
				Objects.requireNonNull(respawnDimensionId, "respawnDimensionId must not be null").isPresent() ? Optional.of(false) : Optional.empty(),
				"survival", diedAtEpochMs);
	}

	private static String text(String value, String field) {
		String checked = Objects.requireNonNull(value, field + " must not be null").trim();
		if (checked.isEmpty()) throw new AgentDomainException("INVALID_DEATH_SNAPSHOT", field + " must not be blank");
		return checked;
	}

	/** Keeps the message within its limit without splitting a character. */
	private static String shortened(String cause) {
		if (cause.length() <= MAX_CAUSE_LENGTH) return cause;
		int end = MAX_CAUSE_LENGTH - 3;
		if (Character.isHighSurrogate(cause.charAt(end - 1))) end--;
		return cause.substring(0, end) + "...";
	}

	private static void finite(double value, String field) {
		if (!Double.isFinite(value)) throw new AgentDomainException("INVALID_DEATH_SNAPSHOT", field + " must be finite");
	}
}
