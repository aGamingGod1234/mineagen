import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { start, FakeBridge, FakeProvider, AgentRegistry, eventually, factToWireObservation } from './fixtures/runtime-coordinator-fixture.mjs';
import { ActiveGoalSupervisor } from '../src/active-goal-supervisor.mjs';
import { AgentPlanner } from '../src/agent-planner.mjs';
import { PlanningScheduler } from '../src/planning-scheduler.mjs';
import { createSessionMetadata } from '../src/provider-session.mjs';
import { LEASE_TIMEOUTS_MS, ORDER_ALIVE_MAX_MS, ORDER_ALIVE_MS, WorkLeaseSupervisor } from '../src/work-lease-supervisor.mjs';

const flush = async () => { for (let index = 0; index < 20; index += 1) await new Promise((resolve) => setImmediate(resolve)); };
const TURN_BUDGET_MS = 900_000, AI_SILENCE_MS = 125_000, CALL_GRACE_MS = 5_000, STEP_MS = 500;
const walk = (timeoutMs) => ({ actionType: 'travel_to', arguments: { x: 40, y: 64, z: 0, timeoutMs } });

/** One hand-turned clock under the real planner, scheduler, work leases, runtime and coordinator. The AI is a script. */
async function play(t, script, { on = true } = {}) {
	const directory = await mkdtemp(join(tmpdir(), 'order-clock-'));
	let time = 0, ids = 0, sequence = 0, run, turns = 0;
	const timers = new Map(), now = () => time;
	const schedule = (callback, delay) => { const handle = ++ids; timers.set(handle, { callback, due: time + delay }); return handle; };
	const unschedule = (handle) => timers.delete(handle);
	const registry = new AgentRegistry(), bridge = new FakeBridge();
	const scheduler = new PlanningScheduler({ now, scheduleTimeout: schedule, cancelTimeout: unschedule });
	const goalSupervisor = new ActiveGoalSupervisor({ clock: now, schedule, cancelSchedule: unschedule, stuckSchedule: () => null, cancelStuckSchedule: () => {},
		requestObservation: (key, reason) => run.coordinator.requestSupervisedObservation(key, reason), onExpire: (event) => run.coordinator.handleLeaseExpired(event) });
	const failed = [];
	const agent = {
		sessionGeneration: 1, sessionMetadata: () => createSessionMetadata(registry.get('agent-a'), { sessionGeneration: 1 }), setGoalRevision() {}, async interrupt() {}, async steer() {},
		act: (input, { signal, executeTool }) => new Promise((resolve, reject) => {
			const first = ++turns === 1;
			signal.addEventListener('abort', () => { if (first) failed.push({ code: signal.reason?.code, at: time }); reject(signal.reason); }, { once: true });
			if (!first) return;
			const call = (callId, tool) => executeTool({ agentId: 'agent-a', goalRevision: 1, turnId: 'turn', callId, tool });
			script(call);
		}),
	};
	const codexService = Object.assign(new FakeProvider(), { getAgent: () => agent, createAgent: async () => agent, replaceAgent: async () => agent, removeAgent: async () => {},
		reconcile: async () => ({ valid: registry.list(), invalid: [], catalog: { models: [] } }) });
	const planner = new AgentPlanner({ registry, scheduler, codexService, now, planningLeaseTimeoutMs: AI_SILENCE_MS, nativeTurnBudgetMs: TURN_BUDGET_MS });
	run = await start({ registry, bridge, planner, scheduler, codexService, goalSupervisor, memoryDirectory: directory, setStatusInterval: () => null, clearStatusInterval: () => {},
		env: on ? { MINEAGEN_ORDERS_CLOCK_FOLLOWS_GAME: 'on' } : {}, config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
	t.after(async () => { await run.coordinator.stop(); await rm(directory, { recursive: true, force: true, maxRetries: 5 }); });
	const commands = () => bridge.sent.filter(({ type }) => type === 'action_command').map(({ payload }) => payload);
	const look = (currentAction) => bridge.emit('observation', { agentId: 'agent-a', payload: { ...factToWireObservation({}, 1, ++sequence, false, 1), currentAction } });
	bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Walk to the portal site.' } });
	look({ active: false });
	await eventually(() => commands().length > 0);
	await flush();
	const naming = ({ actionId, actionType }) => ({ active: true, actionId, actionType });
	return {
		failed, commands, now, coordinator: run.coordinator, bridge,
		cancels: () => bridge.sent.filter(({ type }) => type === 'action_cancel').length,
		/** Lets time pass; Minecraft's looks name `order` (null: they name no order; undefined: no look comes). */
		async pass(ms, order, step = STEP_MS) {
			for (const end = time + ms; time < end;) {
				time = Math.min(end, time + step);
				if (order !== undefined) { look(order === null ? { active: false } : naming(order)); await flush(); }
				for (const [handle, timer] of [...timers]) if (timer.due <= time && timers.delete(handle)) { timer.callback(); await flush(); }
			}
		},
		async finish(command) {
			bridge.emit('action_result', { agentId: 'agent-a', payload: { goalRevision: 1, actionId: command.actionId, commandId: command.actionId, traceId: command.traceId, actionType: command.actionType, state: 'SUCCEEDED', reasonCode: 'ARRIVED', message: 'Arrived.', executionStarted: true, elapsedMs: 1_000 } });
			await flush();
			look({ active: false });
			await flush();
		},
	};
}

/** A walk the AI waits for, held past its own limit (a reflex fights for the body meanwhile). */
const waitedWalk = async (t, options) => {
	const answers = [];
	const game = await play(t, (call) => { call('walk', { kind: 'action', ...walk(3_000) }).then((result) => answers.push(result), (error) => answers.push(error)); }, options);
	return { ...game, answers };
};

test('a step held past its own limit is not cancelled while Minecraft names it', async (t) => {
	const game = await waitedWalk(t);
	await game.pass(50_000, game.commands()[0]);
	assert.deepEqual([game.failed, game.cancels()], [[], 0]);
	await game.finish(game.commands()[0]);
	await eventually(() => game.answers.length === 1);
	assert.equal(game.answers[0].state, 'SUCCEEDED');
});

test('with the switch off the same step is still cancelled at its limit and 5 seconds', async (t) => {
	const game = await waitedWalk(t, { on: false });
	await game.pass(50_000, game.commands()[0]);
	assert.deepEqual(game.failed, [{ code: 'PLANNING_LEASE_EXPIRED', at: 3_000 + CALL_GRACE_MS }]);
	assert.equal(game.cancels(), 1);
});

test('a step Minecraft went silent on ends 15 seconds after the last look that named it', async (t) => {
	const game = await waitedWalk(t);
	await game.pass(20_000, game.commands()[0]);
	await game.pass(ORDER_ALIVE_MS - STEP_MS, undefined);
	assert.deepEqual(game.failed, []);
	await game.pass(STEP_MS, undefined);
	assert.deepEqual(game.failed, [{ code: 'PLANNING_LEASE_EXPIRED', at: 20_000 + ORDER_ALIVE_MS }]);
	assert.equal(game.cancels(), 1);
});

test('looks that name no order, or another one, keep nothing alive', async (t) => {
	for (const order of [null, { actionId: 'someone-elses', actionType: 'travel_to' }]) {
		const game = await waitedWalk(t);
		await game.pass(10_000, order);
		assert.deepEqual(game.failed.map(({ at }) => at), [3_000 + CALL_GRACE_MS]);
	}
});

test('an order queued behind the running one does not get it cancelled', async (t) => {
	const game = await play(t, async (call) => {
		const first = await call('first', { kind: 'start_action', ...walk(60_000) });
		call('second', { kind: 'start_action', after: first.actionId, ...walk(3_000) }).catch(() => {});
	});
	await game.pass(40_000, game.commands()[0]);
	assert.deepEqual([game.failed, game.cancels(), game.commands().length], [[], 0, 1]);
	await game.finish(game.commands()[0]);
	await eventually(() => game.commands().length === 2);
});

test('the 15 minutes of an AI turn do not cut an order Minecraft names, and 30 minutes always do', async (t) => {
	const game = await waitedWalk(t);
	await game.pass(TURN_BUDGET_MS + 60_000, game.commands()[0], 5_000);
	assert.deepEqual(game.failed, []);
	await game.pass(ORDER_ALIVE_MAX_MS, game.commands()[0], 5_000);
	assert.equal(game.failed.length, 1);
	assert.equal(game.failed[0].at, ORDER_ALIVE_MAX_MS);
	assert.equal(game.cancels(), 1);
});

test('an AI that falls silent while its order runs still ends at its own time', async (t) => {
	const game = await play(t, (call) => { void call('walk', { kind: 'start_action', ...walk(600_000) }); });
	await game.pass(AI_SILENCE_MS + STEP_MS, game.commands()[0]);
	assert.deepEqual(game.failed, [{ code: 'PLANNING_LEASE_EXPIRED', at: AI_SILENCE_MS }]);
});

test('a paused game neither ends a named order nor uses up its time', async (t) => {
	const game = await waitedWalk(t);
	await game.pass(20_000, game.commands()[0]);
	game.bridge.emit('serverPause', { paused: true });
	await game.pass(ORDER_ALIVE_MAX_MS, undefined, 60_000);
	game.bridge.emit('serverPause', { paused: false });
	await game.pass(20_000, game.commands()[0]);
	assert.deepEqual(game.failed, []);
	await game.pass(ORDER_ALIVE_MS, undefined);
	assert.equal(game.failed.length, 1);
});

test('the lease of an order left running follows the looks, and time paused does not count', () => {
	let time = 0;
	const timers = new Map(), expired = [];
	const leases = new WorkLeaseSupervisor({ clock: () => time, schedule: (callback, delay) => { const handle = {}; timers.set(handle, { callback, due: time + delay }); return handle; }, cancelSchedule: (handle) => timers.delete(handle),
		stuckSchedule: () => null, cancelStuckSchedule: () => {}, onExpire: ({ lease }) => { if (lease.kind === 'action') expired.push(time); } });
	const key = { agentId: 'agent-a', goalRevision: 1, lifecycleGeneration: 0, sessionEpoch: 0, profileFingerprint: `sha256:${'a'.repeat(64)}` };
	const pass = (ms, named) => { for (const end = time + ms; time < end;) { time += 5_000; if (named) leases.keep(token, ORDER_ALIVE_MS); for (const [handle, timer] of [...timers]) if (timer.due <= time && timers.delete(handle)) timer.callback(); } };
	leases.activate(key);
	const token = leases.acquire(key, 'action');
	pass(LEASE_TIMEOUTS_MS.action + 60_000, true);
	leases.serverPaused(true);
	pass(ORDER_ALIVE_MAX_MS, true);
	leases.serverPaused(false);
	assert.deepEqual(expired, []);
	pass(60_000, true);
	assert.deepEqual(expired, [], 'a long pause does not use up the time an order may run');
	const last = time;
	pass(60_000, false);
	assert.deepEqual(expired, [last + ORDER_ALIVE_MS]);
	leases.close();
});
