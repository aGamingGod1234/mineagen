import test from 'node:test';
import assert from 'node:assert/strict';
import { orderStone } from '../src/obtain-runner.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';

const members = (spec) => spec.split('|');
const held = (rows) => new Map(Object.entries(rows));
const stones = 'minecraft:cobblestone|minecraft:cobbled_deepslate';

test('an order names the stone it is collecting, however much is held', () => {
	const plan = { needs: [{ kind: 'mine', accept: ['minecraft:andesite'], count: 54 }], ops: [] };
	assert.deepEqual(orderStone(['minecraft:andesite'], plan, held({ andesite: 300 }), members), ['minecraft:andesite']);
	assert.deepEqual(orderStone(['minecraft:raw_iron'], { needs: [], ops: [] }, held({ cobblestone: 1280 }), members), []);
});

test('stone a craft takes is named only while two thrown stacks could leave too little', () => {
	const craft = (spec, count) => ({ needs: [], ops: [{ inputs: [{ spec, count }] }] });
	assert.deepEqual(orderStone([], craft('minecraft:andesite', 10), held({ andesite: 10 }), members), ['minecraft:andesite']);
	assert.deepEqual(orderStone([], craft('minecraft:andesite', 10), held({ andesite: 200 }), members), []);
	assert.deepEqual(orderStone([], craft(stones, 8), held({ cobblestone: 20 }), members), [], 'the body keeps 64 of these by itself');
	assert.deepEqual(orderStone([], craft(stones, 80), held({ cobblestone: 100, cobbled_deepslate: 64 }), members), ['minecraft:cobblestone', 'minecraft:cobbled_deepslate']);
	assert.deepEqual(orderStone([], craft(stones, 80), held({ cobblestone: 640 }), members), []);
	assert.deepEqual(orderStone([], craft('minecraft:cobblestone', 4), held({ cobblestone: 4, cobbled_deepslate: 64 }), members), ['minecraft:cobblestone'], 'a piston takes cobblestone only');
	assert.deepEqual(orderStone([], craft('minecraft:cobblestone', 4), held({ cobblestone: 640 }), members), []);
});

test('keep is checked like discard and is not offered by the mine tool', () => {
	const order = (actionType, args) => normalizeMinecraftToolCall('act', { actionType, arguments: args });
	const vein = { x: 1, y: 2, z: 3, timeoutMs: 30_000 };
	assert.deepEqual(order('mine_vein', { ...vein, keep: ['minecraft:andesite'] }).arguments.keep, ['minecraft:andesite']);
	assert.throws(() => order('mine_vein', { ...vein, keep: ['Bad Id'] }), /keep/);
	assert.throws(() => normalizeMinecraftToolCall('mine', { ...vein, vein: true, keep: ['minecraft:andesite'] }), /keep/);
	for (const [type, args] of [['dig_to', { pattern: 'tunnel', heading: 'north', maxBlocks: 8 }], ['travel_to', { x: 1, y: 2, z: 3, tolerance: 2 }]]) {
		assert.deepEqual(order(type, { ...args, timeoutMs: 30_000, keep: ['minecraft:andesite'] }).arguments.keep, ['minecraft:andesite']);
		assert.throws(() => order(type, { ...args, timeoutMs: 30_000, keep: 'andesite' }), /keep/);
	}
});
