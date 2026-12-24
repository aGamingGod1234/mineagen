import assert from 'node:assert/strict';
import test from 'node:test';

import { normalizeMinecraftToolCall, toolAdjustments } from '../src/native-minecraft-tools.mjs';

const step = (verb, target, extra = {}) => normalizeMinecraftToolCall('do_step', { verb, target, why: 'get on with it', ...extra });
const withSwitch = (value, run) => {
	const saved = process.env.MINEAGEN_ORDERS_CLEAR_WORDING;
	process.env.MINEAGEN_ORDERS_CLEAR_WORDING = value;
	try { return run(); }
	finally { if (saved === undefined) delete process.env.MINEAGEN_ORDERS_CLEAR_WORDING; else process.env.MINEAGEN_ORDERS_CLEAR_WORDING = saved; }
};
const ore = { x: 10, y: 20, z: -30, tolerance: 3 };
// [what the AI wrote, the order it means, the note's field]
const slips = [
	[['travel_to', { ...ore, mineOnArrival: true }], ['travel_to', ore, { mineOnArrival: true }], 'target.mineOnArrival'],
	[['travel_to', { ...ore, mineOnArrival: false }], ['travel_to', ore], 'target.mineOnArrival'],
	[['build', { structure: 'pillar', size: 4, itemId: 'minecraft:dirt' }], ['build', { structure: 'pillar', size: 4, materials: 'minecraft:dirt' }], 'target.itemId'],
	[['find', { mob: 'minecraft:enderman', radius: 48, timeoutMs: 60_000 }], ['find', { mob: 'minecraft:enderman', within: 48, timeoutMs: 60_000 }], 'target.radius'],
	[['find', { blockId: 'minecraft:lava', radius: 96, timeoutMs: 60_000 }], ['find', { block: 'minecraft:lava', within: 96, timeoutMs: 60_000 }], 'target.blockId'],
	[['find', { blockId: 'minecraft:lava', timeoutMs: 60_000 }], ['find', { block: 'minecraft:lava', timeoutMs: 60_000 }], 'target.blockId'],
	[['dig_to', { x: 243, z: -138, maxBlocks: 14 }], ['dig_to', { pattern: 'tunnel', x: 243, z: -138, maxBlocks: 14 }], 'target.pattern'],
	[['dig_to', { pattern: 'tunnel', x: 46, z: -137.5 }], ['dig_to', { pattern: 'tunnel', x: 46, z: -138 }], 'target.z'],
];

test('with orders.clearWording on, a slip runs as exactly the order it means and the answer says how it was read', () => withSwitch('on', () => {
	for (const [wrote, means, field] of slips) {
		const read = step(...wrote);
		assert.deepEqual(read, step(...means), JSON.stringify(wrote));
		assert.equal(typeof toolAdjustments(read)[field], 'string', `${field} is noted`);
	}
	const action = args => normalizeMinecraftToolCall('startAction', { actionType: 'dig_to', arguments: args });
	assert.deepEqual(action({ x: 3.5, z: 4 }), action({ pattern: 'tunnel', x: 3, z: 4 }), 'the same dig outside a step');
}));

test('off, every slip is refused as before', () => withSwitch('off', () => {
	for (const [wrote] of slips) assert.throws(() => step(...wrote), { code: 'INVALID_MINECRAFT_TOOL_ARGUMENTS' }, JSON.stringify(wrote));
}));

test('orders that could mean something else, or that the bot cannot do as asked, are still refused', () => withSwitch('on', () => {
	const refused = [
		['travel_to', { ...ore, tolerance: 0.8 }],
		['travel_to', { ...ore, retrace: true, fightThrough: true }],
		['travel_to', { ...ore, mineOnArrival: true }, { until: 'seen:minecraft:lava' }],
		['travel_to', { ...ore, mineOnArrival: true, stopWhenSeen: 'minecraft:lava' }],
		['travel_to', { ...ore, mineOnArrival: 'yes' }],
		['travel_to', { ...ore, mineOnArrival: true }, { mineOnArrival: false }],
		['build', { structure: 'pillar', itemId: 'minecraft:dirt', materials: 'minecraft:stone' }],
		['find', { blockId: 'minecraft:lava' }],
		['find', { blockId: 'minecraft:iron_ore', radius: 48 }],
		['find', { blockId: 'minecraft:lava', block: 'minecraft:water', timeoutMs: 60_000 }],
		['find', { mob: 'minecraft:cow', radius: 40, within: 80, timeoutMs: 60_000 }],
		['find', { blockId: 'minecraft:lava', yaw: 180, distance: 180, timeoutMs: 90_000 }],
		['dig_to', { heading: 'east' }],
		...['stairs_down', 'staircase', 'stairs', 'Stairs', 'stair_down'].map(pattern => ['dig_to', { pattern, x: 1, z: 2 }]),
		['dig_to', { x: 1, z: 2, maxShaftY: -50 }],
	];
	for (const order of refused) assert.throws(() => step(...order), { code: 'INVALID_MINECRAFT_TOOL_ARGUMENTS' }, JSON.stringify(order));
	assert.throws(() => step('travel_to', { ...ore, mineOnArrival: true, stopWhenSeen: 'minecraft:lava' }), /needs a plain travel_to/, 'the refusal says what it cannot go with');
	assert.throws(() => normalizeMinecraftToolCall('act', { actionType: 'dig_to', arguments: { pattern: 'stairs', x: 1, z: 2 } }), { code: 'INVALID_MINECRAFT_TOOL_ARGUMENTS' }, 'stairs outside a step');
}));

test('the caller\'s arguments are left as they were', () => withSwitch('on', () => {
	const call = { verb: 'travel_to', target: { ...ore, mineOnArrival: true }, why: 'mine it' }, before = structuredClone(call);
	normalizeMinecraftToolCall('do_step', call);
	assert.deepEqual(call, before);
}));
