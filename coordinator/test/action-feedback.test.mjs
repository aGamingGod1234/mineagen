import assert from 'node:assert/strict';
import test from 'node:test';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { FakePlanner, RecordingGoalSupervisor, eventually, start, factToWireObservation, resolveNativeSteerInput } from './fixtures/dynamic-main-fixture.mjs';
import { encodeNativeEventInput } from '../src/model-fact-encoding.mjs';

const agentId = 'agent-a', goalRevision = 1;
const record = { agentId, goalRevision, provider: 'codex', model: 'fixture', reasoningEffort: 'medium', currentGoal: 'Reach the village' };
const walk = x => normalizeMinecraftToolCall('startAction', { actionType: 'travel_to', arguments: { x, y: 64, z: 0, tolerance: 1 } });

test('two identical arrivals survive rejected input and reach the planner once without replay', async () => {
	const registry = new AgentRegistry(), planner = new FakePlanner(registry), attempts = [], events = [];
	const gate = Promise.withResolvers();
	let turn;
	planner.requestNativeTurn = async request => {
		turn = request;
		await gate.promise;
		return { toolCalls: 2 };
	};
	planner.steerNativeTurn = async request => {
		await resolveNativeSteerInput(request);
		const input = encodeNativeEventInput(request.input);
		attempts.push(JSON.parse(input.split('\n')[1]).orderRecovery?.actions);
		if (attempts.length === 1) throw Object.assign(new Error('rejected'), { code: 'STEER_REJECTED' });
		return { turnId: 'turn' };
	};
	const run = await start({ registry, planner, env: {}, goalSupervisor: new RecordingGoalSupervisor(),
		traceWriter: { write(event, fields) { events.push({ event, ...fields }); } },
		config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
	const observe = sequence => {
		const wire = factToWireObservation({}, 1, sequence, false, 1000 + sequence);
		if (sequence > 1) wire.lastResult = { present: true, actionId: 'other-' + sequence, actionType: 'travel_to', state: 'FAILED', reasonCode: 'NO_ROUTE', message: 'Stopped' };
		run.bridge.emit('observation', { agentId, payload: wire });
	};
	try {
		run.bridge.emit('goal_control', { agentId, payload: { operation: 'start', goalRevision, goal: record.currentGoal } });
		observe(1);
		await eventually(() => turn !== undefined);
		const ids = [];
		for (const x of [10, 20]) {
			const res = await turn.executeTool({ agentId, goalRevision, turnId: 'turn', callId: 'walk-' + x, tool: walk(x) });
			assert.equal(res.state, 'RUNNING');
			ids.push(res.actionId);
			run.bridge.emit('action_result', { agentId, payload: { goalRevision, actionId: res.actionId, state: 'SUCCEEDED',
				reasonCode: 'ARRIVED', executionStarted: true, physicalAttempted: true, eventSequence: ids.length + 1 } });
			await new Promise(resolve => setImmediate(resolve));
		}
		observe(4);
		await eventually(() => attempts.length === 1);
		assert.deepEqual(attempts[0]?.map(x => x.actionId), ids);
		assert.deepEqual(attempts[0].map(x => x.tried), ['travel_to 10,64,0', 'travel_to 20,64,0']);
		await eventually(() => events.filter(e => e.event === 'action_feedback_delivery' && !e.accepted).length === 2);
		observe(5);
		await eventually(() => attempts.length === 2);
		assert.deepEqual(attempts[1], attempts[0]);
		await eventually(() => events.filter(e => e.event === 'action_feedback_delivery' && e.accepted).length === 2);
		observe(6);
		await eventually(() => attempts.length === 3);
		assert.equal(attempts[2], undefined);
		assert.equal(run.bridge.sent.filter(row => row.type === 'action_command').length, 2);
	} finally { gate.resolve(); await run.coordinator.stop(); }
});

function fixture(t, { enabled = true, reject = false } = {}) {
	const calls = [];
	const runtime = new NativeToolRuntime({ orderRecovery: enabled, bridge: { send: async (type, _, payload) => {
		if (type !== 'action_command') return;
		calls.push(payload);
		if (reject) throw new Error('connection lost during dispatch');
	} } });
	t.after(() => runtime.disposeAll());
	let sequence = 0;
	const observe = (player = {}, dimension = 'minecraft:overworld') => runtime.updateObservation(record, {
		ready: true, observedAtEpochMs: 1000 + ++sequence, world: { worldId: 'world', dimension },
		player: { x: 0, y: 64, z: 0, health: 20, ...player }, inventory: { items: [] }, entities: [], blocks: [],
	}, { eventSequence: sequence });
	const reserve = (owner = record) => runtime.reserveOrders(owner, { includeActions: true });
	const execute = tool => runtime.execute({ agentId, goalRevision, turnId: 'turn', callId: String(calls.length), tool }, record);
	const finish = (id, revision = goalRevision) => runtime.onActionResult(record, {
		goalRevision: revision, actionId: id, state: 'SUCCEEDED', reasonCode: 'ARRIVED', executionStarted: true, physicalAttempted: true,
	});
	observe();
	return { calls, runtime, execute, finish, observe, reserve };
}

test('a stale acceptance cannot swallow a corrected dispatch, and a stale rejection cannot reopen it', async t => {
	const { execute, calls, finish, reserve, observe } = fixture(t, { reject: true });
	await assert.rejects(execute(walk(14)), /connection lost/);
	const id = calls[0].actionId;
	const first = reserve();
	assert.equal(first.payload.actions[0].state, 'UNKNOWN');
	assert.equal(reserve(), null);
	assert.equal(finish(id, 2), false);
	assert.equal(finish(id), true);
	assert.equal(finish(id), false);
	observe();
	first.settle(true);
	const corrected = reserve();
	assert.equal(corrected.payload.actions[0].actionId, id);
	assert.equal(corrected.payload.actions[0].state, 'SUCCEEDED');
	assert.equal(corrected.payload.actions[0].tried, 'travel_to 14,64,0');
	corrected.settle(true);
	first.settle(false);
	assert.equal(reserve(), null);
	assert.equal(calls.length, 1);
});

test('only the live owner sees a report, after danger, without old dimension coordinates', async t => {
	const { execute, finish, observe, reserve, runtime } = fixture(t);
	const { actionId } = await execute(walk(12));
	assert.ok(finish(actionId));
	assert.equal(reserve({ ...record, agentId: 'other' }), null);
	assert.equal(reserve({ ...record, goalRevision: 2 }), null);
	for (const hazard of [{ onFire: true }, { inLava: true }, { health: 0 }, { threats: [{ signals: ['imminent'] }] }]) {
		observe(hazard);
		assert.equal(reserve(), null);
	}
	observe({}, 'minecraft:the_nether');
	const report = reserve();
	assert.equal(report.payload.actions[0].otherDimension, true);
	assert.equal(report.payload.actions[0].tried, 'travel_to');
	await runtime.dispose(agentId, 'goal_replaced');
	report.settle(false);
	observe();
	assert.equal(reserve(), null);
});

test('a counted step joins one receipt to its inventory check without claiming a successful pickup', async t => {
	const { execute, finish, observe, reserve, runtime } = fixture(t);
	await runtime.ordersReady(record);
	const { actionId } = await execute(normalizeMinecraftToolCall('do_step', {
		verb: 'travel_to', target: { x: 6, y: 64, z: 0 }, why: 'Pick up rods', until: 'has:minecraft:blaze_rod*7',
	}));
	assert.ok(finish(actionId));
	await new Promise(resolve => setImmediate(resolve));
	observe();
	const report = reserve();
	assert.equal(report.payload.actions, undefined);
	const [row] = report.payload.outcomes;
	assert.equal(row.actionId, actionId);
	assert.equal(row.physicalAttempted, true);
	assert.equal(row.state, 'SUCCEEDED');
	assert.equal(row.inventory.status, 'short');
	report.settle(true);
	assert.equal(reserve(), null);
});

test('no extra results with the experiment off', async t => {
	const { execute, finish, reserve } = fixture(t, { enabled: false });
	assert.ok(finish((await execute(walk(12))).actionId));
	assert.equal(reserve(), null);
});

test('a blocking call handed back in danger still reports its later result', async t => {
	const { runtime, calls, execute, finish, reserve } = fixture(t);
	const call = execute({ kind: 'action', actionType: 'navigate_to', arguments: { x: 15, y: 64, z: 0, timeoutMs: 30_000 } });
	await eventually(() => calls.length === 1);
	assert.ok(runtime.interruptBlockingTool(agentId, 'danger'));
	assert.equal((await call).state, 'RUNNING');
	assert.ok(finish(calls[0].actionId));
	assert.equal(reserve()?.payload.actions[0].tried, 'navigate_to 15,64,0');
});

test('a burst of identical results drains in bounded batches, including explicit overflow', async t => {
	const { execute, finish, reserve } = fixture(t);
	const ids = [];
	for (let i = 0; i < 65; i++) {
		const { actionId } = await execute(walk(i + 1));
		ids.push(actionId);
		assert.ok(finish(actionId));
	}
	const reported = [];
	let missing = 0;
	for (let i = 0; i < 16; i++) {
		const delivery = reserve();
		assert.equal(delivery.payload.actions.length, 4);
		reported.push(...delivery.payload.actions.map(a => a.actionId));
		missing += delivery.payload.earlierActionsLost ?? 0;
		delivery.settle(true);
	}
	assert.equal(missing, 1);
	assert.deepEqual(reported, ids.slice(1));
	assert.equal(reserve(), null);
});

test('a server timeout is one known ending even when the step and body both report it', async t => {
	const { execute, observe, reserve, runtime } = fixture(t);
	await runtime.ordersReady(record);
	const { actionId } = await execute(normalizeMinecraftToolCall('do_step', {
		verb: 'travel_to', target: { x: 6, y: 64, z: 0 }, why: 'Reach iron',
	}));
	assert.ok(runtime.onActionResult(record, { actionId, goalRevision, actionType: 'travel_to', state: 'TIMED_OUT',
		reasonCode: 'ACTION_TIMEOUT', executionStarted: true, physicalAttempted: true }));
	await new Promise(resolve => setImmediate(resolve));
	observe();
	const report = reserve();
	assert.deepEqual(report.payload.outcomes.map(row => row.state), ['TIMED_OUT']);
	assert.equal(report.payload.actions, undefined);
	assert.equal(report.payload.outcomes[0].physicalAttempted, true);
	report.settle(true);
	assert.equal(reserve(), null);
});

test('late progress and results must describe the action that was sent', async t => {
	const { execute, runtime, reserve, finish } = fixture(t);
	const { actionId } = await execute(walk(12));
	const mismatch = { actionId, goalRevision, actionType: 'mine_vein' };
	assert.equal(runtime.onActionProgress(record, { ...mismatch, elapsedMs: 10 }), false);
	assert.equal(runtime.onActionResult(record, { ...mismatch, state: 'SUCCEEDED', reasonCode: 'VEIN_MINED' }), false);
	assert.equal(reserve(), null);
	assert.equal(finish(actionId), true);
	assert.equal(reserve().payload.actions[0].reasonCode, 'ARRIVED');
});
