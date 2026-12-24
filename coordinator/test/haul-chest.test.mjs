import assert from 'node:assert/strict';
import test from 'node:test';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { LiveTaskViews } from '../src/live-task-view.mjs';
import { emptyKnown, restoreKnown } from '../src/plan-checks.mjs';
import { haulShort, haulStored } from '../src/haul-facts.mjs';
import { haulStep, notNow, shortHunt } from '../src/haul-chest.mjs';
import { immutableGoalSpec } from './fixtures/dynamic-main-fixture.mjs';
import { runHaul } from './helpers/checked-body.mjs';

// plan.haulChest: rods and pearls go in a chest before each pearl hunt, and come out once bag and chest hold the set.

const ON = { MINEAGEN_PLAN_HAUL_CHEST: 'on' };
const NETHER = 'minecraft:the_nether';
const it = (id, count = 1, slot = undefined) => ({ itemId: `minecraft:${id}`, count, ...(slot === undefined ? {} : { slot }) });
const sample = (items = [], extra = {}) => ({ ready: true, observedAtEpochMs: Date.now(), world: { worldId: 'w', dimension: NETHER, biome: 'minecraft:warped_forest' },
	player: { x: 0.5, y: 64, z: 0.5, yaw: 0, health: 20, foodLevel: 20, onGround: true }, position: { x: 0.5, y: 64, z: 0.5 },
	inventory: { selectedSlot: 0, items: [it('iron_sword', 1, 0), ...items] }, blocks: [], items: [], entities: [], ...extra });
const hunt = (untilCount = 14) => normalizeMinecraftToolCall('act', { actionType: 'fight_until', arguments: { mob: 'minecraft:enderman', untilItem: 'minecraft:ender_pearl', untilCount } });
const walk = (x = 5) => normalizeMinecraftToolCall('act', { actionType: 'travel_to', arguments: { x, y: 64, z: 5, tolerance: 1, timeoutMs: 10_000 } });
const chest = (extra = {}) => ({ dimension: NETHER, x: 2, y: 64, z: 0, rods: 0, powder: 0, pearls: 0, eyes: 0, ...extra });
const step = (tool, o, hauls = [], env = ON) => haulStep(tool, o, { hauls, target: 14 }, env);

test('a pearl hunt with rods held stops at a chest; one with nothing worth it, off, or outside the Nether does not', () => {
	const rods = [it('blaze_rod', 7, 1)];
	assert.deepEqual(step(hunt(), sample([...rods, it('chest', 1, 2)])), { step: 'store', row: null, put: true, most: 4 });
	assert.equal(step(hunt(), sample([...rods, it('chest', 1, 2)]), [], {}), null);
	assert.equal(step(walk(), sample([...rods, it('chest', 1, 2)])), null);
	assert.equal(step(hunt(), sample([...rods, it('chest', 1, 2)], { world: { worldId: 'w', dimension: 'minecraft:overworld' } })), null);
	assert.equal(step(hunt(), sample([it('ender_pearl', 2, 1), it('chest', 1, 2)])).put, false);
	assert.equal(step(hunt(), sample([it('ender_pearl', 3, 1), it('chest', 1, 2)])).put, true);
	// No chest: one is made where the wood is at hand.
	assert.deepEqual(step(hunt(), sample(rods)), { step: 'chest' });
	const bare = { world: { worldId: 'w', dimension: NETHER, biome: 'minecraft:nether_wastes' } };
	assert.equal(step(hunt(), sample(rods, bare)), null);
	assert.deepEqual(step(hunt(), sample([...rods, it('oak_planks', 12, 3)], bare)), { step: 'chest' });
	// A chest near is used, one far off is not walked to.
	assert.deepEqual(step(hunt(), sample(rods), [chest()]).row, chest());
	assert.equal(step(hunt(), sample([...rods, it('chest', 1, 2)]), [chest({ x: 90 })]).row, null);
});

test('never in danger, in the air, or with a piglin that would see it', () => {
	const held = [it('blaze_rod', 7, 1), it('chest', 1, 2)], o = sample(held);
	assert.equal(notNow(o), null);
	for (const [label, bad] of [
		['low health', { player: { ...o.player, health: 8 } }], ['falling', { player: { ...o.player, onGround: false } }],
		['chased', { player: { ...o.player, threats: [{ type: 'minecraft:enderman', targeting: true }] } }],
		['piglin', { entities: [{ type: 'minecraft:piglin', alive: true, distance: 12 }] }], ['in lava', { player: { ...o.player, inLava: true } }],
	]) assert.equal(step(hunt(), sample(held, bad)), null, label);
	assert.notEqual(step(hunt(), sample(held, { entities: [{ type: 'minecraft:zombified_piglin', alive: true, distance: 12 }] })), null);
});

test('with the set whole between bag and chest the next order beside the chest takes it out', () => {
	const o = sample([it('ender_pearl', 4, 1)]), full = chest({ rods: 7, pearls: 10 });
	assert.deepEqual(haulShort({ rods: 0, powder: 0, pearls: 4, eyes: 0 }, haulStored({ hauls: [full] }, NETHER, ON), 14), { rods: 0, pearls: 0 });
	assert.deepEqual(step(walk(), o, [full]), { step: 'take', row: full });
	assert.equal(step(walk(), o, [chest({ rods: 7, pearls: 10, x: 30 })]), null, 'too far');
	assert.equal(step(walk(), o, [chest({ rods: 6, pearls: 10 })]), null, 'a rod short');
});

test('the hunt asks for a few pearls beyond those held and never for more than was ordered', () => {
	assert.equal(shortHunt(hunt(14), sample([]), 4).arguments.untilCount, 4);
	assert.equal(shortHunt(hunt(14), sample([it('ender_pearl', 2)]), 4).arguments.untilCount, 6);
	assert.equal(shortHunt(hunt(3), sample([]), 4).arguments.untilCount, 3);
});

/** A small world with one bag and chests that move stacks as the game does. */
function world({ items = [], blocks = [], chests = {}, danger = () => false, place = () => true } = {}) {
	const bag = new Map([[0, it('iron_sword')], ...items.map((row, i) => [i + 1, { itemId: row.itemId, count: row.count }])]);
	const moves = [];
	let open = null, state = 1;
	const floor = [];
	for (let x = -3; x <= 3; x++) for (let z = -3; z <= 3; z++) floor.push({ x, y: 63, z, blockId: 'minecraft:warped_nylium' });
	const boxes = () => Object.keys(chests).map(key => { const [x, y, z] = key.split(',').map(Number); return { x, y, z, blockId: 'minecraft:chest' }; });
	const look = () => sample([], { inventory: { selectedSlot: 0, items: [...bag].map(([slot, row]) => ({ ...row, slot })) }, blocks: [...floor, ...blocks, ...boxes()] });
	const add = (slots, from, row) => { const slot = from.find(n => slots.get(n)?.itemId === row.itemId) ?? from.find(n => !slots.has(n)); slots.set(slot, { itemId: row.itemId, count: (slots.get(slot)?.count ?? 0) + row.count }); };
	const run = (type, args) => {
		if (type === 'place_block') {
			if (!place(args)) return { state: 'FAILED', reasonCode: 'PLACE_REFUSED' };
			chests[`${args.x},${args.y},${args.z}`] = new Map();
			for (const [slot, row] of bag) if (row.itemId === args.itemId) { if (--row.count === 0) bag.delete(slot); break; }
		} else if (type === 'interact_block') {
			open = chests[`${args.x},${args.y},${args.z}`] ?? null;
			if (open === null) return { state: 'FAILED', reasonCode: 'TARGET_OBSTRUCTED' };
		} else if (type === 'menu_click') {
			assert.equal(args.stateId, state); state += 1;
			if (args.slot < 27) { add(bag, [...Array(36).keys()], open.get(args.slot)); open.delete(args.slot); }
			else { const slot = args.slot >= 54 ? args.slot - 54 : args.slot - 27 + 9; assert.equal(bag.get(slot).count, args.expectedCount); add(open, [...Array(27).keys()], bag.get(slot)); bag.delete(slot); }
		} else if (type === 'menu_close') open = null;
		return { state: 'SUCCEEDED', reasonCode: 'DONE' };
	};
	const act = async (type, args) => { moves.push({ type, ...args }); return run(type, args); };
	const body = { act, closeMenu: args => act('menu_close', args), observe: async () => look(), blocksNear: async () => look().blocks, interrupted: () => danger(moves),
		menu: async ({ player = false } = {}) => {
			const rows = open === null ? [] : Array.from({ length: player ? 63 : 27 }, (_, slot) => ({ slot, itemId: 'minecraft:air', count: 0,
				...(slot < 27 ? open.get(slot) : bag.get(slot >= 54 ? slot - 54 : slot - 27 + 9)) }));
			return { menu: open === null ? { menuId: 'minecraft:inventory', containerId: 0, stateId: state, slotCount: 46 } : { menuId: 'minecraft:generic_9x3', containerId: 3, stateId: state, slotCount: 63 }, entries: rows };
		} };
	return { body, moves, chests, bag, look, isOpen: () => open !== null, held: id => [...bag.values()].filter(row => row.itemId === `minecraft:${id}`).reduce((n, row) => n + row.count, 0) };
}

test('the chest is placed on the ground away from lava, the haul goes in, everything else stays, and the screen is closed', async () => {
	const w = world({ items: [it('blaze_rod', 7), it('chest', 1), it('cooked_beef', 9), it('ender_pearl', 3)], blocks: [{ x: 3, y: 63, z: 0, blockId: 'minecraft:lava' }] });
	const notes = [];
	const done = await runHaul({ step: 'store', row: null, put: true, most: 4 }, w.body, (row, gone) => notes.push({ ...row, gone }));
	assert.equal(done.ok, true, done.why);
	assert.deepEqual(done.moved, { rods: 7, powder: 0, pearls: 3, eyes: 0 });
	const placed = w.moves.find(row => row.type === 'place_block');
	assert.ok(placed.x < 0 && placed.y === 64, JSON.stringify(placed));
	assert.deepEqual([w.held('blaze_rod'), w.held('ender_pearl'), w.held('cooked_beef'), w.held('iron_sword')], [0, 0, 9, 1]);
	assert.equal(w.isOpen(), false);
	// The place is kept before the first stack moves, and then what the chest holds.
	assert.deepEqual(notes.map(row => [row.rods, row.pearls, row.gone]), [[0, 0, false], [7, 3, false]]);
	// And back out again.
	const back = await runHaul({ step: 'take', row: done.row }, w.body, () => {});
	assert.deepEqual([back.ok, back.moved.rods, back.moved.pearls, back.row.rods, w.held('blaze_rod')], [true, 7, 3, 0, 7]);
});

test('a chest that is gone is forgotten; a danger ends the visit with the screen closed', async () => {
	const w = world({ items: [it('blaze_rod', 7)], blocks: [{ x: 2, y: 64, z: 0, blockId: 'minecraft:warped_stem' }] }), notes = [];
	const done = await runHaul({ step: 'store', row: chest({ pearls: 4 }), put: true, most: 4 }, w.body, (row, gone) => notes.push(gone));
	assert.deepEqual([done.ok, notes, w.moves.length], [false, [true], 0]);
	const empty = world({ items: [it('blaze_rod', 7)] }), forgotten = [];
	await runHaul({ step: 'take', row: chest({ rods: 7, pearls: 14 }) }, empty.body, (row, gone) => forgotten.push(gone));
	assert.deepEqual(forgotten, [true]);
	const hurt = world({ items: [it('blaze_rod', 7), it('chest', 1)], danger: moves => moves.length > 0 });
	const stopped = await runHaul({ step: 'store', row: null, put: true, most: 4 }, hurt.body, () => {});
	assert.deepEqual([stopped.ok, hurt.isOpen(), hurt.held('blaze_rod')], [false, false, 7]);
});

const spec = immutableGoalSpec('beat the game', { type: 'entity_killed_by_agent', entityType: 'minecraft:ender_dragon', afterGoalStart: true });
const viewer = { agentId: 'haul-view', currentGoal: 'beat the game', currentGoalSpec: spec, goalRevision: 1 };

test('the chest is remembered through a death and a restart, and the next step counts what it holds', async () => {
	assert.deepEqual(restoreKnown({ hauls: [chest({ rods: 7 }), { dimension: NETHER, x: 1 }, chest({ rods: -1 })] }).hauls, [chest({ rods: 7 })]);
	assert.deepEqual(emptyKnown().hauls, []);
	const views = new LiveTaskViews({ environment: ON });
	await views.observe(viewer, sample([it('ender_pearl', 1, 1)], { world: { worldId: 'w', dimension: NETHER, biome: 'minecraft:nether_wastes' } }));
	assert.match(views.continuity(viewer).route, /find a fortress/);
	views.noteHaul(viewer, chest({ rods: 8, pearls: 4 }));
	assert.match(views.continuity(viewer).route, /get \d+ ender_pearls.*in bag and chest: rods 8\/\d, pearls 5\/1\d; chest at 2,64,0/);
	await views.observe(viewer, sample([], { player: { x: 0.5, y: 64, z: 0.5, health: 0, dead: true } }));
	await views.observe(viewer, sample([it('ender_pearl', 1, 1)], { world: { worldId: 'w', dimension: NETHER, biome: 'minecraft:nether_wastes' } }));
	assert.equal(views.haulView(viewer).hauls.length, 1);
	views.noteHaul(viewer, chest({ rods: 8, pearls: 14 }));
	assert.match(views.continuity(viewer).route, /^usual next step: travel_to the haul chest at 2,64,0/);
	// With the whole set in the bag a chest left behind changes nothing.
	await views.observe(viewer, sample([it('ender_pearl', 15, 1), it('blaze_rod', 8, 2)]));
	assert.match(views.continuity(viewer).route, /return home through the portal/);
	views.noteHaul(viewer, chest(), true);
	assert.deepEqual(views.haulView(viewer).hauls, []);
});

test('through the runtime: the rods go in first, the hunt is short, and with the switch off nothing changes', async t => {
	const record = { agentId: 'haul', provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', goalRevision: 1 };
	for (const environment of [ON, {}]) {
		const w = world({ items: [it('blaze_rod', 7), it('chest', 1)] }), traces = [], actions = [];
		let runtime, n = 0, hauls = [];
		runtime = new NativeToolRuntime({ registry: { get: () => record }, environment, trace: (event, fields) => traces.push({ event, ...fields }),
			haulMemory: { view: () => ({ hauls, worldId: 'w', deaths: 0 }), note: (_, row, gone) => { hauls = gone ? [] : [row]; } },
			inspectObservation: async (_, tool) => {
				if (tool.section === 'blocks') return { eventSequence: n, entries: w.look().blocks.slice(tool.offset, tool.offset + tool.limit), coverage: { hasMore: tool.offset + tool.limit < w.look().blocks.length } };
				const page = await w.body.menu({ player: true });
				return { eventSequence: n, menu: page.menu, entries: page.entries.slice(tool.offset, tool.offset + tool.limit) };
			},
			bridge: { send: async (type, agentId, payload) => {
				if (type !== 'action_command') return;
				actions.push(payload);
				const result = await w.body.act(payload.actionType, payload.arguments);
				setTimeout(() => runtime.onActionResult(record, { actionId: payload.actionId, goalRevision: 1, executionStarted: true, physicalAttempted: true, ...result }), 1);
			} },
			requestObservation: async () => ({ observation: w.look(), eventSequence: ++n + 1 }) });
		runtime.updateObservation(record, w.look(), { eventSequence: ++n + 1 });
		t.after(() => runtime.dispose(record.agentId, 'test_complete'));
		const result = await runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: 't1', callId: 'c1', tool: hunt(14), extendLease: () => {} }, record);
		const fight = actions.find(row => row.actionType === 'fight_until');
		if (environment === ON) {
			assert.deepEqual(actions.map(row => row.actionType), ['place_block', 'interact_block', 'menu_click', 'menu_close', 'fight_until']);
			assert.equal(fight.arguments.untilCount, 4);
			assert.match(result.haulChest, /^Put 7 blaze_rods in the chest at /);
			assert.equal(hauls[0].rods, 7);
			assert.equal(traces.filter(row => row.event === 'native_haul_chest' && row.why === null).length, 1);
		} else {
			assert.deepEqual(actions.map(row => row.actionType), ['fight_until']);
			assert.equal(fight.arguments.untilCount, 14);
		}
	}
});
