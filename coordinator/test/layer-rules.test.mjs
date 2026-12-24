import test from 'node:test';
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

// The layer rules in ARCHITECTURE.md ("The five layers"), checked as ratchets: today's exceptions are listed and nothing
// new may join them. A listed exception that is gone, or a file well under its cap, only prints a reminder to trim the
// list: several open changes clear entries at once, and failing on that side would turn main red when two land together.

const ROOT = fileURLToPath(new URL('../../', import.meta.url));
const JAVA = 'src/main/java/dev/agaminggod/mineagen/';

function javaFiles(dir) {
	return readdirSync(dir, { withFileTypes: true }).flatMap((entry) => {
		const path = join(dir, entry.name);
		return entry.isDirectory() ? javaFiles(path) : entry.name.endsWith('.java') ? [path] : [];
	});
}

// A mob range, health level or food level set from a number belongs to the danger sense. A controller may keep its own
// name for one only as an alias read from there. Danger levels are found by name. In the body's code (controllers and
// reflexes) a range, closeness, hit count, chaser, contact, crowd, melee, recovery or survival margin counts too, every
// number constant in SurvivalPerception, which still sets its own health levels and threat range, counts as one, and so
// does each level in COUNTED_LEVELS.
//
// The constant reader blanks out comments and strings, then takes a `static final` field of a number type, with its
// modifiers in any order and annotations between them, whose value is made of decimal or hex numbers alone (casts and
// arithmetic allowed). Known limits: binary numbers (0b110), hex floats (0x1.8p2), bit shifts (1 << 4), a constant
// given its value in a static initializer, interface fields (static and final without saying so), and numbers written
// inline in code rather than as a constant, which are not read at all. On 21 Dec 2026 the
// tree had no danger level written any of these ways; its one number interface field is GoalPredicate's item id limit.
const LEVEL_NAME = /HOSTILE|THREAT|DANGER|HEALTH|FOOD|HUNGER|CREEPER|MOB|BLAZE|WITHER|ENDERMAN|HURT|NEAR/;
const BODY_LEVEL_NAME = /RANGE|CLOSE|HIT|CHASER|CONTACT|CROWD|OUTNUMBER|MELEE|RECOVER|SURVIVE/;
const BODY = 'server/runtime/';
const ALL_LEVELS = new Set(['server/perception/SurvivalPerception.java']);
// Danger levels whose names say so in none of those words, found by reading where the code uses them (21 Dec 2026).
const COUNTED_LEVELS = new Set([
	'server/runtime/controller/CombatBailout.java#SEPARATION',
	'server/runtime/controller/CorneredStand.java#MELEE',
	'server/runtime/controller/CorneredStand.java#OUTNUMBERED',
	'server/runtime/controller/LedgeFetch.java#CROWD_RADIUS',
	'server/runtime/controller/LedgeFetch.java#TURN_BACK_LOSS',
	'server/runtime/controller/ServerFightUntilController.java#RECOVER_DONE',
	'server/runtime/controller/ServerFightUntilController.java#RECOVER_MARGIN',
	'server/runtime/controller/SpawnerHold.java#TURTLE_DONE',
	'server/runtime/controller/ThrowPreview.java#LANDING_COMPANY_RADIUS',
	'server/runtime/controller/TravelStops.java#MINOR_TOTAL',
	'server/runtime/reflex/ReflexActions.java#CROWD',
	'server/runtime/reflex/ReflexActions.java#SHIELD_SHOOTERS',
	'server/runtime/reflex/ReflexActions.java#SURVIVE_MARGIN',
	'server/runtime/reflex/ReflexSensors.java#DRAGON_PASS_BLOCKS',
]);

/** True when a number constant of this name in this file is a danger level, unless NOT_LEVELS says otherwise. */
function namesLevel(path, name) {
	return LEVEL_NAME.test(name) || ALL_LEVELS.has(path) || COUNTED_LEVELS.has(`${path}#${name}`)
		|| path.startsWith(BODY) && BODY_LEVEL_NAME.test(name);
}
const TYPE = '(?:double|float|int|long|short|byte)';
const FIELD = new RegExp(`((?:(?:\\b(?:public|protected|private|static|final|transient|volatile)\\b|@[\\w.]+(?:\\s*\\([^)]*\\))?)\\s+)+)${TYPE}\\s+([^;{}]+);`, 'g');
const NUMBER = /0[xX][0-9a-fA-F_]+[lL]?|(?:\d[\d_]*(?:\.[\d_]*)?|\.\d[\d_]*)(?:[eE][+-]?\d+)?[dDfFlL]?/g;
const CAST = new RegExp(`\\(\\s*${TYPE}\\s*\\)`, 'g');
const DANGER_SENSE = 'server/perception/ThreatPerception.java';

/** The index just past `close`, searched from `from`, or the end of the text when it never closes. */
function after(text, close, from) {
	const at = text.indexOf(close, from);
	return at === -1 ? text.length : at + close.length;
}

/** Java source with every comment and the inside of every string and character replaced by spaces (line breaks kept). */
function codeOnly(text) {
	let out = '';
	for (let i = 0; i < text.length;) {
		let stop;
		if (text.startsWith('//', i) || text.startsWith('/*', i)) {
			const lineEnd = text.indexOf('\n', i);
			stop = text[i + 1] === '*' ? after(text, '*/', i + 2) : lineEnd === -1 ? text.length : lineEnd;
			out += text.slice(i, stop).replace(/[^\n]/g, ' ');
			i = stop;
			continue;
		}
		if (text.startsWith('"""', i)) stop = after(text, '"""', i + 3);
		else if (text[i] === '"' || text[i] === "'") {
			stop = i + 1;
			while (stop < text.length && text[stop] !== text[i] && text[stop] !== '\n') stop += text[stop] === '\\' ? 2 : 1;
			stop = Math.min(stop + 1, text.length);
		} else {
			out += text[i++];
			continue;
		}
		out += text[i] + text.slice(i + 1, stop).replace(/[^\n]/g, ' ');
		i = stop;
	}
	return out;
}

/** Each `NAME = value` of a constant declaration whose value is made of numbers alone. */
function numberConstants(text) {
	const found = [];
	for (const [, modifiers, declarators] of codeOnly(text).matchAll(FIELD)) {
		const words = modifiers.replace(/@[\w.]+(?:\s*\([^)]*\))?/g, ' ').split(/\s+/);
		if (!words.includes('static') || !words.includes('final')) continue;
		for (const declarator of declarators.split(',')) {
			const [, name, value] = declarator.match(/^\s*([A-Za-z_$][\w$]*)\s*=\s*([\s\S]+)$/) ?? [];
			if (name === undefined) continue;
			const rest = value.replace(CAST, ' ').replace(NUMBER, ' ');
			if (/\d|\./.test(value) && /^[\s+\-*/%()]*$/.test(rest)) found.push(name);
		}
	}
	return found;
}

// Names that match but are not a mob range, health level or food level, each with what it is.
const NOT_LEVELS = new Map([
	['client/navigation/LocalPathfinder.java#DROP_HURT_COST', 'a path cost for each point of the game\'s fall damage'],
	['pov/PovVitals.java#MAX_FOOD', 'the game\'s food maximum, for the spectator view'],
	['server/perception/DeathSiteSight.java#NEAR', 'how close the body must be for the death spot to be drawn'],
	['server/perception/DropAhead.java#HURTFUL_DROP', 'the game\'s fall damage height'],
	['server/perception/RiskModel.java#ARMOR_HEALTH_DIVISOR', 'risk score scaling'],
	['server/perception/RiskModel.java#HEALTH_WEIGHT', 'risk score scaling'],
	['server/perception/RiskModel.java#MOB_REFERENCE_SPEED', 'risk score scaling'],
	['server/perception/RiskModel.java#REFERENCE_HEALTH', 'risk score scaling'],
	['server/perception/ServerObservationCollector.java#MAX_NEARBY_TRANSACTION_TARGETS', 'a list length'],
	['server/perception/SurvivalPerception.java#COOLDOWN_TICKS', 'a wait between signals'],
	['server/perception/SurvivalPerception.java#HOLD_TICKS', 'how long a signal must hold'],
	['server/perception/SurvivalPerception.java#MAX_FOOD_LEVEL', 'the game\'s food maximum'],
	['server/perception/ThreatDamage.java#CREEPER_RADIUS', 'the game\'s creeper blast radius'],
	['server/perception/ThreatDamage.java#MOB_SHOT_SPEED', 'the game\'s arrow speed for a mob shot'],
	['server/runtime/FallReport.java#HURTFUL_DROP', 'the game\'s fall damage height'],
	['server/runtime/ServerBarterController.java#DROP_RANGE', 'how far barter drops are picked up'],
	['server/runtime/ServerBarterController.java#PIGLIN_RANGE', 'how far piglins and their drops are looked for'],
	['server/runtime/ServerBarterController.java#SEEK_RANGE', 'how far the body walks to a calm piglin'],
	['server/runtime/ServerBarterController.java#THROW_RANGE', 'how near a piglin must be to throw gold to it'],
	['server/runtime/controller/CombatPlanning.java#DEFAULT_FIGHT_RANGE', 'the swing reach in a fight'],
	['server/runtime/controller/CombatPlanning.java#HIT_ANSWER_TICKS', 'how recent a hit is answered at once'],
	['server/runtime/controller/CombatPlanning.java#NEAREST_SWITCH_MARGIN', 'how much nearer a new target must be to switch'],
	['server/runtime/controller/CombatPlanning.java#TARGET_HITTING_TICKS', 'how recent a hit counts as fighting back'],
	['server/runtime/controller/CorneredStand.java#RANGED_WINDOW_MS', 'a time window'],
	['server/runtime/controller/EndermanGaze.java#NEAR_LIMIT', 'a look angle'],
	['server/runtime/controller/EndermanGaze.java#RANGE', 'the game\'s 64-block enderman stare distance'],
	['server/runtime/controller/ForestRoof.java#CONTACT_MS', 'how long a mob must stay in view'],
	['server/runtime/controller/ForestRoof.java#REUSE_RANGE', 'how near a built shelter is reused'],
	['server/runtime/controller/HuntHop.java#CLOSER_BY', 'how much nearer a search step must be'],
	['server/runtime/controller/RangedShotCheck.java#HIT_MARGIN', 'the game\'s arrow hit margin'],
	['server/runtime/controller/ServerBuildController.java#CAST_FETCH_RANGE', 'how far lava is looked for'],
	['server/runtime/controller/ServerBuildController.java#CAST_LAVA_RANGE', 'how far lava is looked for'],
	['server/runtime/controller/ServerDigController.java#LAVA_NEAR', 'how near seen lava is, a physical fact the body owns'],
	['server/runtime/controller/ServerFightController.java#FOOTWORK_RANGE', 'fight footwork distance'],
	['server/runtime/controller/ServerFightUntilController.java#HEARD_NEAR', 'how near a sound is the fight\'s own'],
	['server/runtime/controller/ServerFightUntilController.java#HURT_TURN_TICKS', 'how long a hit is remembered for turning'],
	['server/runtime/controller/ServerFightUntilController.java#MELEE_SEGMENT_MS', 'how long one engagement runs before it is chosen again'],
	['server/runtime/controller/ServerFightUntilController.java#RECOVER_GAP_MS', 'a wait between recoveries'],
	['server/runtime/controller/ServerFightUntilController.java#RECOVER_MS', 'how long a recovery may last'],
	['server/runtime/controller/ServerFightUntilController.java#RECOVER_RADIUS', 'how far a recovery looks for a better cell'],
	['server/runtime/controller/ServerFightUntilController.java#SIGHT_RANGE', 'how far seen endermen are remembered'],
	['server/runtime/controller/ServerFightUntilController.java#TELEPORT_RANGE', 'the game\'s enderman teleport distance'],
	['server/runtime/controller/ServerRestController.java#MONSTER_REST_RANGE', 'the game\'s monsters-nearby distance for sleep'],
	['server/runtime/controller/ServerTravelController.java#SIGHT_RANGE', 'how far a look ray reaches'],
	['server/runtime/controller/ServerVeinController.java#PIGLIN_GUARD_RANGE', 'the game\'s piglin gold-guard distance'],
	['server/runtime/controller/SpawnerHold.java#BOLD_RANGE', 'how far a rod may lie from the cell'],
	['server/runtime/controller/SpawnerHold.java#COLLECT_RANGE', 'how far rods are walked to'],
	['server/runtime/controller/SpawnerHold.java#HIT_RATE_TICKS', 'a time window'],
	['server/runtime/controller/SpawnerKillBox.java#CLOSE_ENOUGH', 'how near a walk point counts as reached'],
	['server/runtime/controller/SpawnerKillBox.java#SHIELDED_PICKUP_RANGE', 'how far a pickup walks out with a shield'],
	['server/runtime/controller/SwimPlanning.java#AQUATIC_THREAT_WATER_PENALTY_DEGREES', 'a steering angle'],
	['server/runtime/controller/TravelStops.java#PASS_HIT_TICKS', 'how long a hit is remembered before a mob is passed'],
	['server/runtime/controller/WarpedForestHunt.java#FOREST_RANGE', 'how far a search may lead'],
	['server/runtime/controller/WarpedForestHunt.java#LAVA_NEAR', 'how near seen lava is, a physical fact the body owns'],
	['server/runtime/reflex/ReflexActions.java#MELEE_INLAND_TICKS', 'how long a step in off an edge may take'],
	['server/runtime/reflex/ReflexActions.java#MELEE_SHOVE', 'how far a melee hit shoves the body'],
	['server/runtime/reflex/ReflexActions.java#RECOVERY_TICKS', 'the game\'s attack cooldown'],
	['server/watch/EpisodeTracker.java#CLOSE_CALL_HEALTH', 'a danger log metric for people reviewing runs, not play'],
	['server/watch/ProgressWatch.java#NEAR_CANDIDATES', 'a list length'],
]);

// Danger levels set from numbers outside the danger sense on 21 Dec 2026, as file#NAME. Delete each line as it moves.
const DANGER_LEVELS_OUTSIDE = new Set([
	'server/perception/AttentionSignalPolicy.java#CRITICAL_FOOD',
	'server/perception/SurvivalPerception.java#HURT_FRACTION',
	'server/perception/SurvivalPerception.java#HURT_MISSING',
	'server/perception/SurvivalPerception.java#LOW_FRACTION',
	'server/perception/SurvivalPerception.java#SAFE_RANGE',
	'server/runtime/controller/CombatBailout.java#SEPARATION',
	'server/runtime/controller/CombatPlanning.java#CREEPER_SAFE_DISTANCE',
	'server/runtime/controller/CombatPlanning.java#KNOCKBACK_RANGE',
	'server/runtime/controller/CombatPlanning.java#THREAT_RANGE',
	'server/runtime/controller/CorneredStand.java#CLOSE_STEP',
	'server/runtime/controller/CorneredStand.java#CONTACT',
	'server/runtime/controller/CorneredStand.java#MELEE',
	'server/runtime/controller/CorneredStand.java#NEAR',
	'server/runtime/controller/CorneredStand.java#OUTNUMBERED',
	'server/runtime/controller/ForestRoof.java#CONTACT_RANGE',
	'server/runtime/controller/KillDropCollector.java#CLEAR_RANGE',
	'server/runtime/controller/LedgeFetch.java#CROWD_RADIUS',
	'server/runtime/controller/LedgeFetch.java#TURN_BACK_LOSS',
	'server/runtime/controller/ServerDigController.java#CLOSED_TOTAL',
	'server/runtime/controller/ServerDigController.java#DROP_HEALTH_LEFT',
	'server/runtime/controller/ServerEscapeController.java#SHOOTER_RANGE',
	'server/runtime/controller/ServerEscapeController.java#STAND_RANGE',
	'server/runtime/controller/ServerFightController.java#ROD_FLEE_HEALTH',
	'server/runtime/controller/ServerFightUntilController.java#BLAZE_SHOT_RANGE',
	'server/runtime/controller/ServerFightUntilController.java#CHARGE_RANGE',
	'server/runtime/controller/ServerFightUntilController.java#DEFAULT_FLEE_AT_HEALTH',
	'server/runtime/controller/ServerFightUntilController.java#ENDER_HOLD_RANGE',
	'server/runtime/controller/ServerFightUntilController.java#RECOVER_DONE',
	'server/runtime/controller/ServerFightUntilController.java#RECOVER_MARGIN',
	'server/runtime/controller/ServerFightUntilController.java#SPAWNER_RANGE',
	'server/runtime/controller/ServerFightUntilController.java#STARE_MIN_HEALTH',
	'server/runtime/controller/ServerFightUntilController.java#STARE_RANGE',
	'server/runtime/controller/ServerFleeController.java#CONTACT',
	'server/runtime/controller/ServerFleeController.java#DEAD_END_CHASER',
	'server/runtime/controller/ServerFleeController.java#OUTRUN_HURT',
	'server/runtime/controller/ServerFleeController.java#PINNED_HEALTH',
	'server/runtime/controller/ServerFleeController.java#STUCK_HEALTH',
	'server/runtime/controller/ServerSpawnerHoldController.java#BOX_EXIT_HEALTH',
	'server/runtime/controller/ServerSpawnerHoldController.java#LULL_MISSING_HEALTH',
	'server/runtime/controller/ServerTravelController.java#TARGETING_RANGE',
	'server/runtime/controller/SpawnerHold.java#BLAZE_CLEAR',
	'server/runtime/controller/SpawnerHold.java#BOLD_BLAZE_CLEAR',
	'server/runtime/controller/SpawnerHold.java#BOLD_HEALTH',
	'server/runtime/controller/SpawnerHold.java#BOX_BURN_RETREAT_HEALTH',
	'server/runtime/controller/SpawnerHold.java#BOX_RETREAT_HEALTH',
	'server/runtime/controller/SpawnerHold.java#BREACH_HITS',
	'server/runtime/controller/SpawnerHold.java#COLLECT_HEALTH',
	'server/runtime/controller/SpawnerHold.java#DEFEND_RANGE',
	'server/runtime/controller/SpawnerHold.java#EAT_BLAZE_CLEAR',
	'server/runtime/controller/SpawnerHold.java#EAT_HEALTH',
	'server/runtime/controller/SpawnerHold.java#EAT_HUNGER',
	'server/runtime/controller/SpawnerHold.java#LATE_ROD_HEALTH',
	'server/runtime/controller/SpawnerHold.java#LEDGE_BLAZES',
	'server/runtime/controller/SpawnerHold.java#LEDGE_BLAZE_RANGE',
	'server/runtime/controller/SpawnerHold.java#LEDGE_HEALTH',
	'server/runtime/controller/SpawnerHold.java#MELEE_BLAZE',
	'server/runtime/controller/SpawnerHold.java#TURTLE_DONE',
	'server/runtime/controller/SpawnerHold.java#TURTLE_HEALTH',
	'server/runtime/controller/SpawnerHold.java#WITHER_CLEAR',
	'server/runtime/controller/ThrowPreview.java#LANDING_COMPANY_RADIUS',
	'server/runtime/controller/TravelStops.java#ENDERMAN_SAFE_HITS',
	'server/runtime/controller/TravelStops.java#LONE_RANGE',
	'server/runtime/controller/TravelStops.java#MINOR_HIT',
	'server/runtime/controller/TravelStops.java#MINOR_TOTAL',
	'server/runtime/controller/TravelStops.java#SAFE_HITS',
	'server/runtime/reflex/ReflexActions.java#CHASE_RANGE',
	'server/runtime/reflex/ReflexActions.java#CLOSING_RANGE',
	'server/runtime/reflex/ReflexActions.java#CREEPER_CLEAR',
	'server/runtime/reflex/ReflexActions.java#CREEPER_HANDOVER',
	'server/runtime/reflex/ReflexActions.java#CREEPER_RANGE',
	'server/runtime/reflex/ReflexActions.java#CROWD',
	'server/runtime/reflex/ReflexActions.java#CROWD_RANGE',
	'server/runtime/reflex/ReflexActions.java#GUARD_RANGE',
	'server/runtime/reflex/ReflexActions.java#HEALING_FOOD_HEALTH',
	'server/runtime/reflex/ReflexActions.java#HOLD_DRAGON_RANGE',
	'server/runtime/reflex/ReflexActions.java#HOLD_ENDERMAN_RANGE',
	'server/runtime/reflex/ReflexActions.java#PACK_HIT',
	'server/runtime/reflex/ReflexActions.java#PACK_RANGE',
	'server/runtime/reflex/ReflexActions.java#ROOFLESS_SHOOTER_RANGE',
	'server/runtime/reflex/ReflexActions.java#SHIELD_SHOOTERS',
	'server/runtime/reflex/ReflexActions.java#SPAWNER_ACTIVATION_RANGE',
	'server/runtime/reflex/ReflexActions.java#SPAWNER_RANGE',
	'server/runtime/reflex/ReflexActions.java#STRIKE_RANGE',
	'server/runtime/reflex/ReflexActions.java#SURVIVE_MARGIN',
	'server/runtime/reflex/ReflexActions.java#TOP_UP_HUNGER',
	'server/runtime/reflex/ReflexActions.java#WATCHER_RANGE',
	'server/runtime/reflex/ReflexActions.java#WEAK_HITS',
	'server/runtime/reflex/ReflexEngine.java#HARM_HEALTH',
	'server/runtime/reflex/ReflexEngine.java#PACE_RANGE',
	'server/runtime/reflex/ReflexSensors.java#CROSSBOW_RANGE',
	'server/runtime/reflex/ReflexSensors.java#DRAGON_CHARGE_RANGE',
	'server/runtime/reflex/ReflexSensors.java#DRAGON_PASS_BLOCKS',
	'server/runtime/reflex/ReflexSensors.java#DRAGON_PERCH_RANGE',
	'server/runtime/reflex/ReflexSensors.java#DRAW_RANGE',
	'server/runtime/reflex/ShelterHold.java#SHOOTER_RANGE',
]);

test('the constant reader takes the constant forms it claims and skips the rest', () => {
	const text = [
		'private static final double A_RANGE = 12.0D;', 'final static float B = 8.0F, C = 1e2, D = .5f;', 'static final int E = 0x1F;',
		'public static final double F = (double) 12 * 1;', 'static final long G = 1_000L;', 'static private final short H = 3;',
		'@Deprecated static @SuppressWarnings("x") final byte I = (byte) 2;', 'static final int J = 4 /* blocks */;',
		'static final double K = OTHER.RANGE;', 'static final double L = Math.max(1, 2);', 'static final float M = N;',
		'final int O = 5;', '/** static final int P = 6; */', '// static final int Q = 7;', 'String r = "static final int R = 8;";',
		'record S(int a, int b) {', '\tpublic static final int T = 9;',
	].join('\n');
	assert.deepEqual(numberConstants(text), ['A_RANGE', 'B', 'C', 'D', 'E', 'F', 'G', 'H', 'I', 'J', 'T']);
});

test('a new controller or reflex constant named like a known danger level counts as one', () => {
	const names = ['DIG_CLOSE', 'CLOSE', 'LONE_RANGE', 'SAFE_HITS', 'MINOR_HIT', 'SHOOTER_RANGE', 'STAND_RANGE', 'CLEAR_RANGE',
		'DEAD_END_CHASER', 'ENDER_HOLD_RANGE', 'DEFEND_RANGE', 'CONTACT_RANGE', 'LOW_HEALTH', 'HOSTILE_RANGE'];
	for (const dir of ['server/runtime/controller/', 'server/runtime/reflex/']) {
		assert.deepEqual(names.filter((name) => !namesLevel(`${dir}NewController.java`, name)), [], dir);
	}
});

test('no new mob range, health level or food level is set from a number outside the danger sense', () => {
	const found = new Set();
	for (const file of javaFiles(join(ROOT, JAVA))) {
		const path = relative(ROOT, file).split('\\').join('/').slice(JAVA.length);
		if (path === DANGER_SENSE) continue;
		for (const name of numberConstants(readFileSync(file, 'utf8'))) {
			const key = `${path}#${name}`;
			if (namesLevel(path, name) && !NOT_LEVELS.has(key)) found.add(key);
		}
	}
	const added = [...found].filter((key) => !DANGER_LEVELS_OUTSIDE.has(key)).sort();
	assert.deepEqual(added, [], 'set it in the danger sense (server/perception/ThreatPerception.java) and read it from there');
	const gone = [...DANGER_LEVELS_OUTSIDE].filter((key) => !found.has(key)).sort();
	if (gone.length > 0) console.warn(`No longer set from a number here; delete these lines from DANGER_LEVELS_OUTSIDE:\n  ${gone.join('\n  ')}`);
});

// The two coordinator plumbing files, which keep collecting game decisions. A change that must grow one raises its cap
// here with the reason. A file well under its cap only prints a reminder to lower it: several open changes shrink these
// files at once, and failing on the lower side would turn main red when two of them land together.
const SLACK = 50;
const LINE_CAPS = {
	// 5_298: the step wake routing (until-seen, ore lead, stall) moved out to step-wake-routing.mjs.
	// 4_590: the AI's own programs are gone.
	'coordinator/src/dynamic-main.mjs': 4_590,
	// order ledger hooks (#481): one-line calls for a step's begin, call, end, cancel and dispose.
	// 3_530: the AI's own programs are gone.
	'coordinator/src/native-tool-runtime.mjs': 3_530,
};

test('the coordinator plumbing files do not grow', () => {
	for (const [path, cap] of Object.entries(LINE_CAPS)) {
		const lines = readFileSync(join(ROOT, path), 'utf8').split('\n').length - 1;
		assert.ok(lines <= cap, `${path} has ${lines} lines, over its cap of ${cap}. A change that grows this file moves the new lines into their own module, or raises the cap here in the same change with a one-line reason`);
		if (lines < cap - SLACK) console.warn(`${path} has ${lines} lines, more than ${SLACK} under its cap of ${cap}: lower the cap to ${lines}`);
	}
});
