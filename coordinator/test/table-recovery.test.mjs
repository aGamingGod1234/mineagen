import test from 'node:test';
import assert from 'node:assert/strict';
import { manualTableDrop, recoveredBreak, recoverTable, spareStack } from '../src/table-recovery.mjs';
import { getSwitch } from '../src/switches.mjs';
import { goalSpecFingerprint } from '../src/goal-spec.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';

const uuid = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';
const message = `Broken with hand; drops seen: 1x minecraft:crafting_table uuid=${uuid}; no inventory room for crafting_table`;
const receipt = { state: 'SUCCEEDED', reasonCode: 'BLOCK_BROKEN', message };
const mine = { kind: 'action', actionType: 'break_block' };
const travel = { actionType: 'travel_to' };
const full = () => ({
	player: { health: 20 }, world: { dimension: 'minecraft:the_nether' },
	inventory: { selectedSlot: 0, items: Array.from({ length: 36 }, (_, i) => ({
		itemId: i === 1 || i === 10 ? 'minecraft:netherrack' : 'minecraft:cobblestone',
		slot: i === 0 ? 'mainhand' : i, count: i === 10 ? 17 : 64,
	})) },
});

test('manual recovery is on unless switched off and requires a successful break with an identified table drop and no room', () => {
	assert.equal(getSwitch('nether.tableRecovery', {}).value, true);
	assert.equal(getSwitch('nether.tableRecovery', { MINEAGEN_NETHER_TABLE_RECOVERY: 'off' }).value, false);
	assert.equal(getSwitch('nether.tableRecovery', { MINEAGEN_NETHER_TABLE_RECOVERY: 'on' }).value, true);
	assert.equal(manualTableDrop(mine, null, receipt), uuid);
	assert.equal(manualTableDrop({ kind: 'sequence', actions: [mine, travel] }, 0, receipt), uuid);
	assert.equal(manualTableDrop({ kind: 'sequence', actions: [travel, mine] }, 1, receipt), uuid);
	for (const kind of ['obtain', 'gather', 'start_action']) assert.equal(manualTableDrop({ kind }, null, receipt), null);
	assert.equal(manualTableDrop({ kind: 'sequence', actions: [mine, mine] }, 0, receipt), null);
	assert.equal(manualTableDrop({ kind: 'sequence', actions: [mine, travel], finish: {} }, 0, receipt), null);
	for (const change of [{ state: 'FAILED' }, { message: message + '; lava nearby' }, { message: message.split('; no inventory')[0] },
		{ message: message.replace(uuid, 'missing') }, { message: message.replace('minecraft:crafting_table', 'minecraft:dirt') }]) {
		assert.equal(manualTableDrop(mine, null, { ...receipt, ...change }), null);
	}
});

test('only surplus netherrack in the backpack is expendable, with fresh evidence of safe full bags', () => {
	assert.deepEqual(spareStack(full()), { slot: 10, count: 17 });
	for (const change of [
		o => { o.inventory.items[1].count--; }, o => { o.inventory.items.pop(); }, o => { o.inventory.items[10].slot = 9; },
		o => { o.inventory.items[10].itemId = 'minecraft:blaze_rod'; }, o => { o.inventory.items[2].itemId = 'minecraft:crafting_table'; },
		o => { o.continuity = { rememberedSections: ['inventory'] }; }, o => { o.world.dimension = 'minecraft:overworld'; },
		o => { o.player.onFire = true; }, o => { o.player.health = 6; },
		o => { o.player.threats = [{ type: 'minecraft:blaze', distance: 3 }]; },
	]) {
		const o = full();
		change(o);
		assert.equal(spareStack(o), null, String(change));
	}
});

test('one Q-drop then the exact bench, with no retry when the space refills or danger arrives', async () => {
	for (const mode of ['ok', 'refill', 'danger', 'failed', 'interrupted', 'stale', 'picked']) {
		const actions = [];
		await recoverTable(uuid, {
			stopped: () => mode === 'interrupted' && actions.length > 0,
			observe: async () => {
				const o = full();
				if (!actions.length || mode === 'refill') return o;
				if (mode === 'stale') return null;
				o.inventory.items.splice(10, 1);
				if (mode === 'danger') o.player.inLava = true;
				if (mode === 'picked') o.inventory.items.push({ slot: 12, itemId: 'minecraft:crafting_table', count: 1 });
				return o;
			},
			act: async (type, args) => {
				actions.push([type, args]);
				return { state: mode === 'failed' ? 'FAILED' : 'SUCCEEDED' };
			},
		});
		const expected = [['drop_item', { slot: 10, count: 17 }]];
		if (mode === 'ok') expected.push(['pick_up_item', { targetSelector: uuid, timeoutMs: 5000 }]);
		assert.deepEqual(actions, expected, mode);
	}
});

test('an interruption during recovery keeps the break succeeded and marks only the recovery', () => {
	const broke = { state: 'SUCCEEDED', reasonCode: 'BLOCK_BROKEN', message: 'broken' };
	assert.deepEqual(recoveredBreak(broke, null, null), broke);
	assert.deepEqual(recoveredBreak(broke, { state: 'SUCCEEDED', reasonCode: 'ITEM_PICKED_UP' }, null),
		{ ...broke, tableRecovery: 'ITEM_PICKED_UP' });
	assert.deepEqual(recoveredBreak(broke, null, 'danger'), { ...broke, tableRecovery: 'INTERRUPTED', interruptedBy: 'danger' });
	const dropped = { state: 'SUCCEEDED', reasonCode: 'ITEM_DROPPED' };
	assert.deepEqual(recoveredBreak(broke, dropped, 'fork'),
		{ ...broke, tableRecovery: 'INTERRUPTED', interruptedBy: 'fork', tableRecoveryStep: dropped });
	const running = { state: 'RUNNING', actionId: 'a-7', interruptedBy: 'danger', recoveryHint: 'cancelAction a-7' };
	const result = recoveredBreak(broke, running, null);
	assert.equal(result.state, 'SUCCEEDED');
	assert.equal(result.reasonCode, 'BLOCK_BROKEN');
	assert.equal(result.tableRecovery, 'INTERRUPTED');
	assert.equal(result.interruptedBy, 'danger');
	assert.equal(result.tableRecoveryStep, running);
});

// In production the bridge socket keeps the event loop alive while a body tool waits; these tests have no socket.
const keepAlive = setInterval(() => {}, 1_000);
test.after(() => clearInterval(keepAlive));

function goalRecord() {
	const fields = { originalRequest: 'cross the Nether', predicate: { type: 'inventory_contains', itemId: 'minecraft:blaze_rod', count: 1 }, createdAtTick: 10 };
	return { agentId: 'agent-a', provider: 'codex', model: 'gpt-5.6-sol', reasoningEffort: 'xhigh', serviceTier: 'fast', goalRevision: 3, currentGoal: 'cross the Nether',
		currentGoalSpec: { ...fields, fingerprint: goalSpecFingerprint(fields) } };
}

async function sentCount(sent, count) {
	for (let attempt = 0; attempt < 200 && sent.length < count; attempt += 1) await new Promise(resolve => setImmediate(resolve));
	assert.equal(sent.length, count, `body command ${count} was sent`);
}

test('danger during table recovery stops a [break_block, travel_to] sequence before the walk', async () => {
	for (const mode of ['after_drop', 'during_pickup']) {
		const sent = [];
		let samples = 1;
		const runtime = new NativeToolRuntime({ registry: { get: () => goalRecord() }, bridge: { send: async (...args) => sent.push(args) }, sequenceStepSettleMs: 10,
			requestObservation: async () => {
				const o = { ...full(), world: { worldId: 'world-a', dimension: 'minecraft:the_nether' } };
				if (sent.some(([, , payload]) => payload.actionType === 'drop_item')) {
					o.inventory.items.splice(10, 1);
					if (mode === 'after_drop') runtime.interruptBlockingTool('agent-a');
				}
				return { eventSequence: ++samples, observation: o };
			} });
		runtime.updateObservation(goalRecord(), { ...full(), world: { worldId: 'world-a', dimension: 'minecraft:the_nether' } }, { eventSequence: 1 });
		const pending = runtime.execute({ agentId: 'agent-a', goalRevision: 3, turnId: 'turn-' + mode, callId: 'call-' + mode, tool: { kind: 'sequence', actions: [
			{ actionType: 'break_block', arguments: { x: 1, y: 64, z: 1, timeoutMs: 15_000 } },
			{ actionType: 'travel_to', arguments: { x: 60, y: 70, z: 60 } },
		] } }, goalRecord());
		await sentCount(sent, 1);
		assert.equal(sent[0][2].actionType, 'break_block');
		runtime.onActionResult(goalRecord(), { actionId: sent[0][2].actionId, goalRevision: 3, state: 'SUCCEEDED', reasonCode: 'BLOCK_BROKEN', message, executionStarted: true });
		await sentCount(sent, 2);
		assert.equal(sent[1][2].actionType, 'drop_item');
		runtime.onActionResult(goalRecord(), { actionId: sent[1][2].actionId, goalRevision: 3, state: 'SUCCEEDED', reasonCode: 'ITEM_DROPPED', executionStarted: true });
		if (mode === 'during_pickup') {
			await sentCount(sent, 3);
			assert.equal(sent[2][2].actionType, 'pick_up_item');
			assert.equal(runtime.interruptBlockingTool('agent-a'), true);
		}
		const result = await Promise.race([pending, new Promise(resolve => setTimeout(() => resolve({ state: 'STILL_BLOCKED' }), 10_000).unref())]);
		assert.deepEqual(sent.map(([, , payload]) => payload.actionType), mode === 'after_drop' ? ['break_block', 'drop_item'] : ['break_block', 'drop_item', 'pick_up_item'],
			'the walk never starts');
		assert.equal(result.results.length, 1);
		assert.equal(result.results[0].actionType, 'break_block');
		assert.equal(result.results[0].state, 'SUCCEEDED', 'the break that worked stays a success');
		assert.equal(result.results[0].tableRecovery, 'INTERRUPTED');
		assert.deepEqual(result.notStarted, [{ actionType: 'travel_to', state: 'NOT_STARTED', reasonCode: 'AFTER_INTERRUPTED' }]);
		assert.equal(result.interruptedBy, 'danger');
		if (mode === 'after_drop') {
			assert.equal(result.state, 'INTERRUPTED');
			assert.equal(result.stoppedAt, 0);
			assert.equal(result.completed, 1);
		} else {
			// The pickup still runs: it is the call's running action, with the handle to replace or cancel it.
			assert.equal(result.state, 'RUNNING');
			assert.equal(result.actionType, 'pick_up_item');
			assert.equal(result.actionId, sent[2][2].actionId);
			assert.match(result.recoveryHint, /cancelAction/);
			assert.deepEqual(result.sequence, { runningStep: 1, completedSteps: 1, remainingSteps: 1 });
			await assert.rejects(runtime.execute({ agentId: 'agent-a', goalRevision: 3, turnId: 'turn-next', callId: 'call-next',
				tool: { kind: 'action', actionType: 'wait', arguments: { durationMs: 1 } } }, goalRecord()), error => error.code === 'NATIVE_ACTION_IN_PROGRESS');
			runtime.onActionResult(goalRecord(), { actionId: sent[2][2].actionId, goalRevision: 3, state: 'SUCCEEDED', reasonCode: 'ITEM_PICKED_UP' });
		}
	}
});
