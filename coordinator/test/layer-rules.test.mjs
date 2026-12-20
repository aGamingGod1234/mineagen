import test from 'node:test';
import assert from 'node:assert/strict';
import { readdirSync, readFileSync } from 'node:fs';
import { join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

// The layer rules in ARCHITECTURE.md ("The five layers"), checked as ratchets: today's exceptions are listed, nothing new
// may join them, and an exception that is gone must leave the list, so each list only shrinks.

const ROOT = fileURLToPath(new URL('../../', import.meta.url));
const JAVA = 'src/main/java/dev/agaminggod/mineagen/';

function javaFiles(dir) {
	return readdirSync(dir, { withFileTypes: true }).flatMap((entry) => {
		const path = join(dir, entry.name);
		return entry.isDirectory() ? javaFiles(path) : entry.name.endsWith('.java') ? [path] : [];
	});
}

// A mob range, health level or food level set from a number belongs to the danger sense. A controller may keep its own
// name for one only as an alias read from there. Danger levels are found by name.
const LEVEL_NAME = /HOSTILE|THREAT|DANGER|HEALTH|FOOD|HUNGER|CREEPER/;
const CONSTANT = /\b(?:static\s+final|final\s+static)\s+(?:double|float|int|long)\s+([^;]+);/g;
const NUMBER = /0[xX][0-9a-fA-F_]+[lL]?|(?:\d[\d_]*(?:\.[\d_]*)?|\.\d[\d_]*)(?:[eE][+-]?\d+)?[dDfFlL]?/g;
const CAST = /\(\s*(?:double|float|int|long)\s*\)/g;
const DANGER_SENSE = 'server/perception/ThreatPerception.java';

/** Each `NAME = value` of a constant declaration whose value is made of numbers alone (casts and arithmetic allowed). */
function numberConstants(text) {
	const found = [];
	for (const [, declarators] of text.matchAll(CONSTANT)) {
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
	['server/runtime/controller/SwimPlanning.java#AQUATIC_THREAT_WATER_PENALTY_DEGREES', 'a steering angle'],
	['server/runtime/controller/CorneredStand.java#HEALTH_PER_THREAT', 'a ratio of health to attackers'],
	['server/perception/RiskModel.java#REFERENCE_HEALTH', 'risk score scaling'],
	['server/perception/RiskModel.java#ARMOR_HEALTH_DIVISOR', 'risk score scaling'],
	['server/perception/RiskModel.java#HEALTH_WEIGHT', 'risk score scaling'],
	['server/perception/SurvivalPerception.java#MAX_FOOD_LEVEL', 'the game\'s food maximum'],
	['pov/PovVitals.java#MAX_FOOD', 'the game\'s food maximum, for the spectator view'],
	['server/watch/EpisodeTracker.java#CLOSE_CALL_HEALTH', 'a danger log metric for people reviewing runs, not play'],
]);

// Danger levels set from numbers outside the danger sense on 21 Dec 2026, as file#NAME. Delete each line as it moves.
const DANGER_LEVELS_OUTSIDE = new Set([
	'server/perception/AttentionSignalPolicy.java#CRITICAL_FOOD',
	'server/perception/ThreatDamage.java#CREEPER_RADIUS',
	'server/runtime/ServerBarterController.java#DANGER_NEAR_PIGLIN',
	'server/runtime/ServerBarterController.java#HOSTILE_RANGE',
	'server/runtime/ServerBarterController.java#LOW_HEALTH',
	'server/runtime/ServerCastObsidianController.java#HOSTILE_RANGE',
	'server/runtime/ServerCastObsidianController.java#LOW_HEALTH',
	'server/runtime/controller/CombatPlanning.java#CREEPER_SAFE_DISTANCE',
	'server/runtime/controller/CombatPlanning.java#THREAT_RANGE',
	'server/runtime/controller/CorneredStand.java#LOW_HEALTH',
	'server/runtime/controller/ServerBuildController.java#HOSTILE_RANGE',
	'server/runtime/controller/ServerDigController.java#DROP_HEALTH_LEFT',
	'server/runtime/controller/ServerDigController.java#HOSTILE_RANGE',
	'server/runtime/controller/ServerDigController.java#LOW_FOOD',
	'server/runtime/controller/ServerDigController.java#LOW_HEALTH',
	'server/runtime/controller/ServerFightController.java#ROD_FLEE_HEALTH',
	'server/runtime/controller/ServerFightUntilController.java#DEFAULT_FLEE_AT_HEALTH',
	'server/runtime/controller/ServerFightUntilController.java#STARE_MIN_HEALTH',
	'server/runtime/controller/ServerFleeController.java#PINNED_HEALTH',
	'server/runtime/controller/ServerFleeController.java#STUCK_HEALTH',
	'server/runtime/controller/ServerSpawnerHoldController.java#BOX_EXIT_HEALTH',
	'server/runtime/controller/ServerSpawnerHoldController.java#LULL_MISSING_HEALTH',
	'server/runtime/controller/ServerTravelController.java#DEFAULT_MIN_HEALTH',
	'server/runtime/controller/ServerTravelController.java#HOSTILE_CLOSE',
	'server/runtime/controller/ServerTravelController.java#SPRINT_FOOD',
	'server/runtime/controller/ServerVeinController.java#HOSTILE_RANGE',
	'server/runtime/controller/SpawnerHold.java#BOLD_HEALTH',
	'server/runtime/controller/SpawnerHold.java#BOX_BURN_RETREAT_HEALTH',
	'server/runtime/controller/SpawnerHold.java#BOX_RETREAT_HEALTH',
	'server/runtime/controller/SpawnerHold.java#COLLECT_HEALTH',
	'server/runtime/controller/SpawnerHold.java#EAT_HEALTH',
	'server/runtime/controller/SpawnerHold.java#EAT_HUNGER',
	'server/runtime/controller/SpawnerHold.java#LATE_ROD_HEALTH',
	'server/runtime/controller/SpawnerHold.java#LEDGE_HEALTH',
	'server/runtime/controller/SpawnerHold.java#TURTLE_HEALTH',
	'server/runtime/controller/WarpedForestHunt.java#DANGER_KEEP',
	'server/runtime/reflex/ReflexActions.java#CREEPER_CLEAR',
	'server/runtime/reflex/ReflexActions.java#CREEPER_HANDOVER',
	'server/runtime/reflex/ReflexActions.java#CREEPER_RANGE',
	'server/runtime/reflex/ReflexActions.java#HEALING_FOOD_HEALTH',
	'server/runtime/reflex/ReflexActions.java#TOP_UP_HUNGER',
	'server/runtime/reflex/ReflexEngine.java#HARM_HEALTH',
	'server/runtime/reflex/ReflexSensors.java#OWED_MIN_HEALTH',
]);

test('the constant reader sees every way a number constant is written', () => {
	const text = [
		'private static final double A_RANGE = 12.0D;', 'final static float B = 8.0F, C = 1e2, D = .5f;', 'static final int E = 0x1F;',
		'public static final double F = (double) 12 * 1;', 'static final long G = 1_000L;',
		'static final double H = OTHER.RANGE;', 'static final double I = Math.max(1, 2);', 'static final float J = K;',
	].join('\n');
	assert.deepEqual(numberConstants(text), ['A_RANGE', 'B', 'C', 'D', 'E', 'F', 'G']);
});

test('no new mob range, health level or food level is set from a number outside the danger sense', () => {
	const found = new Set();
	for (const file of javaFiles(join(ROOT, JAVA))) {
		const path = relative(ROOT, file).split('\\').join('/').slice(JAVA.length);
		if (path === DANGER_SENSE) continue;
		for (const name of numberConstants(readFileSync(file, 'utf8'))) {
			const key = `${path}#${name}`;
			if (LEVEL_NAME.test(name) && !NOT_LEVELS.has(key)) found.add(key);
		}
	}
	const added = [...found].filter((key) => !DANGER_LEVELS_OUTSIDE.has(key)).sort();
	assert.deepEqual(added, [], 'set it in the danger sense (server/perception/ThreatPerception.java) and read it from there');
	const gone = [...DANGER_LEVELS_OUTSIDE].filter((key) => !found.has(key)).sort();
	assert.deepEqual(gone, [], 'no longer set from a number here: delete these lines from DANGER_LEVELS_OUTSIDE');
});

// The two coordinator plumbing files, which keep collecting game decisions. Each cap sits within SLACK lines above the
// file: a change that shrinks a file lowers its cap, and a change that must grow one raises it here with its reason.
const SLACK = 50;
const LINE_CAPS = {
	'coordinator/src/dynamic-main.mjs': 5_345,
	'coordinator/src/native-tool-runtime.mjs': 4_510,
};

test('the coordinator plumbing files only shrink', () => {
	for (const [path, cap] of Object.entries(LINE_CAPS)) {
		const lines = readFileSync(join(ROOT, path), 'utf8').split('\n').length - 1;
		assert.ok(lines <= cap, `${path} has ${lines} lines, over its cap of ${cap}: move the new behaviour into its own module, or raise the cap here with the reason`);
		assert.ok(lines >= cap - SLACK, `${path} has ${lines} lines, more than ${SLACK} under its cap of ${cap}: lower the cap to ${lines}`);
	}
});
