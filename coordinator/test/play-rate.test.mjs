import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { applyPlayRate, BUILD_AT_20, SAME_GAME_AT_60 } from '../../scripts/quality/lib/play-rate.mjs';
import { parseCommands } from '../../scripts/quality/lib/room-batch-core.mjs';

const quality = new URL('../../scripts/quality/', import.meta.url);
const FIND = 'FIND_ONLY=a node scripts/quality/test-find-live.mjs scripts/quality/spots.json $OUT $JAR';
const BUILD = 'node scripts/quality/test-build-live.mjs scripts/quality/build-spots.json $OUT $JAR';
const rates = (text, arms = ['new', 'old']) => {
	const rooms = parseCommands(text, arms), sped = applyPlayRate(rooms);
	return { sped, rates: rooms.map(room => room.lines.map(line => line.env.FIXTURE_TICK_RATE)) };
};

test('a room that names no speed plays at 60 on both arms where its fixture plays the same game', () => {
	assert.deepEqual(rates(`@a ${FIND}\n@b ${BUILD.replace('node', 'BUILD_ONLY=portal-1001 node')}`), { sped: ['a', 'b'], rates: [['60', '60'], ['60', '60']] });
	assert.deepEqual(rates('@jar node scripts/quality/lib/with-jar.mjs $JAR scripts/quality/test-bed-live.mjs $OUT').rates, [['60', '60']]);
});

test('a rate in a line wins, also when only one arm names it', () => {
	assert.deepEqual(rates(`@a FIXTURE_TICK_RATE=20 ${FIND}\n@b FIXTURE_TICK_RATE=sprint ${FIND}`), { sped: [], rates: [['20', '20'], ['sprint', 'sprint']] });
	assert.deepEqual(rates(`@a:new FIXTURE_TICK_RATE=60 ${FIND}\n@a:old ${FIND}`), { sped: [], rates: [['60', undefined]] });
});

test('fixtures and build spots not shown at 60 keep normal speed', () => {
	const spot = [...BUILD_AT_20][0];
	const text = [`@combat node scripts/quality/test-reflex-combat-live.mjs $OUT`, `@slow BUILD_ONLY=portal-1001,${spot} ${BUILD}`, `@whole-file ${BUILD}`, '@other node scripts/quality/run-ai-room.mjs $OUT'].join('\n');
	assert.deepEqual(rates(text), { sped: [], rates: Array(4).fill([undefined, undefined]) });
	assert.deepEqual(rates(`@mixed:new ${FIND}\n@mixed:old node scripts/quality/test-reflex-combat-live.mjs $OUT`).sped, []);
});

test('every fixture on the list reads the rate and none is marked as not shown at it', async () => {
	for (const name of SAME_GAME_AT_60) {
		const text = await readFile(new URL(`test-${name}-live.mjs`, quality), 'utf8');
		assert.match(text, /fixtureTickRate\(|handRolledTickRate\(/, `${name} never reads FIXTURE_TICK_RATE`);
		assert.doesNotMatch(text, /unshownTickRate\(/, `${name} is marked as not shown at a raised rate`);
	}
});

test('the benchmark plays the listed build spots at 20 too', async () => {
	const { rooms } = JSON.parse(await readFile(new URL('benchmark-rooms.json', quality), 'utf8'));
	for (const spot of BUILD_AT_20) assert.equal(rooms.find(room => room.room === `build-${spot}`)?.tickRate, 20, spot);
});
