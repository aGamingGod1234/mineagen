import assert from 'node:assert/strict';
import test from 'node:test';

import { runObtain } from './helpers/checked-body.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall, toolAdjustments } from '../src/native-minecraft-tools.mjs';
import { restsFirst } from '../src/night-cover.mjs';
import { madeFromBag } from '../src/bag-order.mjs';
import { IN_HAND_NOW, makeFromBag, readToolCall, withItemInHand } from '../src/plain-meaning-repairs.mjs';

const keepAlive = setInterval(() => {}, 1000);
test.after(() => clearInterval(keepAlive));
const withSwitch = async (value, run) => {
	const saved = process.env.MINEAGEN_ORDERS_PLAIN_MEANING;
	if (value === null) delete process.env.MINEAGEN_ORDERS_PLAIN_MEANING; else process.env.MINEAGEN_ORDERS_PLAIN_MEANING = value;
	try { return await run(); }
	finally { if (saved === undefined) delete process.env.MINEAGEN_ORDERS_PLAIN_MEANING; else process.env.MINEAGEN_ORDERS_PLAIN_MEANING = saved; }
};
const step = (verb, target, extra = {}) => ['do_step', { verb, target, why: 'get on with it', ...extra }];
const act = (actionType, args) => ['act', { actionType, arguments: args }];
const there = { x: 10, y: 20, z: -30 };
const take = { x: 1, y: 2, z: 3, operation: 'take_output' };
const neutral = { forward: 1, strafe: 0, jump: true, sneak: false, sprint: false, attack: false, use: false, yaw: 90, pitch: 0, selectedSlot: 2, hand: 'main', ticks: 20 };
const { strafe: _strafe, sneak: _sneak, hand: _hand, ...pressed } = neutral;
const click = { menuId: 'minecraft:generic_9x3', containerId: 31, stateId: 1, slot: 19, button: 0, expectedItemId: 'minecraft:golden_helmet', expectedCount: 1, expectedFingerprint: 'a'.repeat(64) };
// [what the AI wrote, the order it means, the field the answer names]
const slips = [
	[step('travel_to', { ...there, tolerance: 0.7 }), step('travel_to', { ...there, tolerance: 1 }), 'tolerance'],
	[['gather', { itemId: 'minecraft:sand', count: 4, radius: 3 }], ['gather', { itemId: 'minecraft:sand', count: 4, radius: 4 }], 'radius'],
	[step('obtain', { item: 'netherrack', count: 128 }), step('obtain', { item: 'netherrack', count: 64 }), 'count'],
	[step('rest', { timeoutMs: 650_000 }), step('rest', { timeoutMs: 600_000 }), 'timeoutMs'],
	[step('travel_to', { ...there, retrace: true, fightThrough: true }), step('travel_to', { ...there, retrace: true }), 'fightThrough'],
	[step('travel_to', { ...there, retrace: true, fightThrough: true, tolerance: 0.5 }), step('travel_to', { ...there, retrace: true, tolerance: 1 }), 'tolerance'],
	[step('travel_to', { ...there, tolerance: 3 }, { mineOnArrival: true, after: 'native:1' }), step('travel_to', { ...there, tolerance: 3 }, { after: 'native:1' }), 'mineOnArrival'],
	[step('find', { blockId: 'minecraft:lava', radius: 96 }), step('find', { block: 'minecraft:lava', within: 96, timeoutMs: 90_000 }), 'target.blockId'],
	[step('find', { block: 'minecraft:lava', yaw: 90, distance: 60 }), step('travel_to', { yaw: 90, distance: 60, stopWhenSeen: 'minecraft:lava' }), 'verb'],
	[step('dig_to', { y: -54, heading: 'northeast' }), step('dig_to', { y: -54, heading: 'north' }), 'heading'],
	[step('dig_to', { y: 16, background: true }), step('dig_to', { y: 16 }), 'background'],
	[step('mine', { ...there, autoAim: true }), step('mine', there), 'autoAim'],
	[step('build', { structure: 'pillar', size: 4, materials: ['minecraft:sand'] }), step('build', { structure: 'pillar', size: 4, materials: 'minecraft:sand' }), 'materials'],
	[step('build_shelter', { itemId: 'minecraft:cobblestone', roof: true }), step('build', { structure: 'shelter', materials: 'minecraft:cobblestone' }), 'verb'],
	[step('smelt', { ...take, expectedItemId: 'minecraft:iron_ingot' }), step('smelt', take), 'take_output'],
	[act('use_item', { expectedItemId: 'minecraft:water_bucket' }), act('use_item', { expectedItemId: 'minecraft:water_bucket', durationMs: 100 }), 'durationMs'],
	[act('control', pressed), act('control', neutral), 'control'],
	[act('place_block', { ...there, face: 'up', itemId: 'minecraft:brown_bed', desiredState: { facing: 'north' } }), act('place_block', { ...there, face: 'up', itemId: 'minecraft:brown_bed', desiredState: 'minecraft:brown_bed[facing=north]' }), 'desiredState'],
	[['inspect', { section: 'observation', include: ['player'], limit: 4 }], ['inspect', { section: 'observation', limit: 4 }], 'include'],
	[['act', { actionType: 'wait', arguments: { durationMs: 50 }, inspectAfter: { section: 'inventory', include: ['coal'], limit: 9 } }], ['act', { actionType: 'wait', arguments: { durationMs: 50 }, inspectAfter: { section: 'inventory', limit: 9 } }], 'include'],
	[['survey', { include: ['poi', 'minecraft:chest', 'blocks:lava', 'blocks:obsidian', 'blocks:gravel', 'blocks:clay'] }], ['survey', { include: ['poi', 'blocks:minecraft:chest', 'blocks:lava', 'blocks:obsidian', 'blocks:gravel'] }], 'include'],
	[step('find', { block: 'minecraft:lava', within: 12 }), step('find', { block: 'minecraft:lava', within: 16, timeoutMs: 90_000 }), 'within'],
	[step('find', { blockId: 'minecraft:lava', item: 'lava', timeoutMs: 30_000 }), step('find', { block: 'minecraft:lava', timeoutMs: 30_000 }), 'target.item'],
	[step('find', { mob: 'cow', entityType: 'minecraft:cow' }), step('find', { mob: 'cow', timeoutMs: 90_000 }), 'target.entityType'],
	[step('find', { block: 'minecraft:spawner', timeoutMs: 40_000 }, { until: 'seen:minecraft:spawner' }), step('find', { block: 'minecraft:spawner', timeoutMs: 40_000 }), 'until'],
	[step('find', { block: 'minecraft:lava', yaw: -45 }), step('find', { block: 'minecraft:lava', timeoutMs: 90_000 }), 'target.yaw'],
	[step('travel_to', { ...there, tolerance: 0.2, dimension: 'minecraft:the_nether' }), step('travel_to', { ...there, tolerance: 1 }), 'dimension'],
	[['startAction', { actionType: 'travel_to', arguments: { ...there, tolerance: 3, mineOnArrival: true } }], ['startAction', { actionType: 'travel_to', arguments: { ...there, tolerance: 3 } }], 'mineOnArrival'],
	[act('equip_item', { sourceSlot: 34, targetSlot: 39, expectedItemId: 'minecraft:iron_helmet' }), act('equip_item', { sourceSlot: 34, targetSlot: 'head', expectedItemId: 'minecraft:iron_helmet' }), 'targetSlot'],
	[act('menu_click', { ...click, clickType: 'quick_move' }), act('menu_click', { ...click, clickType: 'QUICK_MOVE' }), 'clickType'],
	[act('control_sequence', { frames: [pressed, pressed] }), act('control_sequence', { frames: [neutral, neutral], maxTicks: 40 }), 'frames'],
	[['capabilities', { topic: 'action:dig_to' }], ['capabilities', { section: 'control', topic: 'action:dig_to' }], 'section'],
];
// Unclear, or it names a place, a slot or a mob: refused as before.
const unclear = [
	step('travel_to', { ...there, tolerance: -1 }),
	step('travel_to', { x: 1, z: 2, retrace: true }),
	step('find', { blockId: 'minecraft:lava', mob: 'minecraft:cow' }),
	step('find', { block: 'minecraft:lava', x: 1, z: 2 }),
	step('find', { block: 'minecraft:lava', item: 'minecraft:iron_ore' }),
	step('travel_to', { ...there, tolerance: 3, dimension: 'minecraft:the_nether' }),
	step('build_shelter', { ...there, itemId: 'minecraft:dirt' }),
	step('mine', { ...there, expectedBlockId: 'minecraft:gravel', acceptLavaRisk: true }),
	step('craft', { item: 'bucket', recipeId: 'minecraft:bucket' }),
	step('obtain', { item: 'bucket' }, { keepGoing: true, after: 'native:1' }),
	act('use_item', { expectedItemId: 'minecraft:bread' }),
	act('select_item', { itemId: 'minecraft:stone_pickaxe', slot: 1 }),
	act('drop_item', { slot: 40, count: 1 }),
	['do_step', null], ['sequence', { actions: 'none' }], ['no_such_tool', {}],
];

test('with orders.plainMeaning on, a refused order runs as the order it means and the answer says how it was read', () => withSwitch('on', () => {
	for (const [wrote, means, field] of slips) {
		const heard = [], read = readToolCall(...wrote, (row) => heard.push(row));
		assert.deepEqual(read, normalizeMinecraftToolCall(...means), JSON.stringify(wrote));
		assert.equal(typeof toolAdjustments(read)[field], 'string', `${field} is told: ${JSON.stringify(toolAdjustments(read))}`);
		assert.equal(heard.length, 1, 'and it is in the log');
		assert.equal(typeof heard[0].read[field], 'string');
	}
}));

test('off, and with an unclear meaning also on, the order is refused with the same words as before', async () => {
	const words = (read, call) => { try { read(...call); } catch (error) { return [error.code, error.message]; } return assert.fail(JSON.stringify(call)); };
	for (const value of [null, 'off', 'on']) await withSwitch(value, () => {
		for (const call of value === 'on' ? unclear : [...unclear, ...slips.map(([wrote]) => wrote)]) assert.deepEqual(words(readToolCall, call), words(normalizeMinecraftToolCall, call));
	});
});

test('an order that is fine is never read again', () => withSwitch('on', () => {
	for (const [, means] of slips) assert.deepEqual(readToolCall(...means, () => assert.fail('read again')), normalizeMinecraftToolCall(...means));
}));

test('one slip in a sequence is mended in its own step, and a step can use what an earlier one took in hand', () => withSwitch('on', () => {
	const bucket = { actionType: 'select_item', arguments: { itemId: 'minecraft:bucket' } };
	const use = { actionType: 'use_item', arguments: { expectedItemId: 'minecraft:bucket' } };
	const press = { actionType: 'interact_block', arguments: { x: 1, y: 2, z: 3, face: 'up', hand: 'main' } };
	const read = readToolCall('sequence', { actions: [bucket, use, press] });
	assert.deepEqual(read.actions.map(({ arguments: args }) => args.durationMs ?? args.expectedItemId ?? null), [null, 100, 'minecraft:bucket']);
	assert.equal(typeof toolAdjustments(read)['actions[1].durationMs'], 'string');
	assert.equal(readToolCall('sequence', { actions: [press, bucket] }).actions[0].arguments.expectedItemId, IN_HAND_NOW);
}));

test('"whatever is in the hand" is the item held when the step goes out', () => {
	const tool = (hand) => ({ actionType: 'interact_block', arguments: { expectedItemId: IN_HAND_NOW, hand } });
	const observation = { inventory: { selectedSlot: 3, items: [{ itemId: 'minecraft:sand', slot: 3, count: 2 }, { itemId: 'minecraft:shield', slot: 'offhand', count: 1 }] } };
	assert.equal(withItemInHand(tool('main'), observation).arguments.expectedItemId, 'minecraft:sand');
	assert.equal(withItemInHand(tool('off'), observation).arguments.expectedItemId, 'minecraft:shield');
	assert.equal(withItemInHand(tool('main'), undefined).arguments.expectedItemId, 'minecraft:air');
	const plain = { actionType: 'wait', arguments: { durationMs: 1 } };
	assert.equal(withItemInHand(plain, observation), plain);
});

test('craft and smelt that name the thing make that many more, as far as the bag goes', () => withSwitch('on', () => {
	const near = ['crafting_table', 'furnace'].map((kind, x) => ({ blockId: `minecraft:${kind}`, x, y: 64, z: 2 }));
	const from = (verb, target, items, blocks = near) => makeFromBag(readToolCall(...step(verb, target)), { world: { dimension: 'minecraft:overworld' }, player: { x: 0.5, y: 64, z: 0.5 }, blocks, inventory: { items: items.map(([itemId, count, more], slot) => ({ itemId: `minecraft:${itemId}`, count, slot, ...more })) } });
	const total = (made) => made.tool.arguments.count;
	assert.equal(total(from('craft', { item: 'shield', count: 1 }, [['shield', 1], ['oak_planks', 6], ['iron_ingot', 1]])), 2, 'a spare one');
	const planks = from('craft', { item: 'oak_planks', count: 21 }, [['oak_log', 4]]);
	assert.equal(total(planks), 16);
	assert.match(planks.note, /16 of the 21/);
	assert.equal(total(from('smelt', { item: 'cooked_beef', count: 17 }, [['cooked_beef', 14], ['beef', 3], ['coal', 1]])), 17, 'three raw ones make it 17');
	assert.equal(total(from('smelt', { item: 'iron_ingot', count: 8, fuel: 'oak_planks' }, [['raw_iron', 8], ['oak_planks', 12]])), 8);
	assert.match(from('craft', { item: 'shield', count: 1 }, [['oak_planks', 6], ['iron_ingot', 1]], []).refused.message, /missing 1 any log/, 'no table at hand: its wood is missing too');
	assert.equal(total(from('craft', { item: 'shield', count: 1 }, [['oak_planks', 6], ['iron_ingot', 1], ['crafting_table', 1]], [])), 1, 'the carried table does');
	const lastWood = [['stone_pickaxe', 1], ['stick', 2], ['oak_planks', 2]];
	assert.equal(from('smelt', { item: 'iron_ingot', count: 3 }, [['raw_iron', 3], ...lastWood]).refused?.reasonCode, 'MATERIALS_NOT_HELD', 'the wood of the next pickaxe is no fuel');
	assert.equal(total(from('smelt', { item: 'iron_ingot', count: 3, fuel: 'oak_planks' }, [['raw_iron', 3], ...lastWood])), 3, 'unless the order names it');
	assert.equal(total(from('craft', { item: 'wooden_sword', count: 1 }, lastWood)), 1, 'a craft may use it');
	const nothing = from('craft', { item: 'bucket', count: 1 }, [['iron_ingot', 2]]);
	assert.equal(nothing.refused.reasonCode, 'MATERIALS_NOT_HELD');
	assert.match(nothing.refused.message, /missing 1 /);
	assert.match(from('smelt', { item: 'iron_ingot', count: 4 }, [['coal', 4]]).refused.message, /take_output/);
	const melted = (item, held) => from('smelt', { item, count: 2 }, [[held, 2], ['coal', 1]]).tool?.arguments;
	for (const [item, held, out] of [['raw_iron', 'raw_iron', 'iron_ingot'], ['minecraft:beef', 'beef', 'cooked_beef'], ['oak_log', 'oak_log', 'charcoal'], ['log', 'birch_log', 'charcoal'], ['cobblestone', 'cobblestone', 'stone'], ['stone', 'cobblestone', 'stone'], ['sand', 'sand', 'glass']])
		assert.deepEqual([melted(item, held)?.item, melted(item, held)?.count], [out, 2], `smelt ${item}: what comes out of the furnace`);
	assert.equal(melted('iron_pickaxe', 'iron_pickaxe'), undefined, 'a tool is never melted down');
	assert.match(from('smelt', { item: 'raw_iron', count: 2 }, [['coal', 1]]).refused.message, /smelt iron_ingot \(missing 1 raw_iron/);
	assert.doesNotMatch(from('craft', { item: 'raw_iron', count: 2 }, [['raw_iron', 2]]).refused.message, /obtain goes/, 'no trip for what it holds');
	assert.equal(from('craft', { item: 'no such thing', count: 1 }, []).refused.reasonCode, 'MATERIALS_NOT_HELD');
}));

test('an order to make it from the bag never fetches: with too little it ends where a plain obtain goes out', async () => {
	const tried = async (bagOnly) => {
		const went = [], gone = (name) => async () => { went.push(name); return { state: 'FAILED', reasonCode: 'NO_SOURCE' }; };
		let clock = 0;
		const o = { world: { dimension: 'minecraft:overworld' }, player: { x: 0.5, y: 64, z: 0.5, health: 20, foodLevel: 20, air: 300, maxAir: 300, onGround: true, skyOpen: true }, blocks: [], entities: [], inventory: { selectedSlot: 0, items: [{ itemId: 'minecraft:iron_ingot', slot: 0, count: 2 }] } };
		const body = { observe: async () => { clock += 1000; return structuredClone(o); }, act: gone('act'), mine: gone('mine'), moveTo: gone('moveTo'), gather: gone('gather'), search: gone('search'), look: gone('look'),
			survey: async () => ({}), blocksNear: async () => [], stopped: () => false, interrupted: () => false, note: () => {} };
		const result = await runObtain({ item: 'bucket', timeoutMs: 60_000 }, body, { bagOnly, now: () => clock });
		return { result, went };
	};
	const bag = await tried('all');
	assert.deepEqual(bag.went, []);
	assert.equal(bag.result.state, 'FAILED');
	assert.match(bag.result.message, /still missing 1 /);
	assert.ok((await tried(undefined)).went.length > 0);
});

test('nothing that prepares or judges a trip touches an order from the bag', () => withSwitch('on', () => {
	const night = { world: { dimension: 'minecraft:overworld', dayTime: 15_000 }, player: { x: 0, y: 70, z: 0, health: 20, armor: 0, skyOpen: true } };
	const bag = readToolCall(...step('smelt', { item: 'iron_ingot', count: 4 })), trip = readToolCall(...step('obtain', { item: 'iron_ingot', count: 4 }));
	assert.deepEqual([madeFromBag(bag), madeFromBag(trip)], [true, false]);
	const environment = { MINEAGEN_RESPAWN_REST_FIRST: 'on' };
	assert.deepEqual([restsFirst(night, bag, { environment }), restsFirst(night, trip, { environment })], [false, true]);
}));

/** A body whose crafts and walks end as told. */
async function body(run, { walk = 'SUCCEEDED', items = [], health = 20 } = {}) {
	const record = { agentId: 'plain-agent', goalRevision: 1, provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'high', serviceTier: 'default' };
	const observation = { observedAtEpochMs: Date.now(), world: { dimension: 'minecraft:overworld' },
		player: { x: 0.5, y: 64, z: 0.5, yaw: 0, health, air: 300, maxAir: 300, onGround: true }, inventory: { selectedSlot: 0, items }, blocks: [] };
	const sent = [];
	let sequence = 1, runtime, walking = null;
	const end = (actionId, state = 'SUCCEEDED') => runtime.onActionResult(record, { actionId, goalRevision: 1, state, reasonCode: state === 'SUCCEEDED' ? 'ACTION_COMPLETED' : 'PATH_BLOCKED', executionStarted: true });
	runtime = new NativeToolRuntime({ registry: { get: () => record }, requestObservation: async () => ({ observation: { ...structuredClone(observation), observedAtEpochMs: Date.now() }, eventSequence: ++sequence }),
		inspectObservation: async (_r, q) => ({ section: q.section, entries: [], coverage: { hasMore: false }, eventSequence: ++sequence }),
		bridge: { send: async (type, _a, p) => {
			if (type !== 'action_command') return;
			sent.push([p.actionType, p.arguments]);
			if (p.actionType === 'travel_to') { walking = p.actionId; return; }
			if (p.actionType === 'craft_inventory') items.push({ itemId: p.arguments.recipeId, slot: 5, count: 4 * p.arguments.count });
			queueMicrotask(() => end(p.actionId));
		} } });
	runtime.updateObservation(record, structuredClone(observation), { eventSequence: sequence });
	let call = 0;
	const order = (name, args) => runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: 'turn', callId: `call-${++call}`, tool: readToolCall(name, args) }, record);
	try { return await run({ order, sent, arrive: () => end(walking, walk) }); }
	finally { await runtime.dispose(record.agentId, 'test_complete'); }
}

test('craft written with the thing runs from the bag; with too little in it nothing starts and the answer says what is missing', () => withSwitch('on', async () => {
	await body(async ({ order, sent }) => {
		const result = await order(...step('craft', { item: 'oak_planks', count: 40 }));
		assert.equal(result.reasonCode, 'OBTAINED', JSON.stringify(result));
		assert.deepEqual(sent.map(([type]) => type), ['craft_inventory']);
		assert.match(result.fromBag, /8 of the 40/);
	}, { items: [{ itemId: 'minecraft:oak_log', slot: 0, count: 2 }] });
	await body(async ({ order }) => {
		const result = await order(...step('craft', { item: 'oak_planks', count: 4 }));
		assert.equal(result.reasonCode, 'LOW_HEALTH', JSON.stringify(result));
		assert.match(result.message, /then give the craft order again for what is still missing/, 'obtain would go out for the rest');
		assert.doesNotMatch(result.message, /obtain again/);
	}, { items: [{ itemId: 'minecraft:oak_log', slot: 0, count: 2 }], health: 3 });
	await body(async ({ order, sent }) => {
		const result = await order(...step('craft', { item: 'bucket', count: 1 }));
		assert.equal(result.reasonCode, 'MATERIALS_NOT_HELD');
		assert.equal(sent.length, 0);
	});
}));

for (const walk of ['SUCCEEDED', 'FAILED']) test(`obtain after a walk waits for it and ${walk === 'SUCCEEDED' ? 'then runs' : 'does not start when it went wrong'}`, () => withSwitch('on', async () => {
	await body(async ({ order, sent, arrive }) => {
		const walking = await order(...step('travel_to', { x: 30, y: 64, z: 0, tolerance: 2 }));
		assert.equal(typeof walking.actionId, 'string', JSON.stringify(walking));
		const waiting = order(...step('obtain', { item: 'oak_planks', count: 8 }, { after: walking.actionId }));
		await new Promise(resolve => setTimeout(resolve, 20));
		assert.deepEqual(sent.map(([type]) => type), ['travel_to'], 'nothing before the walk has ended');
		arrive();
		const result = await waiting;
		if (walk === 'SUCCEEDED') {
			assert.equal(result.reasonCode, 'OBTAINED', JSON.stringify(result));
			assert.deepEqual(sent.map(([type]) => type), ['travel_to', 'craft_inventory']);
		} else {
			assert.equal(result.reasonCode, 'PREDECESSOR_NOT_SUCCEEDED');
			assert.match(result.message, /^obtain was not started/);
			assert.equal(sent.length, 1);
		}
	}, { walk, items: [{ itemId: 'minecraft:oak_log', slot: 0, count: 2 }] });
}));
