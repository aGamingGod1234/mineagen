import test from 'node:test';
import assert from 'node:assert/strict';
import { mergePlannerRequest } from '../src/observation-facts.mjs';
import { buildNativeEventInput } from '../src/wake-input.mjs';

// The model presses respawn inside its own turn, so the respawn wake waits in the queue until that turn ends. A routine
// wake that arrives meanwhile merges into it; under wake.respawnLead the respawn keeps its name, as a dimension change does.

const dimension = 'minecraft:overworld';
const death = { x: 30, y: 64, z: 0, dimensionId: dimension, cause: 'Probe was slain by Zombie', diedAtEpochMs: 1_000 };
const recovery = { lastDeath: death, lastLostInventory: [{ itemId: 'minecraft:iron_pickaxe', count: 1 }], dropTicking: { tickedSeconds: 20, tickingNow: false, simulationDistance: 6 } };
const facts = (sequence) => ({ ready: true, observedAtEpochMs: 2_000 + sequence, position: { x: 0, y: 64, z: 0 }, player: { x: 0, y: 64, z: 0, health: 20 },
	items: [], entities: [], blocks: [], inventory: { items: [], tagCounts: {} }, world: { dimension, gameTime: 1_000 + sequence, dayTime: 1_000 + sequence }, recovery, sequence });
const wakeOf = (trigger, sequence, priority = 'ordinary') => ({ goalRevision: 1, priority, trigger, eventSequence: sequence,
	nativeEvent: { event: 'observation', trigger, eventSequence: sequence, observation: facts(sequence) } });
const LEAD = /Respawned\. Your drops wait/;
const record = { goalRevision: 1, currentGoal: 'Beat the game.' };
// A respawn always leaves the re-read pending (dynamic-main #pendingAssessment), so its wake is a new-context wake.
const input = (nativeEvent) => buildNativeEventInput(record, { ...nativeEvent, newContext: true });

function withSwitch(value, run) {
	const before = process.env.MINEAGEN_WAKE_RESPAWN_LEAD;
	if (value === undefined) delete process.env.MINEAGEN_WAKE_RESPAWN_LEAD; else process.env.MINEAGEN_WAKE_RESPAWN_LEAD = value;
	try { return run(); } finally {
		if (before === undefined) delete process.env.MINEAGEN_WAKE_RESPAWN_LEAD; else process.env.MINEAGEN_WAKE_RESPAWN_LEAD = before;
	}
}

test('off (the default): a later routine wake replaces the queued respawn, and the turn has no respawn lead', () => withSwitch(undefined, () => {
	const merged = mergePlannerRequest(wakeOf('respawn', 1), wakeOf('observation', 2));
	assert.deepEqual([merged.trigger, merged.nativeEvent.trigger], ['observation', 'observation']);
	assert.doesNotMatch(input(merged.nativeEvent), LEAD);
}));

test('on: the queued respawn keeps its name over the newer facts, and the turn opens with the respawn lead', () => withSwitch('on', () => {
	const merged = mergePlannerRequest(wakeOf('respawn', 1), wakeOf('observation', 2));
	assert.deepEqual([merged.trigger, merged.nativeEvent.trigger], ['respawn', 'respawn']);
	assert.equal(merged.nativeEvent.observation.sequence, 2, 'the newest facts ride under the kept name');
	assert.match(input(merged.nativeEvent), LEAD);
	// Several routine wakes in a row leave it named.
	assert.equal(mergePlannerRequest(merged, wakeOf('attention', 3)).trigger, 'respawn');
}));

test('on: danger still outranks a queued respawn', () => withSwitch('on', () => {
	const merged = mergePlannerRequest(wakeOf('respawn', 1), wakeOf('damage', 2, 'urgent'));
	assert.deepEqual([merged.priority, merged.trigger, merged.nativeEvent.trigger], ['urgent', 'damage', 'damage']);
}));
