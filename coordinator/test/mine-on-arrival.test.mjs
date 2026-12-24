import assert from 'node:assert/strict';
import test from 'node:test';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';

const target = { x: 10, y: 64, z: 0, tolerance: 3 };
const order = { verb: 'travel_to', target, why: 'Collect iron.', mineOnArrival: true };
const step = spec => normalizeMinecraftToolCall('do_step', spec);

test('mineOnArrival authorizes only a plain walk to an exact block', () => {
	assert.equal(step(order).step.mineOnArrival, true);
	assert.equal(step({ ...order, mineOnArrival: false }).step.mineOnArrival, undefined);
	for (const bad of [{ verb: 'dig_to' }, { after: 'a' }, { until: 'seen:iron_ore' }, { keepGoing: true },
		{ mineOnArrival: 'true' }, { target: { ...target, x: 10.5 } }, { target: { yaw: 90, distance: 10 } }])
		assert.throws(() => step({ ...order, ...bad }), /mineOnArrival/);
});

for (const variant of ['safe', 'failed', 'hurt', 'changed', 'no pick', 'off', 'duplicate']) {
	test('one walk and mine request waits for safe arrival and fresh ore evidence - ' + variant, async t => {
		const sent = [];
		const record = { agentId: 'test', goalRevision: 1, currentGoal: 'Collect iron.', provider: 'codex', model: 'test-model', reasoningEffort: 'low' };
		const runtime = new NativeToolRuntime({ environment: variant === 'off' ? { MINEAGEN_CONCURRENT_PLAN: 'off' } : {},
			bridge: { send: async (type, id, payload) => { if (type === 'action_command') sent.push(payload); } } });
		t.after(() => runtime.disposeAll());
		const sample = (sequence, x, health, blockId) => runtime.updateObservation(record, {
			ready: true, observedAtEpochMs: sequence * 100, player: { x, y: 64, z: 0, health, onGround: true },
			world: { worldId: 'w', dimension: 'minecraft:overworld' }, blocks: [{ x: 10, y: 64, z: 0, blockId }], entities: [],
			inventory: { items: variant === 'no pick' ? [] : [{ itemId: 'minecraft:stone_pickaxe', count: 1, slot: 0 }] },
		}, { eventSequence: sequence });
		sample(1, 0, 20, 'minecraft:iron_ore');
		const req = { agentId: 'test', goalRevision: 1, turnId: 'turn', callId: 'walk', tool: step(order) };
		const running = runtime.execute(req, record);
		await new Promise(resolve => setImmediate(resolve));
		assert.deepEqual(sent.map(s => s.actionType), ['travel_to']);
		if (variant === 'duplicate') assert.equal((await runtime.execute({ ...req, callId: 'other' }, record)).state, 'NOT_STARTED');
		const actionId = sent[0].actionId;
		const failed = variant === 'failed';
		runtime.onActionResult(record, { goalRevision: 1, actionId, state: failed ? 'FAILED' : 'SUCCEEDED', reasonCode: failed ? 'BLOCKED' : 'ARRIVED', eventSequence: 2 });
		assert.equal(sent.length, 1);
		sample(3, 8, variant === 'hurt' ? 16 : 20, variant === 'changed' ? 'minecraft:coal_ore' : 'minecraft:iron_ore');
		const result = await running;
		if (['safe', 'duplicate'].includes(variant)) {
			assert.deepEqual(sent.map(s => s.actionType), ['travel_to', 'mine_vein']);
			assert.equal(result.predecessor.actionId, actionId);
			assert.notEqual(result.actionId, actionId);
			assert.equal(result.actionId, sent[1].actionId);
			assert.equal(result.step.verb, 'mine');
		} else {
			assert.equal(sent.length, 1);
			if (variant === 'off' || variant === 'no pick') assert.equal(result.step.mineQueued, false);
			else assert.equal(result.state, 'NOT_STARTED');
		}
	});
}
