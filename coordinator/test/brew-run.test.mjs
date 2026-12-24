import assert from 'node:assert/strict';
import test from 'node:test';
import { adaptObservation } from '../src/observation-adapter.mjs';
import { brewSlot, brewWays, isKind, potionKind, potionName } from '../src/brew-run.mjs';
import { runBrew } from './helpers/checked-body.mjs';

const mc = (id) => `minecraft:${id}`;
const STEPS = { 'water+nether_wart': 'awkward', 'awkward+magma_cream': 'fire_resistance', 'awkward+sugar': 'swiftness', 'fire_resistance+redstone': 'long_fire_resistance', 'awkward+blaze_powder': 'strength' };
const potion = (kind) => ({ id: 'potion', kind });
/** As the game writes it: the plain one's name, then the effect with its strength and its time. */
const potionTooltip = (kind) => [potionName(kind), ['water', 'awkward'].includes(kind) ? 'No Effects' : `${potionName(kind).replace('Potion of ', '')}${kind.startsWith('strong_') ? ' II (01:30)' : kind.startsWith('long_') ? ' (08:00)' : ' (03:00)'}`];

/**
 * A fake world with the brewing stand's own rules: it brews while fuel and an ingredient that fits are in, 20 s a brew,
 * also with the screen shut, and a broken stand spills. bag: slot -> { id, n, kind }.
 */
function world({ bag, stands = [{ x: 3, y: 64, z: 0 }], water = [], inside = [null, null, null, null, null], fuel = 0, onAct = null, obtain = null, dimension = 'minecraft:overworld', blocks = [], search = null, brews = true }) {
	const state = { clock: 0, at: { x: 0.5, y: 64, z: 0.5 }, selected: 0, bag: new Map(Object.entries(bag).map(([slot, row]) => [Number(slot), { n: 1, ...row }])), stands: [...stands], stand: [...inside], fuel, ticks: 0, open: false, stateId: 1, stop: false, calls: [], fetched: [], water: [...water] };
	const print = (row) => (row ? `${row.id}:${row.kind ?? ''}` : 'empty');
	const add = (row) => { for (let slot = 0; slot < 36; slot++) if (!state.bag.has(slot)) { state.bag.set(slot, { n: 1, ...row }); return true; } return false; };
	const next = () => { const kinds = state.stand.slice(0, 3).filter(Boolean).map((row) => STEPS[`${row.kind}+${state.stand[3]?.id}`]); return kinds.length > 0 && kinds.every(Boolean) ? kinds[0] : null; };
	const pass = (ms) => {
		state.clock += ms;
		if (state.fuel === 0 && state.stand[4]?.id === 'blaze_powder') { state.fuel = 20; state.stand[4] = null; }
		if (state.ticks === 0 && brews && state.fuel > 0 && next()) { state.fuel -= 1; state.ticks = 400; }
		if (state.ticks > 0 && (state.ticks = Math.max(0, state.ticks - ms / 50)) === 0) { const kind = next(); state.stand = state.stand.map((row, i) => (i < 3 && row ? potion(kind) : i === 3 ? null : row)); }
	};
	const ok = (reasonCode = 'ACTION_COMPLETED') => ({ state: 'SUCCEEDED', reasonCode });
	const no = (reasonCode) => ({ state: 'FAILED', reasonCode });
	const slotOf = (n) => (n >= 32 ? n - 32 : n + 4);
	const label = (item) => (item.id === 'potion' ? potionTooltip(item.kind) : [item.id]);
	const row = (slot, item) => ({ slot, itemId: mc(item?.id ?? 'air'), count: item?.n ?? (item ? 1 : 0), fingerprint: print(item), tooltip: item ? label(item) : [] });
	const body = {
		observe: async () => adaptObservation({ ready: true, view: { yaw: 0, pitch: 0 }, position: { ...state.at }, world: { dimension, gameTime: 1000, dayTime: 1000, raining: false, thundering: false },
			player: { health: 20, foodLevel: 20, onGround: true }, entities: [], blocks: [...state.stands.map((t) => ({ ...t, blockId: mc('brewing_stand') })), ...state.water.map((t) => ({ ...t, blockId: mc('water'), state: { level: '0' } })), ...blocks],
			inventory: { selectedSlot: state.selected, items: [...state.bag].map(([slot, item]) => ({ slot: slot === state.selected ? 'mainhand' : slot, itemId: mc(item.id), count: item.n })) } }),
		menu: async () => (state.open ? { menu: { menuId: 'minecraft:brewing_stand', containerId: 5, stateId: state.stateId, slotCount: 41, details: { fuel: state.fuel, brewingTicks: state.ticks } }, entries: state.stand.map((item, slot) => row(slot, item)) }
			: { menu: { menuId: 'minecraft:inventory', containerId: 0, stateId: state.stateId, slotCount: 46, details: {} }, entries: [] }),
		blocksNear: async () => [],
		search: async (target) => { state.calls.push(`search ${target.block}`); search?.(state); return { state: 'SUCCEEDED', reasonCode: 'FIND_SEEN' }; },
		closeMenu: async () => { state.calls.push('menu_close'); state.open = false; state.stateId += 1; return ok('MENU_CLOSED'); },
		act: async (type, args) => {
			state.calls.push(type);
			const forced = onAct?.(type, args, state);
			if (forced) return forced;
			if (type === 'wait') { pass(args.durationMs); return ok(); }
			if (type === 'navigate_to' || type === 'travel_to') { state.at = { x: args.x - 1.5, y: args.y, z: args.z }; return ok(); }
			if (type === 'place_block') { state.stands.push({ x: args.x, y: args.y, z: args.z }); for (const [slot, item] of state.bag) if (item.id === 'brewing_stand') state.bag.delete(slot); return ok(); }
			if (type === 'select_item') { state.selected = [...state.bag].find(([slot, item]) => slot < 9 && mc(item.id) === args.itemId)[0]; return ok(); }
			if (type === 'select_tool') { const item = state.bag.get(args.sourceSlot), other = state.bag.get(args.hotbarSlot); state.bag.set(args.hotbarSlot, item); if (other) state.bag.set(args.sourceSlot, other); else state.bag.delete(args.sourceSlot); state.selected = args.hotbarSlot; return ok(); }
			if (type === 'use_item') {
				assert.equal(state.open, false, 'no bottle is filled with a screen open');
				const item = state.bag.get(state.selected);
				if (item?.id !== 'glass_bottle') return no('ITEM_MISMATCH');
				if (item.n === 1) state.bag.delete(state.selected); else item.n -= 1;
				add(potion('water')); return ok();
			}
			if (type === 'interact_block') { assert.ok(state.stands.some((t) => t.x === args.x && t.z === args.z)); state.open = true; return ok(); }
			assert.equal(args.stateId, state.stateId, 'the screen changed since it was read');
			assert.ok(state.open);
			state.stateId += 1;
			if (type === 'menu_click') { const item = state.stand[args.slot]; assert.equal(args.clickType, 'QUICK_MOVE'); if (!add(item)) return no('MENU_INPUT_NO_CHANGE'); state.stand[args.slot] = null; return ok(); }
			if (type === 'menu_transfer') {
				const slot = slotOf(args.sourceSlot), item = state.bag.get(slot);
				if (item === undefined || mc(item.id) !== args.expectedItemId || state.stand[args.destinationSlot]) return no('SOURCE_MISMATCH');
				state.stand[args.destinationSlot] = { ...item, n: 1 };
				if (item.n === 1) state.bag.delete(slot); else item.n -= 1;
				pass(50);
				return ok();
			}
			throw new Error(`unexpected ${type}`);
		},
		interrupted: () => state.stop, stopped: () => false, forkStop: () => null, note: () => {},
	};
	const placed = [], brewing = [];
	const fetch = async (item, count) => {
		state.fetched.push(item);
		const forced = obtain?.(item, count, state, add);
		if (forced) return forced;
		if (!item.endsWith('_pickaxe')) add({ id: item, n: count });
		else for (const station of placed.splice(0)) { assert.deepEqual(state.stand, [null, null, null, null, null], 'a stand is broken only when empty'); state.stands = state.stands.filter((t) => t.x !== station.x || t.z !== station.z); add({ id: 'brewing_stand' }); }
		return ok('OBTAINED');
	};
	const names = async () => { assert.equal(state.open, false, 'the bag is read on its own screen'); return new Map([...state.bag].map(([slot, item]) => [slot, label(item)])); };
	return { state, placed, brewing, run: (name, count = 3, brew = {}, timeoutMs = 300_000) => runBrew({ brew: { potion: name, ...brew }, count, timeoutMs }, body, { now: () => state.clock, obtain: fetch, placed, brewing, names }) };
}
const has = (state, kind) => [...state.bag.values()].filter((row) => row.id === 'potion' && row.kind === kind).length;
const makings = { 10: { id: 'nether_wart', n: 2 }, 11: { id: 'magma_cream' }, 12: { id: 'blaze_powder' } };
const waters = { 1: potion('water'), 2: potion('water'), 13: potion('water') };
const EMPTY = [null, null, null, null, null];

test('brews three fire resistance potions from water bottles and leaves the stand empty', async () => {
	const w = world({ bag: { ...makings, ...waters } });
	const result = await w.run('fire_resistance');
	assert.deepEqual([result.state, result.reasonCode, result.brewed], ['SUCCEEDED', 'BREWED', 3], JSON.stringify(result));
	assert.match(result.message, /Brewed 3 x Potion of Fire Resistance/);
	assert.equal(has(w.state, 'fire_resistance'), 3);
	assert.deepEqual(w.state.stand, EMPTY);
	assert.equal(w.state.open, false);
	assert.equal(w.state.bag.get(10).n, 1);
});

test('fills empty bottles at a water source first, and looks for one when none is in view', async () => {
	for (const seen of [true, false]) {
		const w = world({ bag: { ...makings, 0: { id: 'iron_sword' }, 20: { id: 'glass_bottle', n: 3 } }, water: seen ? [{ x: 9, y: 63, z: 0 }] : [], search: (state) => { state.water.push({ x: 9, y: 63, z: 0 }); } });
		const result = await w.run('fire resistance'.replace(' ', '_'));
		assert.equal(result.reasonCode, 'BREWED', JSON.stringify(result));
		assert.equal(has(w.state, 'fire_resistance'), 3);
		assert.equal(w.state.calls.includes('search minecraft:water'), !seen);
	}
});

test('a carried stand is set down, used and picked up empty', async () => {
	const w = world({ bag: { ...makings, ...waters, 5: { id: 'brewing_stand' }, 6: { id: 'iron_pickaxe' } }, stands: [], blocks: [{ x: 1, y: 63, z: 0, blockId: 'minecraft:stone' }, { x: 2, y: 63, z: 0, blockId: 'minecraft:stone' }, { x: 0, y: 63, z: 0, blockId: 'minecraft:stone' }] });
	const result = await w.run('fire_resistance');
	assert.equal(result.reasonCode, 'BREWED', JSON.stringify(result));
	assert.equal(w.state.stands.length, 0);
	assert.equal([...w.state.bag.values()].some((row) => row.id === 'brewing_stand'), true);
});

test('bottles that fetching moved to other slots still go into the stand', async () => {
	const w = world({ bag: { 11: { id: 'magma_cream' }, 12: { id: 'blaze_powder' }, 10: { id: 'nether_wart' }, ...waters, 5: { id: 'iron_sword' }, 6: { id: 'stick', n: 4 } }, stands: [],
		blocks: [{ x: 1, y: 63, z: 0, blockId: 'minecraft:stone' }, { x: 2, y: 63, z: 0, blockId: 'minecraft:stone' }, { x: 0, y: 63, z: 1, blockId: 'minecraft:cobblestone' }],
		obtain: (item, count, state, add) => {
			const [first, second] = [state.bag.get(1), state.bag.get(2)];
			state.bag.delete(1); state.bag.delete(2); state.bag.set(20, first); state.bag.set(21, second); state.bag.set(1, { id: 'cobblestone', n: 3 }); add({ id: item, n: count });
			return { state: 'SUCCEEDED', reasonCode: 'OBTAINED' };
		} });
	w.state.bag.set(30, { id: 'blaze_rod', n: 1 });
	const result = await w.run('fire_resistance');
	assert.equal(result.reasonCode, 'BREWED', JSON.stringify([result, w.state.fetched]));
	assert.equal(has(w.state, 'fire_resistance'), 3);
});

test('names everything it cannot get before it walks or fetches', async () => {
	const w = world({ bag: { 6: { id: 'iron_pickaxe' } }, stands: [] });
	const result = await w.run('fire_resistance');
	assert.deepEqual([result.state, result.reasonCode], ['FAILED', 'NO_INGREDIENT'], JSON.stringify(result));
	for (const word of ['nether wart', 'magma cream', 'blaze powder', 'brewing stand', 'glass bottle']) assert.match(result.message, new RegExp(word));
	assert.deepEqual(w.state.calls, []);
	assert.deepEqual(w.state.fetched, []);
	const nether = world({ bag: { ...makings, 5: { id: 'brewing_stand' }, 6: { id: 'glass_bottle', n: 3 } }, stands: [], dimension: 'minecraft:the_nether' });
	assert.match((await nether.run('fire_resistance')).message, /No way to get water/);
	assert.deepEqual(nether.state.calls, []);
});

test('an empty stand in view that lacks what cannot be got is left empty', async () => {
	for (const [bag, word] of [[{ ...waters, 11: { id: 'magma_cream' } }, 'nether wart'], [{ ...waters, 10: { id: 'nether_wart' }, 11: { id: 'magma_cream' } }, 'blaze powder']]) {
		const w = world({ bag });
		const result = await w.run('fire_resistance');
		assert.equal(result.reasonCode, 'NO_INGREDIENT', JSON.stringify(result));
		assert.match(result.message, new RegExp(word));
		assert.deepEqual(w.state.stand, EMPTY);
		assert.equal(has(w.state, 'water'), 3);
	}
	// The fire of a stand still burning needs no powder.
	const lit = world({ bag: { ...waters, 10: { id: 'nether_wart' }, 11: { id: 'magma_cream' } }, fuel: 5 });
	assert.equal((await lit.run('fire_resistance')).reasonCode, 'BREWED');
});

test('danger in the middle leaves the bottles in the stand and says where; asked again it goes on with them', async () => {
	let waits = 0;
	const w = world({ bag: { ...makings, ...waters, 5: { id: 'brewing_stand' }, 6: { id: 'iron_pickaxe' } }, stands: [], blocks: [{ x: 1, y: 63, z: 0, blockId: 'minecraft:stone' }, { x: 2, y: 63, z: 0, blockId: 'minecraft:stone' }, { x: 0, y: 63, z: 0, blockId: 'minecraft:stone' }],
		onAct: (type, _args, state) => { if (type === 'wait' && ++waits === 14) { state.stop = true; return { state: 'INTERRUPTED', reasonCode: 'DANGER' }; } return null; } });
	const first = await w.run('fire_resistance');
	assert.deepEqual([first.state, first.reasonCode], ['INTERRUPTED', 'DANGER'], JSON.stringify(first));
	assert.match(first.message, /3 x Awkward Potion in the brewing stand at/);
	assert.equal(w.state.open, false);
	assert.deepEqual(w.placed, [], 'a stand with potions in it is not up for breaking');
	w.state.stop = false;
	const again = await w.run('fire_resistance');
	assert.equal(again.reasonCode, 'BREWED', JSON.stringify(again));
	assert.equal(has(w.state, 'fire_resistance'), 3);
	assert.equal(w.state.bag.get(10).n, 1, 'one wart in all');
});

test('an order stopped before it has read the stand still remembers the bottles in it', async () => {
	for (const second of ['a mob', 'too short', 'the screen stays shut']) {
		let waits = 0, mob = false, shut = false;
		const w = world({ bag: { ...makings, ...waters }, onAct: (type, _args, state) => {
			if (type === 'wait' && ++waits === 14 || mob && type === 'interact_block') { state.stop = true; return { state: 'INTERRUPTED', reasonCode: 'DANGER' }; }
			return shut && type === 'interact_block' ? { state: 'FAILED', reasonCode: 'NO_CHANGE' } : null;
		} });
		assert.equal((await w.run('fire_resistance')).reasonCode, 'DANGER');
		w.state.stop = false;
		mob = second === 'a mob'; shut = second === 'the screen stays shut';
		const between = await w.run('fire_resistance', 3, {}, second === 'too short' ? 0 : undefined);
		assert.notEqual(between.state, 'SUCCEEDED', second);
		assert.equal(w.brewing.length, 1, second);
		w.state.stop = mob = shut = false;
		const third = await w.run('fire_resistance');
		assert.equal(third.reasonCode, 'BREWED', `${second}: ${JSON.stringify(third)}`);
		assert.equal(has(w.state, 'fire_resistance'), 3);
		assert.deepEqual(w.brewing, []);
	}
});

test('a stand somebody uses while the bot fetches is left alone, and our bottles somebody took are forgotten', async () => {
	const used = world({ bag: { ...makings, 1: { id: 'glass_bottle', n: 3 } }, water: [{ x: 6, y: 63, z: 0 }], onAct: (type, _args, state) => { if (type === 'use_item') state.stand[0] = potion('swiftness'); return null; } });
	const busy = await used.run('fire_resistance');
	assert.equal(busy.reasonCode, 'STAND_BUSY', JSON.stringify(busy));
	assert.deepEqual(used.state.stand, [potion('swiftness'), null, null, null, null]);
	const gone = world({ bag: { ...makings, ...waters } });
	gone.brewing.push({ x: 3, y: 64, z: 0, dimension: 'minecraft:overworld', worldId: null, slots: [0, 1, 2], kinds: ['awkward'] });
	assert.equal((await gone.run('fire_resistance')).reasonCode, 'BREWED');
	assert.deepEqual(gone.brewing, []);
});

test('bottles taken out of the stand during a trip are not said to be in it', async () => {
	const w = world({ bag: { 11: { id: 'magma_cream' }, 12: { id: 'blaze_rod' } }, inside: [potion('awkward'), potion('awkward'), potion('awkward'), null, null], obtain: (_item, _count, state) => { state.stand = [...EMPTY]; return null; } });
	w.brewing.push({ x: 3, y: 64, z: 0, dimension: 'minecraft:overworld', worldId: null, slots: [0, 1, 2], kinds: ['awkward'] });
	const result = await w.run('fire_resistance');
	assert.deepEqual(w.state.fetched, ['blaze_powder']);
	assert.match(result.message, /is empty/, JSON.stringify(result));
	assert.doesNotMatch(result.message, /ask again/);
	assert.deepEqual(w.brewing, []);
});

test('somebody else\'s brew is left alone', async () => {
	for (const inside of [[potion('swiftness'), null, null, null, null], [null, null, null, { id: 'sugar' }, null], [potion('water'), potion('awkward'), null, null, null],
		[potion('fire_resistance'), potion('fire_resistance'), potion('fire_resistance'), null, null], [potion('awkward'), potion('awkward'), potion('awkward'), null, null], [potion('awkward'), null, null, { id: 'magma_cream' }, null]]) {
		const w = world({ bag: { ...makings, ...waters }, inside });
		const result = await w.run('fire_resistance');
		assert.equal(result.reasonCode, 'STAND_BUSY', JSON.stringify(result));
		assert.deepEqual(w.state.stand, inside);
		assert.equal(has(w.state, 'water'), 3);
	}
});

test('awkward potions held save a step, a long potion takes one more, and strength keeps powder for the fire', async () => {
	const short = world({ bag: { 11: { id: 'magma_cream' }, 12: { id: 'blaze_powder' }, 1: potion('awkward'), 2: potion('water') } });
	assert.equal((await short.run('fire_resistance', 1)).reasonCode, 'BREWED');
	assert.equal(has(short.state, 'water'), 1);
	const long = world({ bag: { ...makings, ...waters, 14: { id: 'redstone' } } });
	assert.equal((await long.run('long_fire_resistance')).reasonCode, 'BREWED');
	assert.equal(has(long.state, 'long_fire_resistance'), 3);
	const strong = world({ bag: { ...waters, 10: { id: 'nether_wart' }, 12: { id: 'blaze_powder' } } });
	assert.match((await strong.run('strength')).message, /missing 1 blaze powder/);
	assert.deepEqual(strong.state.stand, EMPTY);
});

test('a brew that never ends is no endless wait, and says where the bottles are', async () => {
	const w = world({ bag: { ...makings, ...waters }, brews: false });
	const result = await w.run('fire_resistance');
	assert.equal(result.reasonCode, 'NOT_BREWED', JSON.stringify(result));
	assert.match(result.message, /3 x Water Bottle in the brewing stand at 3,64,0/);
	assert.ok(w.state.clock < 60_000);
});

test('names, ways and screen slots', () => {
	assert.deepEqual(['fire resistance', 'Potion of Fire Resistance', 'extended swiftness', 'Healing II', 'water', 'luck'].map((name) => potionKind(name)), ['fire_resistance', 'fire_resistance', 'long_swiftness', 'strong_healing', null, null]);
	assert.deepEqual(brewWays('fire_resistance'), [{ stages: ['water', 'awkward', 'fire_resistance'], ingredients: ['nether_wart', 'magma_cream'] }]);
	assert.equal(potionName('strong_turtle_master'), 'Potion of the Turtle Master');
	assert.deepEqual([brewSlot(0), brewSlot(8), brewSlot(9), brewSlot(35)], [32, 40, 5, 31]);
});

test('a finished long potion in the bag is not taken for the plain one', async () => {
	const w = world({ bag: { 1: potion('long_fire_resistance'), 2: potion('long_fire_resistance'), 3: potion('long_fire_resistance'), 14: { id: 'redstone' }, 12: { id: 'blaze_powder' } } });
	const result = await w.run('long_fire_resistance');
	assert.equal(result.reasonCode, 'NO_INGREDIENT', JSON.stringify(result));
	assert.deepEqual(w.state.stand, EMPTY);
	assert.equal(has(w.state, 'long_fire_resistance'), 3);
	for (const [kind, line, want] of [['fire_resistance', 'Fire Resistance (03:00)', true], ['fire_resistance', 'Fire Resistance (08:00)', false], ['long_fire_resistance', 'Fire Resistance (08:00)', true], ['long_poison', 'Poison (01:30)', true], ['poison', 'Poison (00:45)', true],
		['strong_healing', 'Instant Health II', true], ['healing', 'Instant Health II', false], ['healing', 'Instant Health', true], ['strong_slowness', 'Slowness IV (00:20)', true], ['turtle_master', 'Slowness IV (00:20)', true], ['long_turtle_master', 'Slowness IV (00:40)', true], ['strong_turtle_master', 'Slowness VI (00:20)', true]])
		assert.equal(isKind(kind, [potionName(kind), line]), want, `${kind}: ${line}`);
});

test('filling bottles from deep in the bag leaves the sword in the hotbar and in hand', async () => {
	const gear = ['iron_sword', 'iron_pickaxe', 'iron_axe', 'iron_shovel', 'bow', 'shield', 'water_bucket', 'stone_axe'];
	for (const ninth of ['cobblestone', 'crossbow', null]) {
		const bag = { ...makings, 20: { id: 'glass_bottle', n: 3 }, ...Object.fromEntries(gear.map((id, slot) => [slot, { id }])), ...(ninth === null ? {} : { 8: { id: ninth } }) };
		const w = world({ bag, water: [{ x: 9, y: 63, z: 0 }] });
		const result = await w.run('fire_resistance');
		assert.equal(result.reasonCode, 'BREWED', JSON.stringify(result));
		for (const [slot, id] of gear.entries()) assert.equal(w.state.bag.get(slot)?.id, id, `${ninth}: slot ${slot}`);
		assert.equal(w.state.selected, 0, String(ninth));
	}
});
