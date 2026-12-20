import test from 'node:test';
import assert from 'node:assert/strict';
import { mergePlannerRequest } from '../src/observation-facts.mjs';
import { buildNativeEventInput } from '../src/wake-input.mjs';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { DEATH, FakePlanner, eventually, factToWireObservation, start } from './fixtures/dynamic-main-fixture.mjs';

// The model presses respawn inside its own turn, so the respawn wake waits in the queue until that turn ends. A routine
// wake that arrives meanwhile merges into it; under wake.respawnLead the respawn keeps its name, as a dimension change does.

const dimension = 'minecraft:overworld';
const death = { x: 30, y: 64, z: 0, dimensionId: dimension, cause: 'Probe was slain by Zombie', diedAtEpochMs: 1_000 };
const recovery = { lastDeath: death, lastLostInventory: [{ itemId: 'minecraft:iron_pickaxe', count: 1 }], dropTicking: { tickedSeconds: 20, tickingNow: false, simulationDistance: 6 } };
const facts = (sequence) => ({ ready: true, observedAtEpochMs: 2_000 + sequence, position: { x: 0, y: 64, z: 0 }, player: { x: 0, y: 64, z: 0, health: 20 },
	items: [], entities: [], blocks: [], inventory: { items: [], tagCounts: {} }, world: { dimension, gameTime: 1_000 + sequence, dayTime: 1_000 + sequence }, recovery, sequence });
const wakeOf = (trigger, sequence, priority = 'ordinary') => ({ goalRevision: 1, priority, trigger, eventSequence: sequence,
	nativeEvent: { event: 'observation', trigger, eventSequence: sequence, observation: facts(sequence) } });
const LEAD = /Respawned\. Your drops wait/;
const record = { goalRevision: 1, currentGoal: 'Beat the game.' };
// A respawn always leaves the re-read pending (dynamic-main #pendingAssessment), so its wake is a new-context wake.
const input = (nativeEvent) => buildNativeEventInput(record, { ...nativeEvent, newContext: true });

function withSwitch(value, run) {
	const before = process.env.MINEAGEN_WAKE_RESPAWN_LEAD;
	const restore = () => { if (before === undefined) delete process.env.MINEAGEN_WAKE_RESPAWN_LEAD; else process.env.MINEAGEN_WAKE_RESPAWN_LEAD = before; };
	if (value === undefined) delete process.env.MINEAGEN_WAKE_RESPAWN_LEAD; else process.env.MINEAGEN_WAKE_RESPAWN_LEAD = value;
	let result;
	try { result = run(); } catch (error) { restore(); throw error; }
	// An async run keeps the switch until it settles.
	if (typeof result?.then === 'function') return result.finally(restore);
	restore();
	return result;
}

test('off (the default): a later routine wake replaces the queued respawn, and the turn has no respawn lead', () => withSwitch(undefined, () => {
	const merged = mergePlannerRequest(wakeOf('respawn', 1), wakeOf('observation', 2));
	assert.deepEqual([merged.trigger, merged.nativeEvent.trigger], ['observation', 'observation']);
	assert.doesNotMatch(input(merged.nativeEvent), LEAD);
}));

test('on: the queued respawn keeps its name over the newer facts, and the turn opens with the respawn lead', () => withSwitch('on', () => {
	const merged = mergePlannerRequest(wakeOf('respawn', 1), wakeOf('observation', 2));
	assert.deepEqual([merged.trigger, merged.nativeEvent.trigger], ['respawn', 'respawn']);
	assert.equal(merged.nativeEvent.observation.sequence, 2, 'the newest facts ride under the kept name');
	assert.match(input(merged.nativeEvent), LEAD);
	// Several routine wakes in a row leave it named.
	assert.equal(mergePlannerRequest(merged, wakeOf('attention', 3)).trigger, 'respawn');
}));

test('on: danger still outranks a queued respawn', () => withSwitch('on', () => {
	const merged = mergePlannerRequest(wakeOf('respawn', 1), wakeOf('damage', 2, 'urgent'));
	assert.deepEqual([merged.priority, merged.trigger, merged.nativeEvent.trigger], ['urgent', 'damage', 'damage']);
}));

test('on: an ordinary danger wake still outranks a queued respawn', () => withSwitch('on', () => {
	const merged = mergePlannerRequest(wakeOf('respawn', 1), wakeOf('projectile', 2));
	assert.deepEqual([merged.priority, merged.trigger, merged.nativeEvent.trigger], ['ordinary', 'projectile', 'projectile']);
}));

// Through the production coordinator, as in play: the model presses respawn inside its own turn, the respawn arrives while
// that turn is still open, a routine observation follows, and only then does the turn end.
async function respawnInsideTurn() {
	const registry = new AgentRegistry(), planner = new FakePlanner(registry);
	let release, sawRespawnTurn = false;
	const turnEnd = new Promise((resolve) => { release = resolve; });
	planner.requestNativeTurn = async (request) => {
		planner.requests.push(request);
		if (request.input.includes('player_death') && !sawRespawnTurn) {
			sawRespawnTurn = true;
			await request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision, turnId: 'model-respawn', callId: 'call-respawn', tool: normalizeMinecraftToolCall('startAction', { actionType: 'respawn', arguments: {} }) }).catch(() => {});
			await turnEnd;
		}
		return { status: 'completed', toolCalls: 0 };
	};
	const run = await start({ registry, planner, config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
	const t0 = Date.now();
	const world = (tick) => ({ worldId: 'same-game', dimension, gameTime: 100 + tick, dayTime: 100 + tick, raining: false, thundering: false });
	const deathRecord = { ...DEATH, x: 30, y: 64, z: 0, cause: 'Probe was slain by Zombie', gameMode: 'survival', diedAtEpochMs: t0 + 1 };
	const commands = () => run.bridge.sent.filter((m) => m.type === 'action_command');
	try {
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Beat the game.', updatedAtEpochMs: t0 } });
		run.bridge.emit('observation', { agentId: 'agent-a', payload: factToWireObservation({ player: { x: 0.5, y: 64, z: 0.5 }, inventory: { items: [{ itemId: 'minecraft:iron_pickaxe', count: 1 }] }, world: world(0) }, 1, 1, false, t0) });
		await eventually(() => planner.requests.length >= 1);
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'dead', goalRevision: 1, updatedAtEpochMs: t0 + 1, death: deathRecord } });
		await eventually(() => commands().some((m) => m.payload.actionType === 'respawn'));
		const respawn = commands().find((m) => m.payload.actionType === 'respawn');
		const after = (sequence, facts = ['blocks']) => ({ ...factToWireObservation({ player: { x: 0.5, y: 64, z: 0.5 }, inventory: { items: [] }, world: world(sequence) }, 1, sequence, true, t0 + sequence, facts),
			recovery: { lastDeath: deathRecord, lastLostInventory: [{ itemId: 'minecraft:iron_pickaxe', count: 1 }] } });
		// As recorded in play: the respawn, the first sample of the new body and the action's result arrive together.
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'respawn', goalRevision: 1, updatedAtEpochMs: t0 + 2, resumeGoal: true } });
		run.bridge.emit('observation', { agentId: 'agent-a', payload: after(3, ['inventory', 'perception', 'ready', 'sighted']) });
		run.bridge.emit('action_result', { agentId: 'agent-a', payload: { goalRevision: 1, actionId: respawn.payload.actionId, commandId: respawn.payload.actionId, actionType: 'respawn', state: 'SUCCEEDED', reasonCode: 'VANILLA_RESPAWNED', message: 'Respawned', elapsedMs: 1, observedAtEpochMs: t0 + 2, eventSequence: 2 } });
		await eventually(() => run.bridge.sent.filter((m) => m.type === 'agent_ready').length >= 2);
		run.bridge.emit('observation', { agentId: 'agent-a', payload: after(4, ['landmarks']) });
		run.bridge.emit('observation', { agentId: 'agent-a', payload: after(5) });
		// Quiet samples, as recorded between the respawn and the end of the turn.
		const quiet = (sequence) => ({ ...factToWireObservation({ player: { x: 0.5, y: 64, z: 0.5 }, inventory: { items: [] }, world: world(sequence) }, 1, sequence, false, t0 + sequence),
			recovery: { lastDeath: deathRecord, lastLostInventory: [{ itemId: 'minecraft:iron_pickaxe', count: 1 }] } });
		// The turn stays open while these arrive, as it did in play for 2-3 s; releasing it at once would hide the merge.
		for (const sequence of [6, 7, 8]) { run.bridge.emit('observation', { agentId: 'agent-a', payload: quiet(sequence) }); await new Promise((resolve) => setTimeout(resolve, 50)); }
		const before = planner.requests.length;
		release();
		await eventually(() => planner.requests.length > before);
		const next = planner.requests[before];
		return { input: next.input, trigger: JSON.parse(next.input.slice(next.input.indexOf('\n') + 1)).trigger };
	} finally { release(); await run.coordinator.stop(); }
}

test('in play, off: the turn after a respawn pressed mid-turn is a routine wake without the lead', async () => {
	const turn = await withSwitch(undefined, respawnInsideTurn);
	assert.notEqual(turn.trigger, 'respawn');
	assert.doesNotMatch(turn.input, LEAD);
});

test('in play, on: the turn after a respawn pressed mid-turn opens with the respawn lead', async () => {
	const turn = await withSwitch('on', respawnInsideTurn);
	assert.equal(turn.trigger, 'respawn');
	assert.match(turn.input, LEAD);
});
