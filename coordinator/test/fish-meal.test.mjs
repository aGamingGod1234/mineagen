import assert from 'node:assert/strict';
import test from 'node:test';
import { checkedObtainBody, runObtain } from './helpers/checked-body.mjs';
import { catchFish, isFish } from '../src/fish-meal.mjs';
import { huntFirst, mealHeld, mealOf } from '../src/meal-rule.mjs';
import { orderDip } from '../src/order-stops.mjs';

const ANY = { MINEAGEN_FOOD_ANY_MEAT: 'on' };
const ON = { ...ANY, MINEAGEN_FOOD_FISH_TOO: 'on' };
const animal = (kind, x, extra = {}) => ({ type: `minecraft:${kind}`, x: x + 0.5, y: 64, z: 0.5, alive: true, visible: true, perceivedBy: 'sight', stableId: `${kind}${x}`, ...extra });

// A river bank. A dive under water costs a second of air a second and catches `perDive` fish; jump ticks at the surface
// give the breath back.
function river({ herd = [], foodLevel = 10, perDive = 1, bag = { furnace: 1, coal: 8, stone_sword: 1 } } = {}) {
	const calls = [], notes = [], diving = [];
	const inv = new Map(Object.entries(bag));
	const world = { calls, notes, diving, inv, animals: [...herd], air: 300, lowest: 300, clock: 0 };
	const at = { x: 0.5, y: 64, z: 0.5 };
	let under = false;
	world.body = {
		observe: async () => ({ ready: true, observedAtEpochMs: world.clock, player: { ...at, health: 20, foodLevel, skyOpen: true, onGround: !under, inWater: under, underWater: under, air: world.air, maxAir: 300, threats: [] },
			world: { worldId: 'w', dimension: 'minecraft:overworld', biome: 'minecraft:river', dayTime: 3000 }, blocks: [], entities: world.animals.map((row) => ({ ...row, distance: Math.hypot(row.x - at.x, row.z - at.z) })),
			inventory: { selectedSlot: 0, items: [...inv].map(([id, count], slot) => ({ itemId: `minecraft:${id}`, count, slot })) } }),
		act: async (type, args) => {
			calls.push([type, args]);
			if (type === 'travel_to') { at.x = args.x; at.z = args.z; }
			if (type === 'control') { under = false; world.air = Math.min(300, world.air + 80); world.clock += 1_000; }
			if (type === 'fight_until') {
				const item = args.untilItem.replace('minecraft:', '');
				const fish = isFish(args.mob);
				world.clock += fish ? args.timeoutMs : 5_000;
				if (fish) { under = true; world.air = Math.max(0, world.air - 180); world.lowest = Math.min(world.lowest, world.air); }
				const got = Math.min(args.untilCount - (inv.get(item) ?? 0), fish ? perDive : 9);
				if (got > 0) inv.set(item, (inv.get(item) ?? 0) + got);
				return (inv.get(item) ?? 0) >= args.untilCount ? { state: 'SUCCEEDED', reasonCode: 'TARGET_REACHED' } : { state: 'TIMED_OUT', reasonCode: 'FIGHT_UNTIL_TIMED_OUT' };
			}
			return { state: 'SUCCEEDED', reasonCode: 'ACTION_COMPLETED' };
		},
		search: async () => ({ state: 'FAILED', reasonCode: 'FIND_NOT_FOUND', message: 'none' }),
		survey: async () => ({ entries: [] }), note: (text) => notes.push(text), stopped: () => false, interrupted: () => false, recovering: () => {}, diving: (on) => diving.push(on),
	};
	world.hunts = () => calls.filter(([type]) => type === 'fight_until').map(([, args]) => args.mob.replace('minecraft:', ''));
	return world;
}

const withEnv = async (env, work) => {
	Object.assign(process.env, env);
	try { return await work(); } finally { for (const key of Object.keys(env)) delete process.env[key]; }
};
const order = (world, env, what = { item: 'beef', count: 3 }) => withEnv(env, () => runObtain({ timeoutMs: 600_000, ...what }, world.body, { now: () => (world.clock += 20) }));

test('hungry with a salmon near and no land animal: the salmon is dinner, off it is swum past', async () => {
	const on = river({ herd: [animal('salmon', 8)] });
	const result = await order(on, ON);
	assert.equal(result.state, 'SUCCEEDED', result.message);
	assert.deepEqual([...new Set(on.hunts())], ['salmon']);
	assert.ok(on.notes.some((text) => text.startsWith('food.fishToo: hungry (bar 10)')));
	const off = river({ herd: [animal('salmon', 8)] });
	assert.equal((await order(off, ANY)).state, 'FAILED');
	assert.deepEqual(off.hunts(), []);
});

test('a cow in view comes first, and a bot that is not hungry leaves the fish', async () => {
	const cow = river({ herd: [animal('salmon', 4), animal('cow', 20)] });
	await order(cow, ON);
	assert.deepEqual([...new Set(cow.hunts())], ['cow']);
	const full = river({ herd: [animal('salmon', 4)], foodLevel: 20 });
	await order(full, ON);
	assert.deepEqual(full.hunts(), []);
	const calf = river({ herd: [animal('cod', 4), animal('cow', 5, { baby: true })] });
	await order(calf, ON);
	assert.equal(calf.hunts()[0], 'cod');
});

test('the hunt goes in dives with a full breath before each, and the air is its own while it lasts', async () => {
	const world = river({ herd: [animal('salmon', 8)] });
	await order(world, ON, { item: 'salmon', count: 4 });
	assert.equal(world.hunts().length, 4);
	assert.equal(world.lowest, 120, 'never under 5 s of air');
	assert.ok(world.calls.filter(([type]) => type === 'fight_until').every(([, args]) => args.timeoutMs <= 11_000));
	assert.deepEqual(world.diving, [true, false]);
	const off = river({ herd: [animal('salmon', 8)], perDive: 4 });
	await order(off, ANY, { item: 'salmon', count: 4 });
	assert.deepEqual([off.hunts().length, off.diving, off.calls.find(([type]) => type === 'fight_until')[1].timeoutMs], [1, [], 180_000]);
});

test('four dives without a fish end the hunt, and the order goes back to land animals', async () => {
	const world = river({ herd: [animal('salmon', 8)], perDive: 0 });
	const result = await order(world, ON);
	assert.equal(result.state, 'FAILED');
	assert.equal(world.hunts().length, 4);
});

test('a hunt stopped for danger is over at once and gives the air back', async () => {
	const diving = [];
	let stopped = false;
	const body = checkedObtainBody({ observe: async () => ({ player: { x: 0, z: 0, inWater: true, air: 300, maxAir: 300 }, inventory: { items: [] } }), interrupted: () => stopped, stopped: () => false,
		act: async () => { stopped = true; return { state: 'INTERRUPTED', reasonCode: 'DANGER' }; }, diving: (on) => diving.push(on) });
	assert.equal((await catchFish(body, { x: 3, z: 0 }, { mob: 'minecraft:cod', untilItem: 'minecraft:cod', untilCount: 2, timeoutMs: 60_000 })).reasonCode, 'DANGER');
	assert.deepEqual(diving, [true, false]);
});

test('while it dives the drowning call waits for 5 s of air, whatever orderKeepsDip says', () => {
	const run = { diving: true };
	const sample = (airSecondsLeft) => ({ underWater: true, airSecondsLeft, air: airSecondsLeft * 20 });
	const raised = { attention: true, changedFacts: ['player.air'] };
	assert.deepEqual(orderDip(raised, sample(14.9), run).payload, { attention: false, changedFacts: [] });
	assert.equal(orderDip(raised, sample(7.5), run).held, true);
	assert.deepEqual(orderDip({ attention: false, changedFacts: [] }, sample(4.9), run).payload.changedFacts, ['player.air']);
	assert.deepEqual(orderDip({ attention: true, changedFacts: ['player.air', 'threats.x.targeting'] }, sample(12), run).payload, { attention: true, changedFacts: ['threats.x.targeting'] });
	assert.equal(orderDip(raised, sample(14.9), { diving: false }).payload, raised);
});

test('fish count as food held, and only with the switch on', () => {
	const bag = new Map([['cooked_salmon', 5]]);
	assert.equal(mealHeld('cooked_beef', 8, bag, ON), 8, 'five salmon are a trip\'s food');
	assert.equal(mealHeld('cooked_beef', 8, bag, ANY), 0);
	assert.equal(mealOf(['cooked_beef'], 8, { environment: ANY }).ids.includes('cooked_salmon'), false);
	assert.equal(mealOf(['cooked_salmon'], 8, { environment: ON }), null, 'an order for fish stays an order for fish');
});

test('our own check hunts fish for a hungry bot too, by day and with no land animal in view', () => {
	const o = (foodLevel, entities, dayTime = 3000) => ({ player: { x: 0, y: 64, z: 0, foodLevel }, world: { dayTime }, entities });
	const cod = animal('cod', 20);
	assert.equal(huntFirst(o(12, [cod]), 0, ON), true);
	assert.equal(huntFirst(o(12, [cod]), 0, ANY), false);
	assert.equal(huntFirst(o(20, [cod]), 0, ON), false);
	assert.equal(huntFirst(o(12, [cod], 12_000), 0, ON), false);
	assert.equal(huntFirst(o(12, [animal('cod', 40)]), 0, ON), false);
	assert.equal(huntFirst(o(12, [cod, animal('cow', 60)]), 0, ON), false);
});
