import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { LeftPools, bagReadyInstructions, bagReadyStep, canBuildPortal, errandOrder, portalErrand, skipsIronTrip } from '../src/portal-bag.mjs';
import { runErrand } from './helpers/checked-body.mjs';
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
	// Raw iron is iron held.
	assert.match(line(sample([...READY, item('raw_iron', 8)])), /obtain iron_chestplate/);
	assert.match(line(sample([...without('bucket'), item('raw_iron', 3)])), /obtain bucket count 1 /);
	// Down a mine a shield without a table takes a third log, and nothing climbs for it.
	const two = [...without('shield', 'oak_log'), item('oak_log', 2), item('iron_ingot', 1)];
	assert.match(line(sample(two, { y: 12 })), /build nether_portal/);
	assert.match(line(sample([...two, item('crafting_table')], { y: 12 })), /obtain shield/);
	assert.match(line(sample([...READY, item('iron_ingot', 8), item('iron_chestplate', 1, 'chest')])), /build nether_portal/);
	assert.match(line(sample(without('stone_pickaxe'))), /obtain stone_pickaxe count 1/);
	// Short of wood down a mine, no craft that would climb for it.
	assert.match(line(sample(without('stone_pickaxe', 'oak_log'), { y: 12 })), /build nether_portal/);
	assert.match(line(sample(without('stone_pickaxe'), { y: 12 })), /obtain stone_pickaxe/);
	assert.match(line(sample(without('water_bucket').concat(item('bucket')))), /obtain water_bucket, then build nether_portal/);
	// The cast needs plain blocks for its mould.
	assert.match(line(sample([...without('cobblestone'), item('cobblestone', 5)])), /obtain cobblestone count 37 .*plain blocks 5\/13/);
	assert.match(line(sample(without('cobblestone'), { y: -40 })), /obtain cobbled_deepslate count 32 /);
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

test('hungry or hurt with next to nothing to eat, food comes first by the ordinary route', () => {
	const o = sample(READY, { foodLevel: 4 });
	assert.equal(line(o), line(o, { environment: {} }));
	assert.match(line(o, { foodHandedBack: true }), /build nether_portal.*no food held/);
	assert.match(line(sample([...READY, item('cooked_beef', 3)], { foodLevel: 4 })), /build nether_portal.*eat first/);
	assert.match(line(sample(READY, { foodLevel: 4, y: 12 })), /build nether_portal/);
});

test('a whole frame that stands unlit is lit, not built again', () => {
	const known = emptyKnown(), frame = { dimension: 'minecraft:overworld', x: 20, y: 60, z: 5, axis: 'x', obsidian: 10, needed: 10, lit: false };
	known.frames.push(frame);
	// The obsidian to click is the one under the remembered opening cell; anything inside is cleared first.
	assert.match(line(sample(), { known }), /light the frame: walk to 20,60,5, clear its opening, interact_block the top of 20,59,5 .*build nether_portal elsewhere/);
	assert.match(line(sample([item('flint_and_steel'), item('stone_pickaxe')]), { known }), /light the frame/);
	assert.match(line(sample(READY, { foodLevel: 4, dayTime: 15000 }), { known }), /light the frame.*no food held/);
	assert.doesNotMatch(line({ ...sample(), position: { x: 80, y: 64, z: 0 } }, { known }), /light the frame/);
	frame.obsidian = 7;
	assert.doesNotMatch(line(sample(), { known }), /light the frame/);
});

test('at a lit portal the rule sets only the food asked for, and it says nothing in the Nether', () => {
	const lit = emptyKnown();
	lit.frames.push({ dimension: 'minecraft:overworld', x: 0, y: 60, z: 0, axis: 'x', obsidian: 10, needed: 10, lit: true });
	assert.equal(line(sample(), { known: lit }), line(sample(), { known: lit, environment: {} }).replace('/256 points', '/63 points'));
	assert.equal(bagReadyStep({}, sample(READY, { dimension: 'minecraft:the_nether' }), ON), null);
});

const pool = (x, y, z = 0) => [0, 1, 2, 3].map(i => ({ blockId: 'minecraft:lava', x: x + i, y, z, state: { level: '0' }, visible: true }));

test('build nether_portal with no pool in view and in reach looks for lava first, as one order', () => {
	const errand = portalErrand(build({ timeoutMs: 200000 }), sample(), ON);
	assert.deepEqual(errand, { kind: 'find', arguments: { block: 'minecraft:lava', within: 512, timeoutMs: 420000 }, thenBuild: { structure: 'nether_portal', timeoutMs: 200000 } });
	assert.equal(portalErrand(build({ timeoutMs: 900000 }), sample(), ON).thenBuild.timeoutMs, 300000);
	const with_ = blocks => portalErrand(build(), sample(READY, { blocks }), ON);
	// At a pool in view it only builds, unless that pool was left out before.
	assert.equal(with_(pool(10, 60)).atPool, true);
	assert.equal(portalErrand(build(), sample(READY, { blocks: pool(10, 60) }), ON, [{ x: 8, y: 60, z: 2 }]).atPool, undefined);
	assert.equal(portalErrand(build(), sample(READY, { blocks: pool(10, 60) }), ON, [{ x: 60, y: 60, z: 2 }]).atPool, true);
	// What the build itself cannot start from: too far, too deep, a spill, one source, a pocket, or only remembered.
	for (const blocks of [pool(100, 60), pool(10, 40), pool(10, 60).map(b => ({ ...b, state: { level: '3' } })), pool(10, 60).slice(0, 1), pool(10, 60).map(b => ({ ...b, small: true })), pool(10, 60).map(b => ({ ...b, remembered: true }))])
		assert.equal(with_(blocks).atPool, undefined);
	// A landmark does not say whether its lava flows.
	assert.equal(portalErrand(build(), { ...sample(), landmarks: [{ blockId: 'minecraft:lava', x: 30, y: 62, z: 0 }] }, ON).atPool, undefined);
});

test('any other build order is left as it was given', () => {
	for (const [tool, o, env] of [[build(), sample(), {}], [build({ x: 1, y: 2, z: 3 }), sample(), ON],
		[build({ structure: 'bridge' }), sample(), ON], [build(), sample([...READY, item('obsidian', 10)]), ON], [build(), sample(without('water_bucket')), ON],
		[build(), sample([...without('bucket'), item('iron_ingot', 3)]), ON], [build(), sample(READY, { dimension: 'minecraft:the_nether' }), ON], [build(), undefined, ON]]) assert.equal(portalErrand(tool, o, env), null);
	assert.equal(errandOrder(build(), ON), true);
	assert.equal(errandOrder(build(), {}), false);
	assert.equal(errandOrder(build({ structure: 'bridge' }), ON), false);
});

test('the errand walks to lava seen far off, builds there, and hands back a miss, a failed walk or a danger', async () => {
	const tool = portalErrand(build(), sample(), ON);
	const run = async ({ found, atPool, walk = { state: 'SUCCEEDED' }, reaches = true, dangerAfter = Infinity, blocks = [], built = 'PORTAL_LIT', message = built, pools = new LeftPools(() => 0) }) => {
		const calls = []; let at = { x: 0, y: 64, z: 0 };
		const result = await runErrand({ ...tool, ...(atPool ? { atPool } : {}) }, { find: async () => { calls.push('find'); return found; }, pools, interrupted: () => calls.length >= dangerAfter,
			body: { observe: async () => ({ world: { dimension: 'minecraft:overworld' }, position: at, blocks }), act: async (type, args) => { calls.push(type); if (type === 'travel_to') { if (reaches) at = { x: args.x - 4, y: args.y, z: args.z }; return walk; } return { state: built === 'PORTAL_LIT' ? 'SUCCEEDED' : 'FAILED', reasonCode: built, message }; } } });
		return { result, calls, missed: pools.left('minecraft:overworld').map(row => row.x) };
	};
	const seen = (x, y) => ({ state: 'SUCCEEDED', reasonCode: 'FIND_SEEN', find: { seen: { x, y, z: 0 } } });
	let r = await run({ found: seen(20, 60), blocks: pool(20, 60) });
	assert.equal(r.result.reasonCode, 'PORTAL_LIT'); assert.deepEqual(r.calls, ['find', 'build']);
	// Lava in reach that shows no pool from here is walked to; if there is no site beside it either, the next search leaves it out.
	r = await run({ found: seen(20, 60), built: 'BUILD_NO_SITE' });
	assert.deepEqual(r.calls, ['find', 'travel_to', 'build']); assert.deepEqual(r.missed, [20]);
	// A pool with no site beside it is left out too, whether the search found it or it was in view from the start.
	r = await run({ found: seen(20, 60), blocks: pool(20, 60), built: 'BUILD_NO_SITE' }); assert.deepEqual(r.missed, [20, 21, 22, 23]);
	r = await run({ atPool: true, blocks: pool(20, 60), built: 'BUILD_NO_SITE' });
	assert.deepEqual(r.calls, ['build']); assert.deepEqual(r.missed, [20, 21, 22, 23]); assert.match(r.result.message, /looks for other lava/);
	r = await run({ atPool: true, blocks: pool(20, 60) }); assert.equal(r.result.reasonCode, 'PORTAL_LIT'); assert.deepEqual(r.missed, []);
	// Only the lake the build was at: a second pool in reach keeps its turn.
	r = await run({ atPool: true, blocks: [...pool(5, 60), ...pool(35, 60)], built: 'BUILD_NO_SITE' }); assert.deepEqual(r.missed, [5, 6, 7, 8]);
	// Other trouble at a pool, or a frame partly cast there, puts it out at the second time only; short of blocks never does.
	for (const [built, message] of [['BUILD_BLOCKED'], ['NO_STAND_SPOT', 'cast 4 of 10 frame cells'], ['BUILD_SHORT', 'Short of material: no lava source in reach after 0 of 10 cells']]) {
		const pools = new LeftPools(() => 0), again = () => run({ atPool: true, blocks: pool(20, 60), built, message, pools });
		assert.deepEqual((await again()).missed, []); assert.deepEqual((await again()).missed, [20, 21, 22, 23]);
	}
	r = await run({ atPool: true, blocks: pool(20, 60), built: 'BUILD_SHORT', message: 'Short of material: 13 plain blocks needed, 5 carried' }); assert.deepEqual(r.missed, []);
	// Lava in reach still gets its build when the walk stops; a mob or the clock says nothing about the lava.
	for (const [reasonCode, missed] of [['TIMED_OUT', []], ['HOSTILE_NEAR', []], ['NO_ROUTE', [20]]]) {
		r = await run({ found: seen(20, 60), walk: { state: 'FAILED', reasonCode }, reaches: false, built: 'BUILD_NO_SITE' });
		assert.deepEqual(r.calls, ['find', 'travel_to', 'build']); assert.deepEqual(r.missed, missed);
	}
	// One lake far off with no way to it is left out whole.
	r = await run({ found: seen(100, 60), walk: { state: 'FAILED', reasonCode: 'NO_ROUTE' }, reaches: false, blocks: [104, 112, 140].map(x => ({ blockId: 'minecraft:lava', x, y: 60, z: 0 })) });
	assert.deepEqual(r.missed, [100, 104, 112]);
	r = await run({ found: seen(100, 60), walk: { state: 'FAILED', reasonCode: 'OUT_OF_BLOCKS' }, reaches: false });
	assert.match(r.result.message, /Get spare blocks first/); assert.deepEqual(r.missed, []);
	r = await run({ found: seen(100, 60) });
	assert.equal(r.result.reasonCode, 'PORTAL_LIT'); assert.deepEqual(r.calls, ['find', 'travel_to', 'build']);
	r = await run({ found: seen(20, 30), walk: { state: 'FAILED', reasonCode: 'NO_PATH' }, reaches: false });
	assert.equal(r.result.reasonCode, 'NO_PATH'); assert.match(r.result.message, /Lava seen at 20,30,0, but the walk/); assert.deepEqual(r.calls, ['find', 'travel_to']); assert.deepEqual(r.missed, [20]);
	r = await run({ found: seen(100, 60), walk: { state: 'FAILED', reasonCode: 'TIMED_OUT' }, reaches: false });
	assert.deepEqual(r.calls, ['find', 'travel_to']); assert.deepEqual(r.missed, []);
	const missed = { state: 'FAILED', reasonCode: 'FIND_NOT_FOUND' };
	r = await run({ found: missed }); assert.equal(r.result, missed); assert.deepEqual(r.calls, ['find']);
	r = await run({ found: seen(20, 60), dangerAfter: 1 }); assert.equal(r.result.state, 'INTERRUPTED'); assert.deepEqual(r.calls, ['find']);
	r = await run({ found: seen(100, 60), dangerAfter: 2 }); assert.equal(r.result.state, 'INTERRUPTED'); assert.deepEqual(r.calls, ['find', 'travel_to']);
	// An ordinary find is untouched, and the three parts fit one turn's 15 minutes.
	assert.equal(await runErrand({ kind: 'find', arguments: {} }, { find: async () => missed }), missed);
	assert.ok(420_000 + 90_000 + 300_000 < 840_000);
});

test('lava left out comes back after a while, and only in its own dimension', () => {
	let now = 0;
	const pools = new LeftPools(() => now), lava = { x: 1, y: 2, z: 3 };
	assert.equal(pools.failed('minecraft:overworld', lava, [lava], true), true);
	assert.deepEqual(pools.left('minecraft:overworld'), [{ ...lava, dimension: 'minecraft:overworld', blockId: 'minecraft:lava', why: 'unreachable' }]);
	assert.deepEqual(pools.left('minecraft:the_nether'), []);
	// A large lake in small bites: every bite stays out until its time is up.
	for (let i = 0; i < 5; i++) pools.failed('minecraft:overworld', { x: 100 * i, y: 0, z: 0 }, Array.from({ length: 31 }, (_, k) => ({ x: 100 * i + k, y: 0, z: 0 })), true);
	assert.equal(pools.left('minecraft:overworld').length, 156);
	now = 900_000;
	assert.deepEqual(pools.left('minecraft:overworld'), []);
});

test('with a ready bag an item order adds no iron trip', () => {
	assert.equal(skipsIronTrip(sample(), ON), true);
	assert.equal(skipsIronTrip(sample(), {}), false);
	assert.equal(skipsIronTrip(sample(without('flint_and_steel')), ON), false);
});

test('the in-game instructions change only with the switch on', () => {
	const text = readFileSync(new URL('../config/minecraft-agent/AGENTS.md', import.meta.url), 'utf8');
	assert.equal(bagReadyInstructions(text, {}), text);
	// portal.door and prep.rulesOff have their own sentence there.
	assert.equal(bagReadyInstructions(text, { ...ON, MINEAGEN_PORTAL_DOOR: 'on' }), text);
	const on = bagReadyInstructions(text, ON);
	assert.match(on, /order build nether_portal next/);
	assert.doesNotMatch(on, /Aim for full iron and a shield before lighting/);
	assert.match(on, /Follow now\.route at the portal/);
	assert.throws(() => bagReadyInstructions('nothing here', ON));
});
