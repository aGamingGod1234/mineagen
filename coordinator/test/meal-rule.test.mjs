import assert from 'node:assert/strict';
import test from 'node:test';
import { runObtain } from './helpers/checked-body.mjs';
import { MEAL_POINTS, foodForTrip, huntFirst, mealHeld, mealOf } from '../src/meal-rule.mjs';
import { planObtain } from '../src/obtain-plan.mjs';
import { findProfile, sightingOf } from '../src/find-search.mjs';

// food.anyMeat: a small flat world of animals. A hunt takes one kind within 24 blocks, two pieces a head; a search shows
// what lies further off.
function pasture({ herd = [], far = [], bag = { furnace: 1, coal: 16, stone_sword: 1 }, yields = 2 } = {}) {
	const calls = [], searches = [];
	const inv = new Map(Object.entries(bag));
	const at = { x: 0.5, y: 64, z: 0.5 };
	let animals = herd.map((row, n) => ({ alive: true, visible: true, perceivedBy: 'sight', y: 64, z: 0.5, stableId: `a${n}`, ...row }));
	let hidden = far.map((row, n) => ({ alive: true, visible: true, perceivedBy: 'sight', y: 64, z: 0.5, stableId: `f${n}`, ...row }));
	const add = (id, n) => { const next = (inv.get(id) ?? 0) + n; if (next > 0) inv.set(id, next); else inv.delete(id); };
	const near = (row) => Math.hypot(row.x - at.x, row.z - at.z);
	let station = null, load = null, clock = 0;
	const body = {
		observe: async () => ({ ready: true, observedAtEpochMs: (clock += 50), player: { ...at, health: 20, foodLevel: 20, skyOpen: true, onGround: true, threats: [] },
			world: { worldId: 'w', dimension: 'minecraft:overworld', biome: 'minecraft:plains', dayTime: 3000 },
			blocks: station ? [{ ...station, blockId: 'minecraft:furnace', visible: true }] : [], entities: animals.filter((row) => near(row) <= 48).map((row) => ({ ...row, distance: near(row) })),
			inventory: { selectedSlot: 0, items: [...inv].map(([id, count], slot) => ({ itemId: `minecraft:${id}`, count, slot })) } }),
		act: async (type, args) => {
			calls.push([type, args]);
			if (type === 'travel_to') { at.x = args.x; at.z = args.z; }
			if (type === 'fight_until') {
				const item = args.untilItem.replace('minecraft:', '');
				for (const row of animals.filter((one) => one.type === args.mob && near(one) <= 24)) {
					if ((inv.get(item) ?? 0) >= args.untilCount) break;
					animals = animals.filter((one) => one !== row);
					if (!row.baby) add(item, yields);
				}
				return (inv.get(item) ?? 0) >= args.untilCount ? { state: 'SUCCEEDED', reasonCode: 'TARGET_REACHED' } : { state: 'FAILED', reasonCode: 'AREA_CLEARED' };
			}
			return { state: 'SUCCEEDED', reasonCode: 'ACTION_COMPLETED' };
		},
		search: async (target) => {
			searches.push(target);
			const kinds = [target.mob, ...(target.also ?? [])].map((id) => `minecraft:${id.replace('minecraft:', '')}`);
			const found = hidden.find((row) => kinds.includes(row.type));
			if (!found) return { state: 'FAILED', reasonCode: 'FIND_NOT_FOUND', message: 'none' };
			at.x = found.x - 10; at.z = found.z;
			animals.push(...hidden); hidden = [];
			return { state: 'SUCCEEDED', reasonCode: 'FIND_SEEN', find: { seen: { x: found.x, y: found.y, z: Math.floor(found.z), id: found.type } } };
		},
		survey: async () => ({ entries: [] }), note: () => {}, stopped: () => false, interrupted: () => false, recovering: () => {},
	};
	return { body, calls, searches, inv, hunts: () => calls.filter(([type]) => type === 'fight_until').map(([, args]) => args.mob.replace('minecraft:', '')) };
}
const animal = (kind, x, extra = {}) => ({ type: `minecraft:${kind}`, x: x + 0.5, ...extra });
const run = async (order, world, on = true) => {
	let t = 0;
	if (on) process.env.MINEAGEN_FOOD_ANYMEAT = 'on'; else delete process.env.MINEAGEN_FOOD_ANYMEAT;
	try { return await runObtain({ timeoutMs: 900_000, ...order }, world.body, { now: () => (t += 100) }); }
	finally { delete process.env.MINEAGEN_FOOD_ANYMEAT; }
};

test('off, or for anything but one land meat, there is no meal', () => {
	assert.equal(mealOf(['beef'], 8, [], {}), null);
	const on = { MINEAGEN_FOOD_ANYMEAT: 'on' };
	for (const ids of [['bread'], ['cooked_cod'], ['iron_ingot'], ['beef', 'porkchop']]) assert.equal(mealOf(ids, 8, [], on), null, ids.join());
	assert.equal(mealOf(['cooked_beef'], 8, [], on).ids[0], 'cooked_beef');
});

test('raw beef for 4 is filled by the sheep and the pig that stand there', async () => {
	const world = pasture({ herd: [animal('sheep', 6), animal('sheep', 7), animal('pig', 9)] });
	const result = await run({ item: 'beef', count: 4 }, world);
	assert.equal(result.state, 'SUCCEEDED', result.message);
	assert.deepEqual(world.hunts(), ['sheep', 'pig']);
	assert.match(result.message, /2 porkchop, 4 mutton/);
	assert.equal(world.searches.length, 0);
});

test('switched off, the same order walks past them and finds nothing', async () => {
	const world = pasture({ herd: [animal('sheep', 6), animal('sheep', 7), animal('pig', 9)] });
	const result = await run({ item: 'beef', count: 4 }, world, false);
	assert.equal(result.reasonCode, 'NO_SOURCE');
	assert.deepEqual(world.hunts(), []);
	assert.ok(world.searches.every((target) => target.also === undefined));
});

test('a search names every herd, and hunts the one it finds', async () => {
	const world = pasture({ far: [animal('chicken', 90), animal('chicken', 91)], yields: 1 });
	const result = await run({ item: 'beef', count: 1 }, world);
	assert.equal(result.state, 'SUCCEEDED', result.message);
	assert.equal(world.searches[0].mob, 'minecraft:cow');
	assert.deepEqual([...world.searches[0].also].sort(), ['chicken', 'pig', 'sheep']);
	assert.deepEqual(world.hunts(), ['chicken']);
});

test('a trip\'s food ends the order when no animal is at hand, and the herd at hand is still taken', async () => {
	const eight = Array.from({ length: 5 }, (_, n) => animal('cow', 5 + n));
	const alone = pasture({ herd: eight });
	const result = await run({ item: 'beef', count: 24 }, alone);
	assert.equal(result.state, 'SUCCEEDED', result.message);
	assert.equal(alone.inv.get('beef'), 10);
	assert.ok(10 * 15.8 >= MEAL_POINTS);
	assert.equal(alone.searches.length, 0, 'nothing is searched for once a trip\'s food is held');
	const big = pasture({ herd: Array.from({ length: 20 }, (_, n) => animal('cow', 5 + (n % 9))) });
	await run({ item: 'beef', count: 24 }, big);
	assert.equal(big.inv.get('beef'), 24, 'what was asked is the limit while cows stand here');
});

test('a calf is no reason to walk', async () => {
	const world = pasture({ herd: [animal('cow', 6, { baby: true }), animal('sheep', 20)] });
	const result = await run({ item: 'beef', count: 1 }, world);
	assert.equal(result.state, 'SUCCEEDED', result.message);
	assert.deepEqual(world.hunts(), ['sheep']);
});

test('three hunts in a row without meat end the order with what it holds', async () => {
	const world = pasture({ herd: [animal('cow', 6), animal('cow', 7), animal('cow', 8), animal('cow', 9)], yields: 0 });
	const result = await run({ item: 'beef', count: 8 }, world);
	assert.equal(result.reasonCode, 'NO_SOURCE', result.message);
	assert.ok(world.hunts().length + world.searches.length <= 4, JSON.stringify(world.hunts()));
});

test('a hunt that brings some of it is no empty hunt', async () => {
	const world = pasture({ herd: [animal('chicken', 5), animal('chicken', 34), animal('chicken', 60), animal('chicken', 88), animal('chicken', 110)], yields: 1 });
	const result = await run({ item: 'chicken', count: 5 }, world);
	assert.equal(result.state, 'SUCCEEDED', result.message);
	assert.equal(world.inv.get('chicken'), 5);
});

test('an order for cooked meat hunts first and cooks every kind at the end', () => {
	const meal = mealOf(['cooked_beef'], 8, [], { MINEAGEN_FOOD_ANYMEAT: 'on' });
	const o = { player: { x: 0, y: 64, z: 0 }, entities: [animal('sheep', 10, { y: 64, z: 0.5 })] };
	const some = new Map([['mutton', 4], ['beef', 2], ['furnace', 1], ['coal', 4]]);
	// 8 steaks are 126.4 points; 4 mutton and 2 beef are 82: 4 more pieces of the sheep in view.
	assert.deepEqual(meal.goal(some, o), { ids: ['cooked_mutton'], count: 8 });
	const all = new Map([['mutton', 4], ['beef', 5], ['furnace', 1], ['coal', 4]]);
	const goal = meal.goal(all, o);
	assert.deepEqual(goal, { ids: ['cooked_beef'], count: 5, also: [{ ids: ['cooked_mutton'], count: 4 }] });
	const plan = planObtain(goal, { held: all, stations: {} });
	assert.deepEqual(plan.needs, []);
	assert.deepEqual(plan.ops.map((op) => [op.outputs[0], op.times]), [['cooked_beef', 5], ['cooked_mutton', 4]]);
	assert.equal(meal.done(all, o), false, 'raw meat is not a meal yet');
	assert.equal(meal.done(new Map([['cooked_mutton', 4], ['cooked_beef', 5]]), o), true);
});

test('after three empty hunts the raw meat held is cooked and the rest is given up', () => {
	const meal = mealOf(['cooked_beef'], 8, [], { MINEAGEN_FOOD_ANYMEAT: 'on' });
	const raw = new Map([['mutton', 2]]);
	for (let n = 0; n < 3; n++) { meal.hunt({ accept: ['beef'], mobs: ['cow'] }, { mob: 'minecraft:cow' }, raw, null); meal.brought(raw); }
	assert.equal(meal.over, true);
	assert.deepEqual(meal.goal(raw, null), { ids: ['cooked_mutton'], count: 2, also: [] });
	assert.equal(meal.done(new Map([['cooked_mutton', 2]]), null), false);
});

test('a trip may start with 4 steaks when no animal stands near, and with 8 in any case', () => {
	assert.equal(foodForTrip(63, false), false);
	assert.equal(foodForTrip(64, false), true);
	assert.equal(foodForTrip(64, true), false);
	assert.equal(foodForTrip(128, true), true);
});

test('the body hunts in place of an order only by day, short of food, with a grown animal in view', () => {
	const at = (dayTime, entities) => ({ player: { x: 0, y: 64, z: 0 }, world: { dayTime }, entities });
	const cow = animal('cow', 20, { y: 64, z: 0 });
	assert.equal(huntFirst(at(3000, [cow]), 0), true);
	assert.equal(huntFirst(at(3000, [cow]), 64), false);
	assert.equal(huntFirst(at(15000, [cow]), 0), false);
	assert.equal(huntFirst(at(3000, []), 0), false);
	assert.equal(huntFirst(at(3000, [{ ...cow, baby: true }]), 0), false);
	assert.equal(huntFirst(at(3000, [{ ...cow, x: 40 }]), 0), false);
});

test('an order\'s count is on top of the other meats held, up to a trip\'s food', async () => {
	// The kit check asks for a total of one kind: 6 cooked mutton held (76 of 128 points), so "cooked_beef 4" means 4 more.
	const on = { MINEAGEN_FOOD_ANYMEAT: 'on' };
	const meal = mealOf(['cooked_beef'], 4, [], on);
	const bag = (rest) => new Map(Object.entries({ cooked_mutton: 6, ...rest }));
	assert.equal(meal.done(bag(), null), false);
	assert.equal(meal.count(bag()), 0);
	assert.equal(meal.done(bag({ cooked_beef: 3 }), null), false);
	assert.equal(meal.count(bag({ cooked_beef: 3 })), 3);
	assert.equal(meal.done(bag({ cooked_beef: 2, cooked_mutton: 8 }), null), true);
	const world = pasture({ herd: [animal('cow', 6), animal('cow', 7), animal('cow', 8), animal('cow', 9)], bag: { cooked_mutton: 6, furnace: 1, coal: 16, stone_sword: 1 } });
	const result = await run({ item: 'cooked_beef', count: 4, timeoutMs: 60_000 }, world);
	assert.ok(result.held < 4, result.message);
	assert.ok(world.hunts().length > 0);
});

test('an order already filled ends at once, whatever is still raw', async () => {
	const world = pasture({ bag: { cooked_beef: 8, chicken: 1 } });
	const result = await run({ item: 'cooked_beef', count: 8 }, world);
	assert.equal(result.state, 'SUCCEEDED', result.message);
	assert.deepEqual([result.held, result.asked, world.calls.length], [8, 8, 0]);
});

test('hunting stops while there is time to cook what is raw', () => {
	const meal = mealOf(['cooked_beef'], 16, [], { MINEAGEN_FOOD_ANYMEAT: 'on' });
	const o = { player: { x: 0, y: 64, z: 0 }, entities: [animal('cow', 10, { y: 64, z: 0 })] };
	const raw = new Map([['beef', 6]]);
	assert.deepEqual(meal.goal(raw, o, 400_000), { ids: ['cooked_beef'], count: 16 });
	assert.deepEqual(meal.goal(raw, o, 140_000), { ids: ['cooked_beef'], count: 6, also: [] });
	// 260 s: 120 to cook the six and set up, 60 for the hunt's own kitchen, so 8 more pieces and no more.
	assert.equal(meal.hunt({ accept: ['beef'], mobs: ['cow'] }, { mob: 'minecraft:cow' }, raw, o, 260_000).need.count, 8);
});

test('meat in the furnace counts, and a failed order never reports what it did not fill', () => {
	const loads = [{ output: 'cooked_beef', want: 4 }];
	const meal = mealOf(['cooked_beef'], 8, loads, { MINEAGEN_FOOD_ANYMEAT: 'on' });
	assert.equal(meal.hunt({ accept: ['beef'], mobs: ['cow'] }, { mob: 'minecraft:cow' }, new Map(), null).need.count, 4);
	assert.equal(meal.count(new Map([['cooked_chicken', 8]])), 5);
});

test('the check on a finished order counts any land meat by its worth', () => {
	const on = { MINEAGEN_FOOD_ANYMEAT: 'on' };
	const mutton = new Map([['cooked_mutton', 11]]);
	assert.equal(mealHeld('minecraft:cooked_beef', 8, mutton, on), 8);
	assert.equal(mealHeld('cooked_beef', 16, mutton, on), 16, 'a trip\'s food meets every order');
	assert.equal(mealHeld('cooked_beef', 8, new Map([['mutton', 11]]), on), 0);
	assert.equal(mealHeld('cooked_beef', 8, mutton, {}), 0);
	assert.equal(mealHeld('minecraft:bread', 8, mutton, on), 0);
});

test('a search for grown animals does not stop at a calf', () => {
	const at = { player: { x: 0, y: 64, z: 0 }, world: { dimension: 'minecraft:overworld' }, entities: [animal('cow', 5, { y: 64, z: 0, baby: true }), animal('sheep', 20, { y: 64, z: 0 })] };
	assert.equal(sightingOf(findProfile({ mob: 'minecraft:cow', also: ['sheep'], grown: true }), at).id, 'minecraft:sheep');
	assert.equal(sightingOf(findProfile({ mob: 'minecraft:cow' }), at).id, 'minecraft:cow');
});
