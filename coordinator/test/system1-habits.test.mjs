import assert from 'node:assert/strict';
import test from 'node:test';
import { Habits } from '../src/system1/habits.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';

// The habits used to run hidden inside the tool runtime's dispatch. These check the one hook the runtime now calls:
// it stays synchronous when no habit applies, and it says which habit acted.

const record = { agentId: 'habits', provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', goalRevision: 1 };
const sample = (extra = {}) => ({ ready: true, world: { worldId: 'w', dimension: 'minecraft:overworld', dayTime: 6_000 },
	player: { x: 10.5, y: 64, z: 20.5, health: 20, foodLevel: 20, skyOpen: true, onGround: true, armor: 0 }, position: { x: 10.5, y: 64, z: 20.5 },
	inventory: { selectedSlot: 0, items: [{ itemId: 'minecraft:stone_pickaxe', slot: 0, count: 1 }] }, blocks: [], items: [], entities: [], ...extra });
const STOCK = { line: 'usual next step: obtain cooked_beef count 26 before going down', item: 'cooked_beef', count: 26, y: 64, worldId: 'w', deaths: 0 };

function harness({ observation = sample(), descentStock = null, actionResult = { state: 'SUCCEEDED', reasonCode: 'RESTED' } } = {}) {
	const traces = [], actions = [];
	let latest = { goalRevision: 1, observation };
	const body = {
		latest: () => latest,
		acting: () => false,
		programming: () => false,
		blocking: () => false,
		reflexFiring: () => false,
		epoch: () => 0,
		observe: async () => ({ observation: latest.observation, freshness: { fresh: true } }),
		inspect: async () => ({}),
		executeAction: async (request, _record, tool) => { actions.push(tool); return actionResult; },
		withBlockingToolRun: (_record, operation) => operation({ interruptedBy: null }),
		searchBody: () => ({}),
		knownSources: () => null,
		trace: (event, fields) => traces.push({ event, ...fields }),
	};
	const habits = new Habits({ body, descentStock });
	return { habits, traces, actions, setObservation: (o) => { latest = { goalRevision: 1, observation: o }; } };
}
const request = (tool) => ({ agentId: record.agentId, goalRevision: 1, turnId: 't1', callId: 'c1', tool });
const walk = normalizeMinecraftToolCall('act', { actionType: 'travel_to', arguments: { x: 30, y: 64, z: 20 } });

test('an order no habit touches passes through synchronously, unchanged, with nothing done', () => {
	const { habits, traces } = harness();
	const req = request(walk);
	const before = habits.beforeOrder('order', req, record);
	assert.equal(typeof before?.then, 'undefined', 'no habit: no promise, so no extra tick before dispatch');
	assert.deepEqual(before, { request: req, turned: null, eyeThrow: null, did: [] });
	assert.equal(habits.beforeOrder('after', req, record).turned, null);
	assert.equal(habits.beforeOrder('dispatch', req, record), null, 'no night respawn: rest-first cannot apply');
	assert.deepEqual(traces, []);
});

test('a dig down below the food stock turns into the obtain and says so', () => {
	const { habits, traces } = harness({ descentStock: () => STOCK });
	const before = habits.beforeOrder('order', request(normalizeMinecraftToolCall('act', { actionType: 'dig_to', arguments: { x: 10, y: -40, z: 20 } })), record);
	assert.deepEqual(before.did, ['descent_stock']);
	assert.equal(before.request.tool.kind, 'obtain');
	assert.equal(before.request.tool.arguments.item, 'cooked_beef');
	assert.match(before.turned.note, /^Stock food first on the surface: obtain cooked_beef count 26 /);
	assert.deepEqual(traces.map(row => row.event), ['native_descent_stock_turned']);
	// A call with `after` is turned only once its predecessor succeeds (stage 'after'), never as it arrives.
	const queued = habits.beforeOrder('order', request({ ...normalizeMinecraftToolCall('act', { actionType: 'dig_to', arguments: { x: 10, y: -40, z: 20 } }), after: 'a1' }), record);
	assert.equal(queued.turned, null);
});

test('rest-first waits for a night respawn, rests once before the first errand, and reports it', async () => {
	const night = sample({ world: { worldId: 'w', dimension: 'minecraft:overworld', dayTime: 18_000 } });
	const { habits, actions, traces } = harness({ observation: night });
	const errand = request(normalizeMinecraftToolCall('do_step', { verb: 'obtain', target: { item: 'oak_log', count: 4 }, why: 'wood' }));
	assert.equal(habits.beforeOrder('dispatch', errand, record), null);
	habits.onDispose(record.agentId, 'conversation_wake');
	assert.equal(habits.beforeOrder('dispatch', errand, record), null, 'only a respawn arms rest-first');
	habits.onDispose(record.agentId, 'goal_respawn');
	const rested = await habits.beforeOrder('dispatch', errand, record);
	assert.deepEqual(rested.did, ['rest_first']);
	assert.equal(rested.goOn, true);
	assert.match(rested.note, /^respawned at night with no armour, so rest ran first: RESTED/);
	assert.deepEqual(actions.map(tool => tool.actionType), ['rest']);
	assert.deepEqual(traces.map(row => row.event), ['native_rest_first']);
	assert.equal(habits.beforeOrder('dispatch', errand, record), null, 'once rested, the flag is gone');
	habits.onDispose(record.agentId, 'goal_respawn');
	habits.onDispose(record.agentId, 'agent_removed');
	assert.equal(habits.beforeOrder('dispatch', errand, record), null, 'removal clears the flag');
});

test('the body port must be complete', () => {
	assert.throws(() => new Habits({ body: {} }), /habits body\.latest must be a function/);
	assert.throws(() => new Habits({ body: { latest() {} } }), /habits body\.acting must be a function/);
	assert.throws(() => harness().habits.beforeOrder('later', request(walk), record), /unknown habit stage later/);
});
