import assert from 'node:assert/strict';
import test from 'node:test';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';

const agentId = 'agent-a', goalRevision = 1;
const step = args => normalizeMinecraftToolCall('do_step', args);
const dig = { verb: 'dig_to', target: { y: 16 }, why: 'reach iron level' };
const getItem = (item, after, extra = {}) => ({ verb: 'obtain', target: { item, timeoutMs: 60_000, ...extra }, why: 'next kit item', after });
const tick = () => new Promise(resolve => setImmediate(resolve));

// One running dig, then an order chained onto it. Every order after the dig is answered at once and only counted.
async function harness(t, { items = [], environment = {}, first: opening = dig, notebook = undefined, works = {} } = {}) {
	let sequence = 1;
	const sent = [], traces = [];
	const record = { agentId, goalRevision, currentGoal: 'Get iron.', provider: 'codex', model: 'test-model', reasoningEffort: 'low' };
	const world = { ready: true, player: { x: 0.5, y: 64, z: 0.5, health: 20, air: 300, maxAir: 300, onGround: true, skyOpen: true },
		world: { worldId: 'w', dimension: 'minecraft:overworld' }, entities: [], blocks: [],
		inventory: { selectedSlot: 0, items: items.map(([itemId, count], slot) => ({ itemId: `minecraft:${itemId}`, count, slot })) } };
	const view = () => ({ ...structuredClone(world), observedAtEpochMs: sequence * 100 });
	let first = null;
	const runtime = new NativeToolRuntime({ environment, kitHabit: true, ...(notebook === undefined ? {} : { notebook }), trace: (event, fields) => traces.push({ event, ...fields }),
		requestObservation: async () => { sequence++; return { observation: view(), eventSequence: sequence }; },
		inspectObservation: async (_record, query) => ({ section: query.section, entries: [], coverage: { hasMore: false }, eventSequence: ++sequence }),
		bridge: { send: async (type, _id, payload) => {
			if (type !== 'action_command') return;
			sent.push(payload);
			if (first === null || works[payload.actionType] === null) return;
			if (payload.actionType === 'craft_inventory') world.inventory.items.push({ itemId: 'minecraft:stick', count: 4, slot: 5 });
			works[payload.actionType]?.(world);
			const state = payload.actionType === 'craft_inventory' || works[payload.actionType] ? 'SUCCEEDED' : 'FAILED';
			queueMicrotask(() => runtime.onActionResult(record, { actionId: payload.actionId, goalRevision, state, reasonCode: state === 'SUCCEEDED' ? 'ACTION_COMPLETED' : 'NO_PATH', eventSequence: ++sequence }));
		} } });
	t.after(() => runtime.disposeAll());
	const push = (change = {}) => { Object.assign(world.player, change); sequence++; runtime.updateObservation(record, view(), { eventSequence: sequence }); };
	push();
	const call = (args, callId, turnId = 'turn-1') => runtime.execute({ agentId, goalRevision, turnId, callId, tool: step(args) }, record);
	first = await call(opening, 'dig');
	assert.equal(first.state, 'RUNNING');
	const end = (state = 'SUCCEEDED', reasonCode = state === 'SUCCEEDED' ? 'DIG_DONE' : 'PATH_BLOCKED', actionId = first.actionId) =>
		runtime.onActionResult(record, { actionId, goalRevision, state, reasonCode, eventSequence: ++sequence });
	return { runtime, record, first, call, push, end, sent, traces, world };
}

test('a get-item or find order may name the running step; keepGoing and the other foreground orders stay refused', () => {
	assert.deepEqual(step(getItem('stick', 'native:a')).after, 'native:a');
	assert.equal(step({ verb: 'find', target: { mob: 'pig' }, why: 'food', after: 'native:a' }).after, 'native:a');
	assert.equal(Object.hasOwn(step({ verb: 'obtain', target: { item: 'stick' }, why: 'sticks' }), 'after'), false);
	assert.throws(() => step(getItem('stick', '')));
	assert.throws(() => step({ ...getItem('stick', 'native:a'), keepGoing: true }), /keepGoing applies to the background verbs, not obtain/);
	assert.throws(() => step({ verb: 'craft', target: { recipeId: 'stick', count: 4 }, why: 'sticks', after: 'native:a' }), /not craft/);
});

test('a chained get-item order waits for the dig, then runs to its own result', async t => {
	const { runtime, record, first, call, push, end, sent } = await harness(t, { items: [['oak_planks', 8]] });
	const pending = call(getItem('stick', first.actionId, { count: 4 }), 'sticks');
	await tick();
	assert.deepEqual(sent.map(order => order.actionType), ['dig_to'], 'nothing moves the digging body');
	assert.equal(runtime.runningStep(record), 'dig_to');
	end();
	await tick();
	assert.equal(sent.length, 1, 'the receipt alone does not start it: a newer view must confirm the body');
	push();
	const result = await pending;
	assert.equal(result.state, 'SUCCEEDED', JSON.stringify(result));
	assert.equal(result.step.verb, 'obtain');
	assert.equal(result.predecessor.actionId, first.actionId);
	assert.deepEqual(sent.map(order => order.actionType), ['dig_to', 'craft_inventory']);
	assert.equal(runtime.runningStep(record), null);
});

test('an item already held when its turn comes is reported without a move', async t => {
	const { first, call, push, end, sent, world } = await harness(t);
	const pending = call(getItem('stone_pickaxe', first.actionId), 'pick');
	world.inventory.items.push({ itemId: 'minecraft:stone_pickaxe', count: 1, slot: 0, maxDamage: 131, damage: 0 });
	end(); push();
	const result = await pending;
	assert.equal(result.state, 'SUCCEEDED', JSON.stringify(result));
	assert.deepEqual(sent.map(order => order.actionType), ['dig_to']);
});

for (const [name, spoil] of Object.entries({
	'fails': ({ end, push }) => { end('FAILED'); push(); },
	'times out': ({ end, push }) => { end('TIMED_OUT', 'ACTION_TIMEOUT'); push(); },
	'ends in lava': ({ end, push }) => { end(); push({ inLava: true }); },
	'ends with low health': ({ end, push }) => { end(); push({ health: 6 }); },
	'ends in another world': ({ end, push, world }) => { end(); world.world.dimension = 'minecraft:the_nether'; push(); },
	'is stopped by the AI': async ({ runtime, record, first, end }) => {
		const stopping = runtime.execute({ agentId, goalRevision, turnId: 'turn-2', callId: 'stop', tool: normalizeMinecraftToolCall('cancelAction', { actionId: first.actionId, goalRevision }) }, record);
		await tick();
		end('CANCELLED', 'ACTION_CANCELLED');
		await stopping;
	},
})) {
	test(`the waiting order is dropped when the running step ${name}`, async t => {
		const play = await harness(t, { items: [['oak_planks', 8]] });
		const pending = play.call(getItem('stick', play.first.actionId), 'sticks');
		await tick();
		await spoil(play);
		const result = await pending;
		assert.equal(result.state, 'NOT_STARTED', JSON.stringify(result));
		assert.doesNotMatch(JSON.stringify(result), /undefined/);
		assert.deepEqual(play.sent.map(order => order.actionType), ['dig_to']);
		assert.equal(play.runtime.runningStep(play.record), null);
	});
}

test('danger during the wait hands the AI its turn back; the same order can be chained again', async t => {
	const { runtime, first, call, push, end, sent } = await harness(t, { items: [['oak_planks', 8]] });
	const pending = call(getItem('stick', first.actionId, { count: 4 }), 'sticks');
	await tick();
	runtime.interruptBlockingTool(agentId);
	const result = await pending;
	assert.equal(result.state, 'NOT_STARTED');
	assert.equal(result.interruptedBy, 'danger');
	assert.match(result.recoveryHint, /^obtain did not start/);
	assert.deepEqual(sent.map(order => order.actionType), ['dig_to']);
	const again = call(getItem('stick', first.actionId, { count: 4 }), 'again', 'turn-2');
	end(); push();
	assert.equal((await again).state, 'SUCCEEDED');
	assert.deepEqual(sent.map(order => order.actionType), ['dig_to', 'craft_inventory']);
});

test('danger while the first move is being written down drops the order before the body moves', async t => {
	let hold = null;
	const notebook = { writeNote: async () => {}, query: async () => ({}), recordReceipt: async () => {}, recordDispatch: async (_agentId, action) => { if (action.actionType === 'craft_inventory') await hold.promise; } };
	const { runtime, first, call, push, end, sent } = await harness(t, { items: [['oak_planks', 8]], notebook });
	hold = Promise.withResolvers();
	const pending = call(getItem('stick', first.actionId, { count: 4 }), 'sticks');
	end(); push();
	for (let turn = 0; turn < 20; turn++) await tick();
	runtime.interruptBlockingTool(agentId);
	hold.resolve();
	const result = await pending;
	assert.equal(result.state, 'NOT_STARTED', JSON.stringify(result));
	assert.match(result.message, /danger came first/);
	assert.deepEqual(sent.map(order => order.actionType), ['dig_to']);
});

// One view in the air between the order's turn and its first move. The order must not go on refused move by refused move
// and then report that there is no ore, or remember the water as out of reach.
for (const [name, args, items, blocks] of [
	['sticks', getItem('stick'), [['oak_planks', 8]], []],
	['iron ore', getItem('raw_iron'), [['stone_pickaxe', 1]], [{ blockId: 'minecraft:iron_ore', x: 4, y: 64, z: 0 }]],
	['water', getItem('water_bucket'), [['bucket', 1]], [{ blockId: 'minecraft:water', x: 6, y: 63, z: 0, fluid: 'water', source: true }]],
	['a pig', { verb: 'find', target: { mob: 'pig' }, why: 'food' }, [], []],
]) {
	test(`an order for ${name} dropped before its first move says so and nothing else`, async t => {
		const { runtime, record, first, push, end, sent, world, call, traces } = await harness(t, { items });
		world.blocks.push(...blocks);
		const pending = runtime.execute({ agentId, goalRevision, turnId: 'turn-1', callId: 'chained', tool: step({ ...args, after: first.actionId }),
			onTurn: () => push({ onGround: false, fallDistance: 0.4 }) }, record);
		end(); push();
		const result = await pending;
		assert.equal(result.state, 'NOT_STARTED', JSON.stringify(result));
		assert.equal(result.reasonCode, 'PLAN_INVALIDATED');
		assert.match(result.message, /was not started: danger or low health/);
		assert.equal(result.predecessor.actionId, first.actionId);
		assert.deepEqual(sent.map(order => order.actionType), ['dig_to']);
		push({ onGround: true, fallDistance: 0 });
		await call(args.verb === 'find' ? { ...args, target: { ...args.target, timeoutMs: 5_000 } } : args, 'plain', 'turn-2');
		assert.ok(sent.length > 1, `the same order sent plainly moves the body: ${JSON.stringify(traces.slice(-3))}`);
	});
}

test('an item already held stays reported; the kit after it starts from a safe body or not at all', async t => {
	for (const [change, moves] of [[{ onGround: false, fallDistance: 0.4 }, ['dig_to']], [{}, ['dig_to', 'equip_item']]]) {
		const { runtime, record, first, push, end, sent } = await harness(t, { items: [['iron_pickaxe', 1], ['iron_chestplate', 1]] });
		const pending = runtime.execute({ agentId, goalRevision, turnId: 'turn-1', callId: 'pick', tool: step(getItem('iron_pickaxe', first.actionId)), onTurn: () => push(change) }, record);
		end(); push();
		const result = await pending;
		assert.equal(result.state, 'SUCCEEDED', JSON.stringify(result));
		assert.equal(result.reasonCode, 'OBTAINED');
		assert.deepEqual(sent.map(order => order.actionType).slice(0, 2), moves);
	}
});

test('an item already held stays reported when danger comes before a table left behind is picked up', async t => {
	const { runtime, record, push, end, call, sent } = await harness(t, { items: [['oak_planks', 3], ['stick', 2], ['crafting_table', 1]],
		works: { dig_to: null, place_block: () => {}, break_block: () => {}, craft_table: world => world.inventory.items.push({ itemId: 'minecraft:wooden_pickaxe', count: 1, slot: 6 }) } });
	end(); push();
	const made = await call({ verb: 'obtain', target: { item: 'wooden_pickaxe', timeoutMs: 60_000 }, why: 'a pickaxe' }, 'made', 'turn-2');
	assert.equal(made.stations.left, 1, JSON.stringify(made));
	const second = await call(dig, 'dig-2', 'turn-3'), before = sent.length;
	assert.equal(second.state, 'RUNNING', JSON.stringify(second));
	const pending = runtime.execute({ agentId, goalRevision, turnId: 'turn-3', callId: 'pick', tool: step(getItem('wooden_pickaxe', second.actionId)), onTurn: () => push({ onGround: false, fallDistance: 0.4 }) }, record);
	end('SUCCEEDED', 'DIG_DONE', second.actionId); push();
	const result = await pending;
	assert.equal(result.held, 1, JSON.stringify(result));
	assert.notEqual(result.state, 'NOT_STARTED');
	assert.equal(sent.length, before, 'no move from an unsafe body');
});

test('a dropped order is not kept as an order that was stopped, and its reply still names the reflexes it set', async t => {
	const { runtime, record, first, push, end, call, world } = await harness(t, { items: [['oak_planks', 8]] });
	process.env.MINEAGEN_ORDERS_LEDGER = 'on';
	t.after(() => delete process.env.MINEAGEN_ORDERS_LEDGER);
	const tool = step({ ...getItem('stick', first.actionId), reflexes: [{ id: 'tool-swap', when: { type: 'tool_broke', tool: 'pickaxe' }, do: { type: 'select', tool: 'pickaxe' } }] });
	const pending = runtime.execute({ agentId, goalRevision, turnId: 'turn-1', callId: 'sticks', tool, onTurn: () => push({ onGround: false, fallDistance: 0.4 }) }, record);
	end(); push();
	const result = await pending;
	assert.equal(result.state, 'NOT_STARTED', JSON.stringify(result));
	assert.ok(result.reflexes !== undefined);
	assert.equal(result.step.verb, 'obtain');
	push({ onGround: true, fallDistance: 0 });
	for (const id of ['one', 'two', 'three']) await call({ verb: 'obtain', target: { item: 'oak_planks' }, why: 'held already' }, id, 'turn-2');
	assert.equal(runtime.decorateObservation(record, structuredClone(world)).stoppedOrder, undefined);
});

test('replacing the running step drops the waiting order', async t => {
	const { runtime, record, first, call, push, end, sent } = await harness(t, { items: [['oak_planks', 8]] });
	const pending = call(getItem('stick', first.actionId), 'sticks');
	const settled = pending.then(result => result, error => ({ state: 'NOT_STARTED', error }));
	await tick();
	const replacing = runtime.execute({ agentId, goalRevision, turnId: 'turn-2', callId: 'replace', tool: normalizeMinecraftToolCall('replaceAction', { actionId: first.actionId, goalRevision, actionType: 'travel_to', arguments: { x: 0, z: 50 } }) }, record)
		.catch(error => ({ error }));
	await tick();
	end('CANCELLED', 'ACTION_CANCELLED');
	push();
	assert.equal((await settled).state, 'NOT_STARTED');
	await replacing;
	assert.equal(sent.some(order => order.actionType === 'craft_inventory'), false);
});

test('a death or a new goal ends the wait with nothing sent', async t => {
	const { runtime, first, call, sent } = await harness(t, { items: [['oak_planks', 8]] });
	const settled = call(getItem('stick', first.actionId), 'sticks').then(result => result, error => ({ error }));
	await tick();
	await runtime.dispose(agentId, 'goal_dead');
	const result = await settled;
	assert.ok(result.error !== undefined || result.state === 'NOT_STARTED', JSON.stringify(result));
	assert.deepEqual(sent.map(order => order.actionType), ['dig_to']);
});

test('only one order can wait: a second one on the same step is refused and the first still runs', async t => {
	const { first, call, push, end, sent } = await harness(t, { items: [['oak_planks', 8]] });
	const pending = call(getItem('stick', first.actionId, { count: 4 }), 'sticks');
	const second = await call(getItem('torch', first.actionId), 'torches');
	assert.equal(second.state, 'NOT_STARTED');
	assert.equal(second.reasonCode, 'PLAN_SLOT_CLOSED');
	end(); push();
	assert.equal((await pending).state, 'SUCCEEDED');
	assert.deepEqual(sent.map(order => order.actionType), ['dig_to', 'craft_inventory']);
	const late = await call(getItem('stick', first.actionId, { count: 8 }), 'late');
	assert.equal(late.state, 'NOT_STARTED', 'the same step starts one follow-up only');
});

test('with follow-ups off a chained get-item order still starts on success alone', async t => {
	const { runtime, record, first, call, push, end, sent } = await harness(t, { items: [['oak_planks', 8]], environment: { MINEAGEN_CONCURRENT_PLAN: 'off' } });
	const pending = call(getItem('stick', first.actionId, { count: 4 }), 'sticks');
	await tick();
	assert.equal(sent.length, 1);
	assert.equal(runtime.runningStep(record), 'dig_to', 'the waiting order does not take the running step\'s place');
	end(); push();
	assert.equal((await pending).state, 'SUCCEEDED');
	assert.equal(sent.length, 2);
});

test('after a dig with a free-text goal the order gets the same checks', async t => {
	const { first, call, push, end, sent, world } = await harness(t, { items: [['oak_planks', 8]], first: { ...dig, until: 'iron level reached' } });
	const pending = call(getItem('stick', first.actionId, { count: 4 }), 'sticks');
	await tick();
	end();
	world.world.dimension = 'minecraft:the_nether';
	push();
	assert.equal((await pending).reasonCode, 'PLAN_INVALIDATED');
	assert.deepEqual(sent.map(order => order.actionType), ['dig_to']);
});

test('a waiting order is announced when its turn comes, and never when it is dropped', async t => {
	for (const [state, announced] of [['SUCCEEDED', 1], ['FAILED', 0]]) {
		const { runtime, record, first, push, end } = await harness(t, { items: [['oak_planks', 8]] });
		let turns = 0;
		const pending = runtime.execute({ agentId, goalRevision, turnId: 'turn-1', callId: 'sticks', tool: step(getItem('stick', first.actionId, { count: 4 })), onTurn: () => turns++ }, record);
		await tick();
		assert.equal(turns, 0);
		end(state); push();
		await pending;
		assert.equal(turns, announced, state);
	}
});
