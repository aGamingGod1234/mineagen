import assert from 'node:assert/strict';
import test, { describe } from 'node:test';

import { AgentRegistry } from '../src/agent-registry.mjs';
import { classifyObservationTrigger } from '../src/dynamic-main.mjs';
import { FakePlanner, start, eventually, factToWireObservation, ManualTimerQueue } from './fixtures/dynamic-main-fixture.mjs';

const THREAT = '00000000-0000-4000-8000-0000000000aa';
const presented = (request) => JSON.parse(request.input.slice(request.input.indexOf('\n') + 1));
const settle = () => new Promise((resolve) => setTimeout(resolve, 40));

/** Counts scheduled model turns, which is what a wake costs. */
async function coordinatorWith(firstTurnTools = [], options = {}) {
	const registry = new AgentRegistry(), planner = new FakePlanner(registry), timers = new ManualTimerQueue();
	const results = [];
	planner.requestNativeTurn = async (request) => {
		planner.requests.push(request);
		const tools = planner.requests.length === 1 ? firstTurnTools : [{ kind: 'capabilities' }];
		for (const [index, tool] of tools.entries()) {
			results.push(await request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision, turnId: `turn-${planner.requests.length}`, callId: `call-${planner.requests.length}-${index}`, tool }).catch((error) => ({ error: error.code })));
		}
		return { status: 'completed', toolCalls: tools.length };
	};
	const run = await start({ registry, planner, goalSchedule: timers.schedule, cancelGoalSchedule: timers.cancel, ...options,
		config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
	run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Travel safely.' } });
	const raw = factToWireObservation({ player: { health: 20 } }, 1, 1, false, 1000);
	run.bridge.emit('observation', { agentId: 'agent-a', payload: raw });
	await eventually(() => planner.requests.length === 1);
	await settle();
	let sequence = 1;
	const emit = (changedFacts, player = {}, extra = {}) => {
		sequence += 1;
		const sample = structuredClone(raw);
		Object.assign(sample, { eventSequence: sequence, observedAtEpochMs: 1000 + sequence * 50, attention: true, changedFacts, ...extra });
		Object.assign(sample.player, player);
		run.bridge.emit('observation', { agentId: 'agent-a', payload: sample });
	};
	// As the server publishes a change of the drop ahead alone: no attention, no changed fact, sampleOnly.
	const emitSample = (dropAhead) => {
		sequence += 10;
		const sample = structuredClone(raw);
		Object.assign(sample, { eventSequence: sequence, observedAtEpochMs: 1000 + sequence * 50, attention: false, changedFacts: [], sampleOnly: true });
		if (dropAhead === null) delete sample.player.dropAhead;
		else sample.player.dropAhead = dropAhead;
		run.bridge.emit('observation', { agentId: 'agent-a', payload: sample });
	};
	const commands = () => run.bridge.sent.filter(({ type }) => type === 'action_command');
	return { run, planner, results, emit, emitSample, commands };
}

describe('drop edge wake', { concurrency: 8 }, () => {
test('a drop edge alone schedules no model turn, on the first and on repeated approaches', async () => {
	const { run, planner, emitSample } = await coordinatorWith();
	try {
		emitSample({ drop: 9, at: 2 });
		await settle();
		emitSample({ drop: 1, atLeast: true, at: 3 });
		await settle();
		emitSample(null);
		await settle();
		emitSample({ drop: 9, at: 1 });
		await settle();
		assert.equal(planner.requests.length, 1, 'three approaches, no extra model turn');
	} finally { await run.coordinator.stop(); }
});

test('a drop in the same sample never hides another wake reason', async () => {
	const { run, planner, emit } = await coordinatorWith();
	try {
		emit(['player.dropAhead', `threats.${THREAT}.targeting`], { dropAhead: { drop: 9, at: 2 } });
		await eventually(() => planner.requests.length === 2);
		assert.equal(presented(planner.requests[1]).trigger, 'threat');
	} finally { await run.coordinator.stop(); }
});

test('classifier: with the drop ignored, loop, resource, dimension and damage signals keep their wakes', () => {
	const sample = { player: { health: 20 } };
	const edge = { attention: false, changedFacts: [], sampleOnly: true };
	assert.deepEqual(classifyObservationTrigger(edge, sample), { attention: false, priority: 'ordinary', trigger: 'observation', sampleOnly: true });
	assert.deepEqual(classifyObservationTrigger({ attention: true, changedFacts: ['player.dropAhead'] }, sample), { attention: true, priority: 'ordinary', trigger: 'attention' });
	assert.equal(classifyObservationTrigger(edge, sample, { movementLoop: true }).trigger, 'movement_loop');
	assert.equal(classifyObservationTrigger(edge, sample, { resourceDiscovery: true }).trigger, 'resource_discovery');
	assert.equal(classifyObservationTrigger(edge, sample, { dimensionChanged: true }).trigger, 'dimension_changed');
	assert.equal(classifyObservationTrigger(edge, { player: { health: 15 } }, { previousPlayer: { health: 20 } }).trigger, 'damage');
	assert.equal(classifyObservationTrigger({ attention: true, changedFacts: ['player.dropAhead', 'player.fallDistance'] }, sample).trigger, 'fall');
	assert.equal(classifyObservationTrigger({ attention: true, changedFacts: ['player.dropAhead', 'player.health'] }, sample).sampleOnly, undefined);
});

async function heldSightingThenCompletion() {
	const holdTimers = [];
	const fixture = await coordinatorWith([{ kind: 'start_action', actionType: 'wait', arguments: { durationMs: 5000 } }], {
		setWakeHoldTimeout: (callback, delayMs) => { const timer = { callback, delayMs, cleared: false }; holdTimers.push(timer); return timer; },
		clearWakeHoldTimeout: (timer) => { timer.cleared = true; },
	});
	fixture.emit(['sighted']);
	await eventually(() => holdTimers.length === 1);
	const command = fixture.commands().at(-1);
	fixture.run.bridge.emit('action_result', { agentId: 'agent-a', payload: { goalRevision: 1, actionId: command.payload.actionId, state: 'SUCCEEDED', reasonCode: 'WAIT_DONE', actionType: 'wait', eventSequence: 50 } });
	await eventually(() => holdTimers[0].cleared);
	return fixture;
}

test('a completion observation that also carries the drop wakes with the held sighting', async () => {
	const { run, planner, emit } = await heldSightingThenCompletion();
	try {
		emit(['player.dropAhead'], { dropAhead: { drop: 9, at: 2 } });
		await eventually(() => planner.requests.length === 2);
		assert.equal(presented(planner.requests[1]).trigger, 'structure_sighted');
	} finally { await run.coordinator.stop(); }
});

test('a drop sample arriving after the action ended does not swallow its held wake', async () => {
	const { run, planner, emitSample } = await heldSightingThenCompletion();
	try {
		emitSample({ drop: 9, at: 2 });
		await eventually(() => planner.requests.length === 2);
		assert.equal(presented(planner.requests[1]).trigger, 'structure_sighted');
	} finally { await run.coordinator.stop(); }
});

test('each model wake says no guard is installed', async () => {
	const { run, planner, emit } = await coordinatorWith();
	try {
		assert.equal(presented(planner.requests[0]).now.guard, 'none installed');
		emit(['sighted']);
		await eventually(() => planner.requests.length === 2);
		assert.equal(presented(planner.requests[1]).now?.guard, 'none installed');
	} finally { await run.coordinator.stop(); }
});
});
