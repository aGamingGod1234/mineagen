import assert from 'node:assert/strict';
import test from 'node:test';
import { readdirSync } from 'node:fs';
import { copyFile, mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

import { AgentRegistry } from '../src/agent-registry.mjs';
import { AtomicAgentStore } from '../src/observed-memory-store.mjs';
import { EarlyGoalReader } from '../src/goal-early-start.mjs';
import { GoalSpecTranslator } from '../src/goal-spec-translator.mjs';
import { fileTurn } from '../src/file-turns.mjs';
import { LiveTaskViews } from '../src/live-task-view.mjs';
import { FakePlanner, ManualTimerQueue, eventually, factToWireObservation, immutableGoalSpec, start } from './fixtures/dynamic-main-fixture.mjs';

const REQUEST = Object.freeze({ requestId: '00000000-0000-4000-8000-000000000501', originalRequest: 'Get an "iron" pickaxe', candidateIds: ['minecraft:iron_pickaxe'] });
const GOAL = Object.freeze({ requestId: REQUEST.requestId, summary: 'Get an "iron" pickaxe, {soon}.', predicate: { type: 'inventory_contains', itemId: 'minecraft:iron_pickaxe', count: 1 } });
const step = (id, dependsOn = []) => ({ id, label: `Step ${id}`, kind: 'inventory', status: 'pending', dependsOn, detail: '', check: `has:minecraft:${id}*1`,
	evidence: { itemIds: [`minecraft:${id}`], count: 1, dimension: null, blockId: null, x: null, y: null, z: null } });
const PLAN = Object.freeze({ steps: [step('oak_log'), step('stone_pickaxe', ['oak_log'])] });
const ANSWER = JSON.stringify({ ...GOAL, plan: PLAN });

function read(text, size) {
	const reader = new EarlyGoalReader(), goals = [];
	for (let at = 0; at < text.length; at += size) {
		const goal = reader.push(text.slice(at, at + size));
		if (goal !== null) goals.push({ goal, at: at + size });
	}
	return goals;
}

test('the goal is read once, before the plan, however the answer is cut into pieces', () => {
	for (const size of [1, 3, 17, ANSWER.length]) {
		const goals = read(ANSWER, size);
		assert.equal(goals.length, 1, `pieces of ${size}`);
		assert.deepEqual(goals[0].goal, GOAL);
		if (size < 20) assert.ok(goals[0].at < ANSWER.indexOf('"plan"') + size);
	}
	assert.equal(read(JSON.stringify(GOAL, null, 1).replace(/\}$/, ', "plan": null}'), 5).length, 1, 'spaces and line breaks');
});

test('an answer that is not goal first gives no early goal', () => {
	for (const text of [
		JSON.stringify({ plan: PLAN, ...GOAL }), JSON.stringify(GOAL), 'Here is the goal: {"requestId"', '[1,2,3]',
		`{"requestId":"${'x'.repeat(70_000)}`, ANSWER.slice(0, ANSWER.indexOf('"predicate"') + 40),
	]) assert.deepEqual(read(text, 11), [], text.slice(0, 40));
});

function translate(answer, onGoal) {
	return new GoalSpecTranslator({ generate: async ({ onOutput }) => {
		for (let at = 0; onOutput && at < answer.length; at += 9) onOutput(answer.slice(at, at + 9));
		return answer;
	} }).translate(REQUEST, onGoal === undefined ? {} : { onGoal });
}

test('the early goal passes the same checks as the whole answer and equals it without the plan', async () => {
	const goals = [];
	const { plan, ...whole } = await translate(ANSWER, (goal) => goals.push(goal));
	assert.equal(plan.steps.length, 2);
	assert.deepEqual(goals, [whole]);
	assert.deepEqual(await translate(ANSWER), { ...whole, plan }, 'without a listener nothing is streamed and the answer is the same');

	for (const [change, code] of [[{ requestId: '00000000-0000-4000-8000-000000000599' }, 'GOAL_SPEC_REQUEST_MISMATCH'],
		[{ predicate: { ...GOAL.predicate, itemId: 'minecraft:diamond' } }, 'UNLISTED_GOAL_IDENTIFIER']]) {
		const refused = [];
		await assert.rejects(translate(JSON.stringify({ ...GOAL, ...change, plan: PLAN }), (goal) => refused.push(goal)), { code });
		assert.deepEqual(refused, []);
	}
});

const active = () => ({ agentId: 'agent-a', currentGoal: REQUEST.originalRequest, currentGoalSpec: null, goalRevision: 1 });
const seen = () => ({ ready: true, status: 'ready', player: { health: 20 }, world: { worldId: 'w', dimension: 'minecraft:overworld' }, inventory: { items: [{ itemId: 'minecraft:oak_log', count: 2 }] } });

test('a plan that arrives during play fills an empty plan with progress read from the bag, and never replaces one', async () => {
	const views = new LiveTaskViews(), record = active();
	await views.observe(record, seen());
	assert.equal(views.snapshot(record).plan, null);
	assert.equal(await views.adoptPlan(record, REQUEST.originalRequest, PLAN), true);
	assert.deepEqual(views.snapshot(record).plan.steps.map(({ id, status }) => [id, status]), [['oak_log', 'complete'], ['stone_pickaxe', 'pending']]);

	const own = new LiveTaskViews();
	await own.observe(record, seen());
	await own.operate(record, { operation: 'replace', plan: { steps: [step('oak_log')] } });
	assert.equal(await own.adoptPlan(record, REQUEST.originalRequest, PLAN), false);
	assert.equal(own.snapshot(record).plan.steps.length, 1);
});

test('a plan for a goal that is not being played yet waits for it, and another goal does not take it', async () => {
	const views = new LiveTaskViews(), record = active();
	views.suggest('agent-a', REQUEST.originalRequest, PLAN);
	assert.equal(await views.adoptPlan(record, REQUEST.originalRequest, PLAN), false);
	await views.observe({ ...record, currentGoal: 'Get wool' }, seen());
	assert.equal(await views.adoptPlan({ ...record, currentGoal: 'Get wool' }, REQUEST.originalRequest, PLAN), false);
	assert.equal(views.snapshot({ ...record, currentGoal: 'Get wool' }).plan, null);
	await views.observe(record, seen());
	assert.equal(views.snapshot(record).plan.steps.length, 2);
});

/** A coordinator whose translator gives the goal, then holds the plan until `finish` is called. */
async function held({ on = true, ask = true, ...dependencies } = {}) {
	const registry = new AgentRegistry(), planner = new FakePlanner(registry), timers = new ManualTimerQueue(), calls = [];
	planner.requestGoalSpec = (request) => new Promise((resolve, reject) => {
		const goal = { ...GOAL, requestId: request.request.requestId };
		calls.push({ request, resolve: (plan = PLAN) => resolve({ ...goal, ...(plan === null ? {} : { plan }) }), reject });
		request.onGoal?.(structuredClone(goal));
	});
	planner.cancelGoalSpec = (agentId, requestId) => {
		planner.goalSpecCancellations.push({ agentId, requestId });
		calls.find((call) => call.request.request.requestId === requestId)?.reject(Object.assign(new Error('Goal translation was cancelled'), { code: 'PLAN_CANCELLED' }));
		return true;
	};
	const traces = [], errors = [];
	const run = await start({ registry, planner, env: { ...process.env, MINEAGEN_GOAL_START_BEFORE_PLAN: on ? '' : 'off' }, traceWriter: { write: (row) => traces.push(row) },
		setGoalSpecTimeout: timers.schedule, clearGoalSpecTimeout: timers.cancel, ...dependencies });
	run.coordinator.on('runtimeError', (error) => errors.push(error));
	const proposals = () => run.bridge.sent.filter(({ type }) => type === 'goal_spec_proposal');
	const views = () => run.bridge.sent.filter(({ type }) => type === 'task_view');
	if (ask) {
		run.bridge.emit('goal_spec_request', { agentId: 'agent-a', payload: { ...REQUEST } });
		await eventually(() => calls.length === 1);
	}
	return { ...run, planner, timers, calls, traces, errors, proposals, views,
		answer: (status, reasonCode) => run.bridge.emit('goal_spec_result', { agentId: 'agent-a', payload: { requestId: REQUEST.requestId, status, reasonCode } }),
		play: async (operation = 'start', goalRevision = 1) => {
			run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation, goalRevision, goal: REQUEST.originalRequest, goalSpec: immutableGoalSpec(REQUEST.originalRequest, GOAL.predicate) } });
			await eventually(() => registry.get('agent-a').goalRevision === goalRevision);
		} };
}
const settle = () => new Promise((resolve) => setTimeout(resolve, 20));

test('off, Minecraft gets the goal only when the whole answer is written', async () => {
	const run = await held({ on: false });
	try {
		await settle();
		assert.equal(run.calls[0].request.onGoal, undefined);
		assert.equal(run.proposals().length, 0);
		run.calls[0].resolve();
		await eventually(() => run.proposals().length === 1);
		assert.deepEqual(run.proposals()[0].payload, GOAL);
	} finally { await run.coordinator.stop(); }
});

// The server starts the goal before it answers the proposal, so the start arrives first; either order keeps the plan.
for (const startFirst of [true, false]) {
	test(`on, the goal is sent while the plan is written, and the plan joins the game (${startFirst ? 'start' : 'answer'} first)`, async () => {
		const run = await held();
		try {
			await eventually(() => run.proposals().length === 1);
			assert.deepEqual(run.proposals()[0].payload, GOAL);
			if (startFirst) { await run.play(); run.answer('accepted', 'PROPOSAL_ACTIVATED'); } else { run.answer('accepted', 'PROPOSAL_ACTIVATED'); await run.play(); }
			run.bridge.emit('observation', { agentId: 'agent-a', payload: factToWireObservation({ world: { worldId: 'w', dimension: 'minecraft:overworld', gameTime: 1, dayTime: 1, raining: false, thundering: false } }, 1, 1, false, Date.now()) });
			await settle();
			assert.deepEqual(run.planner.goalSpecCancellations, []);
			run.calls[0].resolve();
			await settle();
			run.bridge.emit('task_view_request', { agentId: 'agent-a', payload: { goalRevision: 1 } });
			await eventually(() => run.views().at(-1)?.payload.plan?.steps.length === 2);
			assert.equal(run.proposals().length, 1, 'one goal, sent once');
			assert.equal(run.timers.pendingCount, 0);
			assert.deepEqual(run.errors, []);
		} finally { await run.coordinator.stop(); }
	});
}

test('on, a death keeps the plan coming; a stop, its own end and another goal drop it quietly', async () => {
	for (const [operation, kept] of [['dead', true], ['stop', false], ['complete', false], ['replace', false]]) {
		const run = await held();
		try {
			await run.play();
			run.answer('accepted', 'PROPOSAL_ACTIVATED');
			run.bridge.emit('goal_control', { agentId: 'agent-a', payload: operation === 'replace' ? { operation, goalRevision: 2, goal: 'Get wool', goalSpec: immutableGoalSpec('Get wool') } : operation === 'dead'
				? { operation, goalRevision: 1, death: { cause: 'fell', dimensionId: 'minecraft:overworld', x: 0, y: 64, z: 0, respawnDimensionId: 'minecraft:overworld', respawnX: 0, respawnY: 64, respawnZ: 0, respawnYaw: 0, respawnPitch: 0, respawnForced: false, gameMode: 'survival', diedAtEpochMs: 2 } }
				: { operation, goalRevision: 2 } });
			await settle();
			assert.equal(run.planner.goalSpecCancellations.length, kept ? 0 : 1, operation);
			assert.deepEqual(run.errors, [], operation);
		} finally { await run.coordinator.stop(); }
	}
});

test('on, a goal Minecraft refuses stops that answer and is asked again once, with the reason', async () => {
	const run = await held();
	try {
		await eventually(() => run.proposals().length === 1);
		run.answer('rejected', 'INVALID_GOAL_PREDICATE');
		await settle();
		assert.equal(run.planner.goalSpecCancellations.length, 1);
		assert.equal(run.timers.pendingCount, 1);
		assert.deepEqual(run.errors, []);
		void run.timers.runNext();
		await eventually(() => run.calls.length === 2 && run.proposals().length === 2);
		assert.equal(run.calls[1].request.correctiveFeedback.reasonCode, 'INVALID_GOAL_PREDICATE');
		assert.deepEqual(run.calls[1].request.correctiveFeedback.rejectedProposal, GOAL);
		run.calls[1].resolve();
		await eventually(() => run.timers.pendingCount === 1);
		run.answer('accepted', 'PROPOSAL_STAGED');
		await settle();
		assert.equal(run.timers.pendingCount, 0);
	} finally { await run.coordinator.stop(); }
});

test('on, a plan that fails before Minecraft answers leaves the sent goal standing and asks no second one', async () => {
	const run = await held();
	try {
		await eventually(() => run.proposals().length === 1);
		run.calls[0].reject(Object.assign(new Error('provider went away'), { code: 'PROVIDER_UNAVAILABLE' }));
		await eventually(() => run.timers.pendingCount === 1);
		void run.timers.runNext();
		await eventually(() => run.proposals().length === 2);
		assert.deepEqual(run.proposals()[1].payload, GOAL);
		assert.equal(run.calls.length, 1);
		run.answer('accepted', 'PROPOSAL_ACTIVATED');
		await settle();
		assert.equal(run.timers.pendingCount, 0);
	} finally { await run.coordinator.stop(); }
});

test('on, a plan that fails after the goal started costs only the plan', async () => {
	const run = await held();
	try {
		await run.play();
		run.answer('accepted', 'PROPOSAL_ACTIVATED');
		run.calls[0].reject(Object.assign(new Error('provider went away'), { code: 'PROVIDER_UNAVAILABLE' }));
		await settle();
		assert.equal(run.timers.pendingCount, 0);
		assert.equal(run.proposals().length, 1);
		assert.deepEqual(run.errors, []);
		assert.equal(run.planner.goalSpecCancellations.length, 1, 'the translator is retired');
	} finally { await run.coordinator.stop(); }
});

const ONE_STEP = { steps: [step('oak_log')] };
const observe = (run, goalRevision) => run.bridge.emit('observation', { agentId: 'agent-a', payload: factToWireObservation({ world: { worldId: 'w', dimension: 'minecraft:overworld', gameTime: 1, dayTime: 1, raining: false, thundering: false } }, goalRevision, 1, false, Date.now()) });
const plan = async (run, goalRevision) => {
	const before = run.views().length;
	run.bridge.emit('task_view_request', { agentId: 'agent-a', payload: { goalRevision } });
	await eventually(() => run.views().length > before);
	return run.views().at(-1).payload.plan?.steps.length ?? null;
};
/** Saving and loading a plan takes disk time, so the goal's plan is asked for until it has this many steps. */
const showsPlan = (run, goalRevision, steps, what = `goal ${goalRevision}`) => eventually(async () => (await plan(run, goalRevision)) === steps, `${what}: a plan of ${steps} steps`);

const AGAIN = { ...REQUEST, requestId: '00000000-0000-4000-8000-000000000502' };
const queueAgain = (run) => run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'queue', goalRevision: 1, goal: REQUEST.originalRequest, goalSpec: immutableGoalSpec(REQUEST.originalRequest, GOAL.predicate, 2) } });
const endAndPlayNext = async (run) => {
	run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'complete', goalRevision: 2 } });
	await eventually(() => run.registry.get('agent-a').goalRevision === 2);
	run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 3, goal: REQUEST.originalRequest, goalSpec: immutableGoalSpec(REQUEST.originalRequest, GOAL.predicate, 2) } });
	await eventually(() => run.registry.get('agent-a').goalRevision === 3);
	observe(run, 3);
	await settle();
};

test('the same words asked again and queued: each goal gets its own plan, whichever is written first, as with the switch off', async () => {
	for (const order of ['off', 'first plan first', 'second plan first', 'first plan stored before the repeat', 'second fails']) {
		const run = await held({ on: order !== 'off' });
		try {
			if (order === 'off') { run.calls[0].resolve(ONE_STEP); await eventually(() => run.proposals().length === 1); }
			await run.play();
			run.answer('accepted', 'PROPOSAL_ACTIVATED');
			observe(run, 1);
			await settle();
			if (order === 'first plan stored before the repeat') { run.calls[0].resolve(ONE_STEP); await settle(); }
			run.bridge.emit('goal_spec_request', { agentId: 'agent-a', payload: AGAIN });
			await eventually(() => run.calls.length === 2);
			await settle();
			assert.equal(run.proposals().length, 1, 'words already played wait for the whole answer');
			if (order === 'first plan first') { run.calls[0].resolve(ONE_STEP); await settle(); }
			if (order === 'second fails') run.calls[1].reject(Object.assign(new Error('provider went away'), { code: 'PROVIDER_UNAVAILABLE' }));
			else {
				run.calls[1].resolve();
				await eventually(() => run.proposals().length === 2);
				queueAgain(run);
				run.bridge.emit('goal_spec_result', { agentId: 'agent-a', payload: { requestId: AGAIN.requestId, status: 'accepted', reasonCode: 'PROPOSAL_ACTIVATED' } });
			}
			await settle();
			if (['second plan first', 'second fails'].includes(order)) { run.calls[0].resolve(ONE_STEP); await settle(); }
			await showsPlan(run, 1, 1, `${order}: the first goal`);
			if (order === 'second fails') continue;
			await endAndPlayNext(run);
			await showsPlan(run, 3, 2, `${order}: the queued goal`);
			assert.deepEqual(run.errors, [], order);
		} finally { await run.coordinator.stop(); }
	}
});

test('on, a drafted request asked again: the older plan never replaces the newer one', async () => {
	for (const olderFirst of [true, false]) {
		const run = await held();
		try {
			run.answer('accepted', 'PROPOSAL_STAGED');
			if (olderFirst) { run.calls[0].resolve(ONE_STEP); await settle(); }
			run.bridge.emit('goal_spec_request', { agentId: 'agent-a', payload: AGAIN });
			await eventually(() => run.calls.length === 2);
			await settle();
			assert.equal(run.proposals().length, olderFirst ? 2 : 1);
			if (olderFirst) await run.play();
			run.calls[1].resolve();
			await eventually(() => run.proposals().length === 2);
			await settle();
			if (!olderFirst) { run.calls[0].resolve(ONE_STEP); await settle(); await run.play(); }
			observe(run, 1);
			await settle();
			await showsPlan(run, 1, 2);
			assert.deepEqual(run.errors, []);
		} finally { await run.coordinator.stop(); }
	}
});

test('on, words of a stopped goal asked again start early again', async () => {
	const run = await held();
	try {
		await run.play();
		run.answer('accepted', 'PROPOSAL_ACTIVATED');
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'stop', goalRevision: 2 } });
		await settle();
		run.bridge.emit('goal_spec_request', { agentId: 'agent-a', payload: AGAIN });
		await eventually(() => run.proposals().length === 2);
		assert.equal(run.calls.length, 2);
	} finally { await run.coordinator.stop(); }
});

test('on, a queued goal keeps its plan coming when the goal before it ends', async () => {
	const run = await held();
	try {
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Get wool', goalSpec: immutableGoalSpec('Get wool') } });
		await eventually(() => run.registry.get('agent-a').goalRevision === 1);
		// The start above cancelled the first request, as on main; the queued one follows.
		run.bridge.emit('goal_spec_request', { agentId: 'agent-a', payload: { ...REQUEST, requestId: '00000000-0000-4000-8000-000000000503' } });
		await eventually(() => run.proposals().length === 2);
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'queue', goalRevision: 1, goal: REQUEST.originalRequest, goalSpec: immutableGoalSpec(REQUEST.originalRequest, GOAL.predicate) } });
		run.bridge.emit('goal_spec_result', { agentId: 'agent-a', payload: { requestId: '00000000-0000-4000-8000-000000000503', status: 'accepted', reasonCode: 'PROPOSAL_ACTIVATED' } });
		await eventually(() => run.registry.get('agent-a').queue.length === 1);
		const cancelled = run.planner.goalSpecCancellations.length;
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'complete', goalRevision: 2 } });
		await eventually(() => run.registry.get('agent-a').goalRevision === 2);
		await settle();
		assert.equal(run.planner.goalSpecCancellations.length, cancelled);
		await run.play('start', 3);
		observe(run, 3);
		run.calls[1].resolve();
		await settle();
		await showsPlan(run, 3, 2);
	} finally { await run.coordinator.stop(); }
});

/** A goal control, then the next sample of the world, as in play; Minecraft sends none for a stopped goal. */
async function control(run, operation, goalRevision, fields = {}) {
	run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation, goalRevision, ...fields } });
	await eventually(() => run.registry.get('agent-a').goalRevision === goalRevision);
	observe(run, goalRevision);
	await settle();
}
const playing = (goalRevision) => ({ agentId: 'agent-a', provider: 'codex', model: 'gpt-5.6-sol', reasoningEffort: 'high', serviceTier: 'priority', state: 'STARTING', goalRevision, queue: [],
	currentGoal: REQUEST.originalRequest, currentGoalSpec: immutableGoalSpec(REQUEST.originalRequest, GOAL.predicate) });
async function started(dependencies, accepted = true) {
	const run = await held(dependencies);
	await run.play();
	if (accepted) run.answer('accepted', 'PROPOSAL_ACTIVATED');
	observe(run, 1);
	await settle();
	return run;
}

test('on, a plan lost to a pause is asked for again once the goal goes on, and only once', async () => {
	for (const goesOn of ['resume', 'steer']) {
		const run = await started();
		const onward = (goalRevision) => control(run, goesOn, goalRevision, goesOn === 'steer' ? { goal: `${REQUEST.originalRequest}. Stay near home.` } : {});
		try {
			await control(run, 'stop', 2);
			assert.equal(run.calls.length, 1, 'nothing is asked while the bot is paused');
			await onward(3);
			assert.equal(run.calls.length, 2, goesOn);
			assert.equal(run.calls[1].request.request.originalRequest, REQUEST.originalRequest);
			assert.notEqual(run.calls[1].request.request.requestId, REQUEST.requestId);
			await control(run, 'stop', 4);
			await onward(5);
			assert.equal(run.calls.length, 2, 'a second pause neither stops that answer nor asks a third time');
			run.calls[1].resolve();
			await settle();
			await showsPlan(run, 5, 2);
			assert.equal(run.proposals().length, 1, 'the goal itself is not sent again');
			assert.deepEqual(run.errors, []);
		} finally { await run.coordinator.stop(); }
	}
});

test('on, two samples in a row ask once', async () => {
	const run = await started();
	try {
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'stop', goalRevision: 2 } });
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'resume', goalRevision: 3 } });
		await eventually(() => run.registry.get('agent-a').goalRevision === 3);
		observe(run, 3); observe(run, 3);
		await settle();
		assert.equal(run.calls.length, 2);
	} finally { await run.coordinator.stop(); }
});

test('on, a plan lost with the connection is asked for again when Minecraft is back, also before it accepted the goal', async () => {
	for (const accepted of [true, false]) {
		const run = await started({}, accepted);
		try {
			run.bridge.emit('disconnected');
			await eventually(() => run.registry.get('agent-a').state === 'DISCONNECTED');
			run.bridge.emit('ready', { serverInstanceId: 'test', registry: [playing(1)] });
			await eventually(() => run.registry.get('agent-a').state === 'STARTING');
			await settle();
			observe(run, 1);
			await eventually(() => run.calls.length === 2);
			run.calls[1].resolve();
			await settle();
			await showsPlan(run, 1, 2);
		} finally { await run.coordinator.stop(); }
	}
});

async function memory(t) {
	const directory = await mkdtemp(join(tmpdir(), 'early-goal-'));
	t.after(() => rm(directory, { recursive: true, force: true }));
	return directory;
}
/**
 * The next coordinator, on what the last one saved, with the goal still being played. It returns once the first sample
 * in the world has loaded the saved plan, or with `loaded: false` once that sample has begun to read it.
 */
async function restarted(memoryDirectory, on = true, { loaded = true } = {}) {
	const run = await held({ on, memoryDirectory, ask: false, initialRegistry: [playing(1)] });
	await settle();
	// Minecraft's first samples come before the body is in the world.
	run.bridge.emit('observation', { agentId: 'agent-a', payload: { goalRevision: 1, observedAtEpochMs: Date.now(), ready: false, status: 'PLAYER_UNAVAILABLE', eventSequence: 1, attention: false, changedFacts: [] } });
	await settle();
	assert.equal(run.calls.length, 0, 'not before the body is there');
	const original = LiveTaskViews.prototype.observe;
	let reading = null;
	LiveTaskViews.prototype.observe = function (record, observation, ...rest) {
		const done = original.call(this, record, observation, ...rest);
		if (observation.ready === true) reading ??= done;
		return done;
	};
	try {
		observe(run, 1);
		await eventually(() => reading !== null);
	} finally { LiveTaskViews.prototype.observe = original; }
	if (loaded) await reading;
	await settle();
	return run;
}

test('on, a plan lost to a restart of the coordinator is asked for again by the next one', async (t) => {
	const memoryDirectory = await memory(t), first = await started({ memoryDirectory });
	// As the real scheduler does: closing it ends every translation still running.
	const close = first.scheduler.close.bind(first.scheduler);
	first.scheduler.close = (reason) => { for (const call of first.calls) call.reject(Object.assign(new Error(reason), { code: 'PLAN_CANCELLED' })); return close(reason); };
	await first.coordinator.stop();
	const next = await restarted(memoryDirectory);
	try {
		await eventually(() => next.calls.length === 1);
		next.calls[0].resolve();
		await settle();
		await showsPlan(next, 1, 2);
	} finally { await next.coordinator.stop(); }
	const third = await restarted(memoryDirectory);
	try { assert.equal(third.calls.length, 0, 'the plan came, so nothing is owed'); } finally { await third.coordinator.stop(); }
});

test('on, a queued goal whose plan was cut off gets it once it is played', async () => {
	const words = 'Get wool', wool = { currentGoal: words, currentGoalSpec: immutableGoalSpec(words) };
	const queue = [{ goal: REQUEST.originalRequest, goalRevision: 1, goalSpec: immutableGoalSpec(REQUEST.originalRequest, GOAL.predicate) }];
	const run = await held({ ask: false, initialRegistry: [{ ...playing(1), ...wool }] });
	try {
		run.bridge.emit('goal_spec_request', { agentId: 'agent-a', payload: { ...REQUEST } });
		await eventually(() => run.proposals().length === 1);
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'queue', goalRevision: 1, goal: REQUEST.originalRequest, goalSpec: queue[0].goalSpec } });
		run.answer('accepted', 'PROPOSAL_ACTIVATED');
		await settle();
		run.bridge.emit('disconnected');
		await eventually(() => run.registry.get('agent-a').state === 'DISCONNECTED');
		run.bridge.emit('ready', { serverInstanceId: 'test', registry: [{ ...playing(1), ...wool, queue }] });
		await eventually(() => run.registry.get('agent-a').state === 'STARTING');
		observe(run, 1);
		await settle();
		assert.equal(run.calls.length, 1, 'not while the goal before it is played');
		await endAndPlayNext(run);
		assert.equal(run.calls.length, 2);
		run.calls[1].resolve();
		await settle();
		await showsPlan(run, 3, 2);
	} finally { await run.coordinator.stop(); }
});

/** The bot's own one-step plan, as a coordinator saves it. */
async function writeOwnPlan(memoryDirectory) {
	const views = new LiveTaskViews({ directory: join(memoryDirectory, 'plans') });
	await views.observe(playing(1), seen());
	await views.operate(playing(1), { operation: 'replace', plan: ONE_STEP });
	await views.flush();
}

test('after a crash, a view asked for while the saved plan is still being read waits for it', async (t) => {
	const crashed = await memory(t);
	await writeOwnPlan(crashed);
	const [saved] = readdirSync(join(crashed, 'plans')).filter((name) => name.endsWith('.json'));
	// A slow disk: the read takes its turn only after this one ends.
	const disk = Promise.withResolvers(), slow = fileTurn(join(crashed, 'plans', saved), () => disk.promise);
	const next = await restarted(crashed, true, { loaded: false });
	try {
		const shown = plan(next, 1);
		await new Promise((resolve) => setTimeout(resolve, 100));
		assert.deepEqual(next.views().map(({ payload }) => payload.plan), [], 'no view that says there is no plan');
		disk.resolve();
		await slow;
		assert.equal(await shown, 1);
		assert.deepEqual(next.errors, []);
	} finally { disk.resolve(); await next.coordinator.stop(); }
});

test('after a crash nothing is asked with the switch off, or when the bot had written its own plan', async (t) => {
	for (const how of ['owed', 'off', 'own plan']) {
		const memoryDirectory = await memory(t), crashed = await memory(t), first = await started({ memoryDirectory });
		try {
			// Only the finished file: others are still being written while the coordinator runs.
			let owed;
			await eventually(() => (owed = readdirSync(memoryDirectory).find((name) => name.startsWith('plan-owed') && name.endsWith('.json'))) !== undefined);
			await copyFile(join(memoryDirectory, owed), join(crashed, owed));
		} finally { await first.coordinator.stop(); }
		if (how === 'own plan') {
			await writeOwnPlan(crashed);
		}
		const next = await restarted(crashed, how !== 'off');
		try {
			if (how === 'owed') await eventually(() => next.calls.length === 1);
			assert.equal(next.calls.length, how === 'owed' ? 1 : 0, how);
			if (how === 'own plan') assert.equal(await plan(next, 1), 1);
		} finally { await next.coordinator.stop(); }
	}
});

test('on, nothing is asked again when the plan came, failed, or the switch is off', async () => {
	for (const [how, on] of [['came', true], ['no usable plan', true], ['failed', true], ['off', false]]) {
		const run = await started({ on });
		try {
			if (how === 'came') run.calls[0].resolve();
			if (how === 'no usable plan') run.calls[0].resolve(null);
			if (how === 'failed') run.calls[0].reject(Object.assign(new Error('no'), { code: 'PROVIDER_FAILED' }));
			await settle();
			observe(run, 1);
			await settle();
			const asked = run.calls.length;
			assert.equal(asked, 1, how);
			await control(run, 'stop', 2);
			await control(run, 'resume', 3);
			assert.equal(run.calls.length, asked, how);
		} finally { await run.coordinator.stop(); }
	}
});

test('shutdown waits for an outstanding plan save even when the provider never finishes', async t => {
	const directory = await memory(t);
	const gate = Promise.withResolvers();
	let saving = false, stopped = false;
	const original = AtomicAgentStore.prototype.write;
	const mock = t.mock.method(AtomicAgentStore.prototype, 'write', async function (agentId, value, ...rest) {
		if (Array.isArray(value) && value[0]?.originalRequest === REQUEST.originalRequest) {
			saving = true;
			await gate.promise;
		}
		return original.call(this, agentId, value, ...rest);
	});
	const run = await started({ memoryDirectory: directory });
	const closing = run.coordinator.stop().then(() => { stopped = true; });
	try {
		await eventually(() => saving);
		await settle();
		assert.equal(stopped, false, 'the save is still blocked');
	} finally {
		gate.resolve();
		await closing;
		mock.mock.restore();
	}
	const next = await restarted(directory);
	try { await eventually(() => next.calls.length === 1); }
	finally { await next.coordinator.stop(); }
});

test('a failed one-shot plan retry retires its own translator without asking a third time', async () => {
	const run = await started();
	try {
		await control(run, 'stop', 2);
		await control(run, 'resume', 3);
		assert.equal(run.calls.length, 2);
		const retryId = run.calls[1].request.request.requestId;
		run.calls[1].reject(Object.assign(new Error('failed retry'), { code: 'PROVIDER_FAILED' }));
		await settle();
		assert.deepEqual(run.planner.goalSpecCancellations.filter(row => row.requestId === retryId), [{ agentId: 'agent-a', requestId: retryId }]);
		observe(run, 3);
		await settle();
		assert.equal(run.calls.length, 2);
		assert.deepEqual(run.errors, []);
	} finally { await run.coordinator.stop(); }
});
