package dev.agaminggod.mineagen.control;

import com.mojang.brigadier.arguments.StringArgumentType;
import dev.agaminggod.mineagen.agent.AgentConstants;
import dev.agaminggod.mineagen.agent.AgentGameMode;
import dev.agaminggod.mineagen.agent.AgentId;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

public final class AgentControlCommandBuilder {
	public static final String ROOT = "mineagen";
	private static final Set<String> AGENT_OPERATIONS = Set.of("stop", "resume", "respawn", "remove", "status", "auto", "spectate", "takeover");
	private static final Set<String> PROMPT_OPERATIONS = Set.of("start", "queue", "steer");

	private AgentControlCommandBuilder() {
	}

	public static String summon(String provider, String model, String reasoning, String optionalName) {
		return summon(provider, model, reasoning, optionalName, AgentGameMode.SURVIVAL);
	}

	public static String summon(
			String provider,
			String model,
			String reasoning,
			String optionalName,
			AgentGameMode gameMode
	) {
		return summon(provider, model, reasoning,
				AgentControlCatalog.defaultServiceTier(provider, model), optionalName, gameMode);
	}

	public static String summon(
			String provider,
			String model,
			String reasoning,
			String serviceTier,
			String optionalName,
			AgentGameMode gameMode
	) {
		String checkedProvider = AgentControlCatalog.requireProvider(provider);
		String checkedModel = requireToken(model, "model", AgentConstants.MAX_MODEL_LENGTH);
		String checkedReasoning = requireToken(reasoning, "thinking level", AgentConstants.MAX_REASONING_LENGTH);
		String checkedTier = requireToken(serviceTier, "speed", 24);
		if (!AgentControlCatalog.serviceTiers(checkedProvider, checkedModel).contains(checkedTier)) {
			throw new IllegalArgumentException("This AI can't run at that speed. Pick another speed.");
		}
		String normalizedName = normalizeOptional(optionalName);
		if (normalizedName.length() > AgentConstants.MAX_USER_NAME_LENGTH) {
			throw new IllegalArgumentException("That name is too long. Keep it to " + AgentConstants.MAX_USER_NAME_LENGTH + " letters.");
		}
		String encodedName = normalizedName.isEmpty() ? "\"\"" : StringArgumentType.escapeIfRequired(normalizedName);
		return ROOT + " summon-configured "
				+ checkedProvider + " "
				+ StringArgumentType.escapeIfRequired(checkedModel) + " "
				+ StringArgumentType.escapeIfRequired(checkedReasoning) + " "
				+ StringArgumentType.escapeIfRequired(checkedTier) + " "
				+ Objects.requireNonNull(gameMode, "gameMode must not be null").wireName() + " "
				+ encodedName;
	}
	public static String agent(String operation, String agentId) {
		String checkedOperation = requireOperation(operation, AGENT_OPERATIONS);
		return ROOT + " " + checkedOperation + " " + AgentId.parse(agentId);
	}

	public static String prompt(String operation, String agentId, String prompt) {
		String checkedOperation = requireOperation(operation, PROMPT_OPERATIONS);
		return ROOT + " " + checkedOperation + " " + AgentId.parse(agentId) + " " + normalizePrompt(prompt);
	}

	private static String requireOperation(String operation, Set<String> allowed) {
		String checked = Objects.requireNonNull(operation, "operation must not be null").toLowerCase(Locale.ROOT);
		if (!allowed.contains(checked)) {
			throw new IllegalArgumentException("Unsupported control operation: " + operation);
		}
		return checked;
	}

	private static String requireToken(String value, String field, int maximumLength) {
		String checked = Objects.requireNonNull(value, field + " must not be null").strip();
		if (checked.isEmpty() || checked.length() > maximumLength || checked.codePoints().anyMatch(Character::isISOControl)) {
			throw new IllegalArgumentException("Pick a " + field + " first.");
		}
		return checked;
	}

	private static String normalizeOptional(String value) {
		if (value == null) {
			return "";
		}
		return value.strip().replaceAll("\\s+", " ");
	}

	private static String normalizePrompt(String value) {
		String normalized = Objects.requireNonNull(value, "prompt must not be null").strip().replaceAll("\\s+", " ");
		if (normalized.isEmpty()) {
			throw new IllegalArgumentException("Type a task first.");
		}
		if (normalized.length() > AgentConstants.MAX_PROMPT_LENGTH) {
			throw new IllegalArgumentException("That task is too long. Keep it under " + AgentConstants.MAX_PROMPT_LENGTH + " letters.");
		}
		return normalized;
	}
}
