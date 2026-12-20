package dev.agaminggod.mineagen.server.runtime.controller;

import com.google.gson.JsonObject;
import dev.agaminggod.mineagen.agent.AgentDomainException;

/** The model's explicit fight_target / use_ranged options carried into count mode; a null field keeps the engine default. */
public record CountFightChoices(Boolean pursue, Boolean shield, boolean sneak, Double desiredRange, Integer drawDurationMs, Boolean trackTarget,
		CombatPlanning.TargetPolicy targetPolicy, Boolean continueWithAttackers, boolean includePlayers) {
	static final CountFightChoices NONE = new CountFightChoices(null, null, false, null, null, null, CombatPlanning.TargetPolicy.NAMED, null, false);
	static final String[] FIELDS = { "pursue", "shield", "sneak", "desiredRange", "drawDurationMs", "trackTarget",
			"targetPolicy", "continueWithAttackers", "includePlayers" };

	public static void copy(JsonObject call, JsonObject until) {
		for (String field : FIELDS) if (call.has(field) && !call.get(field).isJsonNull()) until.add(field, call.get(field).deepCopy());
	}

	public static CountFightChoices from(JsonObject until) {
		CombatPlanning.TargetPolicy policy;
		try {
			policy = CombatPlanning.TargetPolicy.parse(until.has("targetPolicy") ? until.get("targetPolicy").getAsString() : null);
		} catch (IllegalArgumentException unknown) {
			throw new AgentDomainException("INVALID_FIELD", "targetPolicy: " + unknown.getMessage());
		}
		return new CountFightChoices(
				until.has("pursue") ? until.get("pursue").getAsBoolean() : null,
				until.has("shield") ? until.get("shield").getAsBoolean() : null,
				until.has("sneak") && until.get("sneak").getAsBoolean(),
				until.has("desiredRange") ? until.get("desiredRange").getAsDouble() : null,
				until.has("drawDurationMs") ? until.get("drawDurationMs").getAsInt() : null,
				until.has("trackTarget") ? until.get("trackTarget").getAsBoolean() : null,
				policy,
				until.has("continueWithAttackers") ? until.get("continueWithAttackers").getAsBoolean() : null,
				until.has("includePlayers") && until.get("includePlayers").getAsBoolean());
	}

	/** pursue:false fights in place; where safety needs a move, the engine hands back instead. */
	boolean mayMove() {
		return pursue == null || pursue;
	}

	/** Repositioning walks run on navigation, which walks upright, so sneak:true keeps the crouch and stays put. */
	boolean mayReposition() {
		return mayMove() && !sneak;
	}

	/** Drops are walked to by default unless the model chose to fight in place (pursue:false); an explicit collect wins. */
	boolean collectByDefault() {
		return mayMove();
	}

	/** Melee pursuit: the model's pursue (default on), never from inside a roof shelter. */
	boolean meleePursue(boolean roofed) {
		return !roofed && mayMove();
	}

	/** The shield between swings: the model's shield:true against every mob, shield:false never, by default blazes only. */
	boolean meleeShield(boolean shieldInOffhand, boolean blazes) {
		return shieldInOffhand && (shield != null ? shield : blazes);
	}

	/** The shot guard, charge guard and backing off with the shield up run unless the model said shield:false. */
	boolean guardShield(boolean shieldInOffhand) {
		return shieldInOffhand && (shield == null || shield);
	}

	int draw() {
		return drawDurationMs != null ? drawDurationMs : 1000;
	}

	boolean track() {
		return trackTarget == null || trackTarget;
	}

	boolean followThrough() {
		return CombatPlanning.followThrough(continueWithAttackers, targetPolicy);
	}

	/** Other types only while they attack with follow-through on; players only with includePlayers. */
	boolean candidate(boolean ofMobType, boolean attacking, boolean player) {
		if (player && !CombatPlanning.switchableKind(true, includePlayers)) return false;
		return ofMobType || attacking && followThrough();
	}

	/** A bow is put down for the mob type in sword reach, others unless continueWithAttackers:false; never for players. */
	boolean reachTurn(boolean ofMobType) {
		return ofMobType || continueWithAttackers == null || continueWithAttackers;
	}
}
