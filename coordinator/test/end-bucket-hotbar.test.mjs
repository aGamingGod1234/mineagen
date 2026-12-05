import assert from 'node:assert/strict';
import test from 'node:test';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';

// end.bucketHotbar (#337): the End fall catch places only from the hotbar or offhand. In the End, a body command from an
// idle body first swaps a water bucket stored in slots 9-35 onto the hotbar, with the held item unchanged.

const record = { agentId: 'end-bucket', provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', goalRevision: 1 };
// A live sample always carries the player's own inventory menu (container 0) while no screen is open.
const OWN_MENU = { containerId: 0, stateId: 5, type: 'minecraft:inventory', cursor: { itemId: 'minecraft:air', count: 0 } };
const sample = ({ dimension = 'minecraft:the_end', bucketSlot = 20, menu = OWN_MENU } = {}) => ({ ready: true, observedAtEpochMs: Date.now(), world: { worldId: 'w', dimension },
	interaction: { menu },
	player: { x: 0.5, y: 64, z: 0.5, health: 20, foodLevel: 20, onGround: true }, position: { x: 0.5, y: 64, z: 0.5 },
	inventory: { selectedSlot: 0, items: [{ itemId: 'minecraft:iron_sword', slot: 0, count: 1 }, { itemId: 'minecraft:end_stone', slot: 1, count: 40 },
		{ itemId: 'minecraft:water_bucket', slot: bucketSlot, count: 1 }] }, blocks: [], items: [], entities: [] });

async function harness(t, { observation = sample(), env } = {}) {
	const before = process.env.MINEAGEN_END_BUCKET_HOTBAR;
	if (env === undefined) delete process.env.MINEAGEN_END_BUCKET_HOTBAR; else process.env.MINEAGEN_END_BUCKET_HOTBAR = env;
	const commands = [], traces = [];
	let runtime, n = 0;
	runtime = new NativeToolRuntime({ registry: { get: () => record },
		trace: (event, fields) => traces.push({ event, ...fields }),
		inspectObservation: async () => ({ eventSequence: n, menu: { menuId: 'minecraft:inventory', containerId: 0, stateId: 7, cursor: { count: 0 } } }),
		bridge: { send: async (type, agentId, payload) => {
			commands.push({ type, payload });
			if (type === 'action_command') setTimeout(() => runtime.onActionResult(record, { actionId: payload.actionId, goalRevision: 1,
				state: 'SUCCEEDED', reasonCode: 'DONE', executionStarted: true, physicalAttempted: true }), 1);
		} },
		requestObservation: async () => ({ observation: structuredClone(observation), eventSequence: ++n + 1 }) });
	runtime.updateObservation(record, structuredClone(observation), { eventSequence: ++n + 1 });
	t.after(async () => {
		await runtime.dispose(record.agentId, 'test_complete');
		if (before === undefined) delete process.env.MINEAGEN_END_BUCKET_HOTBAR; else process.env.MINEAGEN_END_BUCKET_HOTBAR = before;
	});
	let call = 0;
	const step = tool => runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: `t${++call}`, callId: `c${call}`, tool, extendLease: () => {} }, record);
	const actions = () => commands.filter(row => row.type === 'action_command').map(row => row.payload);
	return { step, actions, traces };
}

const walk = () => normalizeMinecraftToolCall('act', { actionType: 'move_to', arguments: { x: 5, y: 64, z: 5, tolerance: 1, timeoutMs: 10_000 } });

test('in the End a bucket in the backpack is swapped onto a free hotbar slot before the command runs', async t => {
	const h = await harness(t);
	await h.step(walk());
	const [swap, move] = h.actions();
	assert.equal(swap.actionType, 'menu_click');
	assert.deepEqual({ slot: swap.arguments.slot, button: swap.arguments.button, clickType: swap.arguments.clickType, expectedItemId: swap.arguments.expectedItemId },
		{ slot: 20, button: 2, clickType: 'SWAP', expectedItemId: 'minecraft:water_bucket' });
	assert.equal(move.actionType, 'move_to', 'the command still runs after the swap');
	assert.equal(h.traces.filter(row => row.event === 'native_end_bucket_hotbar' && row.state === 'SUCCEEDED').length, 1);
});

test('no swap outside the End, with the bucket already in reach, for an inventory command, with a screen open, or with the switch off', async t => {
	for (const [label, options, tool] of [
		['overworld', { observation: sample({ dimension: 'minecraft:overworld' }) }, walk()],
		['hotbar', { observation: sample({ bucketSlot: 5 }) }, walk()],
		['own select', {}, normalizeMinecraftToolCall('act', { actionType: 'select_tool', arguments: { sourceSlot: 20, hotbarSlot: 8, expectedItemId: 'minecraft:water_bucket', minRemainingDurability: 0 } })],
		['switch off', { env: 'off' }, walk()],
		['chest open', { observation: sample({ menu: { containerId: 3, stateId: 1, type: 'minecraft:generic_9x3', cursor: { count: 0 } } }) }, walk()],
	]) {
		const h = await harness(t, options);
		await h.step(tool);
		assert.ok(!h.actions().some(row => row.actionType === 'menu_click'), label);
	}
});
