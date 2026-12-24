import test from 'node:test';
import assert from 'node:assert/strict';
import { enoughForTheWork } from '../src/enough-work.mjs';
import { IRON_LEVEL_STAIRS } from '../src/kit-habit.mjs';
import { checkedObtainBody, runObtain } from './helpers/checked-body.mjs';

const at = { x: 100.5, y: 40, z: -20.5 };
const tunnel = (steps, more = {}) => ({ pattern: 'tunnel', x: 100 + steps, z: -21, maxBlocks: 32, throughCaves: 'small', timeoutMs: 120_000, ...more });

test('a tunnel to a named place gets two blocks a step and some to spare, and the time to cut them', () => {
	const given = enoughForTheWork('dig_to', tunnel(20), at);
	assert.deepEqual(given, { ...tunnel(20), maxBlocks: 58, timeoutMs: 136_000 });
	// Both axes are walked, one after the other.
	assert.equal(enoughForTheWork('dig_to', { ...tunnel(12), z: -29 }, at).maxBlocks, 58);
});

test('stairs get three blocks a level: the climb to the iron level from deep down', () => {
	const given = enoughForTheWork('dig_to', IRON_LEVEL_STAIRS, { x: 0, y: -29, z: 0 });
	assert.deepEqual([given.maxBlocks, given.timeoutMs], [177, 300_000]);
	assert.equal(IRON_LEVEL_STAIRS.maxBlocks, 96, 'the shared order itself stays');
});

test('limits are never lowered, and an order that has enough is the same object', () => {
	for (const [type, args] of [['dig_to', tunnel(5)], ['dig_to', { pattern: 'stairs_down', y: 38, maxBlocks: 48, timeoutMs: 120_000 }], ['travel_to', { x: 110, y: 40, z: -20, timeoutMs: 120_000 }]])
		assert.equal(enoughForTheWork(type, args, at), args);
	assert.equal(enoughForTheWork('dig_to', tunnel(20, { maxBlocks: 90, timeoutMs: 500_000 }), at).timeoutMs, 500_000);
});

test('what names no end, lies too far for a tunnel, or is one short step keeps its limits', () => {
	for (const [type, args] of [
		['dig_to', { pattern: 'tunnel', heading: 'east', maxBlocks: 32, timeoutMs: 60_000 }],
		['dig_to', tunnel(41)],
		// The shaft down to a lava or water source keeps its brake of 8 blocks, however deep the source lies.
		['dig_to', { pattern: 'shaft', y: 30, maxBlocks: 8, throughCaves: 'small', timeoutMs: 20_000 }],
		['dig_to', { pattern: 'unknown', y: -50, maxBlocks: 4, timeoutMs: 1_000 }],
		['travel_to', { yaw: 90, distance: 80, timeoutMs: 45_000 }],
		['travel_to', { x: 200, y: 10, z: -20, timeoutMs: 10_000 }],
		['travel_to', { x: 200, y: 10, z: -20 }],
		['break_block', { x: 200, y: 10, z: -20, timeoutMs: 1_000 }],
	]) assert.equal(enoughForTheWork(type, args, at), args, JSON.stringify(args));
	assert.deepEqual(enoughForTheWork('dig_to', tunnel(20), null), tunnel(20));
	assert.deepEqual(enoughForTheWork('dig_to', tunnel(20), { x: NaN, y: 1, z: 1 }), tunnel(20));
});

test('a walk to an ore far below gets the time to dig there, at most five minutes', () => {
	assert.equal(enoughForTheWork('travel_to', { x: 161.5, y: 1, z: -20.5, timeoutMs: 120_000 }, at).timeoutMs, 20_000 + 61_000 + 39 * 4_000);
	assert.equal(enoughForTheWork('travel_to', { x: 100, y: -60, z: 100, timeoutMs: 120_000 }, at).timeoutMs, 300_000);
});

// An ore 20 steps off that the walk could not reach: the item order tunnels to it.
async function tunnelTo(steps, { timeoutMs = 600_000 } = {}) {
	const ore = { blockId: 'minecraft:iron_ore', x: 100 + steps, y: 40, z: -21 };
	const actions = [];
	let clock = 1_000;
	const body = { observe: async () => ({ world: { worldId: 'w', dimension: 'minecraft:overworld' },
		player: { ...at, health: 20, air: 300, maxAir: 300, onGround: true },
		inventory: { selectedSlot: 0, items: [{ itemId: 'minecraft:stone_pickaxe', slot: 0, count: 1, remainingDurability: 100 }] },
		blocks: [ore, { blockId: 'minecraft:stone', x: 100, y: 39, z: -21 }] }),
	stopped: () => actions.some((row) => row.type === 'dig_to'), interrupted: () => false, note: () => {},
	act: async (type, args) => { actions.push({ type, args }); return type === 'travel_to' ? { state: 'FAILED', reasonCode: 'NO_ROUTE' } : { state: 'SUCCEEDED', reasonCode: 'DIG_LIMIT_REACHED' }; },
	missPlace: () => {} };
	await runObtain({ item: 'raw_iron', timeoutMs }, checkedObtainBody(body), { approaches: [], now: () => clock++ });
	return actions.find((row) => row.type === 'dig_to')?.args;
}

test('an item order tunnels to its ore with the blocks that take, only with the switch on and inside its own time', async (t) => {
	const before = process.env.MINEAGEN_ORDERS_ENOUGH_FOR_THE_WORK;
	t.after(() => { if (before === undefined) delete process.env.MINEAGEN_ORDERS_ENOUGH_FOR_THE_WORK; else process.env.MINEAGEN_ORDERS_ENOUGH_FOR_THE_WORK = before; });
	delete process.env.MINEAGEN_ORDERS_ENOUGH_FOR_THE_WORK;
	const off = await tunnelTo(20);
	assert.deepEqual([off.maxBlocks, off.timeoutMs], [32, 120_000]);
	process.env.MINEAGEN_ORDERS_ENOUGH_FOR_THE_WORK = 'on';
	const on = await tunnelTo(20);
	assert.deepEqual([on.maxBlocks, on.timeoutMs], [58, 136_000]);
	assert.ok((await tunnelTo(20, { timeoutMs: 60_000 })).timeoutMs <= 60_000, 'the item order\'s own time still ends it');
});
