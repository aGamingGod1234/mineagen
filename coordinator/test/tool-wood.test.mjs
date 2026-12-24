import test from 'node:test';
import assert from 'node:assert/strict';
import { notNow, toolWoodStops, treesAtHand, woodWorth } from '../src/tool-wood.mjs';

const TREE = [{ blockId: 'minecraft:oak_log', x: 5, y: 65, z: 0 }, { blockId: 'minecraft:oak_leaves', x: 5, y: 68, z: 1 }];
const look = (over = {}) => ({ world: { dimension: 'minecraft:overworld', dayTime: 3_000, worldId: 'w', ...over.world },
	player: { x: 0.5, y: 65, z: 0.5, skyOpen: true, foodLevel: 18, armor: 0, ...over.player }, blocks: over.blocks ?? TREE });
const bag = (held) => new Map(Object.entries(held));
const LOW = bag({ stone_pickaxe: 1, oak_planks: 4, stick: 4 });
const withSwitch = async (run) => {
	process.env.MINEAGEN_KIT_TOOL_WOOD = 'on';
	try { return await run(); } finally { delete process.env.MINEAGEN_KIT_TOOL_WOOD; }
};
const stops = (result = { state: 'SUCCEEDED', broken: 7 }, missed = new Map(), clock = () => 1_000_000) => {
	const calls = [], steps = [];
	return { calls, steps, ...toolWoodStops({ gather: async (args) => { calls.push(args); return result; }, step: (text) => steps.push(text), now: clock, missed }) };
};

test('wood is counted in logs', () => {
	assert.equal(woodWorth(bag({ oak_log: 2, birch_planks: 6, stick: 4, cobblestone: 64 })), 4);
});

test('no crop, giant mushroom, stripped log or house is a tree', () => {
	const at = (blockId, x = 5) => ({ ...TREE[0], blockId: `minecraft:${blockId}`, x });
	for (const id of ['melon_stem', 'attached_pumpkin_stem', 'mushroom_stem', 'stripped_oak_log', 'oak_wood', 'oak_leaves']) assert.deepEqual(treesAtHand(look({ blocks: [at(id)] })), [], id);
	assert.equal(treesAtHand(look({ blocks: [at('dark_oak_log')] })).length, 1);
	for (const id of ['spruce_planks', 'oak_door', 'glass_pane', 'white_stained_glass', 'red_bed', 'bell']) assert.deepEqual(treesAtHand(look({ blocks: [...TREE, at(id, 12)] })), [], id);
	assert.equal(treesAtHand(look({ blocks: [...TREE, at('spruce_planks', 40)] })).length, 1);
});

test('a tree is a known log in walking distance, seen now or before; none in a village or in another dimension', () => {
	assert.equal(treesAtHand(look())[0]?.x, 5);
	const before = { routeMemory: { seenResources: [{ ...TREE[0], x: 20, dimension: 'minecraft:overworld' }] } };
	assert.equal(treesAtHand({ ...look({ blocks: [] }), ...before })[0]?.x, 20);
	assert.deepEqual(treesAtHand(look({ blocks: TREE.map((row) => ({ ...row, x: row.x + 25 })) })), []);
	assert.deepEqual(treesAtHand(look({ blocks: [{ ...TREE[0], dimension: 'minecraft:the_nether' }] })), []);
	assert.deepEqual(treesAtHand({ ...look(), entities: [{ type: 'minecraft:villager' }] }), []);
});

test('only by day in the open Overworld, not hungry, with a pickaxe, little wood and time left', () => {
	const why = (over, counts = LOW, left = 600_000) => notNow({ observation: look(over), counts, left });
	assert.equal(why({}), null);
	assert.equal(why({ world: { dayTime: 13_000 } }), 'night');
	assert.equal(why({ world: { dayTime: undefined } }), 'night');
	assert.equal(why({ world: { dimension: 'minecraft:the_nether' } }), 'not in the open Overworld');
	assert.equal(why({ player: { skyOpen: false } }), 'not in the open Overworld');
	assert.equal(why({ player: { foodLevel: 5 } }), 'hungry');
	assert.equal(why({}, bag({ oak_planks: 4 })), 'no pickaxe yet');
	assert.equal(why({}, bag({ stone_pickaxe: 1, oak_log: 4 })), 'wood enough');
	assert.equal(why({}, LOW, 60_000), 'little time left');
});

test('one stop an order: it brings the bag to eight logs\' worth and says so', async () => withSwitch(async () => {
	const { cut, calls, steps } = stops();
	assert.equal(await cut({ observation: look(), counts: LOW, left: 600_000 }), true);
	assert.deepEqual(calls, [{ itemIds: ['minecraft:oak_log'], blockIds: ['minecraft:oak_log'], count: 7, radius: 24, timeoutMs: 45_000 }]);
	assert.match(steps[0], /^tool wood: 1\.5 logs' worth left, 7 more from the tree at 5,65,0 first$/);
	assert.equal(await cut({ observation: look(), counts: LOW, left: 600_000 }), false);
}));

test('a tree that gave nothing is left alone by the next orders for five minutes', async () => withSwitch(async () => {
	const missed = new Map();
	let at = 1_000_000;
	const first = stops({ state: 'FAILED', reasonCode: 'NO_PATH', broken: 0 }, missed, () => at);
	assert.equal(await first.cut({ observation: look(), counts: LOW, left: 600_000 }), true);
	at += 60_000;
	const second = stops(undefined, missed, () => at);
	assert.equal(await second.cut({ observation: look(), counts: LOW, left: 600_000 }), false);
	at += 300_000;
	assert.equal(await second.cut({ observation: look(), counts: LOW, left: 600_000 }), true);
}));

test('after a trip for logs the bag is filled to twelve once: by day, with a tree at hand and time left', async () => withSwitch(async () => {
	const EIGHT = bag({ oak_log: 8 }), at = (over = {}, counts = EIGHT, left = 600_000) => ({ observation: look(over), counts, left });
	const { fill, calls, steps } = stops();
	for (const none of [at({ world: { dayTime: 13_000 } }), at({ world: { dayTime: 11_900 } }), at({ blocks: [] }), at({}, bag({ oak_log: 12 })), at({}, EIGHT, 60_000), at({ player: { foodLevel: 4 } })]) assert.equal(await fill(none), false);
	assert.equal(calls.length, 0);
	assert.equal(await fill(at({ player: { skyOpen: false } })), true);
	assert.equal(calls[0].count, 12);
	assert.match(steps[0], /^tool wood: 8\.0 logs' worth after the trip, 4 more from the tree at 5,65,0$/);
	assert.equal(await fill(at()), false);
}));

test('switch off: nothing is cut', async () => {
	const { cut, fill, calls } = stops();
	assert.equal(await cut({ observation: look(), counts: LOW, left: 600_000 }), false);
	assert.equal(await fill({ observation: look(), counts: LOW, left: 600_000 }), false);
	assert.equal(calls.length, 0);
});
