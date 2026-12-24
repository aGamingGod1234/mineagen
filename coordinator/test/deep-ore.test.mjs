import test from 'node:test';
import assert from 'node:assert/strict';
import { DEEP_ORE_Y, MAX_TRIP_PICKS, goesDeep, isDeepOre, oreLevel, tripPicks } from '../src/deep-ore.mjs';
import { findProfile } from '../src/find-search.mjs';
import { planObtain } from '../src/obtain-plan.mjs';
import { runObtain } from './helpers/checked-body.mjs';

const on = async (run) => {
	const old = process.env.MINEAGEN_OBTAIN_DEEP_ORE;
	process.env.MINEAGEN_OBTAIN_DEEP_ORE = 'on';
	try { return await run(); } finally { if (old === undefined) delete process.env.MINEAGEN_OBTAIN_DEEP_ORE; else process.env.MINEAGEN_OBTAIN_DEEP_ORE = old; }
};
const bare = (id) => String(id).replace(/^minecraft:/, '');

test('diamond and redstone are looked for above the lava level with the switch on, as before with it off', async () => {
	for (const ore of ['diamond_ore', 'deepslate_diamond_ore', 'minecraft:redstone_ore']) assert.equal(isDeepOre(ore), true, ore);
	for (const ore of ['iron_ore', 'gold_ore', 'diamond_block', undefined]) assert.equal(isDeepOre(ore), false, String(ore));
	const before = findProfile({ block: 'minecraft:diamond_ore' }).depth, iron = findProfile({ block: 'minecraft:iron_ore' }).depth;
	assert.equal(before, -58);
	await on(() => {
		assert.equal(findProfile({ block: 'minecraft:diamond_ore' }).depth, DEEP_ORE_Y);
		assert.equal(findProfile({ block: 'minecraft:iron_ore' }).depth, iron);
		assert.equal(oreLevel('iron_ore', 16), 16);
	});
});

test('the pickaxes of a trip: two blocks a level down and the tunnels, less the uses held', () => {
	assert.equal(tripPicks(64, 248), 3, 'one iron pickaxe from the surface: 386 blocks short');
	assert.equal(tripPicks(64, 248 + 3 * 129), 0, 'the three made are enough');
	assert.equal(tripPicks(-53, 248), 2, 'at the level already: only the tunnels');
	assert.equal(tripPicks(-60, 401), 0);
	assert.equal(tripPicks(200, 0), MAX_TRIP_PICKS);
	assert.equal(tripPicks(64, Infinity), 0, 'no wear reported: nothing is made');
	assert.equal(tripPicks(undefined, 10), 0);
});

test('only a blind search with its pickaxe in hand is a trip down', () => {
	const plan = (held, seen = []) => planObtain({ ids: ['diamond'], count: 3 }, { held: new Map(Object.entries(held)), seen: new Set(seen) });
	assert.equal(goesDeep(plan({ iron_pickaxe: 1 }), new Set()), true);
	assert.equal(goesDeep(plan({ iron_pickaxe: 1 }, ['diamond_ore']), new Set(['diamond_ore'])), false, 'the ore is in sight');
	assert.equal(goesDeep(plan({ iron_ingot: 3, stick: 2, crafting_table: 1 }), new Set()), false, 'the iron pickaxe is still to be made');
	assert.equal(goesDeep(plan({}), new Set()), false);
	const tool = planObtain({ ids: ['diamond_pickaxe'], count: 1 }, { held: new Map(Object.entries({ iron_pickaxe: 1, stick: 2, crafting_table: 1 })), seen: new Set() });
	assert.equal(goesDeep(tool, new Set()), true, 'diamonds for a diamond pickaxe are the same trip');
	assert.equal(goesDeep(planObtain({ ids: ['raw_iron'], count: 3 }, { held: new Map([['stone_pickaxe', 1]]), seen: new Set() }), new Set()), false, 'iron is no deep ore');
});

/** Under open sky with an iron pickaxe and what is given; the search for the ore ends the order's work. */
function body({ start, y = 64, skyOpen = true, ironDamage = 0, craftFails = false }) {
	const inv = new Map(Object.entries(start)), calls = [], blocks = new Map();
	const max = { iron_pickaxe: 250, stone_pickaxe: 131 };
	const items = () => [...inv].flatMap(([itemId, count]) => max[itemId]
		? Array.from({ length: count }, () => ({ itemId: `minecraft:${itemId}`, count: 1, maxDamage: max[itemId], damage: itemId === 'iron_pickaxe' ? ironDamage : 0 })) : count > 0 ? [{ itemId: `minecraft:${itemId}`, count }] : []).map((row, slot) => ({ ...row, slot }));
	return {
		calls, inv,
		stopped: () => false, interrupted: () => false, note: (text) => calls.push(['note', text]),
		observe: async () => ({ player: { x: 0.5, y, z: 0.5, health: 20, yaw: 0, skyOpen }, inventory: { selectedSlot: 0, items: items() }, entities: [], items: [],
			blocks: [...Array.from({ length: 49 }, (_, i) => ({ blockId: 'minecraft:stone', x: i % 7 - 3, y: y - 1, z: Math.floor(i / 7) - 3, placeableNow: true })),
				...[...blocks].map(([key, id]) => { const [x, by, z] = key.split(',').map(Number); return { blockId: `minecraft:${id}`, x, y: by, z }; })] }),
		search: async (target, options) => { calls.push(['search', target, options]); return { state: 'FAILED', reasonCode: 'FIND_DANGER', message: 'the test ends here' }; },
		moveTo: async () => ({ state: 'SUCCEEDED' }),
		mine: async (args) => { calls.push(['mine', args]); return { state: 'SUCCEEDED' }; },
		gather: async (args) => {
			calls.push(['gather', args]);
			const id = bare(args.itemIds[0]);
			inv.set(id, Math.max(inv.get(id) ?? 0, args.count));
			return { state: 'SUCCEEDED', broken: args.count };
		},
		act: async (type, args) => {
			calls.push([type, args]);
			if (type === 'place_block') { inv.set(bare(args.itemId), inv.get(bare(args.itemId)) - 1); blocks.set(`${args.x},${args.y},${args.z}`, bare(args.itemId)); }
			if (type === 'break_block') { const key = `${args.x},${args.y},${args.z}`, id = blocks.get(key); blocks.delete(key); if (id) inv.set(id, (inv.get(id) ?? 0) + 1); }
			if (type === 'craft_table' && bare(args.recipeId) === 'stone_pickaxe') {
				if (craftFails) return { state: 'FAILED', reasonCode: 'NO_TABLE' };
				inv.set('cobblestone', inv.get('cobblestone') - 3 * args.count); inv.set('stick', inv.get('stick') - 2 * args.count);
				inv.set('stone_pickaxe', (inv.get('stone_pickaxe') ?? 0) + args.count);
			}
			return { state: 'SUCCEEDED' };
		},
	};
}
const ticking = () => { let t = 0; return () => (t += 100); };
const kit = { iron_pickaxe: 1, cobblestone: 30, stick: 12, crafting_table: 1 };
const made = (b) => b.calls.filter(([type, args]) => type === 'craft_table' && /stone_pickaxe/.test(args.recipeId)).length;
const searched = (b) => b.calls.findIndex(([type, target]) => type === 'search' && /diamond/.test(target.block ?? ''));

test('off: the order goes straight down with the iron pickaxe', async () => {
	const b = body({ start: kit });
	await runObtain({ item: 'diamond', count: 3 }, b, { now: ticking() });
	assert.equal(made(b), 0);
	assert.ok(searched(b) >= 0);
});

test('on: three stone pickaxes are made before the search for diamonds, and once', async () => {
	const b = body({ start: kit });
	await on(() => runObtain({ item: 'diamond', count: 3 }, b, { now: ticking() }));
	assert.equal(b.inv.get('stone_pickaxe'), 3);
	const last = b.calls.map(([type, args]) => type === 'craft_table' && /stone_pickaxe/.test(args.recipeId)).lastIndexOf(true);
	assert.ok(last >= 0 && last < searched(b), 'made before the way down');
	assert.equal(b.calls.filter(([type, text]) => type === 'note' && /stone pickaxes for the rock/.test(text)).length, 1);
});

test('on: under cover only what is held is used, and a craft that keeps failing gives way to the search', async () => {
	const covered = body({ start: { iron_pickaxe: 1 }, skyOpen: false, y: 20 });
	await on(() => runObtain({ item: 'diamond', count: 3 }, covered, { now: ticking() }));
	assert.equal(made(covered), 0);
	assert.ok(searched(covered) >= 0, 'the search still starts');
	assert.equal(covered.calls.some(([type]) => type === 'gather'), false, 'no trip for wood from under cover');
	const failing = body({ start: kit, craftFails: true });
	await on(() => runObtain({ item: 'diamond', count: 3 }, failing, { now: ticking() }));
	assert.ok(made(failing) <= 3, `${made(failing)} tries`);
	assert.ok(searched(failing) >= 0, 'the search still starts');
});
