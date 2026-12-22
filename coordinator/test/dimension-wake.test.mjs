import { compactEventInstruction } from '../src/dynamic-main.mjs';
import assert from 'node:assert/strict';
import test from 'node:test';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { buildNativeEventInput, classifyObservationTrigger, mergePlannerRequest, NEW_CONTEXT_EVENT_INSTRUCTION } from '../src/dynamic-main.mjs';

const NETHER_ENTRY = 'Entered the Nether: contexts lists its dangers and armed reflexes.';
import { FakePlanner, RecordingGoalSupervisor, eventually, start } from './fixtures/dynamic-main-fixture.mjs';

// Travel through a portal reaches the model as its own ordinary notification, whatever action owns the body.

const CONFIG = { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } };
const OVERWORLD = 'minecraft:overworld';
const NETHER = 'minecraft:the_nether';
const GENERIC = /^Update; act on fresh facts\./;
const tick = () => new Promise((resolve) => setImmediate(resolve));
const instructionOf = (request) => request.input.split('\n')[0];
const wake = (request) => JSON.parse(request.input.split('\n')[1]);

function world(dimension, sequence = 1) {
	return { dimension, gameTime: 1_000 + sequence, dayTime: 1_000 + sequence, raining: false, thundering: false };
}
function observation(sequence, { dimension = OVERWORLD, attention = true, health = 20, changedFacts = ['blocks'], goalRevision = 1 } = {}) {
	return { agentId: 'agent-a', payload: { goalRevision, eventSequence: sequence, attention, observedAtEpochMs: sequence, changedFacts,
		observation: { player: { x: sequence % 7, y: 64, z: 0, health }, items: [], entities: [], blocks: [], inventory: { items: [], tagCounts: {} }, world: world(dimension, sequence) } } };
}

/** A coordinator whose first turn optionally starts something that owns the body; later turns are scripted. */
async function coordinator({ firstTool = null, turns = [] } = {}) {
	const registry = new AgentRegistry();
	const planner = new FakePlanner(registry);
	const rows = [];
	planner.getExecutionSettings = () => ({ provider: 'codex', model: 'gpt-5.6-sol', reasoningEffort: 'high' });
	planner.requestNativeTurn = async (request) => {
		planner.requests.push(request);
		const turn = planner.requests.length;
		if (turn === 1) {
			if (firstTool !== null) await request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision, turnId: 'turn-1', callId: 'c1', tool: firstTool });
			return { toolCalls: firstTool === null ? 0 : 1 };
		}
		return await turns[turn - 2]?.(request) ?? { toolCalls: 0 };
	};
	const run = await start({ registry, planner, goalSupervisor: new RecordingGoalSupervisor(), traceWriter: { write(event, fields) { rows.push({ event, ...fields }); } }, config: CONFIG });
	run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Beat the game.' } });
	run.bridge.emit('observation', observation(1));
	await eventually(() => rows.some(({ event }) => event === 'native_turn_completed'));
	return { run, planner, rows };
}

test('a dimension edge is its own ordinary trigger; danger in the same sample keeps precedence', () => {
	const moved = { previousPlayer: { health: 20 }, dimensionChanged: true };
	assert.deepEqual(classifyObservationTrigger({ attention: true, changedFacts: ['world.dimension'] }, { player: { health: 20 } }, moved),
		{ attention: true, priority: 'ordinary', trigger: 'dimension_changed' });
	assert.equal(classifyObservationTrigger({ attention: false }, { player: { health: 20 } }, moved).trigger, 'dimension_changed');
	assert.deepEqual(classifyObservationTrigger({ attention: true, changedFacts: ['world.dimension'] }, { player: { health: 12 } }, moved),
		{ attention: true, priority: 'urgent', trigger: 'damage' });
	// An ordinary server reason that arrives with the edge is named as the edge; an urgent one is kept.
	assert.equal(classifyObservationTrigger({ trigger: 'attention' }, { player: { health: 20 } }, moved).trigger, 'dimension_changed');
	assert.equal(classifyObservationTrigger({ trigger: 'lava' }, { player: { health: 20 } }, moved).trigger, 'lava');
	assert.equal(classifyObservationTrigger({ attention: true }, { player: { health: 20 } }, { dimensionChanged: false }).trigger, 'attention');
});

test('a dimension edge outranks ordinary healing in the same sample, after urgent danger', () => {
	const moved = { previousPlayer: { health: 20 }, dimensionChanged: true };
	assert.equal(classifyObservationTrigger({ attention: true, changedFacts: ['world.dimension', 'survival.heal_opportunity'] }, { player: { health: 20 } }, moved).trigger, 'dimension_changed');
	assert.equal(classifyObservationTrigger({ attention: true, changedFacts: ['survival.low_health_no_food'] }, { player: { health: 20 } }, moved).trigger, 'low_health');
	assert.equal(classifyObservationTrigger({ attention: true }, { player: { health: 20 } }, { ...moved, movementLoop: true }).trigger, 'movement_loop');
	assert.equal(classifyObservationTrigger({ attention: true, changedFacts: ['survival.heal_opportunity'] }, { player: { health: 20 } }, { dimensionChanged: false }).trigger, 'heal_opportunity');
});

test('a standalone action does not hold the dimension wake; it carries the assessment once', async () => {
	const { run, planner, rows } = await coordinator({ firstTool: { kind: 'start_action', actionType: 'wait', arguments: { durationMs: 5000 } } });
	try {
		assert.equal(instructionOf(planner.requests[0]), compactEventInstruction(NEW_CONTEXT_EVENT_INSTRUCTION), 'the goal start carries it');
		run.bridge.emit('observation', observation(2, { changedFacts: ['sighted'] }));
		await eventually(() => rows.some(({ event }) => event === 'native_wake_deferred_for_action'));
		run.bridge.emit('observation', observation(3, { dimension: NETHER, changedFacts: ['world.dimension'] }));
		await eventually(() => planner.requests.length === 2);
		assert.equal(wake(planner.requests[1]).trigger, 'dimension_changed');
		assert.equal(instructionOf(planner.requests[1]), `${compactEventInstruction(NEW_CONTEXT_EVENT_INSTRUCTION)} ${NETHER_ENTRY}`);
		assert.match(wake(planner.requests[1]).situation, /^the_nether, no day cycle;/);
		await eventually(() => rows.filter(({ event }) => event === 'native_turn_completed').length === 2);
		run.bridge.emit('observation', observation(4, { dimension: NETHER, changedFacts: ['blocks'], attention: true, health: 20 }));
		const command = run.bridge.sent.find(({ type }) => type === 'action_command');
		run.bridge.emit('action_result', { agentId: 'agent-a', payload: { goalRevision: 1, actionId: command.payload.actionId, state: 'SUCCEEDED', reasonCode: 'WAIT_DONE', actionType: 'wait', eventSequence: 50 } });
		run.bridge.emit('observation', observation(51, { dimension: NETHER }));
		await eventually(() => planner.requests.length === 3);
		assert.match(instructionOf(planner.requests[2]), GENERIC);
	} finally { await run.coordinator.stop(); }
});

test('a standalone action does not hold a portal crossing that arrives with a healing chance', async () => {
	const { run, planner } = await coordinator({ firstTool: { kind: 'start_action', actionType: 'wait', arguments: { durationMs: 5000 } } });
	try {
		run.bridge.emit('observation', observation(2, { dimension: NETHER, changedFacts: ['world.dimension', 'survival.heal_opportunity'] }));
		await eventually(() => planner.requests.length === 2);
		assert.equal(wake(planner.requests[1]).trigger, 'dimension_changed');
		assert.equal(instructionOf(planner.requests[1]), `${compactEventInstruction(NEW_CONTEXT_EVENT_INSTRUCTION)} ${NETHER_ENTRY}`);
	} finally { await run.coordinator.stop(); }
});

test('a queued dimension wake keeps its name when a routine wake merges into it; danger still takes over', () => {
	const wakeOf = (trigger, priority = 'ordinary') => ({ goalRevision: 1, priority, trigger, nativeEvent: { event: 'observation', trigger, observation: { trigger } } });
	const merged = mergePlannerRequest(wakeOf('dimension_changed'), wakeOf('attention'));
	assert.deepEqual([merged.trigger, merged.nativeEvent.trigger, merged.nativeEvent.observation.trigger], ['dimension_changed', 'dimension_changed', 'attention'], 'newest facts, the crossing named');
	const danger = mergePlannerRequest(wakeOf('dimension_changed'), wakeOf('damage', 'urgent'));
	assert.deepEqual([danger.priority, danger.trigger, danger.nativeEvent.trigger], ['urgent', 'damage', 'damage']);
	assert.equal(mergePlannerRequest(wakeOf('attention'), wakeOf('structure_sighted')).trigger, 'structure_sighted');
});

test('queued danger and a crossing merge in either order into a danger wake that shows the Nether', () => {
	const facts = (dimension, health) => ({ player: { x: 0, y: 64, z: 0, health }, items: [], entities: [], blocks: [], inventory: { items: [], tagCounts: {} }, world: world(dimension) });
	const wakeOf = (trigger, priority, dimension) => ({ goalRevision: 1, priority, trigger, nativeEvent: { event: 'observation', trigger, observation: facts(dimension, 12) } });
	const damage = wakeOf('damage', 'urgent', OVERWORLD);
	const crossing = wakeOf('dimension_changed', 'ordinary', NETHER);
	for (const [label, merged] of [['danger first', mergePlannerRequest(damage, crossing)], ['crossing first', mergePlannerRequest(crossing, wakeOf('damage', 'urgent', NETHER))]]) {
		assert.deepEqual([merged.priority, merged.trigger, merged.nativeEvent.trigger], ['urgent', 'damage', 'damage'], label);
		// The crossing raises the pending assessment (newContext); danger keeps its own instruction and the next wake carries it.
		const input = buildNativeEventInput({ goalRevision: 1, currentGoal: 'Beat the game.' }, { ...merged.nativeEvent, newContext: true });
		assert.match(instructionOf({ input }), GENERIC, label);
		assert.equal(wake({ input }).trigger, 'damage', label);
		assert.match(wake({ input }).situation, /^the_nether/, `${label}: the header shows the new dimension`);
	}
	const routine = { ...damage, priority: 'ordinary', trigger: 'attention', nativeEvent: { ...damage.nativeEvent, trigger: 'attention' } };
	assert.equal(mergePlannerRequest(damage, routine).nativeEvent.trigger, 'damage', 'any later ordinary wake leaves danger named');
});
