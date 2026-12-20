import assert from 'node:assert/strict';
import test from 'node:test';
import { GRACE_ORDERS, KEEP_MS, LATER_ORDERS, OrderLedger, sameOrder, stoppedBy } from '../src/order-ledger.mjs';

// The model moves on: n finished steps unrelated to anything stopped.
const moveOn = (ledger, n, goalRevision = 1) => { for (let i = 0; i < n; i++) ledger.end('a', ledger.begin('a', { goalRevision, verb: 'craft', target: { item: `other_${Math.random()}` }, why: 'x' }), { result: { state: 'SUCCEEDED' } }); };
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall, toolResultContent } from '../src/native-minecraft-tools.mjs';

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
	assert.equal(stoppedBy({ state: 'FAILED', reasonCode: 'WATER_AHEAD' }), null, 'a walk refused at water is a route to change, not a stop');
	assert.equal(stoppedBy({ state: 'FAILED', reasonCode: 'NO_ROUTE' }), null, 'a plain failure is the model\'s to read, not a stop');
	assert.equal(stoppedBy({ state: 'SUCCEEDED', reasonCode: 'ARRIVED' }), null);
});

test('the same order: one item, or a place within a few blocks', () => {
	assert.ok(sameOrder({ verb: 'obtain', target: { item: 'minecraft:iron_ingot', count: 3 } }, { verb: 'obtain', target: { item: 'iron_ingot', count: 5 } }));
	assert.ok(!sameOrder({ verb: 'obtain', target: { item: 'iron_ingot' } }, { verb: 'obtain', target: { item: 'cooked_beef' } }));
	assert.ok(sameOrder({ verb: 'travel_to', target: { x: 0, y: 64, z: 0 } }, { verb: 'travel_to', target: { x: 8, y: 66, z: 5 } }));
	assert.ok(!sameOrder({ verb: 'travel_to', target: { x: 0, y: 64, z: 0 } }, { verb: 'travel_to', target: { x: 40, y: 64, z: 0 } }));
	assert.ok(!sameOrder({ verb: 'travel_to', target: { x: 0, y: 64, z: 0 } }, { verb: 'dig_to', target: { x: 0, y: 64, z: 0 } }));
});

test('a stopped order is offered back once the model has moved on without it, until it names it again', () => {
	const time = clock();
	const ledger = new OrderLedger({ now: time.now });
	const walk = ledger.begin('a', { goalRevision: 1, verb: 'travel_to', target: { x: 100, y: 64, z: 0 }, why: 'to the drops' });
	assert.equal(ledger.stoppedOrder('a', 1), null, 'a running order is not offered');
	assert.equal(ledger.end('a', walk, { result: { state: 'FAILED', reasonCode: 'HOSTILE_NEAR' } }), 'stopped');
	assert.equal(ledger.stoppedOrder('a', 1), null, 'just stopped: the model usually takes it up itself');
	moveOn(ledger, GRACE_ORDERS - 1);
	assert.equal(ledger.stoppedOrder('a', 1), null);
	moveOn(ledger, 1);
	time.advance(30_000);
	assert.deepEqual(ledger.stoppedOrder('a', 1), { verb: 'travel_to', target: { x: 100, y: 64, z: 0 }, why: 'to the drops', stoppedBy: 'danger', reasonCode: 'HOSTILE_NEAR', secondsAgo: 30 });
	assert.equal(ledger.stoppedOrder('a', 2), null, 'another goal never sees it');
	ledger.begin('a', { goalRevision: 1, verb: 'travel_to', target: { x: 98, y: 64, z: 3 }, why: 'back to the drops' });
	assert.equal(ledger.stoppedOrder('a', 1), null, 'named again: taken up');
	assert.equal(ledger.entries('a')[0].status, 'taken_up');
});

test('own changes, plain failures, finished work and escapes are never offered', () => {
	const ledger = new OrderLedger({ now: clock().now });
	const dig = ledger.begin('a', { goalRevision: 1, verb: 'dig_to', target: { x: 0, y: 12, z: 0 }, why: 'down' });
	ledger.stopping('a', dig, 'model');
	assert.equal(ledger.end('a', dig, { result: { state: 'CANCELLED', reasonCode: 'CANCELLED' } }), 'changed');
	const walk = ledger.begin('a', { goalRevision: 1, verb: 'travel_to', target: { x: 50, y: 64, z: 0 }, why: 'walk' });
	assert.equal(ledger.end('a', walk, { result: { state: 'FAILED', reasonCode: 'NO_ROUTE' } }), 'failed');
	const iron = ledger.begin('a', { goalRevision: 1, verb: 'obtain', target: { item: 'iron_ingot', count: 3 }, why: 'iron' });
	assert.equal(ledger.end('a', iron, { result: { state: 'INTERRUPTED', reasonCode: 'DANGER', held: 3, asked: 3 } }), 'finished', 'already held what it asked for');
	assert.equal(ledger.begin('a', { goalRevision: 1, verb: 'escape', target: {}, why: 'out' }), null);
	moveOn(ledger, GRACE_ORDERS);
	assert.equal(ledger.stoppedOrder('a', 1), null);
});

test('an offer ends after KEEP_MS or LATER_ORDERS other steps, and the oldest goes first', () => {
	const time = clock();
	const ledger = new OrderLedger({ now: time.now });
	const stop = (verb, target) => ledger.end('a', ledger.begin('a', { goalRevision: 1, verb, target, why: verb }), { result: { state: 'INTERRUPTED', reasonCode: 'NIGHT', held: 1, asked: 4 } });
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

test('a death keeps the order for the next life; removal forgets it', () => {
	const ledger = new OrderLedger({ now: clock().now });
	const walk = ledger.begin('a', { goalRevision: 1, verb: 'travel_to', target: { x: 5, y: 64, z: 5 }, why: 'home' });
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

async function harness(t, ledger) {
	const before = process.env.MINEAGEN_ORDERS_LEDGER;
	if (ledger === undefined) delete process.env.MINEAGEN_ORDERS_LEDGER; else process.env.MINEAGEN_ORDERS_LEDGER = ledger;
	const commands = [];
	let n = 1;
	const runtime = new NativeToolRuntime({ registry: { get: () => record },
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

test('an oversized observe result keeps stoppedOrder when it is compacted', () => {
	const stoppedOrder = { verb: 'obtain', target: { item: 'iron_ingot', count: 3 }, stoppedBy: 'danger', reasonCode: 'HOSTILE_NEAR', secondsAgo: 12 };
	const blocks = Array.from({ length: 4_000 }, (_, i) => ({ blockId: 'minecraft:stone', x: i, y: 60, z: i, distance: i }));
	const { contentItems: [{ text }] } = toolResultContent({ state: 'SUCCEEDED', observation: { ...sample(), blocks, stoppedOrder } });
	const shown = JSON.parse(text);
	assert.equal(shown.truncated, true, 'the result was compacted');
	assert.deepEqual(shown.observation.stoppedOrder, stoppedOrder);
});
