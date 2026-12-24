import test from 'node:test';
import assert from 'node:assert/strict';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';

const item = (itemId, count, slot) => ({ itemId: `minecraft:${itemId}`, count, slot, hotbar: slot < 9 });
const before = { ready: true, observedAtEpochMs: 1000, world: { worldId: 'w', dimension: 'minecraft:overworld', dayTime: 1000 }, position: { x: 0.5, y: -40, z: 0.5 },
	player: { x: 0.5, y: -40, z: 0.5, yaw: 0, pitch: 0, health: 20, foodLevel: 20, armor: 0, skyOpen: false, onGround: true },
	inventory: { items: [item('flint_and_steel', 1, 0), item('water_bucket', 1, 1), item('bucket', 1, 2), item('iron_pickaxe', 1, 3), item('stone_pickaxe', 1, 4), item('cobblestone', 64, 5)] },
	entities: [], blocks: [] };
const POOL = [0, 1, 2, 3].flatMap(x => [0, 1, 2].map(z => ({ blockId: 'minecraft:lava', x: 6 + x, y: -41, z: 4 + z, state: { level: '0' }, visible: true, distance: 8 })));

// The production runtime with only the body's replies made up: the first leg of the search brings the pool into view.
// atPool: the pool is in view from the start and no build finds a site there; the order is given twice.
async function order(tool, environment, far = 0, atPool = false) {
	const keep = process.env.MINEAGEN_PORTAL_BAG_READY;
	if (environment === undefined) delete process.env.MINEAGEN_PORTAL_BAG_READY; else process.env.MINEAGEN_PORTAL_BAG_READY = environment;
	const record = { agentId: 'errand', goalRevision: 1, provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low' };
	let sequence = 0, seen = atPool;
	const sent = [];
	const sample = () => ({ ...structuredClone(before), observedAtEpochMs: 1000 + sequence, blocks: seen ? POOL.map(b => ({ ...b, x: b.x + far, distance: b.distance + far })) : [] });
	const runtime = new NativeToolRuntime({
		requestObservation: async () => ({ eventSequence: ++sequence, observation: sample() }),
		inspectObservation: async () => ({ survey: {} }),
		bridge: { send: async (type, _agent, p) => {
			if (type !== 'action_command') return;
			if (p.actionType !== 'control') sent.push({ actionType: p.actionType, ...p.arguments });
			queueMicrotask(() => {
				const built = p.actionType === 'build';
				if (p.actionType !== 'control') seen = true;
				runtime.onActionResult(record, { actionId: p.actionId, goalRevision: 1, state: built && atPool ? 'FAILED' : 'SUCCEEDED', reasonCode: built ? atPool ? 'BUILD_NO_SITE' : 'PORTAL_LIT' : p.actionType === 'control' ? 'CONTROL_SEGMENT_COMPLETED' : 'DIG_GOAL_REACHED',
					message: built ? atPool ? 'no site' : 'nether_portal lit' : 'done', executionStarted: true, physicalAttempted: true });
			});
		} },
	});
	const alive = setInterval(() => {}, 1000);
	try {
		runtime.updateObservation(record, sample(), { eventSequence: ++sequence });
		const result = await runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: 't', callId: 'c', tool }, record);
		for (let i = 0; i < 200 && !sent.some(row => row.actionType === 'build'); i++) await new Promise(resolve => setTimeout(resolve, 10));
		await new Promise(resolve => setTimeout(resolve, 50));
		if (!atPool) return { result, sent };
		const first = sent.splice(0);
		void runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: 't', callId: 'c2', tool }, record).catch(() => {});
		for (let i = 0; i < 300 && sent.length === 0; i++) await new Promise(resolve => setTimeout(resolve, 10));
		return { result, sent: first, second: sent.map(row => row.actionType) };
	} finally {
		await runtime.dispose(record.agentId, 'test_complete'); clearInterval(alive);
		if (keep === undefined) delete process.env.MINEAGEN_PORTAL_BAG_READY; else process.env.MINEAGEN_PORTAL_BAG_READY = keep;
	}
}
const step = () => normalizeMinecraftToolCall('do_step', { verb: 'build', target: { structure: 'nether_portal' }, why: 'the bag is ready' });

test('build nether_portal with no lava in sight digs for lava and then builds, in one order', async () => {
	const { result, sent } = await order(step(), 'on');
	assert.equal(result.state, 'SUCCEEDED');
	assert.equal(result.reasonCode, 'PORTAL_LIT');
	assert.notEqual(sent[0].actionType, 'build');
	assert.equal(sent.at(-1).actionType, 'build');
	assert.equal(sent.at(-1).structure, 'nether_portal');
});

test('lava seen 100 blocks off is walked to before the build', async () => {
	const { result, sent } = await order(step(), 'on', 100);
	assert.equal(result.reasonCode, 'PORTAL_LIT');
	const types = sent.map(row => row.actionType);
	assert.equal(types.at(-1), 'build');
	assert.equal(types.at(-2), 'travel_to');
	assert.ok(sent.at(-2).x > 100);
});

test('off, the build order goes to the body as before', async () => {
	const { sent } = await order(step(), undefined);
	assert.deepEqual(sent.map(row => row.actionType), ['build']);
});

test('a pool with no room for a portal is built at once, then the next order looks for other lava', async () => {
	const { result, sent, second } = await order(step(), 'on', 0, true);
	assert.equal(result.reasonCode, 'BUILD_NO_SITE');
	assert.deepEqual(sent.map(row => row.actionType), ['build']);
	assert.ok(second.length > 0 && second[0] !== 'build', second.join());
});
