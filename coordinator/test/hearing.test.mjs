import assert from 'node:assert/strict';
import test from 'node:test';

import { buildNativeEventInput, classifyObservationTrigger } from '../src/dynamic-main.mjs';
import { NATIVE_AGENT_INSTRUCTIONS, toolResultContent } from '../src/native-minecraft-tools.mjs';
import { adaptObservation, heardFacts } from '../src/observation-adapter.mjs';

const LAVA_NEAR = { sound: 'block.lava.pop', direction: 'front', elevation: 'below', distance: 3, count: 2 };
const LAVA_FAR = { sound: 'block.lava.ambient', direction: 'left', elevation: 'below', distance: 9 };
const ZOMBIE = { sound: 'entity.zombie.ambient', direction: 'back_left', elevation: 'level', distance: 9, count: 3 };

function wireObservation(heard) {
	return {
		ready: true, status: 'ACTING', position: { x: 0.5, y: 64, z: 0.5 }, view: { yaw: 0, pitch: 0 },
		player: { health: 20, maxHealth: 20, foodLevel: 20 },
		inventory: { items: [] }, entities: [], blocks: [],
		...(heard === undefined ? {} : { heard }),
	};
}

test('heard sounds become player facts with the nearest heard lava', () => {
	const player = adaptObservation(wireObservation([ZOMBIE, LAVA_FAR, LAVA_NEAR])).player;
	assert.deepEqual(player.heard, [ZOMBIE, LAVA_FAR, LAVA_NEAR]);
	assert.deepEqual(player.heardLava, LAVA_NEAR, 'the nearest lava wins, whatever its salience rank');
	const silent = adaptObservation(wireObservation()).player;
	assert.deepEqual(silent.heard, [], 'heard is always present so readers never see undefined');
	assert.equal(silent.heardLava, null);
	assert.throws(() => heardFacts(Array.from({ length: 7 }, () => ZOMBIE)), /heard/);
	assert.throws(() => heardFacts([{ ...ZOMBIE, distance: -1 }]), /distance/);
});

test('native event inputs carry heard on the player record, including the over-budget projection', () => {
	const observation = adaptObservation({
		...wireObservation([LAVA_NEAR, ZOMBIE]),
		blocks: Array.from({ length: 128 }, (_, index) => ({ x: index, y: 60, z: 0, blockId: 'minecraft:stone', tags: Array.from({ length: 32 }, (_, tag) => `#minecraft:tag_${tag}_${'x'.repeat(40)}`) })),
	});
	const input = JSON.parse(buildNativeEventInput({ goalRevision: 1, currentGoal: 'Strip mine for diamonds.' }, { event: 'observation', observation }).split('\n')[1]);
	assert.deepEqual(input.observation.player.heard, [LAVA_NEAR, ZOMBIE], 'heard survives event compaction');
	assert.equal(input.observation.player.heardLava, undefined, 'the nearest lava sound is already in heard');
	assert.deepEqual(observation.player.heardLava, LAVA_NEAR, 'the facts retain the raw alias');
});

test('oversized tool results keep heard sounds with the player facts', () => {
	const observation = adaptObservation({
		...wireObservation([LAVA_NEAR]),
		entities: Array.from({ length: 64 }, (_, index) => ({ uuid: `00000000-0000-4000-8000-${String(index).padStart(12, '0')}`, type: 'minecraft:cow', name: 'x'.repeat(200), distance: index, position: { x: index, y: 64, z: 0 } })),
		blocks: Array.from({ length: 128 }, (_, index) => ({ x: index, y: 60, z: 0, blockId: 'minecraft:stone', tags: Array.from({ length: 32 }, (_, tag) => `#minecraft:tag_${tag}_${'x'.repeat(40)}`) })),
	});
	const encoded = toolResultContent({ observation }).contentItems[0].text;
	const result = JSON.parse(encoded);
	assert.equal(result.truncated, true, 'the fixture exceeds the tool result limit');
	assert.deepEqual(result.observation.player.heard, [LAVA_NEAR]);
});

test('first heard lava is ordinary attention, never the urgent in-lava or fire trigger', () => {
	assert.deepEqual(classifyObservationTrigger({ attention: true, changedFacts: ['heard'] }, { player: { health: 20, inLava: false, onFire: false } }),
		{ attention: true, priority: 'ordinary', trigger: 'attention' });
});

test('the model is told it can hear, within the instruction budgets', () => {
	assert.match(NATIVE_AGENT_INSTRUCTIONS, /heardLava/);
	assert.ok(NATIVE_AGENT_INSTRUCTIONS.length <= 1_500);
});
