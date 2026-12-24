import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { bagReadyInstructions, bagReadyStep, canBuildPortal, portalErrand, runErrand } from '../src/portal-bag.mjs';
import { routeLine } from '../src/skill-fits.mjs';
import { emptyKnown, evaluatePlanCheck } from '../src/plan-checks.mjs';

const ON = { MINEAGEN_PORTAL_BAG_READY: 'on' };
const item = (id, count = 1, slot) => ({ itemId: `minecraft:${id}`, count, ...(slot ? { slot } : {}) });
// What the bot carries at a median ready moment: no spare food, no armour.
const READY = [item('flint_and_steel'), item('water_bucket'), item('bucket'), item('iron_pickaxe'), item('stone_pickaxe'), item('stone_sword'),
	item('shield', 1, 'offhand'), item('cobblestone', 64), item('oak_log', 6), item('furnace')];
const without = (...ids) => READY.filter(row => !ids.includes(row.itemId.slice(10)));
const cow = { stableId: 'cow', type: 'minecraft:cow', distance: 8, alive: true, x: 8, y: 64, z: 0 };
const sample = (items = READY, { y = 64, entities = [], blocks = [], dimension = 'minecraft:overworld', dayTime = 1000, foodLevel = 20 } = {}) => ({ ready: true, observedAtEpochMs: 1000,
	world: { worldId: 'w', dimension, dayTime }, position: { x: 0, y, z: 0 }, player: { health: 20, foodLevel, armor: 0, skyOpen: y > 50 }, inventory: { items }, entities, blocks });
const line = (o, { environment = ON, known = emptyKnown(), ...rest } = {}) => routeLine({ observation: o, known, evaluate: evaluatePlanCheck, environment, ...rest });
const build = (args = {}) => ({ kind: 'start_action', actionType: 'build', arguments: { structure: 'nether_portal', ...args } });

test('a bag that can build a portal is sent to the portal, not to food, wood, iron or armour', () => {
	assert.match(line(sample()), /^usual next step: build nether_portal: it finds lava/);
	assert.match(line(sample(READY, { y: 12 })), /^usual next step: build nether_portal/);
	// Off, the same bag is sent for the surface stock.
	assert.doesNotMatch(line(sample(), { environment: {} }), /build nether_portal/);
});

test('a bag that cannot build one keeps the ordinary route', () => {
	for (const bag of [without('flint_and_steel'), without('bucket'), without('iron_pickaxe', 'stone_pickaxe')])
		assert.equal(line(sample(bag)), line(sample(bag), { environment: {} }));
	const count = bag => re => bag.filter(row => re.test(row.itemId)).reduce((n, row) => n + row.count, 0);
	assert.equal(canBuildPortal(count([...without('bucket'), item('iron_ingot', 3)])), true);
	assert.equal(canBuildPortal(count([item('flint_and_steel'), item('obsidian', 10)])), true);
	assert.equal(canBuildPortal(count([item('obsidian', 10)])), false);
});

test('a missing piece is asked for only where it is quick', () => {
	assert.match(line(sample([...without('bucket'), item('iron_ingot', 3)])), /obtain bucket count 1 /);
	assert.match(line(sample([...without('shield'), item('iron_ingot', 1)])), /obtain shield/);
	assert.match(line(sample(without('shield'))), /build nether_portal/);
	assert.match(line(sample([...READY, item('iron_ingot', 8)])), /obtain iron_chestplate/);
	assert.match(line(sample([...READY, item('iron_ingot', 7)])), /build nether_portal/);
	assert.match(line(sample([...READY, item('iron_ingot', 8), item('iron_chestplate', 1, 'chest')])), /build nether_portal/);
	assert.match(line(sample(without('stone_pickaxe'))), /obtain stone_pickaxe count 1/);
	// Short of wood down a mine, no craft that would climb for it.
	assert.match(line(sample(without('stone_pickaxe', 'oak_log'), { y: 12 })), /build nether_portal/);
	assert.match(line(sample(without('stone_pickaxe'), { y: 12 })), /obtain stone_pickaxe/);
	assert.match(line(sample(without('water_bucket').concat(item('bucket')))), /obtain water_bucket, then build nether_portal/);
});

test('food and logs only on the surface by day, and only from what is there', () => {
	assert.match(line(sample(READY, { entities: [cow] })), /obtain cooked_beef count 4 from the animals in view/);
	assert.match(line(sample(READY, { entities: [cow] }), { foodHandedBack: true }), /build nether_portal/);
	assert.match(line(sample([...READY, item('cooked_beef', 5)], { entities: [cow] })), /build nether_portal/);
	assert.match(line(sample(READY, { entities: [cow], dayTime: 15000 })), /build nether_portal/);
	assert.match(line(sample(without('oak_log'))), /obtain log count 4 /);
	assert.match(line(sample(without('oak_log')), { woodHandedBack: true }), /build nether_portal/);
	assert.match(line(sample(without('oak_log'), { y: 12, entities: [cow] })), /build nether_portal/);
	// The rule never says "before going down": that is what makes the descent check hunt first.
	for (const bag of [READY, without('oak_log')]) assert.doesNotMatch(line(sample(bag, { entities: [cow] })), /before going down/);
});

test('at a lit portal the rule sets only the food asked for, and it says nothing in the Nether', () => {
	const lit = emptyKnown();
	lit.frames.push({ dimension: 'minecraft:overworld', x: 0, y: 60, z: 0, axis: 'x', obsidian: 10, needed: 10, lit: true });
	assert.equal(line(sample(), { known: lit }), line(sample(), { known: lit, environment: {} }).replace('/256 points', '/63 points'));
	assert.equal(bagReadyStep({}, sample(READY, { dimension: 'minecraft:the_nether' }), ON), null);
});

test('build nether_portal with no lava at hand looks for lava first, as one order', () => {
	const errand = portalErrand(build({ timeoutMs: 200000 }), sample(), null, ON);
	assert.deepEqual(errand, { kind: 'find', arguments: { block: 'minecraft:lava', within: 512, timeoutMs: 540000 }, thenBuild: { structure: 'nether_portal', timeoutMs: 200000 } });
	const lava = { blockId: 'minecraft:lava', x: 10, y: 60, z: 0 };
	assert.equal(portalErrand(build(), sample(READY, { blocks: [lava] }), null, ON), null);
	assert.equal(portalErrand(build(), sample(), { sightings: [{ kind: 'lava', what: 'minecraft:lava', x: 30, y: 40, z: 0 }] }, ON), null);
	// Too small to cast from, or too far for the build itself: still a search.
	assert.notEqual(portalErrand(build(), sample(READY, { blocks: [{ ...lava, small: true }] }), null, ON), null);
	assert.notEqual(portalErrand(build(), sample(), { blocks: [{ ...lava, x: 90 }] }, ON), null);
});

test('any other build order is left as it was given', () => {
	for (const [tool, o, env] of [[build(), sample(), {}], [build({ x: 1, y: 2, z: 3 }), sample(), ON], [{ ...build(), after: 'a' }, sample(), ON],
		[build({ structure: 'bridge' }), sample(), ON], [build(), sample([...READY, item('obsidian', 10)]), ON], [build(), sample(without('water_bucket')), ON],
		[build(), sample(READY, { dimension: 'minecraft:the_nether' }), ON], [build(), undefined, ON]]) assert.equal(portalErrand(tool, o, null, env), null);
});

test('the build follows a lava sighting, and a search that found none hands back its own result', async () => {
	const calls = [], tool = portalErrand(build(), sample(), null, ON), seen = { state: 'SUCCEEDED', reasonCode: 'FIND_SEEN' };
	const deps = found => ({ find: async () => { calls.push('find'); return found; }, build: async args => { calls.push(args); return { state: 'SUCCEEDED', reasonCode: 'PORTAL_LIT', message: 'lit' }; }, extendLease: ms => calls.push(ms) });
	assert.equal((await runErrand(tool, deps(seen))).reasonCode, 'PORTAL_LIT');
	assert.deepEqual(calls.splice(0), [540000, 'find', 300000, { structure: 'nether_portal' }]);
	const missed = { state: 'FAILED', reasonCode: 'FIND_NOT_FOUND' };
	assert.equal(await runErrand(tool, deps(missed)), missed);
	assert.deepEqual(calls.splice(0), [540000, 'find']);
	// An ordinary find is untouched.
	assert.equal(await runErrand({ kind: 'find', arguments: {} }, deps(seen)), seen);
	assert.deepEqual(calls, ['find']);
});

test('the in-game instructions change only with the switch on', () => {
	const text = readFileSync(new URL('../config/minecraft-agent/AGENTS.md', import.meta.url), 'utf8');
	assert.equal(bagReadyInstructions(text, {}), text);
	const on = bagReadyInstructions(text, ON);
	assert.match(on, /order build nether_portal next/);
	assert.doesNotMatch(on, /Aim for full iron and a shield before lighting/);
	assert.match(on, /Follow now\.route at the portal/);
	assert.throws(() => bagReadyInstructions('nothing here', ON));
});
