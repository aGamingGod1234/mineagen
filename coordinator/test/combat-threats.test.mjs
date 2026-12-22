import assert from 'node:assert/strict';
import test from 'node:test';

import { classifyObservationTrigger } from '../src/dynamic-main.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { adaptObservation, threatFacts } from '../src/observation-adapter.mjs';

const ZOMBIE = '00000000-0000-0000-0000-0000000000aa';
const CREEPER = '00000000-0000-0000-0000-0000000000cc';

function threatEntry(uuid, type, distance, signals) {
	return { uuid, type, distance, bearing: 170, targeting: signals.includes('targeting'), swelling: signals.includes('swelling'), lineOfSight: true, signals };
}

test('a server threat edge is urgent "threat" attention, after damage but before ordinary changes', () => {
	assert.deepEqual(classifyObservationTrigger({ changedFacts: [`threats.${ZOMBIE}.targeting`] }, {}),
		{ attention: true, priority: 'urgent', trigger: 'threat' });
	assert.equal(classifyObservationTrigger({ changedFacts: ['player.health', `threats.${ZOMBIE}.targeting`] }, {}).trigger, 'damage');
	assert.deepEqual(classifyObservationTrigger({ trigger: 'threat' }, {}), { attention: true, priority: 'urgent', trigger: 'threat' });
	assert.equal(classifyObservationTrigger({ changedFacts: [`entities.${ZOMBIE}`], attention: true }, {}).priority, 'ordinary');
});

test('threat facts are always present on the player and the most urgent threat wins over the nearest', () => {
	assert.deepEqual(threatFacts(undefined), { threats: [], threat: null, highestRiskThreat: null, bestWeapon: null });
	const facts = threatFacts({ entries: [threatEntry(CREEPER, 'minecraft:creeper', 6, ['swelling']), threatEntry(ZOMBIE, 'minecraft:zombie', 3, ['targeting'])],
		bestWeapon: { slot: 1, itemId: 'minecraft:stone_sword' } });
	assert.deepEqual(facts.threats.map((threat) => threat.uuid), [ZOMBIE, CREEPER], 'without risk scores, threats are nearest first');
	assert.equal(facts.threat.uuid, CREEPER, 'a swelling creeper outranks a closer zombie');
	assert.equal(facts.threat.stableId, CREEPER, 'the threat id can be copied as an exact targetId');
	assert.deepEqual(facts.bestWeapon, { slot: 1, itemId: 'minecraft:stone_sword' });
	const wire = {
		ready: true, position: { x: 0, y: 64, z: 0 }, view: { yaw: 0, pitch: 0 }, player: { health: 20 },
		entities: [{ uuid: ZOMBIE, type: 'minecraft:zombie', name: 'Zombie', distance: 3, position: { x: 0, y: 64, z: -3 },
			hostile: true, alive: true, health: 20, maxHealth: 20, targetingAgent: true, perceivedBy: 'sound' }],
		blocks: [], inventory: { items: [] }, threats: { entries: [threatEntry(ZOMBIE, 'minecraft:zombie', 3, ['targeting'])] },
	};
	const adapted = adaptObservation(wire);
	assert.equal(adapted.player.threat.uuid, ZOMBIE);
	assert.equal(adapted.entities[0].targetingAgent, true);
	assert.equal(adapted.entities[0].perceivedBy, 'sound', 'mobs heard behind the agent keep their perception source');
});

test('fight and flee calls require exact observed target ids', () => {
	const call = (actionType, args) => normalizeMinecraftToolCall('act', { actionType, arguments: args });
	call('fight_target', { targetId: ZOMBIE, timeoutMs: 15000, fleeAtHealth: 6 });
	call('flee_from', { targetId: CREEPER, distance: 10, timeoutMs: 8000 });
	assert.throws(() => call('fight_target', { targetSelector: 'nearest_hostile', timeoutMs: 1000 }), /targetSelector/);
	assert.throws(() => call('flee_from', { targetId: 'nearest_hostile', distance: 8, timeoutMs: 1000 }), /nearest/);
});

test('native event projections keep combat entity fields and never trim a hunting mob out of the entity rows', async () => {
	const { buildNativeEventInput } = await import('../src/dynamic-main.mjs');
	const passive = Array.from({ length: 30 }, (_, index) => ({ uuid: `passive-${index}`, type: 'minecraft:cow', distance: index + 1, alive: true, hostile: false }));
	const hunter = { uuid: ZOMBIE, type: 'minecraft:zombie', distance: 15, alive: true, hostile: true, health: 20, maxHealth: 20, targetingAgent: true, perceivedBy: 'sound' };
	const creeper = { uuid: CREEPER, type: 'minecraft:creeper', distance: 14, alive: true, hostile: true, swelling: true, fuse: 0.3, targetingAgent: true, perceivedBy: 'sight' };
	const observation = { player: { health: 20, ...threatFacts({ entries: [threatEntry(ZOMBIE, 'minecraft:zombie', 15, ['targeting'])] }) },
		inventory: { items: [] }, entities: [...passive, creeper, hunter], blocks: [] };
	const input = JSON.parse(buildNativeEventInput({ goalRevision: 1, currentGoal: 'Mine safely.' }, { event: 'observation', observation, trigger: 'threat' }).split('\n')[1]);
	const rows = input.observation.entities;
	const zombie = rows.find((row) => row.uuid === ZOMBIE);
	const swelling = rows.find((row) => row.uuid === CREEPER);
	assert.ok(zombie && swelling, 'hunting mobs are kept even beyond the nearest rows');
	assert.equal(zombie.targetingAgent, true);
	assert.equal(zombie.perceivedBy, 'sound');
	assert.equal(swelling.swelling, true);
	assert.equal(swelling.fuse, 0.3);
	assert.equal(input.observation.player.threat.uuid, ZOMBIE, 'threat facts ride on the player record');
	assert.equal(input.trigger, 'threat');
});
