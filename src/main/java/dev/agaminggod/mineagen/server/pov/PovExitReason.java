package dev.agaminggod.mineagen.server.pov;

import dev.agaminggod.mineagen.control.AgentControlCommandBuilder;
import dev.agaminggod.mineagen.pov.PovMode;
import java.util.Objects;
import java.util.Optional;

/** Why a POV session ended, with the operator-facing explanation. */
public enum PovExitReason {
	MANUAL("You're back in your own body."),
	REPLACED("You switched views."),
	OPERATOR_DISCONNECTED("You left the game."),
	OPERATOR_DIED("Your own body died."),
	OPERATOR_DIMENSION_CHANGED("Your own body went to another dimension."),
	OPERATOR_TELEPORTED("Your own body was teleported."),
	PERMISSION_LOST("You're not an operator anymore."),
	AGENT_REMOVED("That agent has left your world."),
	AGENT_DIMENSION_CHANGED("That agent went to another dimension."),
	BODY_DAMAGED("Your own body lost 2 hearts, so you're back in it."),
	CLAIMED_BY_SCENARIO("A test is using that agent now."),
	SERVER_STOPPING("The world is closing."),
	FAILED("Something went wrong, so you're back in your own body. The server log has the details.");

	/** Any larger jump between two ticks is a teleport; the client keeps the body still in both modes. */
	public static final double TELEPORT_DISTANCE_BLOCKS = 32.0D;

	private final String message;

	PovExitReason(String message) {
		this.message = message;
	}

	public String message() {
		return message;
	}

	/** Only a takeover ends on a dimension change; a spectator's body follows the agent. */
	public static String agentDimensionMessage(String dimensionId, PovMode mode, String agentName, String agentSelector) {
		String command = "/" + AgentControlCommandBuilder.ROOT + (mode == PovMode.TAKEOVER ? " takeover " : " spectate ");
		return agentName + " went to " + place(dimensionId) + ". Go there too, then type " + command + agentSelector + " again.";
	}

	static String place(String dimensionId) {
		return switch (dimensionId) {
			case "minecraft:the_nether" -> "the Nether";
			case "minecraft:the_end" -> "the End";
			case "minecraft:overworld" -> "the Overworld";
			default -> "the " + dimensionId.substring(dimensionId.indexOf(':') + 1).replaceAll("[_/]", " ").replaceFirst("^the ", "");
		};
	}

	/**
	 * The most fundamental reason first, so a disconnect is never reported as a teleport. Body damage and an agent
	 * dimension change end only takeovers; only a body move the session did not make counts as the operator's.
	 */
	public static Optional<PovExitReason> select(Observation observation) {
		Objects.requireNonNull(observation, "observation must not be null");
		boolean takeover = observation.mode() == PovMode.TAKEOVER;
		if (!observation.operatorOnline()) return Optional.of(OPERATOR_DISCONNECTED);
		if (!observation.agentRegistered()) return Optional.of(AGENT_REMOVED);
		if (!observation.operatorMayControl()) return Optional.of(PERMISSION_LOST);
		if (!observation.operatorAlive()) return Optional.of(OPERATOR_DIED);
		if (takeover && PovSession.BodyDamage.reachesExit(observation.bodyDamage())) return Optional.of(BODY_DAMAGED);
		if (observation.operatorDimensionChanged()) return Optional.of(OPERATOR_DIMENSION_CHANGED);
		if (observation.operatorMovedBlocks() > TELEPORT_DISTANCE_BLOCKS) return Optional.of(OPERATOR_TELEPORTED);
		if (takeover && observation.agentPresent() && observation.agentDimensionDiffers()) return Optional.of(AGENT_DIMENSION_CHANGED);
		return Optional.empty();
	}

	public record Observation(
			PovMode mode,
			boolean operatorOnline,
			boolean operatorAlive,
			boolean operatorMayControl,
			boolean operatorDimensionChanged,
			double operatorMovedBlocks,
			boolean agentRegistered,
			boolean agentPresent,
			boolean agentDimensionDiffers,
			double bodyDamage
	) {
		public Observation {
			Objects.requireNonNull(mode, "mode must not be null");
			if (!Double.isFinite(operatorMovedBlocks) || operatorMovedBlocks < 0.0D) {
				throw new IllegalArgumentException("operatorMovedBlocks must be finite and non-negative");
			}
			if (!Double.isFinite(bodyDamage) || bodyDamage < 0.0D) {
				throw new IllegalArgumentException("bodyDamage must be finite and non-negative");
			}
		}
	}
}
