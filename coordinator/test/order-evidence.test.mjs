import test from 'node:test';
import assert from 'node:assert/strict';
import { verifyOrder } from '../src/order-evidence.mjs';

const item = 'minecraft:blaze_rod';
const obtain = { verb: 'obtain', target: { item: 'blaze_rod', count: 7 } };
const fight = { verb: 'fight_until', target: { untilItem: item, untilCount: 7 } };
const receipt = { state: 'SUCCEEDED', reasonCode: 'OBTAINED', item: 'blaze_rod', held: 7, asked: 7 };
const sample = (...items) => ({ inventory: { items } });
const rods = count => ({ itemId: item, count });
const unknown = { status: 'unknown' };

test('current inventory wins in either direction, including an empty inventory', () => {
	assert.deepEqual(verifyOrder(obtain, receipt, sample()), { status: 'short', item, asked: 7, held: 0 });
	assert.deepEqual(verifyOrder(obtain, { state: 'FAILED' }, sample(rods(3), rods(5), { itemId: 'minecraft:stick', count: 8 })),
		{ status: 'met', item, asked: 7, held: 8 });
});

test('obtain defaults to one and follows the runner’s usable tool count', () => {
	const pick = { verb: 'obtain', target: { item: 'iron_pickaxe' } };
	assert.deepEqual(verifyOrder(pick, null, sample({ itemId: 'minecraft:iron_pickaxe', count: 1, damage: 249, maxDamage: 250 })),
		{ status: 'short', item: 'minecraft:iron_pickaxe', asked: 1, held: 0 });
});

test('only a matching confirmed obtain receipt establishes a total without an observation', () => {
	assert.deepEqual(verifyOrder(obtain, receipt, null), { status: 'met', item, asked: 7, held: 7 });
	for (const change of [{ state: 'FAILED' }, { item: 'stick' }, { asked: 6 }, { held: 6 }, { held: '7' }, { reasonCode: undefined }])
		assert.deepEqual(verifyOrder(obtain, { ...receipt, ...change }, null), unknown);
	for (const order of [obtain, fight]) assert.deepEqual(verifyOrder(order, { state: 'SUCCEEDED' }, null), unknown);
});

test('count fights use the total and require a valid pair', () => {
	for (const verb of ['fight_until', 'fight_target', 'use_ranged'])
		assert.deepEqual(verifyOrder({ ...fight, verb }, null, sample(rods(6))), { status: 'short', item, held: 6, asked: 7 });
	for (const untilCount of [undefined, null, 0, -1, 1.5, '7', 2305, Infinity])
		assert.deepEqual(verifyOrder({ ...fight, target: { untilItem: item, untilCount } }, null, sample(rods(7))), unknown);
});

test('only an unambiguous explicit inventory label gives gather a total', () => {
	const gather = { verb: 'gather', target: { itemId: item, count: 2 } };
	for (const until of [undefined, 'seven rods', 'has:#minecraft:logs*7', 'has:minecraft:stick|minecraft:blaze_rod*7', 'has:minecraft:stick*0'])
		assert.deepEqual(verifyOrder({ ...gather, until }, receipt, sample(rods(7))), unknown);
	assert.deepEqual(verifyOrder({ ...gather, until: 'has:minecraft:blaze_rod*7' }, null, sample(rods(3))),
		{ status: 'short', item, held: 3, asked: 7 });
	assert.deepEqual(verifyOrder({ ...fight, until: 'has:minecraft:blaze_rod*8' }, null, sample(rods(7))), unknown);
});

test('fuzzy names, unknown tags and invalid obtain counts stay unknown', () => {
	for (const target of [{ item: 'iron' }, { item: '#minecraft:unknown_tag' }, { item: 'stickz' }, { item, count: null }, { item, count: 65 }])
		assert.deepEqual(verifyOrder({ verb: 'obtain', target }, null, sample()), unknown);
});

test('stale, partial or malformed observations cannot confirm or disprove a receipt', () => {
	const full = sample(rods(7));
	for (const observation of [{}, { inventory: {} }, { ...full, ready: false }, { ...full, player: { dead: true } },
		{ ...full, continuity: { rememberedSections: ['inventory'] } }, { ...full, resultCoverage: { inventory: { retained: 1, availableInSnapshot: 2 } } },
		{ inventory: { ...full.inventory, partial: true } }, sample(null), sample(rods('7')), sample(rods(-1)), sample(rods(7), {}),
		sample({ ...rods(4), slot: 1 }, { ...rods(4), slot: 1 })])
		assert.deepEqual(verifyOrder(obtain, receipt, observation), unknown);
});

test('families count the same members as obtain, and exact targets stay exact', () => {
	const logs = sample({ itemId: 'minecraft:birch_log', count: 2, slot: 1 }, { itemId: 'minecraft:oak_log', count: 2, slot: 2 });
	const order = item => ({ verb: 'obtain', target: { item, count: 4 } });
	for (const name of ['log', 'logs', '#minecraft:logs']) {
		const goal = order(name);
		assert.equal(verifyOrder(goal, null, logs).held, 4);
		assert.equal(verifyOrder(goal, null, logs).status, 'met');
		assert.equal(verifyOrder(goal, null, sample(logs.inventory.items[0])).status, 'short');
		assert.equal(verifyOrder(goal, null, { ...logs, partial: true }).status, 'unknown');
		assert.equal(verifyOrder(goal, { ...receipt, item: 'oak_log', held: 4, asked: 4 }, null).status, 'unknown');
	}
	assert.equal(verifyOrder(order('oak_log'), null, logs).held, 2);
	assert.equal(verifyOrder({ ...order('log'), until: 'has:minecraft:oak_log*4' }, null, logs).status, 'unknown');
	const stem = sample({ itemId: 'minecraft:warped_stem', count: 4 });
	assert.equal(verifyOrder(order('#minecraft:logs'), null, stem).status, 'met');
	assert.equal(verifyOrder(order('log'), null, stem).status, 'short');
});
