import assert from 'node:assert/strict';
import test from 'node:test';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { normalizeMinecraftToolCall as tool } from '../src/native-minecraft-tools.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { adaptObservation } from '../src/observation-adapter.mjs';
import { validateProtocolV2Payload as validate } from '../src/protocol-v2.mjs';
import { FakePlanner, RecordingGoalSupervisor, eventually, factToWireObservation, start } from './fixtures/dynamic-main-fixture.mjs';

const agentId = 'agent-a', goalRevision = 1;
const record = { agentId, goalRevision, currentGoal: 'Explore the tunnel', provider: 'codex', model: 'fixture', reasoningEffort: 'low' };
const tick = () => new Promise(resolve => setImmediate(resolve));
const walk = { yaw: 0, distance: 20, tolerance: 3 };
const request = (name, args, callId = 'walk') => ({ agentId, goalRevision, turnId: 'turn', callId, tool: tool(name, args) });
const repeat = request('do_step', { verb: 'travel_to', target: walk, keepGoing: true, until: 'has:blaze_rod*7', why: 'Collect the remaining rods' });

function sample(n, { at = n * 1000, z = 0, y = 64, health = 20, rods = 4, onGround = true,
	worldId = 'world-a', dimension = 'minecraft:overworld', danger = false, last } = {}) {
	const wire = factToWireObservation({
		world: { worldId, dimension, gameTime: at / 50, dayTime: at / 50, raining: false, thundering: false },
		player: { z, y, health, onGround }, inventory: { items: [{ itemId: 'minecraft:blaze_rod', count: rods }] },
	}, goalRevision, n, true, at);
	if (danger) wire.threats = { entries: [{ uuid: '11111111-1111-4111-8111-111111111111', type: 'minecraft:creeper',
		distance: 2, bearing: 0, dy: 0, targeting: true, swelling: true, lineOfSight: true, signals: ['targeting'] }] };
	if (last) wire.lastResult = { present: true, actionId: last.actionId, actionType: last.actionType, state: last.state, reasonCode: last.reasonCode, message: last.message };
	return validate('observation', wire);
}

// The server reports success for both of these actions without attaching position.
function receipt(command, at = 1900, overrides = {}) {
	const { traceId, actionId, actionType } = command;
	return validate('action_result', { traceId, actionId, actionType, commandId: actionId, goalRevision,
		state: 'SUCCEEDED', reasonCode: actionType === 'dig_to' ? 'DIG_LIMIT_REACHED' : 'ARRIVED',
		message: 'Leg finished', executionStarted: true, physicalAttempted: true, observedAtEpochMs: at, elapsedMs: 800, ...overrides });
}

for (const [actionType, args, z] of [['travel_to', walk, 18], ['dig_to', { pattern: 'tunnel', heading: 'south', maxBlocks: 16 }, 8]]) {
	test('the coordinator waits for the body after a successful ' + actionType, async t => {
		const registry = new AgentRegistry(), planner = new FakePlanner(registry);
		const entered = Promise.withResolvers(), leave = Promise.withResolvers();
		planner.requestNativeTurn = async req => { entered.resolve(req); await leave.promise; return { status: 'completed', toolCalls: 1 }; };
		const run = await start({ registry, planner, env: {}, goalSupervisor: new RecordingGoalSupervisor(),
			config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
		t.after(async () => { leave.resolve(); await run.coordinator.stop(); });
		const commands = () => run.bridge.sent.filter(row => row.type === 'action_command').map(row => row.payload);
		const emit = (type, payload) => run.bridge.emit(type, { agentId, payload });
		emit('goal_control', { operation: 'start', goalRevision, goal: record.currentGoal });
		emit('observation', sample(1));
		const pending = (await entered.promise).executeTool(request('act', { actionType, arguments: args, keepGoing: true }));
		await eventually(() => commands().length === 1);
		emit('observation', sample(7, { z: z - 0.25 }));
		await tick();
		const last = receipt(commands()[0], 7900);
		emit('action_result', last);
		await tick();
		assert.equal(commands().length, 1, 'the in-flight sample is not an endpoint');
		emit('observation', sample(8, { z, last }));
		const reply = await pending;
		assert.equal(reply.continuing?.leg, 2);
		assert.equal(reply.continuing.actionId, commands()[1].actionId);
		assert.deepEqual(commands().map(c => [c.actionType, c.provenance.eventSequence]), [[actionType, 1], [actionType, 8]]);
	});
}

function harness(t, notebook) {
	const sent = [];
	const runtime = new NativeToolRuntime({ notebook, bridge: { send: async (type, id, payload) => {
		if (type === 'action_command') sent.push(payload);
	} } });
	t.after(() => runtime.disposeAll());
	const push = (n, options) => {
		const o = adaptObservation(sample(n, options));
		if (options?.partial) o.inventory.partial = true;
		return runtime.updateObservation(record, o, { eventSequence: n });
	};
	push(1);
	const end = (at, options) => {
		const last = receipt(sent.at(-1), at, options);
		assert.equal(runtime.onActionResult(record, last), true);
		return last;
	};
	return { runtime, sent, push, end, call: req => runtime.execute(req, record) };
}

for (const [scenario, change, result] of [
	['arrival within tolerance without moving', { z: 0 }], ['walking backwards', { z: -15 }],
	['falling', { y: 58, onGround: false }], ['a different world', { worldId: 'world-b' }],
	['a portal crossing', { dimension: 'minecraft:the_nether' }], ['a sample older than the receipt', { at: 1800 }],
	['an unattempted move', {}, { physicalAttempted: false }], ['no execution proof', {}, { executionStarted: false, physicalAttempted: false }],
	['an incomplete count', { partial: true }], ['the seventh rod', { rods: 7 }], ['a nearby creeper', { danger: true }],
]) {
	test('automatic travel ends on ' + scenario, async t => {
		const { sent, call, end, push } = harness(t);
		assert.equal((await call(repeat)).state, 'RUNNING');
		const last = end(1900, result);
		push(2, { z: 18, last, ...change });
		await tick();
		assert.equal(sent.length, 1);
	});
}

test('a previous navigation endpoint cannot keep a stationary walk alive', async t => {
	const { sent, call, end, push } = harness(t);
	await call(request('startAction', { actionType: 'navigate_to', arguments: { x: 0, y: 64, z: 3, sprint: false, tolerance: 1, timeoutMs: 10000 } }, 'navigate'));
	push(2, { z: 3, last: end(1900, { reasonCode: 'DESTINATION_REACHED', actionObservation: {
		position: { x: 0, y: 64, z: 3 }, observedAtEpochMs: 1900, worldTick: 38, yaw: 0, pitch: 0, velocity: { x: 0, y: 0, z: 0 }, onGround: true,
	} }) });
	await call(request('startAction', { actionType: 'travel_to', arguments: { x: 0, z: 15, tolerance: 1 } }, 'approach'));
	push(3, { z: 15, last: end(2900) });
	await call(request('startAction', { actionType: 'travel_to', arguments: { ...walk, distance: 2 }, keepGoing: true }));
	push(4, { z: 15, last: end(3900) });
	await tick();
	assert.deepEqual(sent.map(c => c.actionType), ['navigate_to', 'travel_to', 'travel_to']);
});

for (const [scenario, change] of [
	['the seventh rod', { rods: 7 }], ['a wound', { health: 5 }], ['a portal crossing', { dimension: 'minecraft:the_nether' }],
	['a creeper', { danger: true }], ['a safe update', {}],
]) {
	test('recheck a second leg at dispatch after ' + scenario, async t => {
		const writing = Promise.withResolvers(), release = Promise.withResolvers();
		let writes = 0;
		const { sent, call, end, push } = harness(t, {
			writeNote: async () => {}, query: async () => ({}), recordReceipt: async () => {},
			recordDispatch: async () => { if (++writes === 2) { writing.resolve(); await release.promise; } },
		});
		await call(repeat);
		const last = end();
		push(2, { z: 18, last });
		await writing.promise;
		assert.equal(sent.length, 1);
		push(3, { z: 18, last, ...change });
		release.resolve();
		await tick();
		assert.deepEqual(sent.map(c => c.provenance.eventSequence), scenario === 'a safe update' ? [1, 3] : [1]);
	});
}

test('a new body request owns the gap between the receipt and the push', async t => {
	const { call, sent, end, push } = harness(t);
	await call(repeat);
	const last = end();
	await tick();
	const next = await call(request('startAction', { actionType: 'wait', arguments: { durationMs: 100 } }, 'stop'));
	assert.equal(next.state, 'RUNNING');
	push(2, { z: 18, last });
	await tick();
	assert.deepEqual(sent.map(c => c.actionType), ['travel_to', 'wait']);
});

for (const [name, from, to, expected, change = {}, overrides = {}] of [
	['one full cell', 0.5, 1.357, 2],
	['one cell across zero', -0.5, 0.357, 2],
	['movement inside one cell', 0.05, 0.93, 1],
	['boundary jitter', 0.98, 1.03, 1],
	['the wrong direction', 0.5, -0.357, 1],
	['a change of floor', 0.5, 1.36, 1, { y: 63 }],
	['a new danger', 0.5, 1.36, 1, { danger: true }],
	['the last rod already held', 0.5, 1.36, 1, { rods: 7 }],
	['a sighting', 0.5, 1.36, 1, {}, { reasonCode: 'TARGET_SEEN' }],
	['no physical proof', 0.5, 1.36, 1, {}, { physicalAttempted: false }],
]) {
	test('short tunnel continuation on ' + name, async t => {
		const { sent, push, call, end } = harness(t);
		push(2, { z: from });
		const first = await call(request('do_step', { verb: 'dig_to', target: { pattern: 'tunnel', heading: 'south', maxBlocks: 2 },
			keepGoing: true, until: 'has:blaze_rod*7', why: 'Dig along the passage' }));
		assert.equal(first.state, 'RUNNING');
		const last = end(2900, overrides);
		push(3, { z: to, last, ...change });
		await tick();
		assert.equal(sent.length, 1);
		push(4, { z: to, last });
		await tick();
		assert.equal(sent.length, expected);
		if (expected === 2) assert.equal(sent[1].provenance.eventSequence, 4);
	});
}

const countedDig = request('do_step', { verb: 'dig_to', target: { pattern: 'tunnel', heading: 'south', maxBlocks: 2 },
	keepGoing: true, until: 'has:blaze_rod*7', why: 'Dig along the passage' });

for (const [scenario, update, expected] of [
	['a delayed pickup', { rods: 7 }, 1],
	['danger during the pickup delay', { danger: true }, 1],
	['an incomplete inventory', { partial: true }, 1],
	['a backwards game clock', { at: 1950 }, 1],
	['a count still short after the pickup window', {}, 2],
]) {
	test('a counted dig rechecks ' + scenario, async t => {
		const { sent, push, call, end } = harness(t);
		await call(countedDig);
		const last = end();
		push(2, { z: 2, last });
		await tick();
		push(3, { z: 2, at: 2150, last, ...update });
		await tick();
		push(4, { z: 2, at: 2500, last });
		await tick();
		assert.equal(sent.length, 1);
		push(5, { z: 2, at: 2550, last });
		await tick();
		assert.equal(sent.length, expected);
		if (expected === 2) assert.equal(sent[1].provenance.eventSequence, 5);
	});
}

for (const replacement of [true, false]) {
	test('a counted dig cannot restart after ' + (replacement ? 'a replacement' : 'a pickup timeout'), async t => {
		t.mock.timers.enable({ apis: ['setTimeout'] });
		const { sent, push, call, end } = harness(t);
		await call(countedDig);
		const last = end();
		push(2, { z: 2, last });
		await tick();
		if (replacement) await call(request('startAction', { actionType: 'wait', arguments: { durationMs: 100 } }, 'wait'));
		else t.mock.timers.tick(1500);
		await tick();
		push(3, { z: 2, last });
		await tick();
		assert.deepEqual(sent.map(c => c.actionType), replacement ? ['dig_to', 'wait'] : ['dig_to']);
	});
}
