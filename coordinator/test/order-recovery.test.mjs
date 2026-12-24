import assert from 'node:assert/strict';
import test from 'node:test';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { OrderRecovery } from '../src/order-recovery.mjs';
import { OrderLedger } from '../src/order-ledger.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { FakePlanner, RecordingGoalSupervisor, eventually, start, factToWireObservation, resolveNativeSteerInput } from './fixtures/dynamic-main-fixture.mjs';

const record = { agentId: 'agent-a', provider: 'codex', model: 'fixture', reasoningEffort: 'medium', goalRevision: 1, currentGoal: 'Reach the End' };
const itemId = 'minecraft:blaze_rod';
const shot = (count = 0, worldId = 'world') => ({ ready: true, observedAtEpochMs: Date.now(), world: { worldId, dimension: 'minecraft:overworld' },
	player: { x: 0, y: 64, z: 0, health: 20, foodLevel: 20 }, inventory: { items: count ? [{ itemId, count, slot: 0 }] : [] }, entities: [], blocks: [] });
const fight = { verb: 'fight_until', target: { mob: 'minecraft:blaze', untilItem: itemId, untilCount: 7 }, why: 'Make eyes' };
const walk = x => ({ verb: 'travel_to', target: { x, y: 64, z: 0 }, why: 'Find the village' });
const rodsWalk = { ...walk(30), why: 'Collect rods for eyes', until: 'has:minecraft:blaze_rod*7' };
const { agentId } = record;

async function harness(options, owner = record) {
	const recovery = new OrderRecovery(options), ledger = new OrderLedger();
	ledger.recovery = recovery;
	recovery.observe(owner, shot());
	await recovery.flush();
	const begin = order => ledger.beginStep(agentId, { ...order, goalRevision: owner.goalRevision });
	const ended = (order, result = { state: 'FAILED', reasonCode: 'HOSTILE_NEAR' }) => ledger.called(agentId, begin(order), result, false);
	const reserve = (count, next = owner) => {
		const sample = shot(count);
		recovery.observe(next, sample);
		return recovery.reserve(next, sample);
	};
	return { recovery, ledger, begin, ended, reserve };
}

test('five identically worded endings survive a rejected delivery, out-of-order acceptance and a stale callback', async () => {
	const { ended, reserve } = await harness();
	for (let i = 1; i <= 5; i++) ended(walk(i));
	const a = reserve(), b = reserve();
	assert.deepEqual(a.payload.outcomes.map(row => row.target.x), [1, 2, 3, 4]);
	assert.equal(b.payload.outcomes[0].target.x, 5);
	assert.equal(new Set([...a.payload.outcomes, ...b.payload.outcomes].map(row => row.id)).size, 5);
	assert.equal(reserve(), null);
	b.settle(true);
	a.settle(false);
	const retry = reserve();
	assert.deepEqual(retry.payload, a.payload);
	a.settle(true);
	retry.settle(false);
	const final = reserve();
	assert.deepEqual(final.payload, retry.payload);
	final.settle(true);
	assert.equal(reserve(), null);
});

test('current inventory can disprove a successful action or resolve an interrupted one without replaying it', async () => {
	const { ended, reserve, recovery } = await harness();
	ended(fight, { state: 'SUCCEEDED', reasonCode: 'UNTIL_COUNT_REACHED' });
	assert.equal(recovery.reserve(record, shot()), null, 'pre-action sample');
	const short = reserve(1);
	assert.deepEqual(short.payload.outcomes[0].inventory, { status: 'short', held: 1, asked: 7, item: itemId });
	assert.equal(short.payload.outcomes[0].reconsider, true);
	short.settle(true);
	ended(fight);
	const enough = reserve(7).payload.outcomes[0];
	assert.equal(enough.stoppedBy, 'danger');
	assert.equal(enough.inventory.status, 'met');
	assert.equal(enough.reconsider, false);
});

test('refusal, explicit cancellation, reissue and repeated terminal receipts are distinct', async () => {
	const { ended, begin, reserve, ledger } = await harness();
	ended(walk(1), { state: 'NOT_STARTED' });
	const id = begin(walk(2));
	ledger.stopping(agentId, id, 'model');
	ledger.end(agentId, id, { result: { state: 'CANCELLED' } });
	ledger.end(agentId, id, { result: { state: 'FAILED' } });
	assert.equal(reserve(), null);
	ended(walk(3));
	ended(walk(4));
	ledger.admit(agentId, begin(walk(3)));
	assert.deepEqual(reserve().payload.outcomes.map(row => row.reconsider), [false, true]);
});

test('a pause carries running work as unknown across resume, stale receipts and a dead sample', async () => {
	const { begin, reserve, recovery, ledger } = await harness();
	const id = begin(fight);
	ledger.admit(agentId, id, 'fight1');
	recovery.dispose(agentId, 'goal_stop', { ...record, goalRevision: 2 });
	const resumed = { ...record, goalRevision: 3 };
	recovery.dispose(agentId, 'goal_resume', resumed);
	ledger.end(agentId, id, { result: { state: 'SUCCEEDED' } });
	assert.equal(recovery.reserve(resumed, { ...shot(), player: { dead: true } }), null);
	const [row] = reserve(2, resumed).payload.outcomes;
	assert.equal(row.actionId, 'fight1');
	assert.equal(row.state, 'UNKNOWN');
	assert.equal(row.inventory.held, 2);
	assert.equal(row.reconsider, true);
});

test('a different world, a replacement with the same wording, and removal all fence late endings', async () => {
	for (const reason of ['world', 'goal_replace', 'agent_removed']) {
		const { begin, ended, recovery, ledger, reserve } = await harness();
		ended(walk(1));
		const id = begin(walk(2));
		if (reason === 'world') recovery.observe(record, shot(0, 'another'));
		else recovery.dispose(agentId, reason);
		ledger.end(agentId, id, { result: { state: 'CANCELLED' } });
		assert.equal(reserve(), null);
	}
});

test('restart retains unaccepted endings and unknown running work, then drains accepted ones to disk', async t => {
	const directory = await mkdtemp(join(tmpdir(), 'order-'));
	t.after(() => rm(directory, { recursive: true, force: true }));
	const first = await harness({ directory });
	first.ended(walk(42));
	const old = first.reserve();
	first.begin(fight);
	await first.recovery.flush();
	const second = await harness({ directory });
	const message = second.reserve(3);
	assert.equal(message.payload.outcomes[0].id, old.payload.outcomes[0].id);
	assert.equal(message.payload.outcomes[1].stoppedBy, 'restart');
	assert.equal(message.payload.outcomes[1].inventory.held, 3);
	message.settle(true);
	await second.recovery.flush();
	const third = await harness({ directory });
	assert.equal(third.reserve(), null);
});

test('a real background step checks its terminal action against a subsequent raw inventory', async t => {
	const sent = [];
	const runtime = new NativeToolRuntime({ orderRecovery: true, bridge: { send: async type => sent.push(type) }, registry: { get: () => record } });
	t.after(() => runtime.disposeAll());
	runtime.updateObservation(record, shot(), { eventSequence: 1 });
	const result = await runtime.execute({ agentId, goalRevision: 1, turnId: 'turn', callId: 'call', tool: normalizeMinecraftToolCall('do_step', fight) }, record);
	assert.equal(result.state, 'RUNNING');
	assert.equal(runtime.reserveOrders(record), null);
	runtime.onActionResult(record, { actionId: result.actionId, goalRevision: 1, state: 'SUCCEEDED', reasonCode: 'UNTIL_COUNT_REACHED', executionStarted: true });
	await new Promise(resolve => setImmediate(resolve));
	assert.equal(runtime.reserveOrders(record), null);
	runtime.updateObservation(record, shot(1), { eventSequence: 2 });
	const [row] = runtime.reserveOrders(record).payload.outcomes;
	assert.equal(row.actionId, result.actionId);
	assert.equal(row.inventory.status, 'short');
	assert.equal(row.why, 'Make eyes');
	assert.equal(sent.filter(type => type === 'action_command').length, 1);
});

for (const [order, state, reasonCode] of [[walk(90), 'FAILED', 'HOSTILE_NEAR'], [rodsWalk, 'SUCCEEDED', 'ARRIVED']])
test(`production coordinator retries a rejected steer after ${reasonCode} without repeating the walk`, async () => {
	const registry = new AgentRegistry(), planner = new FakePlanner(registry), attempts = [], events = [];
	let release, started;
	const gate = new Promise(resolve => { release = resolve; });
	planner.requestNativeTurn = async request => {
		started = await request.executeTool({ agentId, goalRevision: 1, turnId: 'turn', callId: 'call', tool: normalizeMinecraftToolCall('do_step', order) });
		await gate;
		return { toolCalls: 1 };
	};
	planner.steerNativeTurn = async request => {
		await resolveNativeSteerInput(request);
		const payload = JSON.parse(request.input.split('\n')[1]);
		attempts.push(payload.orderRecovery);
		if (attempts.length === 1) throw Object.assign(new Error('rejected'), { code: 'STEER_REJECTED' });
		return { turnId: 'turn' };
	};
	const run = await start({ registry, planner, env: {}, goalSupervisor: new RecordingGoalSupervisor(),
		traceWriter: { write(event, fields) { events.push({ event, ...fields }); } },
		config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
	const observe = (sequence, actionId) => {
		const wire = factToWireObservation({ inventory: shot(3).inventory }, 1, sequence, false, 1000 + sequence);
		// Arrival alone need not wake the agent. A later unrelated failure provides the next eligible input.
		if (actionId) wire.lastResult = { present: true, actionId: order === rodsWalk ? 'other-' + sequence : actionId, actionType: 'travel_to', state: 'FAILED', reasonCode: 'HOSTILE_NEAR', message: 'Stopped' };
		run.bridge.emit('observation', { agentId, payload: wire });
	};
	try {
		run.bridge.emit('goal_control', { agentId, payload: { operation: 'start', goalRevision: 1, goal: record.currentGoal } });
		observe(1);
		await eventually(() => started !== undefined);
		run.bridge.emit('action_result', { agentId, payload: { goalRevision: 1, actionId: started.actionId, state, reasonCode, executionStarted: true, eventSequence: 2 } });
		await eventually(() => events.some(e => e.event === 'order_recovery_ended'));
		observe(3, started.actionId);
		await eventually(() => attempts.length === 1);
		assert.equal(attempts[0]?.outcomes[0].target.x, order.target.x);
		if (order === rodsWalk) {
			assert.equal(attempts[0].outcomes[0].reconsider, true);
			assert.equal(attempts[0].outcomes[0].inventory.held, 3);
		}
		await eventually(() => events.some(e => e.event === 'order_recovery_delivery' && !e.accepted));
		observe(4, started.actionId);
		await eventually(() => attempts.length === 2);
		assert.deepEqual(attempts[1], attempts[0]);
		await eventually(() => events.some(e => e.event === 'order_recovery_delivery' && e.accepted));
		observe(5, 'another');
		await eventually(() => attempts.length === 3);
		assert.equal(attempts[2], undefined);
		assert.equal(run.bridge.sent.filter(row => row.type === 'action_command').length, 1);
	} finally { release(); await run.coordinator.stop(); }
});

test('a delayed inventory from before the terminal action cannot settle the count', async () => {
	const recovery = new OrderRecovery();
	const sample = (count, at, sequence) => {
		const observation = { ...shot(count), observedAtEpochMs: at };
		recovery.observe(record, observation, sequence);
		return recovery.reserve(record, observation);
	};
	sample(0, 100, 1);
	await recovery.flush();
	recovery.begin(agentId, { ...fight, id: 1, goalRevision: 1 });
	const result = { state: 'FAILED', actionId: 'body', reasonCode: 'DANGER', eventSequence: 5, observedAtEpochMs: 500 };
	recovery.receipt(record, result, 'danger');
	recovery.end(agentId, 1, { result, by: 'danger' });
	assert.equal(sample(7, 400, 3), null);
	assert.equal(sample(7, 500, 4), null);
	assert.equal(sample(7, 450, 6), null);
	assert.equal(sample(7, 300, 2), null);
	const row = sample(2, 600, 7).payload.outcomes[0];
	assert.equal(row.inventory.held, 2);
	assert.equal(row.reconsider, true);
});

test('an interrupted coordinate in another dimension is history only', async () => {
	const { recovery, ended } = await harness();
	const nether = shot();
	nether.world.dimension = 'minecraft:the_nether';
	recovery.observe(record, nether);
	ended(walk(500));
	const home = shot();
	recovery.observe(record, home);
	const row = recovery.reserve(record, home).payload.outcomes[0];
	assert.equal(row.dimension, nether.world.dimension);
	assert.equal(row.otherDimension, true);
	assert.equal(row.target, undefined);
	assert.equal(row.reconsider, false);
});

test('routine updates in lava, fire, suffocation or immediate danger keep the message owed', async () => {
	const { recovery, ended, reserve } = await harness();
	ended(walk(30));
	for (const hazard of [{ inLava: true }, { onFire: true }, { suffocating: true }, { air: 0 }, { threats: [{ signals: ['imminent'] }] }]) {
		const observation = shot();
		Object.assign(observation.player, hazard);
		recovery.observe(record, observation);
		assert.equal(recovery.reserve(record, observation), null);
	}
	assert.equal(reserve().payload.outcomes[0].target.x, 30);
});

for (const accepted of [true, false]) test(`an uncertain send gets a corrected ending, first delivery accepted=${accepted}`, async t => {
	const commands = [];
	const runtime = new NativeToolRuntime({ orderRecovery: true, bridge: { send: async (type, _, payload) => {
		if (type === 'action_command') { commands.push(payload); throw new Error('lost after send'); }
	} } });
	t.after(() => runtime.disposeAll());
	const observe = eventSequence => runtime.updateObservation(record, shot(), { eventSequence });
	observe(1);
	await assert.rejects(runtime.execute({ agentId, goalRevision: 1, turnId: 'turn', callId: 'call', tool: normalizeMinecraftToolCall('do_step', walk(40)) }, record), /lost after send/);
	observe(2);
	const before = runtime.reserveOrders(record);
	assert.equal(before.payload.outcomes[0].state, 'UNKNOWN');
	if (accepted) before.settle(true);
	const receipt = { goalRevision: 1, actionId: commands[0].actionId, state: 'SUCCEEDED', reasonCode: 'ARRIVED', eventSequence: 3 };
	assert.equal(runtime.onActionResult(record, receipt), true);
	assert.equal(runtime.onActionResult(record, receipt), false);
	before.settle(true);
	observe(4);
	const after = runtime.reserveOrders(record);
	assert.equal(after.payload.outcomes[0].id, before.payload.outcomes[0].id);
	assert.equal(after.payload.outcomes[0].state, 'SUCCEEDED');
	assert.equal(after.payload.outcomes[0].reconsider, false);
	after.settle(true);
	assert.equal(runtime.reserveOrders(record), null);
	assert.equal(commands.length, 1);
});

test('an overflowing queue reports omitted orders and keeps 32 distinct outcomes', async () => {
	const { ended, reserve } = await harness();
	for (let i = 0; i < 34; i++) ended(walk(i));
	const first = reserve();
	assert.equal(first.payload.earlierOutcomesLost, 2);
	first.settle(true);
	const ids = new Set(first.payload.outcomes.map(row => row.id));
	for (let i = 0; i < 7; i++) {
		const next = reserve();
		assert.equal(next.payload.earlierOutcomesLost, undefined);
		for (const row of next.payload.outcomes) ids.add(row.id);
		next.settle(true);
	}
	assert.equal(ids.size, 32);
	assert.equal(reserve(), null);
});

test('resume before the first live observation of a restarted coordinator keeps a paused goal', async t => {
	const directory = await mkdtemp(join(tmpdir(), 'order-'));
	t.after(() => rm(directory, { recursive: true, force: true }));
	const first = await harness({ directory });
	first.ended(walk(45));
	const paused = { ...record, goalRevision: 2 }, resumed = { ...record, goalRevision: 3 };
	first.recovery.dispose(agentId, 'goal_stop', paused, record);
	await first.recovery.flush();
	const second = new OrderRecovery({ directory });
	second.dispose(agentId, 'goal_resume', resumed, paused);
	const sample = shot();
	second.observe(resumed, sample);
	await second.flush();
	assert.equal(second.reserve(resumed, sample).payload.outcomes[0].target.x, 45);
});

test('a foreground obtain shows its confirmed total in the tool reply with recovery enabled only', async t => {
	for (const orderRecovery of [false, true]) {
		let sequence = 1;
		const runtime = new NativeToolRuntime({ orderRecovery, bridge: { send: async () => assert.fail('already held') },
			requestObservation: async () => ({ observation: shot(7), eventSequence: ++sequence }), registry: { get: () => record } });
		t.after(() => runtime.disposeAll());
		runtime.updateObservation(record, shot(7), { eventSequence: 1 });
		const tool = normalizeMinecraftToolCall('do_step', { verb: 'obtain', why: 'Make eyes', target: { item: 'blaze_rod', count: 7 } });
		const result = await runtime.execute({ agentId, goalRevision: 1, turnId: 'turn', callId: 'call', tool }, record);
		assert.equal(result.state, 'SUCCEEDED', JSON.stringify(result));
		assert.deepEqual(result.step.inventory, orderRecovery ? { status: 'met', item: itemId, asked: 7, held: 7 } : undefined);
	}
});

test('the plan can turn a direct attack into a counted fight after normalization', async t => {
	const targetId = '11111111-1111-4111-8111-111111111111';
	const commands = [];
	const runtime = new NativeToolRuntime({ orderRecovery: true, planNeeds: () => [{ id: itemId, have: 0, need: 7, step: 'rods' }],
		bridge: { send: async (type, _, payload) => { if (type === 'action_command') commands.push(payload); } } });
	t.after(() => runtime.disposeAll());
	runtime.updateObservation(record, { ...shot(), entities: [{ uuid: targetId, type: 'minecraft:blaze', distance: 5 }] }, { eventSequence: 1 });
	const tool = { kind: 'start_action', actionType: 'fight_target', arguments: { targetId, timeoutMs: 15000 } };
	const result = await runtime.execute({ agentId, goalRevision: 1, turnId: 'turn', callId: 'call', tool }, record);
	assert.equal(commands.length, 1);
	runtime.onActionResult(record, { actionId: result.actionId, state: 'FAILED', reasonCode: 'DANGER', eventSequence: 2 });
	await new Promise(resolve => setImmediate(resolve));
	runtime.updateObservation(record, shot(3), { eventSequence: 3 });
	const [row] = runtime.reserveOrders(record).payload.outcomes;
	assert.deepEqual(row.inventory, { status: 'short', item: itemId, held: 3, asked: 7 });
	assert.equal(row.reconsider, true);
});

test('the coordinator carries a paused fight into the next live turn and drops it on replacement', async () => {
	for (const operation of ['resume', 'replace']) {
		const registry = new AgentRegistry(), planner = new FakePlanner(registry), deliveries = [];
		let started;
		planner.requestNativeTurn = async request => {
			deliveries.push(JSON.parse(request.input.split('\n')[1]));
			if (request.goalRevision === 1) started = await request.executeTool({
				agentId, goalRevision: 1, turnId: 'first', callId: 'fight', tool: normalizeMinecraftToolCall('do_step', fight),
			});
			return { toolCalls: request.goalRevision === 1 ? 1 : 0 };
		};
		const run = await start({ registry, planner, env: {}, goalSupervisor: new RecordingGoalSupervisor(),
			config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
		const control = (operation, goalRevision, goal) => run.bridge.emit('goal_control', { agentId, payload: { operation, goalRevision, ...(goal ? { goal } : {}) } });
		const observe = revision => run.bridge.emit('observation', { agentId, payload: factToWireObservation({ inventory: shot(revision).inventory }, revision, revision, false, 1000 + revision) });
		try {
			control('start', 1, record.currentGoal);
			observe(1);
			await eventually(() => started !== undefined);
			control('stop', 2);
			await eventually(() => registry.get(agentId).goalRevision === 2);
			control(operation, 3, operation === 'replace' ? record.currentGoal : null);
			await eventually(() => registry.get(agentId).goalRevision === 3);
			observe(3);
			await eventually(() => deliveries.length === 2);
			const message = deliveries[1].orderRecovery;
			if (operation === 'replace') assert.equal(message, undefined);
			else {
				assert.equal(message.outcomes.length, 1);
				const [row] = message.outcomes;
				assert.equal(row.actionId, started.actionId);
				assert.equal(row.state, 'UNKNOWN');
				assert.equal(row.inventory.held, 3);
				assert.equal(row.inventory.asked, 7);
				assert.equal(row.reconsider, true);
			}
			assert.equal(run.bridge.sent.filter(row => row.type === 'action_command').length, 1);
		} finally { await run.coordinator.stop(); }
	}
});

test('a successful walk is still short until a complete bag proves otherwise, including after restart and a detour', async t => {
	const directory = await mkdtemp(join(tmpdir(), 'order-'));
	t.after(() => rm(directory, { recursive: true, force: true }));
	const first = await harness({ directory });
	first.ended(rodsWalk, { state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
	const partial = { ...shot(7), partial: true };
	first.recovery.observe(record, partial);
	assert.equal(first.recovery.reserve(record, partial), null);
	const delivery = first.reserve(3);
	assert.equal(delivery.payload.outcomes[0].reconsider, true);
	delivery.settle(true);
	assert.equal(first.reserve(3), null);
	await first.recovery.flush();
	const second = await harness({ directory });
	assert.equal(second.reserve(3), null);
	second.recovery.interrupt(record, { actionId: 'food' });
	second.recovery.receipt(record, { actionId: 'food', state: 'SUCCEEDED' });
	const again = second.reserve(5);
	assert.equal(again.payload.outcomes[0].inventory.held, 5);
	assert.equal(again.payload.outcomes[0].reminder, true);
	again.settle(true);
	assert.equal(second.reserve(7), null);
	second.recovery.interrupt(record, { actionId: 'shield' });
	second.recovery.receipt(record, { actionId: 'shield', state: 'SUCCEEDED' });
	assert.equal(second.reserve(0), null, 'spending the rods does not reopen a satisfied purpose');
	second.ended(rodsWalk, { state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
	assert.equal(second.reserve(7), null);
	assert.equal(second.reserve(0), null);
	await second.recovery.flush();
});

test('a real walk interrupted by eating and then fighting waits for a safe post-fight bag across restart', async t => {
	const directory = await mkdtemp(join(tmpdir(), 'order-'));
	t.after(() => rm(directory, { recursive: true, force: true }));
	const commands = [], cancels = [];
	const runtime = new NativeToolRuntime({ orderRecovery: true, orderDirectory: directory, registry: { get: () => record },
		bridge: { send(type, _, payload) {
			if (type === 'action_command') commands.push(payload);
			if (type === 'action_cancel') cancels.push(payload);
		} } });
	t.after(() => runtime.disposeAll());
	const observe = (eventSequence, count = 3, danger = false) => {
		const sample = shot(count);
		sample.player.inLava = danger;
		sample.inventory.items.push({ itemId: 'minecraft:bread', slot: 1, count: 1, tags: ['#c:foods'] });
		runtime.updateObservation(record, sample, { eventSequence });
	};
	const call = (callId, tool) => runtime.execute({ agentId, goalRevision: 1, turnId: 'turn', callId, tool }, record);
	observe(1);
	await runtime.ordersReady(record);
	const walkResult = await call('walk', normalizeMinecraftToolCall('do_step', rodsWalk));
	const replace = async (previous, actionType, args, eventSequence) => {
		const pending = call(actionType, { kind: 'replace_action', actionId: previous.actionId, goalRevision: 1, actionType, arguments: args });
		await eventually(() => cancels.at(-1)?.actionId === previous.actionId);
		runtime.onActionResult(record, { actionId: previous.actionId, state: 'CANCELLED', reasonCode: 'ACTION_CANCELLED', eventSequence });
		await eventually(() => commands.at(-1)?.actionType === actionType);
		observe(eventSequence + 1);
		assert.equal(runtime.reserveOrders(record), null);
		runtime.interruptBlockingTool(agentId);
		assert.equal((await pending).state, 'RUNNING');
		return commands.at(-1);
	};
	const food = await replace(walkResult, 'use_item', { durationMs: 2000, expectedItemId: 'minecraft:bread' }, 2);
	const combat = await replace(food, 'fight_target', { targetId: '11111111-1111-4111-8111-111111111111', timeoutMs: 5000 }, 4);
	runtime.onActionResult(record, { actionId: combat.actionId, state: 'SUCCEEDED', reasonCode: 'TARGET_KILLED', eventSequence: 7 });
	observe(6, 7);
	assert.equal(runtime.reserveOrders(record), null);
	observe(8, 3, true);
	assert.equal(runtime.reserveOrders(record), null);
	await runtime.disposeAll();
	const second = await harness({ directory });
	const offer = second.reserve(4);
	assert.equal(offer.payload.outcomes.length, 1);
	const [row] = offer.payload.outcomes;
	assert.equal(row.actionId, walkResult.actionId);
	assert.equal(row.why, rodsWalk.why);
	assert.equal(row.inventory.held, 4);
	assert.equal(row.reconsider, true);
	offer.settle(false);
	assert.equal(second.reserve(7), null);
	assert.equal(second.reserve(2), null);
	assert.equal(commands.length, 3);
	await second.recovery.flush();
});

test('late acceptance cannot revive an already satisfied walk or carry a shortage into a replacement goal', async () => {
	for (const change of ['met', 'replace', 'world', 'dimension']) {
		const { recovery, ended, reserve } = await harness();
		ended(rodsWalk, { state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
		const pending = reserve(3);
		if (change === 'replace') recovery.dispose(agentId, 'goal_replace');
		else {
			const sample = shot(change === 'met' ? 7 : 3, change === 'world' ? 'another' : 'world');
			if (change === 'dimension') sample.world.dimension = 'minecraft:the_nether';
			recovery.observe(record, sample);
		}
		pending.settle(true);
		assert.equal(reserve(0), null);
		recovery.interrupt(record, { actionId: 'fight' });
		recovery.receipt(record, { actionId: 'fight', state: 'SUCCEEDED' });
		assert.equal(reserve(0), null, change);
	}
});

test('selection for a meal is temporary, using an unrelated item or setting a new destination is not', () => {
	const recovery = new OrderRecovery();
	const select = { actionType: 'select_item' }, use = { actionType: 'use_item' }, walk = { actionType: 'travel_to' };
	assert.equal(recovery.replacementCause({ actions: [select, use] }, () => true), 'temporary');
	assert.equal(recovery.replacementCause(use, () => false), 'model');
	assert.equal(recovery.replacementCause({ actions: [walk, use] }, () => true), 'model');
	assert.equal(recovery.replacementCause(walk), 'model');
});

test('a fight started during delivery cannot let the old acknowledgement consume the new reminder', async () => {
	const { recovery, ended, reserve } = await harness();
	ended(rodsWalk, { state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
	const delivery = reserve(2);
	recovery.interrupt(record, { actionId: 'fight' });
	delivery.settle(true);
	recovery.receipt(record, { actionId: 'fight', state: 'SUCCEEDED' });
	const reminder = reserve(4);
	assert.equal(reminder.payload.outcomes[0].inventory.held, 4);
	reminder.settle(true);
	assert.equal(reserve(4), null);
});

test('a real interrupted walk gets two safe chances to continue after acknowledgement, with no automatic command', async t => {
	const sent = [];
	const runtime = new NativeToolRuntime({ orderRecovery: true, bridge: { send: async type => sent.push(type) }, registry: { get: () => record } });
	t.after(() => runtime.disposeAll());
	const start = Date.now();
	let eventSequence = 0;
	const update = (ms, count = 2, extra = {}) => {
		runtime.updateObservation(record, { ...shot(count), observedAtEpochMs: start + ms, ...extra }, { eventSequence: ++eventSequence });
		return runtime.reserveOrders(record);
	};
	update(0);
	await runtime.ordersReady(record);
	const result = await runtime.execute({ agentId, goalRevision: 1, turnId: 'turn', callId: 'walk', tool: normalizeMinecraftToolCall('do_step', rodsWalk) }, record);
	assert.equal(result.state, 'RUNNING');
	runtime.onActionResult(record, { actionId: result.actionId, goalRevision: 1, state: 'CANCELLED', reasonCode: 'DANGER', executionStarted: true, eventSequence: ++eventSequence });
	await new Promise(resolve => setImmediate(resolve));
	const initial = update(100);
	initial.settle(true);
	assert.equal(update(15099), null);
	assert.equal(update(15100, 2, { player: { ...shot().player, inLava: true } }), null);
	assert.equal(update(15101, 2, { currentAction: { active: true } }), null);
	assert.equal(update(15102, 2, { partial: true }), null);
	const retry = update(15103);
	assert.ok(retry, 'a safe idle body still needs the rods');
	const [row] = retry.payload.outcomes;
	assert.equal(row.id, initial.payload.outcomes[0].id);
	assert.equal(row.reminder, true);
	assert.deepEqual(normalizeMinecraftToolCall('do_step', row.suggestedStep), normalizeMinecraftToolCall('do_step', rodsWalk));
	assert.equal(update(15104), null);
	retry.settle(false);
	const resent = update(15105);
	assert.deepEqual(resent.payload, retry.payload);
	resent.settle(true);
	assert.equal(update(60104), null);
	update(60105).settle(true);
	assert.equal(update(200000), null);
	assert.equal(sent.filter(type => type === 'action_command').length, 1);
});

test('a short arrival wakes from an idle sample, preserves its allowance across restarts and never repeats the destination', async t => {
	const directory = await mkdtemp(join(tmpdir(), 'order-'));
	t.after(() => rm(directory, { recursive: true, force: true }));
	const start = Date.now() + 1000;
	const first = await harness({ directory });
	first.ended(rodsWalk, { state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
	const check = (recovery, elapsed, count, expected) => {
		const observation = { ...shot(count), observedAtEpochMs: start + elapsed };
		recovery.observe(record, observation);
		assert.equal(recovery.needsContinuation(record, observation), expected);
		const delivery = recovery.reserve(record, observation);
		assert.equal(Boolean(delivery), expected);
		if (!expected) return;
		assert.equal(recovery.needsContinuation(record, observation), false);
		const [row] = delivery.payload.outcomes;
		assert.equal(row.suggestedStep, undefined);
		assert.equal(row.inventory.held, count);
		delivery.settle(true);
	};
	check(first.recovery, 0, 3, true);
	await first.recovery.flush();
	const second = await harness({ directory });
	check(second.recovery, 4999, 4, false);
	check(second.recovery, 5000, 4, true);
	await second.recovery.flush();
	const third = await harness({ directory });
	check(third.recovery, 49999, 3, false);
	check(third.recovery, 50000, 4, true);
	await third.recovery.flush();
	const fourth = await harness({ directory });
	check(fourth.recovery, 200000, 5, false);
	await fourth.recovery.flush();
});

test('a stopped trip stays retired after a full bag or a new admitted step, even with a late acknowledgement and restart', async t => {
	for (const change of ['met', 'superseded']) {
		const directory = await mkdtemp(join(tmpdir(), 'order-'));
		t.after(() => rm(directory, { recursive: true, force: true }));
		const first = await harness({ directory });
		first.ended(rodsWalk, { state: 'CANCELLED', reasonCode: 'DANGER' });
		const pending = first.reserve(3);
		if (change === 'met') {
			first.recovery.observe(record, shot(7));
			first.recovery.observe(record, shot(0));
		} else first.ended(walk(10), { state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
		pending.settle(true);
		await first.recovery.flush();
		const second = await harness({ directory });
		const later = { ...shot(0), observedAtEpochMs: Date.now() + 60000 };
		second.recovery.observe(record, later);
		assert.equal(second.recovery.needsContinuation(record, later), false, change);
		assert.equal(second.recovery.reserve(record, later)?.payload.outcomes.some(row => row.reconsider) ?? false, false);
		await second.recovery.flush();
	}
});

test('an interrupted uncounted walk gets one inspection reminder and no replay proposal', async () => {
	const { recovery, ended, reserve } = await harness();
	ended(walk(30));
	reserve().settle(true);
	const later = { ...shot(), observedAtEpochMs: Date.now() + 60000 };
	recovery.observe(record, later);
	assert.equal(recovery.needsContinuation(record, later), true);
	const delivery = recovery.reserve(record, later);
	assert.equal(delivery.payload.outcomes[0].suggestedStep, undefined);
	delivery.settle(true);
	const last = { ...later, observedAtEpochMs: later.observedAtEpochMs + 60000 };
	recovery.observe(record, last);
	assert.equal(recovery.needsContinuation(record, last), false);
});

test('an unchanged heartbeat wakes an idle coordinator again and the planner can choose the proposed walk', async () => {
	const registry = new AgentRegistry(), planner = new FakePlanner(registry), turns = [], events = [];
	const actions = [];
	planner.requestNativeTurn = async request => {
		const { orderRecovery } = JSON.parse(request.input.split('\n')[1]);
		turns.push(orderRecovery);
		if (turns.length === 2) return { toolCalls: 0 }; // Acknowledgement without progress.
		const args = turns.length === 1 ? { ...rodsWalk, target: { ...rodsWalk.target, tolerance: 1 } } : turns.length === 3 ? orderRecovery?.outcomes[0].suggestedStep : null;
		if (!args) return { toolCalls: 0 };
		const tool = normalizeMinecraftToolCall('do_step', args);
		actions.push(await request.executeTool({ agentId, goalRevision: 1, turnId: 'turn-' + turns.length, callId: 'walk-' + turns.length, tool }));
		return { toolCalls: 1 };
	};
	const run = await start({ registry, planner, env: {}, goalSupervisor: new RecordingGoalSupervisor(),
		traceWriter: { write(event, fields) { events.push({ event, ...fields }); } },
		config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
	const observe = (sequence, at) => run.bridge.emit('observation', { agentId, payload: factToWireObservation({ inventory: shot(3).inventory }, 1, sequence, false, at) });
	const completed = () => events.filter(e => e.event === 'native_turn_completed');
	try {
		run.bridge.emit('goal_control', { agentId, payload: { operation: 'start', goalRevision: 1, goal: record.currentGoal } });
		observe(1, 1000);
		await eventually(() => completed().length === 1);
		assert.equal(actions[0].state, 'RUNNING');
		run.bridge.emit('action_result', { agentId, payload: { goalRevision: 1, actionId: actions[0].actionId,
			state: 'CANCELLED', reasonCode: 'DANGER', executionStarted: true, eventSequence: 2 } });
		await eventually(() => events.some(e => e.event === 'order_recovery_ended'));
		observe(3, 2000);
		await eventually(() => completed().length === 2);
		assert.equal(completed()[1].trigger, 'order_continuation');
		assert.equal(turns[1].outcomes[0].inventory.held, 3);
		assert.equal(actions.length, 1);
		observe(4, 17000);
		await eventually(() => completed().length === 3);
		assert.equal(completed()[2].trigger, 'order_continuation');
		assert.equal(turns[2].outcomes[0].reminder, true);
		assert.equal(turns[2].outcomes[0].suggestedStep.target.tolerance, 1);
		assert.equal(actions[1].state, 'RUNNING');
		assert.notEqual(actions[1].actionId, actions[0].actionId);
		assert.equal(run.bridge.sent.filter(row => row.type === 'action_command').length, 2);
	} finally { await run.coordinator.stop(); }
});

test('rejected continuation inputs back off, then wait for an independent wake', async () => {
	const { recovery, ended } = await harness();
	ended(rodsWalk, { state: 'SUCCEEDED', reasonCode: 'ARRIVED' });
	const start = Date.now();
	for (const [elapsed, due] of [[0, true], [1000, false], [15000, true], [59000, false], [60000, true], [300000, false]]) {
		const sample = { ...shot(3), observedAtEpochMs: start + elapsed };
		recovery.observe(record, sample);
		assert.equal(recovery.needsContinuation(record, sample), due, String(elapsed));
		if (due) recovery.reserve(record, sample).settle(false);
		if (elapsed === 300000) recovery.reserve(record, sample).settle(true);
	}
});

test('a backlog cannot hide the latest shortage, and a nearby destination is never proposed again', async () => {
	const { ended, recovery } = await harness();
	for (let i = 0; i < 5; i++) ended(walk(i));
	ended({ ...rodsWalk, target: { ...rodsWalk.target, tolerance: 1 } }, { state: 'CANCELLED', reasonCode: 'DANGER' });
	const near = shot(3);
	near.player.x = 29;
	recovery.observe(record, near);
	assert.equal(recovery.needsContinuation(record, near), true);
	const { outcomes } = recovery.reserve(record, near).payload;
	assert.equal(outcomes.length, 4);
	assert.equal(outcomes[0].inventory.held, 3);
	assert.equal(outcomes[0].suggestedStep, undefined);
});

test('a walk stopped before dispatch by retreat cannot replace an interrupted rod trip', async t => {
	const { ReflexBook } = await import('../src/reflexes.mjs');
	const sent = [];
	const runtime = new NativeToolRuntime({ orderRecovery: true, reflexBook: new ReflexBook({ instincts: true }),
		bridge: { send: async (type, id, payload) => sent.push({ type, payload }) }, registry: { get: () => record } });
	t.after(() => runtime.disposeAll());
	const start = Date.now();
	let sequence = 0;
	const sample = (time, danger = false, count = 2) => runtime.updateObservation(record, {
		...shot(count), observedAtEpochMs: start + time, player: { ...shot().player, yaw: 0, health: danger ? 9 : 20,
			threats: danger ? [{ type: 'minecraft:zombie', targeting: true, distance: 4, bearing: 0 }] : [] },
	}, { eventSequence: ++sequence });
	const run = (callId, args) => runtime.execute({ ...record, turnId: callId, callId, tool: normalizeMinecraftToolCall('do_step', args) }, record);
	sample(0);
	await runtime.ordersReady(record);
	const trip = await run('trip', rodsWalk);
	runtime.onActionResult(record, { actionId: trip.actionId, goalRevision: 1, state: 'CANCELLED', reasonCode: 'DANGER',
		executionStarted: true, physicalAttempted: true, eventSequence: ++sequence });
	await new Promise(resolve => setImmediate(resolve));
	sample(100);
	const first = runtime.reserveOrders(record);
	first.settle(true);
	sample(200, true);
	const refusal = await run('inward', { ...walk(0), target: { x: 0, y: 64, z: 4 } });
	assert.equal(refusal.reasonCode, 'RETREAT_RECOVERY');
	sample(500);
	assert.equal(runtime.reserveOrders(record), null);
	sample(16100);
	const reminder = runtime.reserveOrders(record);
	const [row] = reminder.payload.outcomes;
	assert.equal(row.id, first.payload.outcomes[0].id);
	assert.equal(row.inventory.held, 2);
	assert.equal(row.inventory.asked, 7);
	assert.equal(row.suggestedStep.target.x, 30);
	reminder.settle(true);
	sample(65000, false, 7);
	assert.equal(runtime.reserveOrders(record), null);
	assert.equal(sent.filter(row => row.type === 'action_command').length, 1);
});

for (const settled of ['early', 'late', 'rejected']) {
	test('a corrected walk stays in dispatch order after a new destination, acknowledgement ' + settled, async t => {
		const commands = [];
		const runtime = new NativeToolRuntime({ orderRecovery: true, bridge: { send: async (type, id, payload) => {
			if (type !== 'action_command') return;
			commands.push(payload);
			if (commands.length === 1) throw new Error('lost after send');
		} } });
		t.after(() => runtime.disposeAll());
		const push = eventSequence => runtime.updateObservation(record, shot(4), { eventSequence });
		const call = (name, args, turnId) => runtime.execute({ agentId, goalRevision: 1, turnId, callId: turnId,
			tool: normalizeMinecraftToolCall(name, args) }, record);
		const done = index => runtime.onActionResult(record, { goalRevision: 1, actionId: commands[index].actionId,
			actionType: 'travel_to', state: 'SUCCEEDED', reasonCode: 'ARRIVED', executionStarted: true, physicalAttempted: true });
		push(1);
		await assert.rejects(call('do_step', rodsWalk, 'pick-up'), /lost after send/);
		push(2);
		const uncertain = runtime.reserveOrders(record);
		assert.equal(uncertain.payload.outcomes[0].state, 'UNKNOWN');
		if (settled === 'early') uncertain.settle(true);
		const next = await call('do_step', walk(-12), 'leave');
		assert.equal(next.state, 'RUNNING');
		assert.equal(done(1), true);
		push(3);
		assert.equal(done(0), true);
		assert.equal(done(0), false);
		push(4);
		uncertain.settle(settled !== 'rejected');
		const delivery = runtime.reserveOrders(record);
		const corrected = delivery.payload.outcomes.find(o => o.actionId === commands[0].actionId);
		assert.equal(corrected.state, 'SUCCEEDED');
		assert.equal(corrected.inventory.held, 4);
		assert.equal(corrected.reconsider, false, 'the old shortage is historical');
		delivery.settle(true);
		const current = await call('actionStatus', {}, 'status');
		assert.equal(current.lastResult.actionId, next.actionId);
		const old = await call('actionStatus', { actionId: commands[0].actionId }, 'old');
		assert.equal(old.state, 'SUCCEEDED');
		assert.ok(Number.isFinite(old.durationMs));
		const follow = after => call('startAction', { actionType: 'wait', arguments: { durationMs: 200 }, after }, 'after-' + after);
		await assert.rejects(follow(commands[0].actionId), { code: 'STALE_ACTION' });
		assert.equal(commands.length, 2);
		assert.equal((await follow(next.actionId)).state, 'RUNNING');
		assert.equal(commands.length, 3);
	});
}
