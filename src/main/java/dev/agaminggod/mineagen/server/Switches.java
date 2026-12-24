package dev.agaminggod.mineagen.server;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * The server's gameplay switches, mirroring coordinator/src/switches.mjs for every server or both-side entry; each parser
 * copies its reader's semantics. coordinator/test/switches.test.mjs parses this source, so keep one entry per line in
 * {@link #ALL} and one {@link Flag} per line. Java and JS trim and fold case alike for ASCII values only.
 */
public final class Switches {
	private Switches() {
	}

	/**
	 * Raw text matching {@code token} means {@code meansOn}, anything else the opposite; with {@code list}, on when the
	 * comma list holds the token.
	 */
	public record Flag(String token, boolean meansOn, boolean trim, boolean anyCase, boolean list) {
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

	// Reader shapes: Boolean.getBoolean (any case, no trim), !"false".equals, and the trimmed any-case forms.
	static final Flag JAVA_GET_BOOLEAN = new Flag("true", true, false, true, false);
	static final Flag JAVA_NOT_FALSE_EXACT = new Flag("false", false, false, false, false);
	static final Flag TRUE_WORD = new Flag("true", true, true, true, false);
	static final Flag NOT_FALSE_WORD = new Flag("false", false, true, true, false);
	static final Flag ON_WORD = new Flag("on", true, true, true, false);
	static final Flag OFF_WORD = new Flag("off", false, true, true, false);
	static final Flag LIST_HAS_INSTINCTS = new Flag("instincts", true, false, false, true);

	/** Server and both-side switches; the reason, numbers and readers for each are in coordinator/src/switches.mjs. */
	public static final List<Switch> ALL = List.of(
		new Switch("instincts", "MINEAGEN_INSTINCTS", "mineagen.instincts", "both", true, LIST_HAS_INSTINCTS, JAVA_GET_BOOLEAN, "default-on"),
		new Switch("travel.shallowShore", "MINEAGEN_TRAVEL_SHALLOW_SHORE", "mineagen.travel.shallowShore", "server", true, NOT_FALSE_WORD, JAVA_NOT_FALSE_EXACT, "default-on"),
		new Switch("travel.skipBuried", null, "mineagen.travel.skipBuried", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		new Switch("travel.gazeGuard", null, "mineagen.travel.gazeGuard", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		new Switch("travel.endermanFight", null, "mineagen.travel.endermanFight", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		new Switch("fight.chargeGuard", null, "mineagen.fight.chargeGuard", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		new Switch("fight.recover", null, "mineagen.fight.recover", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		new Switch("dig.floorLavaGuard", null, "mineagen.dig.floorLavaGuard", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		new Switch("reflex.plugInflow", null, "mineagen.reflex.plugInflow", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		new Switch("perception.spawnerPlatform", null, "mineagen.perception.spawnerPlatform", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		new Switch("fight.spawnerHold", null, "mineagen.fight.spawnerHold", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		new Switch("fight.spawnerHoldOpen", null, "mineagen.fight.spawnerHoldOpen", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		new Switch("fight.spawnerKillBox", null, "mineagen.fight.spawnerKillBox", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		new Switch("fight.blazeSurvival", "MINEAGEN_BLAZE_SURVIVAL", "mineagen.fight.blazeSurvival", "both", true, NOT_FALSE_WORD, JAVA_NOT_FALSE_EXACT, "default-on"),
		new Switch("fight.forestHunt", null, "mineagen.fight.forestHunt", "server", false, JAVA_GET_BOOLEAN, null, "default-off"),
		new Switch("fight.shelterStare", null, "mineagen.fight.shelterStare", "server", false, JAVA_GET_BOOLEAN, null, "default-off"),
		new Switch("fight.huntHop", null, "mineagen.fight.huntHop", "server", false, JAVA_GET_BOOLEAN, null, "default-off"),
		new Switch("fight.huntHopWide", null, "mineagen.fight.huntHopWide", "server", false, JAVA_GET_BOOLEAN, null, "default-off"),
		new Switch("fight.huntHopSound", null, "mineagen.fight.huntHopSound", "server", false, JAVA_GET_BOOLEAN, null, "default-off"),
		new Switch("fight.hopShelterReturn", null, "mineagen.fight.hopShelterReturn", "server", false, JAVA_GET_BOOLEAN, null, "default-off"),
		new Switch("fight.hopFirmSite", null, "mineagen.fight.hopFirmSite", "server", false, JAVA_GET_BOOLEAN, null, "default-off"),
		new Switch("fight.fullIds", null, "mineagen.fight.fullIds", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		new Switch("fight.skipUnreachable", null, "mineagen.fight.skipUnreachable", "server", true, JAVA_NOT_FALSE_EXACT, null, "default-on"),
		new Switch("killPosition", null, "mineagen.killPosition", "server", true, NOT_FALSE_WORD, null, "default-on"),
		new Switch("fight.holdBailRetreat", "MINEAGEN_HOLD_BAIL_RETREAT", null, "server", true, OFF_WORD, null, "default-on"),
		new Switch("rest.softGround", "MINEAGEN_REST_SOFT_GROUND", null, "server", true, OFF_WORD, null, "default-on"),
		new Switch("creeper.guard", "MINEAGEN_CREEPER_GUARD", null, "server", true, OFF_WORD, null, "default-on"),
		new Switch("reflex.holdRun", "MINEAGEN_REFLEX_HOLD_RUN", null, "server", true, OFF_WORD, null, "default-on"),
		new Switch("reflex.eatThrough", "MINEAGEN_EAT_THROUGH", null, "server", true, OFF_WORD, null, "default-on"),
		new Switch("reflex.throwRoom", "MINEAGEN_THROW_ROOM", null, "server", true, OFF_WORD, null, "default-on"),
		new Switch("dig.landingCheck", "MINEAGEN_DIG_LANDING_CHECK", null, "server", true, OFF_WORD, null, "default-on"),
		new Switch("reflex.retreatShield", "MINEAGEN_RETREAT_SHIELD", null, "server", true, OFF_WORD, null, "default-on"),
		new Switch("travel.directPillar", "MINEAGEN_TRAVEL_DIRECT_PILLAR", null, "server", true, OFF_WORD, null, "default-on"),
		new Switch("pickup.rodStep", "MINEAGEN_ROD_STEP", null, "server", true, OFF_WORD, null, "default-on"),
		new Switch("watch", null, "mineagen.watch", "server", false, TRUE_WORD, null, "diagnostic"),
		new Switch("end.strikeRearm", "MINEAGEN_END_STRIKE_REARM", "mineagen.end.strikeRearm", "server", true, NOT_FALSE_WORD, JAVA_NOT_FALSE_EXACT, "default-on"),
		new Switch("reflex.defaultRearm", "MINEAGEN_REFLEX_DEFAULT_REARM", "mineagen.reflex.defaultRearm", "server", true, NOT_FALSE_WORD, JAVA_NOT_FALSE_EXACT, "default-on"),
		new Switch("reflex.airCeiling", "MINEAGEN_REFLEX_AIR_CEILING", "mineagen.reflex.airCeiling", "server", true, ON_WORD, JAVA_GET_BOOLEAN, "default-on"),
		new Switch("travel.retraceFightThrough", "MINEAGEN_TRAVEL_RETRACE_FIGHT_THROUGH", "mineagen.travel.retraceFightThrough", "both", false, ON_WORD, JAVA_GET_BOOLEAN, "default-off"),
		new Switch("travel.cutBamboo", "MINEAGEN_TRAVEL_CUT_BAMBOO", "mineagen.travel.cutBamboo", "server", true, ON_WORD, JAVA_GET_BOOLEAN, "default-on"),
		new Switch("travel.handPassage", "MINEAGEN_TRAVEL_HAND_PASSAGE", "mineagen.travel.handPassage", "server", true, ON_WORD, JAVA_GET_BOOLEAN, "default-on"),
		new Switch("search.heardLava", "MINEAGEN_SEARCH_HEARD_LAVA", "mineagen.search.heardLava", "server", true, NOT_FALSE_WORD, JAVA_NOT_FALSE_EXACT, "default-on"),
		new Switch("dig.heardLavaOpen", "MINEAGEN_DIG_HEARD_LAVA_OPEN", "mineagen.dig.heardLavaOpen", "server", true, NOT_FALSE_WORD, JAVA_NOT_FALSE_EXACT, "default-on"),
		new Switch("pool.sharedMemory", "MINEAGEN_POOL_SHARED_MEMORY", "mineagen.pool.sharedMemory", "server", true, ON_WORD, JAVA_GET_BOOLEAN, "default-on"),
		new Switch("reflex.lavaCutStep", "MINEAGEN_REFLEX_LAVA_CUT_STEP", "mineagen.reflex.lavaCutStep", "server", true, NOT_FALSE_WORD, JAVA_NOT_FALSE_EXACT, "default-on"),
		new Switch("body.junkRoom", "MINEAGEN_JUNK_ROOM", "mineagen.body.junkRoom", "both", true, ON_WORD, JAVA_GET_BOOLEAN, "default-on"),
		new Switch("travel.digNearBelow", "MINEAGEN_TRAVEL_DIG_NEAR_BELOW", "mineagen.travel.digNearBelow", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("travel.wayOn", "MINEAGEN_TRAVEL_WAY_ON", "mineagen.travel.wayOn", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("travel.overtime", "MINEAGEN_TRAVEL_OVERTIME", "mineagen.travel.overtime", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("build.castInstead", "MINEAGEN_BUILD_CAST_INSTEAD", "mineagen.build.castInstead", "server", true, ON_WORD, JAVA_GET_BOOLEAN, "default-on"),
		new Switch("travel.toolBeforeOre", "MINEAGEN_TRAVEL_TOOL_BEFORE_ORE", "mineagen.travel.toolBeforeOre", "server", true, ON_WORD, JAVA_GET_BOOLEAN, "default-on"),
		new Switch("frame.clearLine", "MINEAGEN_FRAME_CLEAR_LINE", "mineagen.frame.clearLine", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("fight.ownShelter", "MINEAGEN_FIGHT_OWN_SHELTER", "mineagen.fight.ownShelter", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("dig.leaveWater", "MINEAGEN_DIG_LEAVE_WATER", "mineagen.dig.leaveWater", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("dig.roundWater", "MINEAGEN_DIG_ROUND_WATER", "mineagen.dig.roundWater", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("dig.layFloor", "MINEAGEN_DIG_LAY_FLOOR", "mineagen.dig.layFloor", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("dig.roundOre", "MINEAGEN_DIG_ROUND_ORE", "mineagen.dig.roundOre", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("body.carryOnTool", "MINEAGEN_CARRY_ON_TOOL", "mineagen.body.carryOnTool", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("body.carryOnMob", "MINEAGEN_CARRY_ON_MOB", "mineagen.body.carryOnMob", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("players.followGive", "MINEAGEN_PLAYERS_FOLLOW_GIVE", "mineagen.players.followGive", "both", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("work.clear", "MINEAGEN_WORK_CLEAR", "mineagen.work.clear", "both", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("players.guard", "MINEAGEN_PLAYERS_GUARD", "mineagen.players.guard", "both", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("players.fetchThings", "MINEAGEN_PLAYERS_FETCH_THINGS", "mineagen.players.fetchThings", "both", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("work.light", "MINEAGEN_WORK_LIGHT", "mineagen.work.light", "both", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("body.fasterHands", "MINEAGEN_BODY_FASTER_HANDS", "mineagen.body.fasterHands", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("travel.tunnelPace", "MINEAGEN_TRAVEL_TUNNEL_PACE", "mineagen.travel.tunnelPace", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("body.digPauseKept", "MINEAGEN_BODY_DIG_PAUSE_KEPT", "mineagen.body.digPauseKept", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("dig.stepPace", "MINEAGEN_DIG_STEP_PACE", "mineagen.dig.stepPace", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("dig.longTime", "MINEAGEN_DIG_LONG_TIME", "mineagen.dig.longTime", "both", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("body.passMob", "MINEAGEN_PASS_MOB", "mineagen.body.passMob", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("body.loneMob", "MINEAGEN_LONE_MOB", "mineagen.body.loneMob", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("body.timeBack", "MINEAGEN_TIME_BACK", "mineagen.body.timeBack", "both", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("reflex.airFirst", "MINEAGEN_AIR_FIRST", "mineagen.reflex.airFirst", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("fight.bagSword", "MINEAGEN_BAG_SWORD", "mineagen.fight.bagSword", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("players.spareMates", "MINEAGEN_PLAYERS_SPARE_MATES", "mineagen.players.spareMates", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("travel.lowRoofSwim", "MINEAGEN_TRAVEL_LOW_ROOF_SWIM", "mineagen.travel.lowRoofSwim", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("chat.hearsName", "MINEAGEN_CHAT_HEARS_NAME", "mineagen.chat.hearsName", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("chat.sideJobs", "MINEAGEN_CHAT_SIDE_JOBS", "mineagen.chat.sideJobs", "both", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("travel.boat", "MINEAGEN_TRAVEL_BOAT", "mineagen.travel.boat", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental"),
		new Switch("dig.throughWater", "MINEAGEN_DIG_THROUGH_WATER", "mineagen.dig.throughWater", "server", false, ON_WORD, JAVA_GET_BOOLEAN, "experimental")
	);

	private static final Map<String, Switch> BY_NAME = byName();

	private static Map<String, Switch> byName() {
		Map<String, Switch> names = new LinkedHashMap<>();
		for (Switch item : ALL) {
			if (names.put(item.name(), item) != null) throw new IllegalStateException("switch names must be unique: " + item.name());
		}
		return Collections.unmodifiableMap(names);
	}

	/** Read now from the environment and system properties, on every call. */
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

	public static Map<String, Resolved> resolve(Map<String, String> env, Map<String, String> properties) {
		Map<String, Resolved> resolved = new LinkedHashMap<>();
		for (Switch item : ALL) resolved.put(item.name(), resolve(item, env, properties));
		return Collections.unmodifiableMap(resolved);
	}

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

	public static String describe() {
		return describe(current());
	}
}
