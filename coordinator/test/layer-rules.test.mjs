import test from 'node:test';
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

// The layer rules in ARCHITECTURE.md ("The five layers"), checked as ratchets: today's exceptions are listed, nothing new
// may join them, and an exception that is gone must leave the list, so each list only shrinks. The line caps fail only
// when a file grows past them.

const ROOT = fileURLToPath(new URL('../../', import.meta.url));
const JAVA = 'src/main/java/dev/agaminggod/mineagen/';

function javaFiles(dir) {
	return readdirSync(dir, { withFileTypes: true }).flatMap((entry) => {
		const path = join(dir, entry.name);
		return entry.isDirectory() ? javaFiles(path) : entry.name.endsWith('.java') ? [path] : [];
	});
}

// A mob range, health level or food level set from a number belongs to the danger sense. A controller may keep its own
// name for one only as an alias read from there. Danger levels are found by name, and every number constant in
// SurvivalPerception, which still sets its own health levels and threat range, counts as one.
//
// The constant reader blanks out comments and strings, then takes a `static final` field of a number type, with its modifiers in any
// order and annotations between them, whose value is made of decimal or hex numbers alone (casts and arithmetic
// allowed). Known limits, with no instance in the tree on 21 Dec 2026: binary numbers (0b110), hex floats (0x1.8p2),
// interface fields (static and final without saying so), and a constant set inside an instance initializer.
const LEVEL_NAME = /HOSTILE|THREAT|DANGER|HEALTH|FOOD|HUNGER|CREEPER|MOB|BLAZE|WITHER|ENDERMAN|HURT|NEAR/;
const ALL_LEVELS = new Set(['server/perception/SurvivalPerception.java']);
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
	['server/perception/ThreatDamage.java#MOB_SHOT_SPEED', 'the game\'s arrow speed for a mob shot'],
	['server/runtime/FallReport.java#HURTFUL_DROP', 'the game\'s fall damage height'],
	['server/runtime/controller/CombatPlanning.java#NEAREST_SWITCH_MARGIN', 'how much nearer a new target must be to switch'],
	['server/runtime/controller/EndermanGaze.java#NEAR_LIMIT', 'a look angle'],
	['server/runtime/controller/ServerFightUntilController.java#HEARD_NEAR', 'how near a sound is the fight\'s own'],
	['server/runtime/controller/ServerFightUntilController.java#HURT_TURN_TICKS', 'how long a hit is remembered for turning'],
	['server/runtime/controller/SwimPlanning.java#AQUATIC_THREAT_WATER_PENALTY_DEGREES', 'a steering angle'],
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
	'server/perception/ThreatDamage.java#CREEPER_RADIUS',
	'server/runtime/ServerBarterController.java#DANGER_NEAR_PIGLIN',
	'server/runtime/ServerBarterController.java#HOSTILE_RANGE',
	'server/runtime/ServerBarterController.java#LOW_HEALTH',
	'server/runtime/ServerCastObsidianController.java#HOSTILE_RANGE',
	'server/runtime/ServerCastObsidianController.java#LOW_HEALTH',
	'server/runtime/controller/CombatPlanning.java#CREEPER_SAFE_DISTANCE',
	'server/runtime/controller/CombatPlanning.java#THREAT_RANGE',
	'server/runtime/controller/CorneredStand.java#HEALTH_PER_THREAT',
	'server/runtime/controller/CorneredStand.java#LOW_HEALTH',
	'server/runtime/controller/CorneredStand.java#NEAR',
	'server/runtime/controller/ServerBuildController.java#HOSTILE_RANGE',
	'server/runtime/controller/ServerDigController.java#DROP_HEALTH_LEFT',
	'server/runtime/controller/ServerDigController.java#HOSTILE_RANGE',
	'server/runtime/controller/ServerDigController.java#LAVA_NEAR',
	'server/runtime/controller/ServerDigController.java#LOW_FOOD',
	'server/runtime/controller/ServerDigController.java#LOW_HEALTH',
	'server/runtime/controller/ServerFightController.java#ROD_FLEE_HEALTH',
	'server/runtime/controller/ServerFightUntilController.java#BLAZE_SHOT_RANGE',
	'server/runtime/controller/ServerFightUntilController.java#DEFAULT_FLEE_AT_HEALTH',
	'server/runtime/controller/ServerFightUntilController.java#STARE_MIN_HEALTH',
	'server/runtime/controller/ServerFleeController.java#OUTRUN_HURT',
	'server/runtime/controller/ServerFleeController.java#PINNED_HEALTH',
	'server/runtime/controller/ServerFleeController.java#STUCK_HEALTH',
	'server/runtime/controller/ServerSpawnerHoldController.java#BOX_EXIT_HEALTH',
	'server/runtime/controller/ServerSpawnerHoldController.java#LULL_MISSING_HEALTH',
	'server/runtime/controller/ServerTravelController.java#DEFAULT_MIN_HEALTH',
	'server/runtime/controller/ServerTravelController.java#HOSTILE_CLOSE',
	'server/runtime/controller/ServerTravelController.java#SPRINT_FOOD',
	'server/runtime/controller/ServerVeinController.java#HOSTILE_RANGE',
	'server/runtime/controller/SpawnerHold.java#BLAZE_CLEAR',
	'server/runtime/controller/SpawnerHold.java#BOLD_BLAZE_CLEAR',
	'server/runtime/controller/SpawnerHold.java#BOLD_HEALTH',
	'server/runtime/controller/SpawnerHold.java#BOX_BURN_RETREAT_HEALTH',
	'server/runtime/controller/SpawnerHold.java#BOX_RETREAT_HEALTH',
	'server/runtime/controller/SpawnerHold.java#COLLECT_HEALTH',
	'server/runtime/controller/SpawnerHold.java#EAT_BLAZE_CLEAR',
	'server/runtime/controller/SpawnerHold.java#EAT_HEALTH',
	'server/runtime/controller/SpawnerHold.java#EAT_HUNGER',
	'server/runtime/controller/SpawnerHold.java#LATE_ROD_HEALTH',
	'server/runtime/controller/SpawnerHold.java#LEDGE_BLAZES',
	'server/runtime/controller/SpawnerHold.java#LEDGE_BLAZE_RANGE',
	'server/runtime/controller/SpawnerHold.java#LEDGE_HEALTH',
	'server/runtime/controller/SpawnerHold.java#MELEE_BLAZE',
	'server/runtime/controller/SpawnerHold.java#TURTLE_HEALTH',
	'server/runtime/controller/SpawnerHold.java#WITHER_CLEAR',
	'server/runtime/controller/TravelStops.java#ENDERMAN_SAFE_HITS',
	'server/runtime/controller/WarpedForestHunt.java#DANGER_KEEP',
	'server/runtime/controller/WarpedForestHunt.java#LAVA_NEAR',
	'server/runtime/reflex/ReflexActions.java#CREEPER_CLEAR',
	'server/runtime/reflex/ReflexActions.java#CREEPER_HANDOVER',
	'server/runtime/reflex/ReflexActions.java#CREEPER_RANGE',
	'server/runtime/reflex/ReflexActions.java#HEALING_FOOD_HEALTH',
	'server/runtime/reflex/ReflexActions.java#HOLD_ENDERMAN_RANGE',
	'server/runtime/reflex/ReflexActions.java#TOP_UP_HUNGER',
	'server/runtime/reflex/ReflexEngine.java#HARM_HEALTH',
	'server/runtime/reflex/ReflexSensors.java#OWED_MIN_HEALTH',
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

test('no new mob range, health level or food level is set from a number outside the danger sense', () => {
	const found = new Set();
	for (const file of javaFiles(join(ROOT, JAVA))) {
		const path = relative(ROOT, file).split('\\').join('/').slice(JAVA.length);
		if (path === DANGER_SENSE) continue;
		for (const name of numberConstants(readFileSync(file, 'utf8'))) {
			const key = `${path}#${name}`;
			if ((LEVEL_NAME.test(name) || ALL_LEVELS.has(path)) && !NOT_LEVELS.has(key)) found.add(key);
		}
	}
	const added = [...found].filter((key) => !DANGER_LEVELS_OUTSIDE.has(key)).sort();
	assert.deepEqual(added, [], 'set it in the danger sense (server/perception/ThreatPerception.java) and read it from there');
	const gone = [...DANGER_LEVELS_OUTSIDE].filter((key) => !found.has(key)).sort();
	assert.deepEqual(gone, [], 'no longer set from a number here: delete these lines from DANGER_LEVELS_OUTSIDE');
});

// The two coordinator plumbing files, which keep collecting game decisions. A change that must grow one raises its cap
// here with the reason. A file well under its cap only prints a reminder to lower it: several open changes shrink these
// files at once, and failing on the lower side would turn main red when two of them land together.
const SLACK = 50;
const LINE_CAPS = {
	'coordinator/src/dynamic-main.mjs': 5_345,
	'coordinator/src/native-tool-runtime.mjs': 4_510,
};

test('the coordinator plumbing files do not grow', () => {
	for (const [path, cap] of Object.entries(LINE_CAPS)) {
		const lines = readFileSync(join(ROOT, path), 'utf8').split('\n').length - 1;
		assert.ok(lines <= cap, `${path} has ${lines} lines, over its cap of ${cap}: move the new behaviour into its own module, or raise the cap here with the reason`);
		if (lines < cap - SLACK) console.warn(`${path} has ${lines} lines, more than ${SLACK} under its cap of ${cap}: lower the cap to ${lines}`);
	}
});
