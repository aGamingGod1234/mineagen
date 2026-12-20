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
// name for one only as an alias read from there.
const DANGER_LEVEL = /static\s+final\s+(?:double|float|int|long)\s+([A-Z0-9_]*(?:HOSTILE|THREAT|DANGER|LOW_HEALTH|LOW_FOOD)[A-Z0-9_]*)\s*=\s*-?[0-9][0-9_.]*[dDfFlL]?\s*;/g;
const DANGER_SENSE = `${JAVA}server/perception/ThreatPerception.java`;

// Danger levels set from numbers outside the danger sense on 21 Dec 2026, as file#NAME. Remove each one as it moves.
const DANGER_LEVELS_OUTSIDE = new Set([
	'server/runtime/ServerBarterController.java#DANGER_NEAR_PIGLIN',
	'server/runtime/ServerBarterController.java#HOSTILE_RANGE',
	'server/runtime/ServerBarterController.java#LOW_HEALTH',
	'server/runtime/ServerCastObsidianController.java#HOSTILE_RANGE',
	'server/runtime/ServerCastObsidianController.java#LOW_HEALTH',
	'server/runtime/controller/CombatPlanning.java#THREAT_RANGE',
	'server/runtime/controller/CorneredStand.java#HEALTH_PER_THREAT',
	'server/runtime/controller/CorneredStand.java#LOW_HEALTH',
	'server/runtime/controller/ServerBuildController.java#HOSTILE_RANGE',
	'server/runtime/controller/ServerDigController.java#HOSTILE_RANGE',
	'server/runtime/controller/ServerDigController.java#LOW_FOOD',
	'server/runtime/controller/ServerDigController.java#LOW_HEALTH',
	'server/runtime/controller/ServerTravelController.java#HOSTILE_CLOSE',
	'server/runtime/controller/ServerVeinController.java#HOSTILE_RANGE',
	'server/runtime/controller/SwimPlanning.java#AQUATIC_THREAT_WATER_PENALTY_DEGREES',
	'server/runtime/controller/WarpedForestHunt.java#DANGER_KEEP',
]);

test('no new mob range, health level or food level is set from a number outside the danger sense', () => {
	const found = new Set();
	for (const file of javaFiles(join(ROOT, JAVA))) {
		const path = relative(ROOT, file).split('\\').join('/');
		if (path === DANGER_SENSE) continue;
		for (const match of readFileSync(file, 'utf8').matchAll(DANGER_LEVEL)) found.add(`${path.slice(JAVA.length)}#${match[1]}`);
	}
	const added = [...found].filter((key) => !DANGER_LEVELS_OUTSIDE.has(key)).sort();
	assert.deepEqual(added, [], 'set it in the danger sense (server/perception/ThreatPerception.java) and read it from there');
	const gone = [...DANGER_LEVELS_OUTSIDE].filter((key) => !found.has(key)).sort();
	assert.deepEqual(gone, [], 'these now read from the danger sense: remove them from DANGER_LEVELS_OUTSIDE');
});

// The two coordinator files that grew past what one reader can hold. New behaviour goes in its own module; a change that
// shrinks one lowers its cap here.
const LINE_CAPS = {
	'coordinator/src/dynamic-main.mjs': 5_345,
	'coordinator/src/native-tool-runtime.mjs': 4_860,
};

test('the coordinator plumbing files do not grow', () => {
	for (const [path, cap] of Object.entries(LINE_CAPS)) {
		const lines = readFileSync(join(ROOT, path), 'utf8').split('\n').length - 1;
		assert.ok(lines <= cap, `${path} has ${lines} lines, over its cap of ${cap}: put the new behaviour in its own module`);
	}
});
