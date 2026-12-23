import assert from 'node:assert/strict';
import test from 'node:test';
import { GRACE_ORDERS, KEEP_MS, LATER_ORDERS, OrderLedger, sameOrder, stoppedBy } from '../src/order-ledger.mjs';

import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall, toolResultContent } from '../src/native-minecraft-tools.mjs';

// A step the body took (begun and admitted).
const started = (ledger, order) => { const id = ledger.begin('a', order); if (id !== null) ledger.admit('a', id); return id; };
// The model moves on: n finished steps unrelated to anything stopped.
const moveOn = (ledger, n, goalRevision = 1) => { for (let i = 0; i < n; i++) ledger.end('a', started(ledger, { goalRevision, verb: 'craft', target: { item: `other_${Math.random()}` }, why: 'x' }), { result: { state: 'SUCCEEDED' } }); };

// orders.ledger: a step something else stopped is kept and offered back as stoppedOrder until the model names it again.
// In the 20 Dec from-scratch games 387 plan orders were cut and 80 never picked up again; the stop was echoed once.

function clock(start = 1_000_000) {
	let now = start;
	return { now: () => now, advance: (ms) => { now += ms; } };
}

test('who stopped a step, read from its end', () => {
	assert.equal(stoppedBy({ state: 'FAILED', reasonCode: 'HOSTILE_NEAR' }), 'danger');
	assert.equal(stoppedBy({ state: 'INTERRUPTED', reasonCode: 'NIGHT' }), 'night');
	assert.equal(stoppedBy({ state: 'INTERRUPTED', reasonCode: 'NEEDED_ORE_IN_REACH' }), 'ore_lead');
	assert.equal(stoppedBy({ state: 'FAILED', reasonCode: 'SEARCH_STALLED' }), 'stall_stop');
	assert.equal(stoppedBy({ state: 'CANCELLED', reasonCode: 'CANCELLED' }), 'coordinator');
	assert.equal(stoppedBy({ state: 'RUNNING', interruptedBy: 'danger' }), 'danger', 'a blocking step danger handed back early');
	assert.equal(stoppedBy({ state: 'FAILED', reasonCode: 'AGENT_DEAD' }), 'death', 'the body\'s death result can beat the death dispose');
	assert.equal(stoppedBy({ state: 'FAILED', reasonCode: 'WATER_AHEAD' }), null, 'a walk refused at water is a route to change, not a stop');
	assert.equal(stoppedBy({ state: 'FAILED', reasonCode: 'NO_ROUTE' }), null, 'a plain failure is the model\'s to read, not a stop');
	assert.equal(stoppedBy({ state: 'SUCCEEDED', reasonCode: 'ARRIVED' }), null);
	assert.equal(stoppedBy({ state: 'CANCELLED', reasonCode: 'CANCELLED', cancelledBy: 'reflex:creeper_flee' }), 'reflex', 'a reflex that took the body');
});

test('the same order: one item, or a place within a few blocks', () => {
	assert.ok(sameOrder({ verb: 'obtain', target: { item: 'minecraft:iron_ingot', count: 3 } }, { verb: 'obtain', target: { item: 'iron_ingot', count: 5 } }));
	assert.ok(!sameOrder({ verb: 'obtain', target: { item: 'iron_ingot' } }, { verb: 'obtain', target: { item: 'cooked_beef' } }));
	assert.ok(sameOrder({ verb: 'travel_to', target: { x: 0, y: 64, z: 0 } }, { verb: 'travel_to', target: { x: 8, y: 66, z: 5 } }));
	assert.ok(!sameOrder({ verb: 'travel_to', target: { x: 0, y: 64, z: 0 } }, { verb: 'travel_to', target: { x: 40, y: 64, z: 0 } }));
	assert.ok(!sameOrder({ verb: 'travel_to', target: { x: 0, y: 64, z: 0 } }, { verb: 'dig_to', target: { x: 0, y: 64, z: 0 } }));
	// The verbs' own fields (the do_step normalizer's): a new count or radius is the same order, a new recipe is not.
	assert.ok(sameOrder({ verb: 'gather', target: { itemId: 'oak_log', count: 4 } }, { verb: 'gather', target: { itemId: 'minecraft:oak_log', count: 3 } }));
	assert.ok(!sameOrder({ verb: 'gather', target: { itemId: 'oak_log' } }, { verb: 'gather', target: { itemId: 'birch_log' } }));
	assert.ok(sameOrder({ verb: 'find', target: { mob: 'minecraft:cow', within: 64 } }, { verb: 'find', target: { mob: 'minecraft:cow', within: 96 } }));
	assert.ok(!sameOrder({ verb: 'find', target: { mob: 'minecraft:cow' } }, { verb: 'find', target: { mob: 'minecraft:pig' } }));
	const table = { x: 1, y: 64, z: 2 };
	assert.ok(!sameOrder({ verb: 'craft', target: { recipeId: 'minecraft:stick', ...table } }, { verb: 'craft', target: { recipeId: 'minecraft:oak_planks', ...table } }), 'another recipe at the same table');
	assert.ok(sameOrder({ verb: 'craft', target: { recipeId: 'minecraft:stick', count: 1, ...table } }, { verb: 'craft', target: { recipeId: 'minecraft:stick', count: 4, ...table } }));
	assert.ok(!sameOrder({ verb: 'craft', target: { recipeId: 'minecraft:stick', ...table } }, { verb: 'craft', target: { recipeId: 'minecraft:stick', x: 90, y: 64, z: 2 } }), 'the same recipe at a far table');
	assert.ok(!sameOrder({ verb: 'smelt', target: { operation: 'load', expectedItemId: 'raw_iron', ...table } }, { verb: 'smelt', target: { operation: 'load', expectedItemId: 'raw_gold', ...table } }));
	assert.ok(sameOrder({ verb: 'dig_to', target: { y: 11, maxBlocks: 64, timeoutMs: 1 } }, { verb: 'dig_to', target: { y: 12, maxBlocks: 96, timeoutMs: 2 } }), 'a dig straight down, by its depth');
	assert.ok(!sameOrder({ verb: 'dig_to', target: { y: 11 } }, { verb: 'dig_to', target: { y: -40 } }));
});

test('a long target is matched whole and shown compacted', () => {
	const time = clock();
	const ledger = new OrderLedger({ now: time.now });
	const logs = (count) => ({ itemId: 'minecraft:oak_log', count, blockIds: ['minecraft:oak_log', 'minecraft:birch_log', 'minecraft:spruce_log', 'minecraft:dark_oak_log'], radius: 48, timeoutMs: 300000 });
	assert.ok(JSON.stringify(logs(4)).length > 160);
	const gather = started(ledger, { goalRevision: 1, verb: 'gather', target: logs(4), why: 'logs' });
	ledger.end('a', gather, { result: { state: 'FAILED', reasonCode: 'HOSTILE_NEAR' } });
	moveOn(ledger, GRACE_ORDERS);
	assert.deepEqual(Object.keys(ledger.stoppedOrder('a', 1).target), ['summary'], 'the view gets the compacted copy');
	started(ledger, { goalRevision: 1, verb: 'gather', target: logs(3), why: 'logs' });
	assert.equal(ledger.entries('a').find(row => row.id === gather).status, 'taken_up', 'gathering the same logs again takes it up');
});

test('a cancel counts only when the step ends cancelled', () => {
	const ledger = new OrderLedger({ now: clock().now });
	const step = { orderId: started(ledger, { goalRevision: 1, verb: 'travel_to', target: { x: 100, y: 64, z: 0 }, why: 'w' }), actionId: 'act-1' };
	ledger.cancelling('a', step, 'act-other', 'escape');
	ledger.cancelling('a', step, 'act-1', 'model');
	assert.equal(ledger.end('a', step.orderId, { result: { state: 'FAILED', reasonCode: 'HOSTILE_NEAR' } }), 'stopped', 'the cancel failed or lost the race: danger stopped it');
	assert.equal(ledger.entries('a').at(-1).by, 'danger');
	const cancelled = { orderId: started(ledger, { goalRevision: 1, verb: 'travel_to', target: { x: 300, y: 64, z: 0 }, why: 'w' }), actionId: 'act-2' };
	ledger.cancelling('a', cancelled, 'act-2', 'model');
	ledger.cancelling('a', cancelled, 'act-2', 'escape');
	assert.equal(ledger.end('a', cancelled.orderId, { result: { state: 'CANCELLED', reasonCode: 'CANCELLED' } }), 'changed', 'the first accepted cancel names who stopped it');
	const reflexed = { orderId: started(ledger, { goalRevision: 1, verb: 'travel_to', target: { x: 600, y: 64, z: 0 }, why: 'w' }), actionId: 'act-3' };
	ledger.cancelling('a', reflexed, 'act-3', 'model');
	assert.equal(ledger.end('a', reflexed.orderId, { result: { state: 'CANCELLED', reasonCode: 'CANCELLED', cancelledBy: 'reflex:creeper_flee' } }), 'stopped', 'the model\'s cancel failed; a reflex cancelled it');
	assert.equal(ledger.entries('a').at(-1).by, 'reflex');
});

test('a stopped order is offered back once the model has moved on without it, until it names it again', () => {
	const time = clock();
	const ledger = new OrderLedger({ now: time.now });
	const walk = started(ledger, { goalRevision: 1, verb: 'travel_to', target: { x: 100, y: 64, z: 0 }, why: 'to the drops' });
	assert.equal(ledger.stoppedOrder('a', 1), null, 'a running order is not offered');
	assert.equal(ledger.end('a', walk, { result: { state: 'FAILED', reasonCode: 'HOSTILE_NEAR' } }), 'stopped');
	assert.equal(ledger.stoppedOrder('a', 1), null, 'just stopped: the model usually takes it up itself');
	moveOn(ledger, GRACE_ORDERS - 1);
	assert.equal(ledger.stoppedOrder('a', 1), null);
	moveOn(ledger, 1);
	time.advance(30_000);
	assert.deepEqual(ledger.stoppedOrder('a', 1), { verb: 'travel_to', target: { x: 100, y: 64, z: 0 }, why: 'to the drops', stoppedBy: 'danger', reasonCode: 'HOSTILE_NEAR', secondsAgo: 30 });
	assert.equal(ledger.stoppedOrder('a', 2), null, 'another goal never sees it');
	started(ledger, { goalRevision: 1, verb: 'travel_to', target: { x: 98, y: 64, z: 3 }, why: 'back to the drops' });
	assert.equal(ledger.stoppedOrder('a', 1), null, 'named again: taken up');
	assert.equal(ledger.entries('a')[0].status, 'taken_up');
});

test('own changes, plain failures, finished work and escapes are never offered', () => {
	const ledger = new OrderLedger({ now: clock().now });
	const dig = started(ledger, { goalRevision: 1, verb: 'dig_to', target: { x: 0, y: 12, z: 0 }, why: 'down' });
	ledger.stopping('a', dig, 'model');
	assert.equal(ledger.end('a', dig, { result: { state: 'CANCELLED', reasonCode: 'CANCELLED' } }), 'changed');
	const walk = started(ledger, { goalRevision: 1, verb: 'travel_to', target: { x: 50, y: 64, z: 0 }, why: 'walk' });
	assert.equal(ledger.end('a', walk, { result: { state: 'FAILED', reasonCode: 'NO_ROUTE' } }), 'failed');
	const iron = started(ledger, { goalRevision: 1, verb: 'obtain', target: { item: 'iron_ingot', count: 3 }, why: 'iron' });
	assert.equal(ledger.end('a', iron, { result: { state: 'INTERRUPTED', reasonCode: 'DANGER', held: 3, asked: 3 } }), 'finished', 'already held what it asked for');
	assert.equal(started(ledger, { goalRevision: 1, verb: 'escape', target: {}, why: 'out' }), null);
	moveOn(ledger, GRACE_ORDERS);
	assert.equal(ledger.stoppedOrder('a', 1), null);
});

test('an offer ends after KEEP_MS or LATER_ORDERS other steps, and the oldest goes first', () => {
	const time = clock();
	const ledger = new OrderLedger({ now: time.now });
	const stop = (verb, target) => ledger.end('a', started(ledger, { goalRevision: 1, verb, target, why: verb }), { result: { state: 'INTERRUPTED', reasonCode: 'NIGHT', held: 1, asked: 4 } });
	stop('obtain', { item: 'oak_log', count: 4 });
	time.advance(1_000);
	stop('obtain', { item: 'cobblestone', count: 8 });
	moveOn(ledger, GRACE_ORDERS - 1);
	assert.deepEqual(ledger.stoppedOrder('a', 1), { verb: 'obtain', target: { item: 'oak_log', count: 4 }, why: 'obtain', stoppedBy: 'night', reasonCode: 'NIGHT', held: 1, asked: 4, secondsAgo: 1 },
		'the cobblestone order counts as a step the model began after the logs');
	time.advance(KEEP_MS);
	assert.equal(ledger.stoppedOrder('a', 1), null, 'the logs aged out; the cobblestone is still in its grace');
	moveOn(ledger, 1);
	assert.equal(ledger.stoppedOrder('a', 1).target.item, 'cobblestone');
	moveOn(ledger, LATER_ORDERS - GRACE_ORDERS);
	assert.equal(ledger.stoppedOrder('a', 1), null, 'the model has moved on');
});

test('a refused or NOT_STARTED call neither takes a stopped order up nor counts as a step begun', () => {
	const ledger = new OrderLedger({ now: clock().now });
	const walk = started(ledger, { goalRevision: 1, verb: 'travel_to', target: { x: 100, y: 64, z: 0 }, why: 'to the drops' });
	ledger.end('a', walk, { result: { state: 'FAILED', reasonCode: 'HOSTILE_NEAR' } });
	const retry = ledger.begin('a', { goalRevision: 1, verb: 'travel_to', target: { x: 100, y: 64, z: 0 }, why: 'again' });
	ledger.end('a', retry, { error: Object.assign(new Error('busy'), { code: 'ACTION_BUSY' }) });
	const queued = ledger.begin('a', { goalRevision: 1, verb: 'obtain', target: { item: 'bread' }, why: 'food' });
	ledger.called('a', queued, { state: 'NOT_STARTED', reasonCode: 'AFTER_INTERRUPTED', interruptedBy: 'danger' }, false);
	assert.deepEqual(ledger.entries('a').map(row => [row.verb, row.status, row.laterOrders]), [['travel_to', 'stopped', 0]], 'a queued step danger kept from starting is dropped');
	moveOn(ledger, GRACE_ORDERS);
	assert.equal(ledger.stoppedOrder('a', 1).why, 'to the drops');
});

test('a hand-back that names no stopper is filed at once, not when its action ends', () => {
	const ledger = new OrderLedger({ now: clock().now });
	const craft = ledger.begin('a', { goalRevision: 1, verb: 'craft', target: { recipeId: 'minecraft:stick' }, why: 'x' });
	const running = { actionId: 'act-1', result: new Promise(() => {}) };
	ledger.called('a', craft, { state: 'RUNNING', actionId: 'act-1', interruptedBy: 'fork' }, false, running);
	assert.equal(ledger.end('a', craft, { result: { state: 'CANCELLED', reasonCode: 'ACTION_CANCELLED' } }), null, 'already filed as a plain failure');
	assert.deepEqual(ledger.entries('a'), []);
});

test('a death keeps the order for the next life; removal forgets it', () => {
	const ledger = new OrderLedger({ now: clock().now });
	const walk = started(ledger, { goalRevision: 1, verb: 'travel_to', target: { x: 5, y: 64, z: 5 }, why: 'home' });
	ledger.stopping('a', walk, 'death');
	ledger.end('a', walk, { error: Object.assign(new Error('gone'), { code: 'NATIVE_ACTION_CANCELLED' }) });
	moveOn(ledger, GRACE_ORDERS);
	assert.equal(ledger.stoppedOrder('a', 1).stoppedBy, 'death');
	ledger.forget('a');
	assert.equal(ledger.stoppedOrder('a', 1), null);
});

// The runtime: a background step stopped by the body, with the switch off and on.
const record = { agentId: 'ledger', provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', goalRevision: 1 };
const sample = () => ({ ready: true, observedAtEpochMs: Date.now(), world: { worldId: 'w', dimension: 'minecraft:overworld', dayTime: 6_000 },
	player: { x: 0.5, y: 64, z: 0.5, health: 20, foodLevel: 20, skyOpen: true, onGround: true }, position: { x: 0.5, y: 64, z: 0.5 },
	inventory: { selectedSlot: 0, items: [] }, blocks: [], items: [], entities: [] });

// The old stoppedOrder view is only used when the newer recovery queue is disabled.
async function harness(t, ledger, orderRecovery = false) {
	const before = process.env.MINEAGEN_ORDERS_LEDGER;
	if (ledger === undefined) delete process.env.MINEAGEN_ORDERS_LEDGER; else process.env.MINEAGEN_ORDERS_LEDGER = ledger;
	const commands = [];
	let n = 1;
	const runtime = new NativeToolRuntime({ orderRecovery, registry: { get: () => record },
		bridge: { send: async (type, agentId, payload) => { commands.push({ type, payload }); } },
		requestObservation: async () => ({ observation: sample(), eventSequence: ++n }) });
	runtime.updateObservation(record, sample(), { eventSequence: 1 });
	t.after(async () => {
		await runtime.dispose(record.agentId, 'agent_removed');
		if (before === undefined) delete process.env.MINEAGEN_ORDERS_LEDGER; else process.env.MINEAGEN_ORDERS_LEDGER = before;
	});
	let call = 0;
	const run = (tool) => runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: `t${++call}`, callId: `c${call}`, tool }, record);
	const walk = () => run(normalizeMinecraftToolCall('do_step', { verb: 'travel_to', target: { x: 80, y: 64, z: 0 }, why: 'to the village' }));
	const end = async (actionId, state, reasonCode) => {
		runtime.onActionResult(record, { actionId, goalRevision: 1, state, reasonCode, executionStarted: true, physicalAttempted: true });
		await new Promise(resolve => setTimeout(resolve, 5));
	};
	const view = () => runtime.decorateObservation(record, sample(), { deliver: false });
	// The model moves on: walks elsewhere that arrive.
	const moveOn = async (n) => {
		for (let i = 0; i < n; i++) {
			const elsewhere = await run(normalizeMinecraftToolCall('do_step', { verb: 'travel_to', target: { x: -200 - 40 * i, y: 64, z: 300 }, why: 'something else' }));
			await end(elsewhere.actionId, 'SUCCEEDED', 'ARRIVED');
		}
	};
	return { runtime, run, walk, end, view, moveOn, commands };
}

test('switch off: the view is exactly as before, with no stoppedOrder', async t => {
	const h = await harness(t);
	const started = await h.walk();
	assert.equal(started.state, 'RUNNING');
	const quiet = h.view();
	await h.end(started.actionId, 'FAILED', 'HOSTILE_NEAR');
	const after = h.view();
	assert.equal(after.stoppedOrder, undefined);
	assert.deepEqual(Object.keys(after).sort(), Object.keys(quiet).sort());
});

test('switch on: a walk the body stops for a mob is offered back, through a failed turn, until walked again', async t => {
	const h = await harness(t, 'on');
	const started = await h.walk();
	assert.equal(h.view().stoppedOrder, undefined, 'running: nothing to offer');
	await h.end(started.actionId, 'FAILED', 'HOSTILE_NEAR');
	assert.equal(h.view().stoppedOrder, undefined, 'not yet: the model usually takes a stopped walk up itself');
	await h.moveOn(GRACE_ORDERS);
	const offered = h.view().stoppedOrder;
	assert.deepEqual({ ...offered, secondsAgo: 0 }, { verb: 'travel_to', target: { x: 80, y: 64, z: 0 }, why: 'to the village', stoppedBy: 'danger', reasonCode: 'HOSTILE_NEAR', secondsAgo: 0 });
	// A failed model turn disposes the lifecycle; the ledger outlives it.
	await h.runtime.dispose(record.agentId, 'turn_failed');
	h.runtime.updateObservation(record, sample(), { eventSequence: 50 });
	assert.equal(h.view().stoppedOrder?.verb, 'travel_to');
	// The model's own cancel of the new walk is its change of plan, not a stop; walking there again took the old one up.
	const again = await h.walk();
	assert.equal(h.view().stoppedOrder, undefined);
	const cancelling = h.run({ kind: 'cancel_action', actionId: again.actionId, goalRevision: 1 });
	await h.end(again.actionId, 'CANCELLED', 'CANCELLED');
	await cancelling;
	assert.equal(h.view().stoppedOrder, undefined);
});

test('switch on: a death during a walk keeps it for the next life', async t => {
	const h = await harness(t, 'on');
	await h.walk();
	await h.runtime.dispose(record.agentId, 'goal_dead');
	await new Promise(resolve => setTimeout(resolve, 5));
	h.runtime.updateObservation(record, sample(), { eventSequence: 60 });
	await h.moveOn(GRACE_ORDERS);
	assert.equal(h.view().stoppedOrder?.stoppedBy, 'death');
});

test('switch on: a walk the model stops itself, by cancel or replace, is never offered; a refused cancel changes nothing', async t => {
	const h = await harness(t, 'on');
	const to = (x) => h.run(normalizeMinecraftToolCall('do_step', { verb: 'travel_to', target: { x, y: 64, z: 900 }, why: `to ${x}` }));
	const first = await to(1_000);
	const cancelling = h.run({ kind: 'cancel_action', actionId: first.actionId, goalRevision: 1 });
	await h.end(first.actionId, 'CANCELLED', 'ACTION_CANCELLED');
	await cancelling;
	await h.moveOn(GRACE_ORDERS);
	assert.equal(h.view().stoppedOrder, undefined, 'a cancel is the model\'s own change of plan');
	const second = await to(2_000);
	const replacing = h.run({ kind: 'replace_action', actionId: second.actionId, goalRevision: 1, actionType: 'wait', arguments: { durationMs: 1 } });
	await new Promise(resolve => setTimeout(resolve, 5));
	await h.end(second.actionId, 'CANCELLED', 'ACTION_CANCELLED');
	const replacement = h.commands.filter(row => row.type === 'action_command').at(-1).payload.actionId;
	await h.end(replacement, 'SUCCEEDED', 'WAITED');
	await replacing;
	await h.moveOn(GRACE_ORDERS);
	assert.equal(h.view().stoppedOrder, undefined, 'so is a replace');
	// A cancel refused for a stale goal revision leaves the walk running; when the body then stops it, it is offered.
	const third = await to(3_000);
	await assert.rejects(h.run({ kind: 'cancel_action', actionId: third.actionId, goalRevision: 0 }));
	await h.end(third.actionId, 'FAILED', 'HOSTILE_NEAR');
	await h.moveOn(GRACE_ORDERS);
	assert.equal(h.view().stoppedOrder?.stoppedBy, 'danger');
});

test('switch on: a call that never started does not count toward the grace', async t => {
	const h = await harness(t, 'on');
	const walking = await h.walk();
	await h.end(walking.actionId, 'FAILED', 'HOSTILE_NEAR');
	const queued = await h.run(normalizeMinecraftToolCall('do_step', { verb: 'travel_to', target: { x: -900, y: 64, z: 0 }, why: 'after it', after: walking.actionId }));
	assert.equal(queued.state, 'NOT_STARTED');
	await h.moveOn(GRACE_ORDERS - 1);
	assert.equal(h.view().stoppedOrder, undefined, 'one real step since, not two');
	await h.moveOn(1);
	assert.equal(h.view().stoppedOrder?.verb, 'travel_to');
});

test('switch on: an escape that stops a walk files it as stopped by the escape', async t => {
	const h = await harness(t, 'on');
	const walking = await h.walk();
	const escaping = h.run(normalizeMinecraftToolCall('do_step', { verb: 'escape', target: {}, why: 'drowning' }));
	await new Promise(resolve => setTimeout(resolve, 5));
	await h.end(walking.actionId, 'CANCELLED', 'ACTION_CANCELLED');
	const escaped = await escaping;
	if (typeof escaped?.actionId === 'string' && escaped.actionId !== walking.actionId) await h.end(escaped.actionId, 'SUCCEEDED', 'ESCAPED');
	await h.moveOn(GRACE_ORDERS);
	assert.deepEqual([h.view().stoppedOrder?.verb, h.view().stoppedOrder?.stoppedBy], ['travel_to', 'escape']);
});

test('switch on: a foreground obtain danger interrupts is offered with how far it got, and only within its goal', async t => {
	const h = await harness(t, 'on');
	h.runtime.interruptBlockingTool(record.agentId, { armNext: true });
	const obtained = await h.run(normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item: 'oak_log', count: 4 }, why: 'wood' }));
	assert.equal(obtained.state, 'INTERRUPTED');
	await h.moveOn(GRACE_ORDERS);
	const offered = h.view().stoppedOrder;
	assert.deepEqual([offered?.verb, offered?.stoppedBy, offered?.reasonCode, offered?.held, offered?.asked], ['obtain', 'danger', 'DANGER', 0, 4]);
	assert.equal(h.runtime.decorateObservation({ ...record, goalRevision: 2 }, sample(), { deliver: false }).stoppedOrder, undefined, 'a new goal does not see it');
});

test('switch on: a foreground craft danger hands back is filed by how its action ends', async t => {
	const h = await harness(t, 'on');
	const craft = async (recipeId) => {
		h.runtime.interruptBlockingTool(record.agentId, { armNext: true });
		const handed = await h.run(normalizeMinecraftToolCall('do_step', { verb: 'craft', target: { recipeId, count: 1 }, why: 'tools' }));
		assert.deepEqual([handed.state, handed.interruptedBy], ['RUNNING', 'danger'], 'the craft runs on under the danger turn');
		return handed;
	};
	const finished = await craft('minecraft:stick');
	await h.end(finished.actionId, 'SUCCEEDED', 'CRAFTED');
	await h.moveOn(GRACE_ORDERS);
	assert.equal(h.view().stoppedOrder, undefined, 'the craft that finished under the danger turn is not offered');
	const cancelled = await craft('minecraft:wooden_pickaxe');
	const cancelling = h.run({ kind: 'cancel_action', actionId: cancelled.actionId, goalRevision: 1 });
	await h.end(cancelled.actionId, 'CANCELLED', 'ACTION_CANCELLED');
	await cancelling;
	await h.moveOn(GRACE_ORDERS);
	const offered = h.view().stoppedOrder;
	assert.deepEqual([offered?.verb, offered?.target?.recipeId, offered?.stoppedBy, offered?.reasonCode], ['craft', 'minecraft:wooden_pickaxe', 'danger', undefined],
		'the one stopped to deal with danger is offered, under the hand-back (which has no code), not the ACTION_CANCELLED its action ended with');
});

test('switch on: a find danger hands back is offered even when the leg it handed back then finishes', async t => {
	const h = await harness(t, 'on');
	h.runtime.interruptBlockingTool(record.agentId, { armNext: true });
	const handed = await h.run(normalizeMinecraftToolCall('do_step', { verb: 'find', target: { block: 'iron_ore' }, why: 'iron' }));
	assert.deepEqual([handed.state, handed.reasonCode, handed.interruptedBy], ['RUNNING', 'FIND_DANGER', 'danger'], 'one leg of the search runs on');
	await h.end(handed.actionId, 'SUCCEEDED', 'ARRIVED');
	await h.moveOn(GRACE_ORDERS);
	const offered = h.view().stoppedOrder;
	assert.deepEqual([offered?.verb, offered?.target?.block, offered?.stoppedBy, offered?.reasonCode], ['find', 'minecraft:iron_ore', 'danger', 'FIND_DANGER'],
		'the leg arriving is not the block found');
});

test('an oversized observe result keeps stoppedOrder when it is compacted', () => {
	const stoppedOrder = { verb: 'obtain', target: { item: 'iron_ingot', count: 3 }, stoppedBy: 'danger', reasonCode: 'HOSTILE_NEAR', secondsAgo: 12 };
	const blocks = Array.from({ length: 4_000 }, (_, i) => ({ blockId: 'minecraft:stone', x: i, y: 60, z: i, distance: i }));
	const { contentItems: [{ text }] } = toolResultContent({ state: 'SUCCEEDED', observation: { ...sample(), blocks, stoppedOrder } });
	const shown = JSON.parse(text);
	assert.equal(shown.truncated, true, 'the result was compacted');
	assert.deepEqual(shown.observation.stoppedOrder, stoppedOrder);
});

test('recovery replaces the legacy stoppedOrder view even when the ledger is enabled', async t => {
	const h = await harness(t, 'on', true);
	const started = await h.walk();
	await h.end(started.actionId, 'FAILED', 'HOSTILE_NEAR');
	await h.moveOn(GRACE_ORDERS);
	assert.equal(h.view().stoppedOrder, undefined);
});
