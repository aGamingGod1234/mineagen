import assert from 'node:assert/strict';
import test from 'node:test';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { buildNativeEventInput, classifyObservationTrigger } from '../src/dynamic-main.mjs';
import { heldToolBreak } from '../src/held-tool-break.mjs';
import { FakePlanner, RecordingGoalSupervisor, eventually, start } from './fixtures/dynamic-main-fixture.mjs';

// A held tool breaking reaches the model. Nothing swaps the tool: the model decides.

const CONFIG = { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } };
const tick = () => new Promise((resolve) => setImmediate(resolve));
const wake = (request) => JSON.parse(request.input.split('\n')[1]);

const tool = (slot, itemId, damage, maxDamage) => ({ slot, itemId, count: 1, damage, maxDamage });
/** A stone pickaxe at its last use held from hotbar slot 7. */
function inventory({ held = tool('mainhand', 'minecraft:stone_pickaxe', 130, 131), selectedSlot = 7 } = {}) {
	return { selectedSlot, selectedItem: held?.itemId ?? 'minecraft:air', tagCounts: {}, items: [
		...(held === null ? [] : [held]), tool('offhand', 'minecraft:shield', 0, 336), { slot: 1, itemId: 'minecraft:cobblestone', count: 64 },
		tool(4, 'minecraft:stone_sword', 0, 131), tool(5, 'minecraft:iron_pickaxe', 126, 250), tool(35, 'minecraft:wooden_pickaxe', 55, 59),
	] };
}
const BROKEN = { itemId: 'minecraft:stone_pickaxe', hand: 'mainhand', slot: 7,
	sameKind: [{ itemId: 'minecraft:iron_pickaxe', slot: 5, usesLeft: 124 }, { itemId: 'minecraft:wooden_pickaxe', slot: 35, usesLeft: 4 }] };

test('a held tool at its last uses gone from the hand and the inventory is a break, with the same-kind tools still held', () => {
	assert.deepEqual(heldToolBreak(inventory(), inventory({ held: null })), BROKEN);
	const offhand = { selectedSlot: 0, items: [tool('offhand', 'minecraft:shears', 237, 238)] };
	assert.deepEqual(heldToolBreak(offhand, { selectedSlot: 0, items: [] }), { itemId: 'minecraft:shears', hand: 'offhand', sameKind: [] });
});

test('a tool that leaves the hand without breaking is not a break', () => {
	assert.equal(heldToolBreak(inventory({ held: tool('mainhand', 'minecraft:stone_pickaxe', 20, 131) }), inventory({ held: null })), null);
	// Another hotbar slot selected: the worn pickaxe is still in slot 7.
	const moved = inventory({ held: tool('mainhand', 'minecraft:iron_pickaxe', 126, 250), selectedSlot: 5 });
	moved.items = moved.items.filter((row) => row.slot !== 5).concat(tool(7, 'minecraft:stone_pickaxe', 130, 131));
	assert.equal(heldToolBreak(inventory(), moved), null);
	const shuffled = inventory({ held: null });
	shuffled.items.push(tool(20, 'minecraft:stone_pickaxe', 130, 131));
	assert.equal(heldToolBreak(inventory(), shuffled), null);
	assert.equal(heldToolBreak(inventory({ held: tool('mainhand', 'minecraft:stone_pickaxe', 129, 131) }), inventory()), null);
	assert.equal(heldToolBreak(null, inventory({ held: null })), null);
});

test('the break is its own ordinary trigger; danger in the same sample keeps precedence', () => {
	const signals = { previousPlayer: { health: 20 }, toolBreak: BROKEN };
	assert.deepEqual(classifyObservationTrigger({ attention: true, changedFacts: [] }, { player: { health: 20 } }, signals),
		{ attention: true, priority: 'ordinary', trigger: 'tool_broke' });
	// A quiet heartbeat sample is attention too, and an ordinary server reason in the same sample is named as the break.
	assert.equal(classifyObservationTrigger({ attention: false }, { player: { health: 20 } }, signals).trigger, 'tool_broke');
	assert.equal(classifyObservationTrigger({ attention: true, trigger: 'attention' }, { player: { health: 20 } }, signals).trigger, 'tool_broke');
	assert.equal(classifyObservationTrigger({ attention: true }, { player: { health: 12 } }, signals).trigger, 'damage');
	assert.equal(classifyObservationTrigger({ attention: true }, { player: { health: 20 } }, { previousPlayer: { health: 20 } }).trigger, 'attention');
	const event = wake({ input: buildNativeEventInput({ agentId: 'agent-a', goalRevision: 1 }, { event: 'observation', trigger: 'tool_broke',
		observation: { player: { health: 20 }, inventory: inventory({ held: null }), toolBroke: BROKEN } }) });
	assert.deepEqual(event.observation.toolBroke, BROKEN, 'the wake names what broke and the spares');
});

function observation(sequence, inv, changedFacts = ['blocks']) {
	return { agentId: 'agent-a', payload: { goalRevision: 1, eventSequence: sequence, attention: true, observedAtEpochMs: sequence, changedFacts,
		observation: { player: { x: 0, y: 64, z: 0, health: 20 }, items: [], entities: [], blocks: [], inventory: inv,
			world: { dimension: 'minecraft:overworld', gameTime: 1_000 + sequence, dayTime: 1_000 + sequence, raining: false, thundering: false } } } };
}

test('a pickaxe that breaks during a background action names the wake its end brings, with the spare pickaxes', async () => {
	const registry = new AgentRegistry();
	const planner = new FakePlanner(registry);
	const rows = [];
	planner.getExecutionSettings = () => ({ provider: 'codex', model: 'gpt-5.6-sol', reasoningEffort: 'high' });
	planner.requestNativeTurn = async (request) => {
		planner.requests.push(request);
		if (planner.requests.length === 1) await request.executeTool({ agentId: request.agentId, goalRevision: request.goalRevision, turnId: 'turn-1', callId: 'c1', tool: { kind: 'start_action', actionType: 'wait', arguments: { durationMs: 20000 } } });
		return { toolCalls: planner.requests.length === 1 ? 1 : 0 };
	};
	const run = await start({ registry, planner, goalSupervisor: new RecordingGoalSupervisor(), traceWriter: { write(event, fields) { rows.push({ event, ...fields }); } }, config: CONFIG });
	try {
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Mine iron.' } });
		run.bridge.emit('observation', observation(1, inventory()));
		await eventually(() => run.bridge.sent.some((message) => message.type === 'action_command'));
		run.bridge.emit('observation', observation(2, inventory()));
		await tick(); await tick();
		assert.equal(planner.requests.length, 1);
		run.bridge.emit('observation', observation(3, inventory({ held: null }), []));
		await tick(); await tick();
		assert.equal(run.bridge.sent.some((message) => message.type === 'action_cancel'), false, 'the action keeps running; nothing swaps the tool');
		const command = run.bridge.sent.find((message) => message.type === 'action_command');
		run.bridge.emit('action_result', { agentId: 'agent-a', payload: { goalRevision: 1, actionId: command.payload.actionId, state: 'SUCCEEDED', reasonCode: 'WAIT_DONE', actionType: 'wait', eventSequence: 50 } });
		run.bridge.emit('observation', observation(51, inventory({ held: null }), []));
		await eventually(() => planner.requests.length >= 2);
		const event = wake(planner.requests[1]);
		assert.equal(event.trigger, 'tool_broke');
		assert.match(event.changed, /lost stone pickaxe/);
	} finally { await run.coordinator.stop(); }
});
