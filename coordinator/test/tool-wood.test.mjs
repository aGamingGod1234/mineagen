import test from 'node:test';
import assert from 'node:assert/strict';
import { notNow, toolWoodStops, treesAtHand, tripLogs, woodWorth } from '../src/tool-wood.mjs';

const ON = { MINEAGEN_KIT_TOOL_WOOD: 'on' };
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
	return { calls, steps, cut: toolWoodStops({ gather: async (args) => { calls.push(args); return result; }, step: (text) => steps.push(text), now: clock, missed }) };
};

test('wood is counted in logs, and a stop at the trees fills to twelve only with the switch on', () => {
	assert.equal(woodWorth(bag({ oak_log: 2, birch_planks: 6, stick: 4, cobblestone: 64 })), 4);
	assert.equal(tripLogs(bag({ oak_log: 3 }), ON), 9);
	assert.equal(tripLogs(bag({ oak_log: 20 }), ON), 0);
	assert.equal(tripLogs(bag({}), {}), 0);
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

test('switch off: nothing is cut', async () => {
	const { cut, calls } = stops();
	assert.equal(await cut({ observation: look(), counts: LOW, left: 600_000 }), false);
	assert.equal(calls.length, 0);
});
