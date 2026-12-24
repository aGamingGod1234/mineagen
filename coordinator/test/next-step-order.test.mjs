import test from 'node:test';
import assert from 'node:assert/strict';
import { foodStockHandback, netherFoodNeed, routeLine } from '../src/skill-fits.mjs';
import { emptyKnown, evaluatePlanCheck } from '../src/plan-checks.mjs';

// The next-step line where food.anyMeat and portal.bagReady meet: one order between them, whichever switches are on.

const FOOD = { MINEAGEN_FOOD_ANY_MEAT: 'on' }, PORTAL = { MINEAGEN_PORTAL_BAG_READY: 'on' }, BOTH = { ...FOOD, ...PORTAL };
const item = (id, count = 1, slot) => ({ itemId: `minecraft:${id}`, count, ...(slot ? { slot } : {}) });
const TOOLS = [item('stone_pickaxe', 2), item('stone_sword'), item('crafting_table'), item('furnace'), item('cobblestone', 64), item('oak_log', 16), item('coal', 8)];
const READY = [...TOOLS, item('iron_pickaxe'), item('flint_and_steel'), item('water_bucket'), item('bucket'), item('shield', 1, 'offhand')];
const steaks = count => item('cooked_beef', count);
const cow = { stableId: 'cow', type: 'minecraft:cow', distance: 8, alive: true, x: 8, y: 64, z: 0 };
const sample = (items, { y = 64, entities = [], dayTime = 1000 } = {}) => ({ ready: true, observedAtEpochMs: 1000, world: { worldId: 'w', dimension: 'minecraft:overworld', dayTime },
	position: { x: 0, y, z: 0 }, player: { x: 0, y, z: 0, health: 20, foodLevel: 20, armor: 0, skyOpen: y > 50 }, inventory: { items }, entities, blocks: [] });
const line = (o, environment, rest = {}) => routeLine({ observation: o, known: emptyKnown(), evaluate: evaluatePlanCheck, instincts: true, environment, ...rest });

test('before the bag is ready, four steaks are enough to go down when no animal is in view', () => {
	const fed = sample([...TOOLS, steaks(4)]);
	assert.match(line(fed, {}), /before going down \(food 63\/320 points/);
	assert.doesNotMatch(line(fed, FOOD), /before going down \(food/);
	assert.match(line(sample([...TOOLS, steaks(3)]), FOOD), /food 47\/126 points/);
	// Animals at hand are taken up to a trip's food, never past it.
	assert.match(line(sample([...TOOLS, steaks(4)], { entities: [cow] }), FOOD), /obtain cooked_beef count 8 .*food 63\/126 points/);
	assert.doesNotMatch(line(sample([...TOOLS, steaks(8)], { entities: [cow] }), FOOD), /food \d+\/\d+ points/);
	for (const held of [0, 1, 2, 3, 4, 5, 6, 7]) assert.match(line(sample([...TOOLS, ...(held ? [steaks(held)] : [])], { entities: [cow] }), FOOD), /obtain cooked_beef count 8 /);
});

test('a ready bag goes to the portal first: with both switches on the line is the portal rule\'s own', () => {
	for (const o of [sample(READY), sample([...READY, steaks(3)]), sample(READY, { y: 12 }), sample(READY, { dayTime: 14_000 }), sample([...READY, steaks(4)], { entities: [cow] })])
		assert.equal(line(o, BOTH), line(o, PORTAL));
	assert.match(line(sample([...READY, steaks(4)], { entities: [cow] }), BOTH), /build nether_portal/);
	// Short of four steaks, a cow in view by day is one quick stop; at night it is not.
	assert.match(line(sample(READY, { entities: [cow] }), BOTH), /obtain cooked_beef count 4 /);
	assert.match(line(sample(READY, { entities: [cow], dayTime: 14_000 }), BOTH), /^usual next step: build nether_portal/);
});

test('a bag that is not ready keeps the food rule with both switches on', () => {
	const o = sample([...TOOLS, steaks(1)]);
	assert.equal(line(o, BOTH), line(o, FOOD));
});

test('eight steaks are a trip\'s food at the lit portal too: no hunt for the ninth', () => {
	const eight = sample([...READY, steaks(8)]);
	assert.equal(netherFoodNeed(eight, 0, {}).count, 9);
	assert.equal(netherFoodNeed(eight, 0, FOOD), null);
	assert.equal(netherFoodNeed(sample([...READY, steaks(4)]), 0, FOOD), null);
	assert.notEqual(netherFoodNeed(sample([...READY, steaks(4)], { entities: [cow] }), 0, FOOD), null);
	assert.notEqual(netherFoodNeed(sample([...READY, steaks(3)]), 0, FOOD), null);
});

test('portal.bagReady: a lit portal asks for the same four steaks as the step that built it', () => {
	const known = { ...emptyKnown(), frames: [{ lit: true, dimension: 'minecraft:overworld', x: 40, y: 64, z: 0 }] };
	const ten = sample([...READY, steaks(10)]), three = sample([...READY, steaks(3)]);
	assert.match(line(ten, {}, { known }), /before entering the portal \(food 158\/256 points/);
	for (const environment of [PORTAL, BOTH]) {
		assert.doesNotMatch(line(ten, environment, { known }), /food \d+\/\d+ points \(minimum/);
		assert.doesNotMatch(line(sample([...READY, steaks(4)], { entities: [cow] }), environment, { known }), /cooked_beef/);
		assert.equal(netherFoodNeed(sample([...READY, steaks(4)], { entities: [cow] }), 0, environment), null);
		// It asks up to the amount it lets go at: one more steak, not six.
		assert.equal(netherFoodNeed(three, 0, environment).count, 4);
		assert.match(line(three, environment, { known }), /before entering the portal \(food 47\/63 points/);
	}
});

test('a look for animals that found none lets the food step go; an animal in view brings it back', () => {
	const none = { state: 'FAILED', reasonCode: 'NO_SOURCE', item: 'minecraft:cooked_beef' };
	assert.equal(foodStockHandback({ kind: 'obtain', arguments: { item: 'cooked_beef', count: 4 } }, none), true);
	const empty = sample(TOOLS);
	for (const environment of [FOOD, BOTH]) {
		assert.match(line(empty, environment), /look for cows.* before going down/);
		assert.doesNotMatch(line(empty, environment, { foodHandedBack: true }), /look for cows|cooked/);
		assert.match(line(sample(TOOLS, { entities: [cow] }), environment, { foodHandedBack: true }), /obtain cooked_beef count 8 /);
	}
});
