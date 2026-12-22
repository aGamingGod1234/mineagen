import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { start, FakeBridge, FakeProvider, AgentRegistry, eventually, factToWireObservation, record } from './fixtures/runtime-coordinator-fixture.mjs';
import { ActiveGoalSupervisor } from '../src/active-goal-supervisor.mjs';
import { AgentPlanner } from '../src/agent-planner.mjs';
import { PlanningScheduler } from '../src/planning-scheduler.mjs';
import { createSessionMetadata } from '../src/provider-session.mjs';
import { LEASE_TIMEOUTS_MS, ORDER_ALIVE_MAX_MS, ORDER_ALIVE_MS, WorkLeaseSupervisor } from '../src/work-lease-supervisor.mjs';

const flush = async () => { for (let index = 0; index < 20; index += 1) await new Promise((resolve) => setImmediate(resolve)); };
const TURN_BUDGET_MS = 900_000, AI_SILENCE_MS = 125_000, CALL_GRACE_MS = 5_000, STEP_MS = 500;
const walk = (timeoutMs) => ({ actionType: 'travel_to', arguments: { x: 40, y: 64, z: 0, timeoutMs } });

/** One hand-turned clock under the real planner, scheduler, work leases, runtime and coordinator. The AI is a script. */
async function play(t, script, { on = true, bots = ['agent-a'] } = {}) {
	const directory = await mkdtemp(join(tmpdir(), 'order-clock-'));
	let time = 0, ids = 0, sequence = 0, run, calls;
	const timers = new Map(), now = () => time;
	const schedule = (callback, delay) => { const handle = ++ids; timers.set(handle, { callback, due: time + delay }); return handle; };
	const unschedule = (handle) => timers.delete(handle);
	const registry = new AgentRegistry(), bridge = new FakeBridge();
	const scheduler = new PlanningScheduler({ now, scheduleTimeout: schedule, cancelTimeout: unschedule });
	const goalSupervisor = new ActiveGoalSupervisor({ clock: now, schedule, cancelSchedule: unschedule, stuckSchedule: () => null, cancelStuckSchedule: () => {},
		requestObservation: (key, reason) => run.coordinator.requestSupervisedObservation(key, reason), onExpire: (event) => run.coordinator.handleLeaseExpired(event) });
	const failed = [];
	const provider = (agentId, turns = 0) => ({
		sessionGeneration: 1, sessionMetadata: () => createSessionMetadata(registry.get(agentId), { sessionGeneration: 1 }), setGoalRevision() {}, async interrupt() {}, async steer() {},
		act: (input, { signal, executeTool }) => new Promise((resolve, reject) => {
			const first = ++turns === 1;
			signal.addEventListener('abort', () => { if (first) failed.push({ code: signal.reason?.code, at: time }); reject(signal.reason); }, { once: true });
			if (!first) return;
			const call = (callId, tool) => executeTool({ agentId, goalRevision: 1, turnId: 'turn', callId, tool });
			calls = call;
			void Promise.resolve(script(call)).then((ended) => { if (ended === 'turn over') resolve({ status: 'completed', toolCalls: 1 }); });
		}),
	});
	const agents = new Map(bots.map((agentId) => [agentId, provider(agentId)]));
	const codexService = Object.assign(new FakeProvider(), { getAgent: (agentId) => agents.get(agentId), createAgent: async ({ agentId }) => agents.get(agentId), replaceAgent: async ({ agentId }) => agents.get(agentId), removeAgent: async () => {},
		reconcile: async () => ({ valid: registry.list(), invalid: [], catalog: { models: [] } }) });
	const planner = new AgentPlanner({ registry, scheduler, codexService, now, planningLeaseTimeoutMs: AI_SILENCE_MS, nativeTurnBudgetMs: TURN_BUDGET_MS });
	run = await start({ registry, bridge, planner, scheduler, codexService, goalSupervisor, memoryDirectory: directory, setStatusInterval: () => null, clearStatusInterval: () => {}, initialRegistry: bots.map((agentId) => record(agentId)),
		env: on ? { MINEAGEN_ORDERS_CLOCK_FOLLOWS_GAME: 'on' } : {}, config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
	t.after(async () => { await run.coordinator.stop(); await rm(directory, { recursive: true, force: true, maxRetries: 5 }); });
	const commands = () => bridge.sent.filter(({ type }) => type === 'action_command').map(({ payload }) => payload);
	const look = (currentAction, agentId = 'agent-a') => bridge.emit('observation', { agentId, payload: { ...factToWireObservation({}, 1, ++sequence, false, 1), currentAction } });
	for (const agentId of bots) {
		bridge.emit('goal_control', { agentId, payload: { operation: 'start', goalRevision: 1, goal: 'Walk to the portal site.' } });
		look({ active: false }, agentId);
	}
	await eventually(() => commands().length >= bots.length);
	await flush();
	const naming = ({ actionId, actionType }) => ({ active: true, actionId, actionType });
	return {
		failed, commands, bridge, call: (...args) => calls(...args),
		cancels: () => bridge.sent.filter(({ type }) => type === 'action_cancel').length,
		cancelled: () => bridge.sent.filter(({ type }) => type === 'action_cancel').map(({ agentId }) => agentId),
		/** Lets time pass; Minecraft's looks name `order` (null: they name no order; undefined: no look comes). */
		async pass(ms, order, step = STEP_MS, agentId = 'agent-a') {
			for (const end = time + ms; time < end;) {
				time = Math.min(end, time + step);
				for (const [handle, timer] of [...timers]) if (timer.due <= time && timers.delete(handle)) { timer.callback(); await flush(); }
				if (order !== undefined) { look(order === null ? { active: false } : naming(order), agentId); await flush(); }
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

test('a quick second call does not bring back the old time of the first', async (t) => {
	const game = await waitedWalk(t);
	await game.pass(20_000, game.commands()[0]);
	await game.call('read', { kind: 'capabilities' }).catch(() => {});
	await game.pass(10_000, game.commands()[0]);
	assert.deepEqual([game.failed, game.cancels()], [[], 0]);
});

test('an order left running after the AI turn ended is kept too', async (t) => {
	for (const on of [true, false]) {
		const game = await play(t, async (call) => { await call('walk', { kind: 'start_action', ...walk(3_000) }); return 'turn over'; }, { on });
		await game.pass(LEASE_TIMEOUTS_MS.action + 60_000, game.commands()[0]);
		assert.equal(game.cancels(), on ? 0 : 1);
	}
});

test("one bot's looks do not keep another bot's silent order alive", async (t) => {
	const game = await play(t, async (call) => { await call('walk', { kind: 'start_action', ...walk(3_000) }); return 'turn over'; }, { bots: ['agent-a', 'agent-b'] });
	const second = game.bridge.sent.find(({ type, agentId }) => type === 'action_command' && agentId === 'agent-b').payload;
	await game.pass(LEASE_TIMEOUTS_MS.action + 60_000, second, STEP_MS, 'agent-b');
	assert.deepEqual(game.cancelled(), ['agent-a']);
});

test('after an order that outlived the 15 minutes the AI still gets its whole time to think', async (t) => {
	const game = await waitedWalk(t), end = TURN_BUDGET_MS + 300_000;
	await game.pass(end, game.commands()[0], 5_000);
	await game.finish(game.commands()[0]);
	await eventually(() => game.answers.length === 1);
	await game.pass(AI_SILENCE_MS + STEP_MS, null);
	assert.deepEqual(game.failed, [{ code: 'PLANNING_LEASE_EXPIRED', at: end + AI_SILENCE_MS }]);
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

/** A clock turned by hand for one part alone. */
function handClock() {
	let time = 0;
	const timers = new Map();
	return { now: () => time, schedule: (callback, delay) => { const handle = {}; timers.set(handle, { callback, due: time + delay }); return handle; }, cancel: (handle) => timers.delete(handle),
		pass(ms, each = () => {}) { for (const end = time + ms; time < end;) { time += 1_000; for (const [handle, timer] of [...timers]) if (timer.due <= time && timers.delete(handle)) timer.callback(); each(); } } };
}

test('the lease of an order left running follows the looks for 30 minutes, and time paused does not count', () => {
	const clock = handClock(), expired = [];
	const leases = new WorkLeaseSupervisor({ clock: clock.now, schedule: clock.schedule, cancelSchedule: clock.cancel, stuckSchedule: () => null, cancelStuckSchedule: () => {},
		onExpire: ({ lease }) => { if (lease.kind === 'action') expired.push(clock.now()); } });
	const key = { agentId: 'agent-a', goalRevision: 1, lifecycleGeneration: 0, sessionEpoch: 0, profileFingerprint: `sha256:${'a'.repeat(64)}` };
	leases.activate(key);
	const token = leases.acquire(key, 'action'), named = () => leases.keep(token, ORDER_ALIVE_MS), pausedMs = 2 * ORDER_ALIVE_MAX_MS;
	clock.pass(LEASE_TIMEOUTS_MS.action + 60_000, named);
	leases.serverPaused(true);
	clock.pass(pausedMs, named);
	leases.serverPaused(false);
	assert.deepEqual(expired, []);
	clock.pass(ORDER_ALIVE_MAX_MS, named);
	assert.deepEqual(expired, [ORDER_ALIVE_MAX_MS + pausedMs]);
	// A look during a pause adds nothing: this one was last named 5 s before the pause, so 10 s are left after it.
	const silent = leases.acquire(key, 'action', { timeoutMs: 1_000 });
	leases.keep(silent, ORDER_ALIVE_MS);
	clock.pass(5_000);
	leases.serverPaused(true);
	clock.pass(20_000, () => leases.keep(silent, ORDER_ALIVE_MS));
	leases.serverPaused(false);
	const from = clock.now();
	clock.pass(ORDER_ALIVE_MS);
	assert.equal(expired[1], from + ORDER_ALIVE_MS - 5_000);
	leases.close();
});

test('the clocks of an AI turn keep the time they had through a pause', async () => {
	const turn = async (steps) => {
		const clock = handClock(), scheduler = new PlanningScheduler({ now: clock.now, scheduleTimeout: clock.schedule, cancelTimeout: clock.cancel });
		let renew, ended = null;
		scheduler.schedule('agent-a', ({ renewLease, signal }) => { renew = renewLease; signal.addEventListener('abort', () => { ended = clock.now(); }); return new Promise(() => {}); }, { leaseTimeoutMs: 50_000, maxLeaseDurationMs: 60_000 }).catch(() => {});
		await flush();
		steps({ clock, scheduler, renew, named: () => scheduler.keep('agent-a', ORDER_ALIVE_MS), pause: (ms, each) => { scheduler.serverPaused(true); clock.pass(ms, each); scheduler.serverPaused(false); } });
		scheduler.close();
		return ended;
	};
	// The AI last spoke at 30 s and may be silent for 50 s; the turn's own 60 s grow with the looks. 100 s are paused.
	assert.equal(await turn(({ clock, renew, named, pause }) => { clock.pass(30_000, named); renew({ phase: 'provider' }); clock.pass(10_000, named); pause(100_000); clock.pass(100_000, named); }), 180_000);
	// The last look came at 40 s, just before the pause (one during it does not count): 15 s are left after it, also when another call starts.
	assert.equal(await turn(({ clock, renew, named, pause }) => { renew({ phase: 'tool', timeoutMs: 5_000 }); named(); clock.pass(40_000, named); pause(100_000, named); clock.pass(1_000); renew({ phase: 'tool', timeoutMs: 1 }); clock.pass(60_000); }), 155_000);
	// An order ended 20 s before the 30 minutes: the AI's 50 s to think stop at the 30 minutes.
	assert.equal(await turn(({ clock, renew, named }) => { renew({ phase: 'tool', timeoutMs: 5_000 }); named(); clock.pass(ORDER_ALIVE_MAX_MS - 20_000, named); renew({ phase: 'provider' }); clock.pass(60_000); }), ORDER_ALIVE_MAX_MS);
	// Named without end: 30 minutes and the pause.
	assert.equal(await turn(({ clock, renew, named, pause }) => { renew({ phase: 'tool', timeoutMs: 5_000 }); clock.pass(40_000, named); pause(100_000); clock.pass(2 * ORDER_ALIVE_MAX_MS, named); }), ORDER_ALIVE_MAX_MS + 100_000);
});
