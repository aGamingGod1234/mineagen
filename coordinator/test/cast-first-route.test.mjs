import test from 'node:test';
import assert from 'node:assert/strict';
import { PORTAL_ENTRY_NEXT, ROUTE_BYTES, netherFoodNeed, portalEntryPrep, routeLine } from '../src/skill-fits.mjs';
import { emptyKnown, evaluatePlanCheck } from '../src/plan-checks.mjs';

// route.castFirst (#346): in the 6 Dec effort round 11 of 14 games that made flint_and_steel never entered the Nether.
// With the casting kit held, the route kept the surface food minimum, an iron re-trip, the shield and the armour ahead of
// the portal for 93-155 minutes; three bots that lit a portal down a mine read "16 cooked food or 128 food points before
// crossing", climbed back up to hunt and never came back. The states below are taken from those games' wakes.

const ON = {};
const OFF = { MINEAGEN_ROUTE_CAST_FIRST: 'off' };
const item = (id, count = 1, slot) => ({ itemId: `minecraft:${id}`, count, ...(slot ? { slot } : {}) });
const sample = (items, { y = 64, skyOpen = y >= 50, foodLevel = 20, health = 20, entities = [] } = {}) => ({ ready: true, observedAtEpochMs: 1000,
	world: { dimension: 'minecraft:overworld' }, position: { x: 0, y, z: 0 }, player: { x: 0, y, z: 0, health, foodLevel, skyOpen },
	inventory: { items }, entities });
const line = (o, { known = emptyKnown(), environment = ON, ...rest } = {}) => routeLine({ observation: o, known, evaluate: evaluatePlanCheck, environment, ...rest });
const lava = (y = 20) => { const known = emptyKnown(); known.lavaPools.push({ dimension: 'minecraft:overworld', x: 140, y, z: 60 }); return known; };
const litFrame = () => { const known = emptyKnown(); known.frames.push({ dimension: 'minecraft:overworld', x: 4, y: -54, z: 0, axis: 'x', obsidian: 10, needed: 10, lit: true }); return known; };
const KIT = [item('water_bucket'), item('bucket'), item('flint_and_steel')];
const ARMOUR = [item('iron_helmet', 1, 'head'), item('iron_chestplate', 1, 'chest'), item('iron_leggings', 1, 'legs'), item('iron_boots', 1, 'feet')];
const cow = n => ({ stableId: `cow-${n}`, type: 'minecraft:cow', distance: 8, alive: true, x: 8, y: 64, z: n });

test('on the surface with the casting kit, the frame comes before the food minimum (r4-c, minute 54)', () => {
	// Wooden pickaxe, both buckets, flint_and_steel, a shield, 7 steaks and a raw beef, lava known: the route asked for
	// "cooked_beef count 21 ... before going down (food 115/320 points)"; the food rows headed it for 30 minutes after
	// flint_and_steel, 12 of them a search with no animal in view, and the stock fell to 0 by minute 89.
	const items = [item('wooden_pickaxe'), item('shield', 1, 'offhand'), ...KIT, item('cobblestone', 183), item('cooked_beef', 7), item('beef', 1),
		item('raw_iron', 1), item('dark_oak_planks', 3), item('crafting_table')];
	assert.match(line(sample(items), { known: lava(), environment: OFF }), /^usual next step: obtain cooked_beef count \d+ .*before going down/);
	// Only a stone pickaxe is missing for the dig to the lava (183 cobblestone held), then the cast.
	assert.equal(line(sample(items), { known: lava() }), 'usual next step: obtain stone_pickaxe (wooden pickaxe, no stone tools)');
	const stone = [item('stone_pickaxe'), ...items.slice(1)];
	assert.match(line(sample(stone), { known: lava() }), /^usual next step: build nether_portal beside the lava pool \(casts the frame with your buckets and lights it\)/);
	// A herd in view is still taken first: the stock is one short hunt, not a search.
	const herd = line(sample(stone, { entities: [cow(1)] }), { known: lava() });
	assert.match(herd, /^usual next step: obtain cooked_beef count \d+ .*taking every cow in view, before going down/);
	assert.equal(herd, line(sample(stone, { entities: [cow(1)] }), { known: lava(), environment: OFF }));
});

test('down a mine with the iron pickaxe lost, the frame comes before an iron re-trip (r8-c, minute 101)', () => {
	// Stone pickaxe, 2 iron, one iron piece worn, no food: the route said "obtain iron_ingot count 3 in one trip" and
	// "iron_chestplate" for 87 minutes, with lava popping 7 blocks away.
	const items = [item('stone_pickaxe'), item('stone_sword'), item('iron_boots', 1, 'feet'), item('shield', 1, 'offhand'), ...KIT,
		item('raw_iron', 2), item('cobbled_deepslate', 64), item('furnace'), item('crafting_table', 2), item('oak_planks', 8)];
	const o = sample(items, { y: 17 });
	assert.match(line(o, { known: lava(10), environment: OFF }), /^usual next step: obtain iron_ingot count 3 in one trip/);
	assert.match(line(o, { known: lava(10) }), /^usual next step: build nether_portal beside the lava pool/);
	// The shield and the armour no longer hold it either: the walk into the lit portal checks them where the iron is.
	const bare = items.filter(i => !['minecraft:shield', 'minecraft:iron_boots'].includes(i.itemId));
	assert.match(line(sample(bare, { y: 17 }), { known: lava(10), environment: OFF }), /^usual next step: obtain iron_ingot count 4 in one trip/);
	assert.match(line(sample([item('iron_pickaxe'), ...bare.slice(1)], { y: 17 }), { known: lava(10), environment: OFF }), /^usual next step: obtain iron_ingot count 1 in one trip.*shield 1/);
	assert.match(line(sample([item('iron_pickaxe'), item('shield', 1, 'offhand'), ...bare.slice(1)], { y: 17 }), { known: lava(10), environment: OFF }), /^usual next step: obtain iron_(helmet|chestplate|leggings|boots)/);
	for (const kit of [bare, [item('iron_pickaxe'), ...bare.slice(1)], [item('iron_pickaxe'), item('shield', 1, 'offhand'), ...bare.slice(1)]])
		assert.match(line(sample(kit, { y: 17 }), { known: lava(10) }), /^usual next step: build nether_portal beside the lava pool/);
});

test('a carried frame and a lighter go straight to the build; without the kit the order is unchanged', () => {
	const frame = [item('stone_pickaxe'), item('obsidian', 10), item('flint_and_steel'), item('cooked_beef', 2)];
	assert.equal(line(sample(frame)), 'usual next step: build nether_portal (10 obsidian held)');
	assert.match(line(sample(frame), { environment: OFF }), /before going down/);
	// No lighter yet: the kit row heads as before, and the food minimum before it.
	const noLight = [item('iron_pickaxe'), item('shield', 1, 'offhand'), item('bucket', 2), item('iron_ingot', 1), item('cooked_beef', 2)];
	assert.equal(line(sample(noLight)), line(sample(noLight), { environment: OFF }));
	assert.match(line(sample(noLight, { y: 20 })), /^usual next step: obtain flint_and_steel/);
	// The low-hunger note still rides on the portal step.
	assert.match(line(sample([item('stone_pickaxe'), ...KIT], { foodLevel: 8 }), { known: lava() }), /low hunger\/health, food 0 held: obtain cooked_beef on the way/);
});

test('a portal lit down a mine is entered with the food carried (r2-a, minute 112)', () => {
	// Full iron, a shield, 4 cooked mutton (50 points): it wrote "return here after provisioning on surface" and climbed.
	const items = [item('stone_pickaxe'), item('shield', 1, 'offhand'), ...ARMOUR, item('stone_sword'), item('cooked_mutton', 4), item('bucket'),
		item('flint_and_steel'), item('cobblestone', 64)];
	const deep = sample(items, { y: -54 });
	const off = line(deep, { known: litFrame(), environment: OFF });
	assert.match(off, /16 cooked food or 128 food points before crossing/);
	const on = line(deep, { known: litFrame() });
	assert.ok(on.startsWith(`usual next step: ${PORTAL_ENTRY_NEXT}`), on);
	assert.match(on, /down a mine, cross with the food carried, no climb back for more/);
	assert.ok(Buffer.byteLength(on) <= ROUTE_BYTES);
	// The PORTAL_LIT result names it too, from the sample where the portal lit; on the surface it keeps the whole kit.
	assert.match(portalEntryPrep(deep), /down a mine, cross with the food carried/);
	assert.match(portalEntryPrep(sample(items, { y: 70 })), /16 cooked food or 128 food points before crossing/);
	assert.match(portalEntryPrep(), /16 cooked food or 128 food points before crossing/);
});

test('the Nether kit food need down a mine cooks raw meat carried and never sends a hunt', () => {
	const kit = [item('stone_pickaxe'), item('shield', 1, 'offhand'), ...ARMOUR, item('cooked_mutton', 4)];
	// On the surface the kit still asks for its 128 points, from the animals in view.
	assert.deepEqual(netherFoodNeed(sample(kit, { y: 70, entities: [cow(1)] }), 0, ON), { item: 'cooked_beef', count: 5, portions: 4, points: 50 });
	// Down a mine with nothing to cook: no need, the walk goes in.
	assert.equal(netherFoodNeed(sample(kit, { y: -54 }), 0, ON), null);
	assert.notEqual(netherFoodNeed(sample(kit, { y: -54 }), 0, OFF), null);
	// Raw meat with a furnace (or 8 stone) and fuel: cooked there, no more than is carried.
	const raw = [...kit, item('porkchop', 3), item('cobblestone', 20), item('coal', 2)];
	assert.deepEqual(netherFoodNeed(sample(raw, { y: -54 }), 0, ON), { item: 'cooked_porkchop', count: 3, portions: 4, points: 50 });
	assert.equal(netherFoodNeed(sample([...kit, item('porkchop', 3)], { y: -54 }), 0, ON), null, 'no furnace, no stone, no fuel: straight in');
});
