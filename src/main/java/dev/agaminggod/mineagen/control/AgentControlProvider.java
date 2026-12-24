package dev.agaminggod.mineagen.control;

import dev.agaminggod.mineagen.agent.AgentValidators;
import java.util.List;
import java.util.Objects;

/**
 * What the coordinator found for one provider (CLI, sign-in, account, models, limit kind); null is unknown.
 * {@code apiKeySaved} says only that the server has a key for it; no part of the key is ever here.
 */
public record AgentControlProvider(
		String id,
		String label,
		int color,
		Boolean installed,
		String version,
		Boolean signedIn,
		String account,
		String plan,
		String defaultModel,
		List<String> freeModels,
		String limitKind,
		String limit,
		long checkedAt,
		boolean apiKeySaved
) {
	public static final int MAX_PROVIDERS = 16;

	public AgentControlProvider(String id, String label, int color, Boolean installed, String version, Boolean signedIn,
			String account, String plan, String defaultModel, List<String> freeModels, String limitKind, String limit, long checkedAt) {
		this(id, label, color, installed, version, signedIn, account, plan, defaultModel, freeModels, limitKind, limit, checkedAt, false);
	}

	public AgentControlProvider withApiKeySaved(boolean saved) {
		return new AgentControlProvider(id, label, color, installed, version, signedIn, account, plan, defaultModel, freeModels, limitKind, limit, checkedAt, saved);
	}

	/** The row for a player who cannot change these settings: which tools work, not whose account or how much is left. */
	public AgentControlProvider withoutAccountDetails() {
		return new AgentControlProvider(id, label, color, installed, null, apiKeySaved ? Boolean.TRUE : signedIn, null, null,
				defaultModel, freeModels, null, null, 0L, false);
	}

	public AgentControlProvider {
		id = AgentValidators.requireProvider(id);
		label = bounded(label, "label", 48);
		if (color < 0 || color > 0xFFFFFF) throw new IllegalArgumentException("color must be RGB");
		version = version == null ? null : bounded(version, "version", 48);
		account = account == null ? null : bounded(account, "account", 48);
		plan = plan == null ? null : bounded(plan, "plan", 32);
		defaultModel = defaultModel == null ? null : bounded(defaultModel, "default model", 128);
		freeModels = List.copyOf(freeModels == null ? List.of() : freeModels);
		if (freeModels.size() > AgentControlModelOption.MAX_OPTIONS) throw new IllegalArgumentException("too many free models");
		for (String model : freeModels) bounded(model, "free model", 128);
		limitKind = limitKind == null ? "unknown" : bounded(limitKind, "limit kind", 24);
		limit = limit == null ? null : bounded(limit, "limit", 48);
		if (checkedAt < 0) throw new IllegalArgumentException("checkedAt must not be negative");
	}

	private static String bounded(String value, String field, int maximum) {
		String checked = Objects.requireNonNull(value, field + " must not be null").strip();
		if (checked.isEmpty() || checked.length() > maximum || checked.codePoints().anyMatch(Character::isISOControl)) {
			throw new IllegalArgumentException(field + " is invalid");
		}
		return checked;
	}
}
