package dev.agaminggod.mineagen.server;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * The server's gameplay switches, mirroring coordinator/src/switches.mjs for every entry whose side is server or both.
 * Each parser copies its reader's current semantics (exact or any case, trimmed or not), so moving a reader here changes
 * nothing. Every server reader goes through {@link #get(String)}, and the server logs {@link #describe()} at start.
 * coordinator/test/switches.test.mjs reads this
 * source and checks names, sources, defaults, parsers and statuses match the coordinator registry, so keep one entry per
 * line in {@link #ALL} and one {@link Flag} per line. The same test compiles this file with a small harness and checks
 * {@link #describe(Map)} against the coordinator's line for the same values. The two agree on ASCII values only: Java's
 * trim and equalsIgnoreCase treat some non-ASCII whitespace and letters differently from JS's trim and toLowerCase.
 */
public final class Switches {
	private Switches() {
	}

	/**
	 * A two-way parser: raw text matching {@code token} means {@code meansOn}, anything else the opposite; with
	 * {@code list}, on when the comma list (items trimmed, exact case) holds the token. Unset is the opposite of the
	 * token's meaning.
	 */
	public record Flag(String token, boolean meansOn, boolean trim, boolean anyCase, boolean list) {
		public String id() {
			if (list) return "list-has:" + token;
			return (meansOn ? "on-if:" : "off-if:") + token + (trim ? "/trim" : "") + (anyCase ? "/any-case" : "");
		}

		public boolean parse(String raw) {
			if (list) {
				for (String word : raw.split(",", -1)) {
					if (word.trim().equals(token)) return true;
				}
				return false;
			}
			String text = trim ? raw.trim() : raw;
			boolean hit = anyCase ? text.equalsIgnoreCase(token) : text.equals(token);
			return hit == meansOn;
		}
	}

	/** One switch: env and property may each be null (not both); a two-source switch is on when either source is. */
	public record Switch(String name, String env, String property, String side, boolean defaultValue, Flag parser, Flag propertyParser, String status) {
	}

	/** A resolved value and where it came from: default, env or property. */
	public record Resolved(boolean value, String source) {
	}

	// Reader shapes: Boolean.getBoolean (any case, no trim), "true".equals, !"false".equals, and the trimmed any-case forms.
	static final Flag JAVA_GET_BOOLEAN = new Flag("true", true, false, true, false);
	static final Flag JAVA_NOT_FALSE_EXACT = new Flag("false", false, false, false, false);
	static final Flag TRUE_WORD = new Flag("true", true, true, true, false);
	static final Flag NOT_FALSE_WORD = new Flag("false", false, true, true, false);
	static final Flag ON_WORD = new Flag("on", true, true, true, false);
	static final Flag OFF_WORD = new Flag("off", false, true, true, false);
	static final Flag LIST_HAS_INSTINCTS = new Flag("instincts", true, false, false, true);

	/** Server and both-side switches; the reason, numbers and readers for each are in coordinator/src/switches.mjs. */
	public static final List<Switch> ALL = List.of(
		// Instincts.java enabled(): per call; property or env.
		new Switch("instincts", "MINEAGEN_INSTINCTS", "mineagen.instincts", "both", true, LIST_HAS_INSTINCTS, JAVA_GET_BOOLEAN, "default-on"),
		// ServerTravelController.java walkAroundEnabled(): per call; property or env.
		new Switch("travel.walkAround", "MINEAGEN_TRAVEL_WALK_AROUND", "mineagen.travel.walkAround", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "default-off"),
		// ServerTravelController.java shallowShoreEnabled(): per call; property or env.
		new Switch("travel.shallowShore", "MINEAGEN_TRAVEL_SHALLOW_SHORE", "mineagen.travel.shallowShore", "server", true, NOT_FALSE_WORD, JAVA_NOT_FALSE_EXACT, "default-on"),
		// ServerRetraceController.java skipBuriedEnabled(): per call; property only.
		new Switch("travel.skipBuried", null, "mineagen.travel.skipBuried", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		// ServerTravelController.java GAZE_GUARD: class load.
		new Switch("travel.gazeGuard", null, "mineagen.travel.gazeGuard", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		// ServerTravelController.java ENDERMAN_FIGHT: class load.
		new Switch("travel.endermanFight", null, "mineagen.travel.endermanFight", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		// ServerFightUntilController.java CHARGE_GUARD: class load.
		new Switch("fight.chargeGuard", null, "mineagen.fight.chargeGuard", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		// ServerFightUntilController.java RECOVER: class load.
		new Switch("fight.recover", null, "mineagen.fight.recover", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		// ServerActionExecutor.java FLOOR_LAVA_GUARD: class load (tests reassign it).
		new Switch("dig.floorLavaGuard", null, "mineagen.dig.floorLavaGuard", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		// ReflexActions.java LeaveFire.PLUG_INFLOW: class load (tests reassign it).
		new Switch("reflex.plugInflow", null, "mineagen.reflex.plugInflow", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		// FarSight.java SPAWNER_PLATFORM: class load.
		new Switch("perception.spawnerPlatform", null, "mineagen.perception.spawnerPlatform", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		// SpawnerHold.java ENABLED: class load.
		new Switch("fight.spawnerHold", null, "mineagen.fight.spawnerHold", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		// SpawnerHold.java OPEN_FIGHT: class load.
		new Switch("fight.spawnerHoldOpen", null, "mineagen.fight.spawnerHoldOpen", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		new Switch("fight.spawnerKillBox", null, "mineagen.fight.spawnerKillBox", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		new Switch("fight.blazeSurvival", "MINEAGEN_BLAZE_SURVIVAL", "mineagen.fight.blazeSurvival", "both", true, NOT_FALSE_WORD, JAVA_NOT_FALSE_EXACT, "default-on"),
		// WarpedForestHunt.java enabled: class load (tests reassign it).
		new Switch("fight.forestHunt", null, "mineagen.fight.forestHunt", "server", false, JAVA_GET_BOOLEAN, null, "default-off"),
		// ServerFightUntilController.java SHELTER_STARE: class load (tests reassign it).
		new Switch("fight.shelterStare", null, "mineagen.fight.shelterStare", "server", false, JAVA_GET_BOOLEAN, null, "default-off"),
		// ServerFightUntilController.java HUNT_HOP: class load (tests reassign it).
		new Switch("fight.huntHop", null, "mineagen.fight.huntHop", "server", false, JAVA_GET_BOOLEAN, null, "default-off"),
		// ServerFightUntilController.java HUNT_HOP_WIDE: class load (tests reassign it).
		new Switch("fight.huntHopWide", null, "mineagen.fight.huntHopWide", "server", false, JAVA_GET_BOOLEAN, null, "default-off"),
		// ServerFightUntilController.java HUNT_HOP_SOUND: class load (tests reassign it).
		new Switch("fight.huntHopSound", null, "mineagen.fight.huntHopSound", "server", false, JAVA_GET_BOOLEAN, null, "default-off"),
		// ServerFightUntilController.java HOP_SHELTER_RETURN: class load (tests reassign it).
		new Switch("fight.hopShelterReturn", null, "mineagen.fight.hopShelterReturn", "server", false, JAVA_GET_BOOLEAN, null, "default-off"),
		// ServerFightUntilController.java HOP_FIRM_SITE: class load (tests reassign it).
		new Switch("fight.hopFirmSite", null, "mineagen.fight.hopFirmSite", "server", false, JAVA_GET_BOOLEAN, null, "default-off"),
		// ServerFightUntilController.java fullIds(): per fight call.
		new Switch("fight.fullIds", null, "mineagen.fight.fullIds", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		// UnreachableTargets.java fromProperty(): per fight call.
		new Switch("fight.skipUnreachable", null, "mineagen.fight.skipUnreachable", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		// KillSighting.java enabled(): per call.
		new Switch("killPosition", null, "mineagen.killPosition", "server", true, NOT_FALSE_WORD, null, "default-on"),
		// ReflexEngine.java holdRun: class load (tests reassign it).
		new Switch("fight.holdBailRetreat", "MINEAGEN_HOLD_BAIL_RETREAT", null, "server", true, OFF_WORD, null, "default-on"),
		new Switch("rest.softGround", "MINEAGEN_REST_SOFT_GROUND", null, "server", true, OFF_WORD, null, "default-on"),
		new Switch("creeper.guard", "MINEAGEN_CREEPER_GUARD", null, "server", true, OFF_WORD, null, "default-on"),
		new Switch("reflex.holdRun", "MINEAGEN_REFLEX_HOLD_RUN", null, "server", true, OFF_WORD, null, "default-on"),
		// ReflexScheduler.java eatThrough: class load (tests reassign it).
		new Switch("reflex.eatThrough", "MINEAGEN_EAT_THROUGH", null, "server", true, OFF_WORD, null, "default-on"),
		// ReflexActions.java Defend.throwRoom: class load (tests reassign it).
		new Switch("reflex.throwRoom", "MINEAGEN_THROW_ROOM", null, "server", true, OFF_WORD, null, "default-on"),
		// Watcher.java enabled(): per call.
		new Switch("watch", null, "mineagen.watch", "server", false, TRUE_WORD, null, "diagnostic"),
		// ReflexScheduler.java rearmTicks(): per disable; property or env.
		new Switch("end.strikeRearm", "MINEAGEN_END_STRIKE_REARM", "mineagen.end.strikeRearm", "server", true, NOT_FALSE_WORD, JAVA_NOT_FALSE_EXACT, "default-on"),
		new Switch("reflex.defaultRearm", "MINEAGEN_REFLEX_DEFAULT_REARM", "mineagen.reflex.defaultRearm", "server", true, NOT_FALSE_WORD, JAVA_NOT_FALSE_EXACT, "default-on"),
		// ReflexActions.java SwimUp: per call, property or env.
		new Switch("reflex.airCeiling", "MINEAGEN_REFLEX_AIR_CEILING", "mineagen.reflex.airCeiling", "server", true, ON_WORD, JAVA_GET_BOOLEAN, "default-on"),
		// ProtocolCodec.java travel_to and ServerActionExecutor.java retrace: per call; property or env.
		new Switch("travel.retraceFightThrough", "MINEAGEN_TRAVEL_RETRACE_FIGHT_THROUGH", "mineagen.travel.retraceFightThrough", "both", false, ON_WORD, JAVA_GET_BOOLEAN, "default-off"),
		// ServerTravelController.java cutBambooEnabled(): per call; property or env.
		new Switch("travel.cutBamboo", "MINEAGEN_TRAVEL_CUT_BAMBOO", "mineagen.travel.cutBamboo", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "default-off"),
		// ServerTravelController.java handPassageEnabled() reads the property or environment on each call.
		new Switch("travel.handPassage", "MINEAGEN_TRAVEL_HAND_PASSAGE", "mineagen.travel.handPassage", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "default-off"),
		// ServerDigController.java heardLavaEnabled(): per call; property or env.
		new Switch("search.heardLava", "MINEAGEN_SEARCH_HEARD_LAVA", "mineagen.search.heardLava", "server", true, NOT_FALSE_WORD, JAVA_NOT_FALSE_EXACT, "default-on"),
		// ServerDigController.java heardLavaOpenEnabled(): per call; property or env.
		new Switch("dig.heardLavaOpen", "MINEAGEN_DIG_HEARD_LAVA_OPEN", "mineagen.dig.heardLavaOpen", "server", true, NOT_FALSE_WORD, JAVA_NOT_FALSE_EXACT, "default-on"),
		// ReflexActions.java LeaveFire.cutStepEnabled(): per call; property or env.
		new Switch("reflex.lavaCutStep", "MINEAGEN_REFLEX_LAVA_CUT_STEP", "mineagen.reflex.lavaCutStep", "server", true, NOT_FALSE_WORD, JAVA_NOT_FALSE_EXACT, "default-on")
	);

	private static final Map<String, Switch> BY_NAME = byName();

	private static Map<String, Switch> byName() {
		Map<String, Switch> names = new LinkedHashMap<>();
		for (Switch item : ALL) {
			if (names.put(item.name(), item) != null) throw new IllegalStateException("switch names must be unique: " + item.name());
		}
		return Collections.unmodifiableMap(names);
	}

	/**
	 * One switch's value for this JVM, read now from its environment variable and system property: a reader calls this
	 * when it read before (per call, or once into a static at class load).
	 */
	public static boolean get(String name) {
		Switch item = BY_NAME.get(name);
		if (item == null) throw new IllegalArgumentException("unknown switch " + name);
		return resolve(item, item.env() == null ? null : System.getenv(item.env()), item.property() == null ? null : System.getProperty(item.property())).value();
	}

	static Resolved resolve(Switch item, Map<String, String> env, Map<String, String> properties) {
		return resolve(item, item.env() == null ? null : env.get(item.env()), item.property() == null ? null : properties.get(item.property()));
	}

	static Resolved resolve(Switch item, String raw, String propertyRaw) {
		Boolean fromEnv = raw == null ? null : item.parser().parse(raw);
		Flag propertyParser = item.env() == null ? item.parser() : item.propertyParser();
		Boolean fromProperty = propertyRaw == null ? null : propertyParser.parse(propertyRaw);
		if (item.property() == null) return fromEnv == null ? new Resolved(item.defaultValue(), "default") : new Resolved(fromEnv, "env");
		if (item.env() == null) return fromProperty == null ? new Resolved(item.defaultValue(), "default") : new Resolved(fromProperty, "property");
		// Two sources: on when either is, as the readers OR them.
		if (Boolean.TRUE.equals(fromEnv)) return new Resolved(true, "env");
		if (Boolean.TRUE.equals(fromProperty)) return new Resolved(true, "property");
		if (fromEnv != null) return new Resolved(false, "env");
		if (fromProperty != null) return new Resolved(false, "property");
		return new Resolved(item.defaultValue(), "default");
	}

	/** Every server switch resolved against the given environment and properties, in registry order. */
	public static Map<String, Resolved> resolve(Map<String, String> env, Map<String, String> properties) {
		Map<String, Resolved> resolved = new LinkedHashMap<>();
		for (Switch item : ALL) resolved.put(item.name(), resolve(item, env, properties));
		return Collections.unmodifiableMap(resolved);
	}

	/** Every server switch resolved against this JVM's environment and system properties. */
	public static Map<String, Resolved> current() {
		Properties system = System.getProperties();
		Map<String, String> properties = new LinkedHashMap<>();
		for (String key : system.stringPropertyNames()) properties.put(key, system.getProperty(key));
		return resolve(System.getenv(), properties);
	}

	/** The same line as describeSwitches in coordinator/src/switches.mjs: {@code switches name=on name=off@property ...}. */
	public static String describe(Map<String, Resolved> resolved) {
		StringBuilder line = new StringBuilder("switches");
		for (Map.Entry<String, Resolved> entry : resolved.entrySet()) {
			Resolved value = entry.getValue();
			line.append(' ').append(entry.getKey()).append('=').append(value.value() ? "on" : "off");
			if (!"default".equals(value.source())) line.append('@').append(value.source());
		}
		return line.toString();
	}

	/** {@link #describe(Map)} for this JVM. */
	public static String describe() {
		return describe(current());
	}
}
