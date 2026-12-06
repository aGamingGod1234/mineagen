import assert from 'node:assert/strict';
import test from 'node:test';
import { ORE_LEAD_REACH, oreLeadHazard, stepOreLead } from '../src/wake-filter.mjs';
import { harvestable, knownLine, needOptions, oreNeeded } from '../src/need-sources.mjs';
import { newResourceMemory, rememberKnownBlocks, rememberResources, knownResources } from '../src/seen-resources.mjs';
import { routeIronShort } from '../src/kit-habit.mjs';
import { LiveTaskViews } from '../src/live-task-view.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';

// Issue #349: needed ore passed during a travel or dig step was folded away, and remembered ore leads had no radius.

const item = (id, count = 1, slot) => ({ itemId: `minecraft:${id}`, count, ...(slot ? { slot } : {}) });
const STONE_PICK = [item('stone_pickaxe', 1, 'mainhand')];
const view = ({ veins = [], blocks = [], items = STONE_PICK, y = 64 } = {}) => ({ world: { dimension: 'minecraft:overworld' }, player: { x: 0, y, z: 0 },
	inventory: { items }, blocks, sighted: { veins } });
const vein = (blockId, distance, extra = {}) => ({ x: distance, y: 64, z: 0, distance, bearing: 0, blockId: `minecraft:${blockId}`, visible: 2, ...extra });
const lead = (observation, { step = 'travel_to', known = [], names = ['iron'] } = {}) => stepOreLead({ step, observation, known,
	needed: oreNeeded(names), harvests: (blockId) => harvestable(blockId, observation.inventory.items) });

test('a running travel_to or dig_to is woken for needed ore its pickaxe mines within a short detour', () => {
	const iron = vein('iron_ore', 8);
	assert.deepEqual(lead(view({ veins: [iron] })), { row: iron, resource: 'iron' }, 'needed iron 8 blocks away with a stone pickaxe');
	assert.equal(lead(view({ veins: [iron] }), { step: 'dig_to' })?.resource, 'iron');
	assert.equal(lead(view({ veins: [vein('deepslate_iron_ore', 8)] }))?.resource, 'iron', 'deepslate iron is iron');
	assert.equal(lead(view({ veins: [vein('diamond_ore', 8)] }), { names: ['diamond'] }), null, 'diamond with a stone pickaxe: wrong tool, stays folded');
	assert.equal(lead(view({ veins: [vein('diamond_ore', 8)], items: [item('iron_pickaxe')] }), { names: ['diamond'] })?.resource, 'diamond');
	assert.equal(lead(view({ veins: [iron], items: [item('wooden_pickaxe')] })), null, 'a wooden pickaxe drops nothing from iron');
	assert.equal(lead(view({ veins: [vein('coal_ore', 6)] })), null, 'coal when only iron is needed stays folded');
	assert.equal(lead(view({ veins: [iron] }), { names: [] }), null, 'nothing needed');
	assert.equal(lead(view({ veins: [vein('iron_ore', ORE_LEAD_REACH + 4)] })), null, 'out of reach');
	assert.equal(lead(view({ veins: [iron] }), { step: 'mine_vein' }), null, 'only the long walking and digging steps');
	assert.equal(lead(view({ veins: [iron] }), { known: [{ ...iron, x: 11 }] }), null, 'the same vein already seen in this step');
	assert.equal(lead(view({ veins: [iron] }), { known: [{ ...vein('coal_ore', 8) }] })?.resource, 'iron', 'another ore in the same place is another vein');
	assert.equal(lead(view({ veins: [iron] }), { known: [{ ...iron, x: 30 }] })?.resource, 'iron', 'iron 22 blocks from a known vein is another vein');
	// The nearest needed vein is the one named.
	assert.equal(lead(view({ veins: [vein('iron_ore', 14), iron] }))?.row.distance, 8);
});

test('a needed vein beside lava, across a drop or up a climb is no safe detour and stays folded', () => {
	const iron = vein('iron_ore', 8);
	const lava = { blockId: 'minecraft:lava', x: 9, y: 64, z: 1 };
	assert.equal(oreLeadHazard(iron, view({ blocks: [lava] })), 'lava beside it');
	assert.equal(lead(view({ veins: [iron], blocks: [lava] })), null);
	assert.equal(lead(view({ veins: [iron], blocks: [{ ...lava, x: 20 }] }))?.resource, 'iron', 'lava 12 blocks off is not beside it');
	assert.equal(oreLeadHazard({ ...iron, y: 58 }, view()), 'below a drop', 'six blocks below the feet');
	assert.equal(lead(view({ veins: [{ ...iron, y: 58 }] })), null);
	assert.equal(lead(view({ veins: [{ ...iron, y: 61 }] }))?.resource, 'iron', 'three below is a step down');
	assert.equal(oreLeadHazard({ ...iron, y: 72 }, view()), 'up a climb');
	assert.equal(oreLeadHazard(iron, view()), null);
});

test('only an ore a needed resource takes is needed; harvestable reads the harvest tools of the game', () => {
	const needed = oreNeeded(['iron', 'coal']);
	assert.equal(needed('minecraft:iron_ore'), 'iron');
	assert.equal(needed('minecraft:deepslate_coal_ore'), 'coal');
	assert.equal(needed('minecraft:gold_ore'), null);
	assert.equal(needed('minecraft:raw_iron_block'), null, 'a block, not an ore vein');
	assert.equal(harvestable('minecraft:iron_ore', STONE_PICK), true);
	assert.equal(harvestable('minecraft:iron_ore', [item('wooden_pickaxe')]), false);
});

test('remembered ore leads past the keep radius are not re-added, and a cell seen changed is dropped', () => {
	const at = (x, blocks = []) => ({ world: { dimension: 'minecraft:overworld' }, player: { x, y: 40, z: 0 }, blocks });
	const far = newResourceMemory();
	rememberKnownBlocks(far, at(0.5), [{ blockId: 'minecraft:diamond_ore', x: 300, y: -50, z: 0 }], { now: 1 });
	assert.equal(far.rows.size, 0, 'an enclosed ore 300 blocks away is not re-added');
	rememberKnownBlocks(far, at(0.5), [{ blockId: 'minecraft:diamond_ore', x: 200, y: -50, z: 0 }], { now: 1 });
	assert.equal(far.rows.size, 1, 'one inside the radius is kept');
	// The ore is seen mined (stone at its cell): rememberResources drops it, and the store's stale copy does not bring it back.
	const memory = newResourceMemory();
	const ore = { blockId: 'minecraft:iron_ore', x: 5, y: 38, z: 2 };
	rememberKnownBlocks(memory, at(0.5), [ore], { now: 1 });
	assert.equal(knownResources(memory, at(0.5)).length, 1);
	const changed = at(0.5, [{ ...ore, blockId: 'minecraft:stone' }]);
	rememberResources(memory, changed, { now: 2 });
	rememberKnownBlocks(memory, changed, [ore], { now: 2 });
	assert.equal(knownResources(memory, changed).length, 0, 'a re-seen changed cell is dropped and stays dropped');
});

test('the known and options lines list no ore remembered past the lead radius', () => {
	const position = { x: 0, y: 40, z: 0 };
	const known = { sightings: [{ what: 'minecraft:diamond_ore', kind: 'vein', x: 700, y: -58, z: 0, visible: 3 }],
		blocks: [{ blockId: 'minecraft:diamond_ore', x: -650, y: -58, z: 10 }, { blockId: 'minecraft:iron_ore', x: 40, y: 30, z: 0 }] };
	const line = knownLine({ known, position });
	assert.match(line, /iron_ore/);
	assert.doesNotMatch(line, /diamond_ore/, 'a 700-block diamond lead is not offered');
	const options = needOptions({ resources: ['diamond'], position, known, items: [item('iron_pickaxe')] });
	assert.doesNotMatch(options ?? '', /@700|@-650/);
});

test('route iron: the tools and the iron armour not yet carried, less the iron held', () => {
	assert.equal(routeIronShort({ items: [] }), 3 + 1 + 3 + 1 + 24, 'pickaxe 3, shield 1, a bucket 3 (the second waits for the chestplate), flint and steel 1, armour 24');
	const kitted = [item('iron_pickaxe'), item('shield', 1, 'offhand'), item('bucket', 2), item('flint_and_steel'),
		item('iron_chestplate', 1, 'chest'), item('iron_leggings', 1, 'legs'), item('iron_boots', 1, 'feet'), item('iron_helmet', 1, 'head')];
	assert.equal(routeIronShort({ items: kitted }), 0);
	assert.equal(routeIronShort({ items: kitted.filter((row) => row.slot !== 'head') }), 5, 'the helmet');
	assert.equal(routeIronShort({ items: [...kitted.filter((row) => row.slot !== 'head'), item('raw_iron', 5)] }), 0, 'raw iron held counts');
});

const record = (goal) => ({ agentId: 'agent-ore', currentGoal: goal, currentGoalSpec: null, goalRevision: 1 });
const step = (id, check) => ({ id, label: id, kind: 'inventory', status: 'pending', dependsOn: [], detail: '', evidence: null, check });
const sample = (items) => ({ ready: true, observedAtEpochMs: 1_000, world: { worldId: 'w', dimension: 'minecraft:overworld' }, position: { x: 0, y: 64, z: 0 },
	player: { dead: false, health: 20 }, inventory: { items }, entities: [], blocks: [], landmarks: [] });

test('needed resources: plan has-checks, unmet tool and armour tiers, the route iron kit, or the goal text', async () => {
	const planned = async (goal, checks, items = STONE_PICK) => {
		const views = new LiveTaskViews(), r = record(goal);
		await views.observe(r, sample(items));
		if (checks.length) await views.operate(r, normalizeMinecraftToolCall('taskPlan', { operation: 'replace', plan: { steps: checks.map((check, index) => step(`s${index}`, check)) } }));
		return views.neededResources(r);
	};
	assert.deepEqual(await planned('make a bucket', ['has:minecraft:bucket|minecraft:water_bucket|minecraft:lava_bucket*1']), ['iron'], 'a bucket step needs iron');
	assert.deepEqual(await planned('get an iron pickaxe', ['tool:pickaxe:iron+']), ['iron'], 'an iron pickaxe step needs iron');
	assert.deepEqual(await planned('wear iron armour', ['worn:iron+4']), ['iron'], 'an iron armour step needs iron');
	assert.deepEqual(await planned('get an iron pickaxe', ['tool:pickaxe:iron+'], [item('iron_pickaxe')]), [], 'met');
	assert.deepEqual(await planned('Get iron.', []), ['iron'], 'no plan: the goal text');
	// Beat the game: the route's iron (buckets, armour) is needed though no plan step names it.
	assert.ok((await planned('beat the game', ['in:minecraft:the_nether'])).includes('iron'));
	const kitted = [item('iron_pickaxe'), item('shield', 1, 'offhand'), item('bucket', 2), item('flint_and_steel'),
		item('iron_chestplate', 1, 'chest'), item('iron_leggings', 1, 'legs'), item('iron_boots', 1, 'feet'), item('iron_helmet', 1, 'head')];
	assert.ok(!(await planned('beat the game', ['in:minecraft:the_nether'], kitted)).includes('iron'), 'kitted: iron is not needed');
});
