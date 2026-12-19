import assert from 'node:assert/strict';
import test from 'node:test';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';

process.env.MINEAGEN_PLAN_GOAL_ONLY = 'on';

const record = { agentId: 'kit', goalRevision: 1, provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low' };
const frame = { dimension: 'minecraft:overworld', x: 4, y: 64, z: 0, lit: true };

function setup(t) {
	const commands = [];
	const stock = t.mock.fn(() => ({ item: 'cooked_beef', count: 8, portals: [frame], worldId: 'w', deaths: 0, line: 'obtain cooked beef' }));
	const runtime = new NativeToolRuntime({
		registry: { get: () => record }, portalStock: stock, descentStock: stock, kitHabit: true,
		bridge: { send: async (type, agentId, payload) => { if (type === 'action_command') commands.push(payload.actionType); } },
	});
	t.after(() => runtime.dispose(record.agentId, 'test_complete'));
	const sample = { ready: true, world: { worldId: 'w', dimension: 'minecraft:overworld' },
		player: { x: 0, y: 64, z: 0, health: 20, skyOpen: true }, sighted: { portalFrames: [frame] },
		inventory: { items: [{ itemId: 'minecraft:stone_pickaxe', slot: 'mainhand', count: 1 }] } };
	runtime.updateObservation(record, sample, { eventSequence: 1 });
	let id = 0;
	const run = tool => runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: 'turn', callId: `call-${++id}`, tool }, record);
	const step = (verb, target, after) => run(normalizeMinecraftToolCall('do_step', { verb, target, why: 'chosen move', ...(after ? { after } : {}) }));
	const finish = async ({ actionId }, state, reasonCode, message) => {
		assert.ok(runtime.onActionResult(record, { actionId, goalRevision: 1, state, reasonCode, message, executionStarted: true, physicalAttempted: true }));
		return run({ kind: 'action_status', actionId });
	};
	return { runtime, step, finish, commands, stock, sample };
}

test('goal-only play keeps a descent and its queued portal walk, with no gear checks or ore detour', async t => {
	const { runtime, step, finish, commands, stock, sample } = setup(t);
	const dig = await step('dig_to', { y: 16 });
	assert.equal(dig.state, 'RUNNING');
	assert.equal(dig.stockedTool, undefined);
	const veins = [{ blockId: 'minecraft:iron_ore', x: 5, y: 64, z: 0, distance: 5, visible: 2 }];
	assert.equal(runtime.stepOreLead(record, { ...sample, sighted: { veins } }, () => ['iron']), null);
	assert.equal(runtime.oreLeadLine(record), null);
	await finish(dig, 'SUCCEEDED', 'DIG_GOAL_REACHED', 'dug');
	const walk = await step('travel_to', { x: 4, y: 64, z: 0, tolerance: 1 }, dig.actionId);
	assert.equal(walk.state, 'RUNNING');
	assert.equal(walk.predecessor.actionId, dig.actionId);
	assert.equal(walk.stockedFirst, undefined);
	assert.equal(stock.mock.callCount(), 0);
	assert.deepEqual(commands, ['dig_to', 'travel_to']);
	await finish(walk, 'SUCCEEDED', 'ARRIVED', 'arrived');
});

test('goal-only portal receipts retain the server facts without a suggested retry or kit', async t => {
	const { step, finish } = setup(t);
	const cast = await step('cast_obsidian', { x: 4, y: 64, z: 0, axis: 'z', frame: true });
	const partial = 'No lava in reach; frame at 4,64,0 axis z: 8/10 cells seen cast';
	const failure = await finish(cast, 'FAILED', 'NO_LAVA_IN_REACH', partial);
	assert.equal(failure.message, partial);
	assert.equal(failure.failure.blockedBy, partial);
	const build = await step('build', { structure: 'nether_portal' });
	const lit = await finish(build, 'SUCCEEDED', 'PORTAL_LIT', '10/10 cells, lit');
	assert.equal(lit.message, '10/10 cells, lit');
});
