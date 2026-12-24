import assert from 'node:assert/strict';
import test from 'node:test';
import { adaptObservation } from '../src/observation-adapter.mjs';
import { anvilSlot, mends, piecesFor } from '../src/anvil-run.mjs';
import { runAnvil } from './helpers/checked-body.mjs';

const mc = (id) => `minecraft:${id}`;
const ARMOUR = ['head', 'chest', 'legs', 'feet'];
const DEFAULT = (id) => id.split('_').map((word) => word[0].toUpperCase() + word.slice(1)).join(' ');

/**
 * A fake world with the anvil's own rules, as the game's code has them (AnvilMenu, 26.3): a piece of material mends a
 * quarter for one level, a second item adds its life and 12 in 100 for two, a new name costs one, no name typed in takes
 * the old one off, work done before adds to the price, 40 or more gives nothing, and the result needs its levels.
 * bag: slot -> { id, n, worn, max, ench, name, prior }.
 */
function world({ bag, worn = {}, level = 10, anvils = [{ x: 3, y: 64, z: 0 }], onAct = null, chip = null, blocks = [] }) {
	const fill = (row) => ({ n: 1, ...(/_(pickaxe|sword|chestplate)$/.test(row.id) ? { max: 250, worn: 0 } : {}), ...row });
	const state = { at: { x: 0.5, y: 64, z: 0.5 }, bag: new Map(Object.entries(bag).map(([slot, row]) => [Number(slot), fill(row)])), worn: Object.fromEntries(Object.entries(worn).map(([slot, row]) => [slot, fill(row)])), level,
		anvils: anvils.map((t) => ({ id: 'anvil', ...t })), open: null, on: [null, null], typed: null, stateId: 1, stop: false, calls: [], fetched: [] };
	const named = (row) => row.name ?? DEFAULT(row.id);
	const print = (row) => (row ? JSON.stringify([row.id, row.worn, row.name, row.ench]) : 'empty');
	const add = (row) => {
		const same = [...state.bag.values()].find((one) => one.max === undefined && print(one) === print(row));
		if (same) { same.n += row.n; return true; }
		for (let slot = 0; slot < 36; slot++) if (!state.bag.has(slot)) { state.bag.set(slot, row); return true; }
		return false;
	};
	const made = () => {
		const [item, other] = state.on;
		if (item === null) return { cost: 0, out: null };
		const out = { ...item };
		let cost = 0, uses = 0;
		if (other !== null) {
			if (item.max && mends(item.id, other.id)) {
				for (; out.worn > 0 && uses < other.n; uses++) { out.worn -= Math.min(out.worn, Math.floor(out.max / 4)); cost += 1; }
				if (uses === 0) return { cost: 0, out: null };
			} else if (item.max && other.id === item.id) {
				const left = item.max - item.worn + other.max - other.worn + Math.floor(item.max * 12 / 100), now = Math.max(0, item.max - left);
				if (now < item.worn) { out.worn = now; cost += 2; }
				if (other.ench) { out.ench = [...new Set([...(item.ench ?? []), ...other.ench])]; cost += 1; }
			} else return { cost: 0, out: null };
		}
		let naming = 0;
		if (!state.typed) { if (item.name !== undefined) { naming = 1; delete out.name; } }
		else if (state.typed !== named(item)) { naming = 1; out.name = state.typed; }
		if (cost + naming === 0) return { cost: 0, out: null };
		let total = cost + naming + (item.prior ?? 0) + (other?.prior ?? 0);
		if (cost === 0 && total >= 40) total = 39;
		return { cost: total, out: total >= 40 ? null : out, uses };
	};
	const ok = (reasonCode = 'ACTION_COMPLETED') => ({ state: 'SUCCEEDED', reasonCode });
	const no = (reasonCode) => ({ state: 'FAILED', reasonCode });
	const slotOf = (n) => (n >= 30 ? n - 30 : n + 6);
	const row = (slot, item) => ({ slot, itemId: mc(item?.id ?? 'air'), count: item?.n ?? 0, fingerprint: print(item), tooltip: item ? [named(item), ...(item.ench ?? []), ''] : [] });
	const seenRow = (slot, item) => ({ slot, itemId: mc(item.id), count: item.n, ...(item.max ? { damage: item.worn, maxDamage: item.max } : {}) });
	const body = {
		observe: async () => adaptObservation({ ready: true, view: { yaw: 0, pitch: 0 }, position: { ...state.at }, world: { dimension: 'minecraft:overworld', gameTime: 1000, dayTime: 1000, raining: false, thundering: false },
			player: { health: 20, foodLevel: 20, onGround: true }, entities: [], blocks: [...state.anvils.map(({ id, ...t }) => ({ ...t, blockId: mc(id) })), ...blocks],
			inventory: { selectedSlot: 0, items: [...ARMOUR.filter((slot) => state.worn[slot]).map((slot) => seenRow(slot, state.worn[slot])), ...[...state.bag].map(([slot, item]) => seenRow(slot === 0 ? 'mainhand' : slot, item))] } }),
		menu: async () => {
			if (state.open === null) return { menu: { menuId: 'minecraft:inventory', containerId: 0, stateId: state.stateId, slotCount: 46, details: {} }, entries: [] };
			const { cost, out } = made();
			return { menu: { menuId: 'minecraft:anvil', containerId: 5, stateId: state.stateId, slotCount: 39, details: { levelCost: cost, canTakeResult: out !== null && state.level >= cost } }, entries: [row(0, state.on[0]), row(1, state.on[1]), row(2, out)] };
		},
		blocksNear: async () => [],
		closeMenu: async (args) => { assert.equal(args.stateId, state.stateId); for (const item of state.on) if (item) add(item); state.on = [null, null]; state.open = null; state.typed = null; state.stateId += 1; return ok('MENU_CLOSED'); },
		act: async (type, args) => {
			state.calls.push(type);
			const forced = onAct?.(type, args, state);
			if (forced) return forced;
			if (type === 'navigate_to' || type === 'travel_to') { state.at = { x: args.x - 1.5, y: args.y, z: args.z }; return ok(); }
			if (type === 'place_block') { const [slot, item] = [...state.bag].find(([, one]) => mc(one.id) === args.itemId); state.anvils.push({ id: item.id, x: args.x, y: args.y, z: args.z }); state.bag.delete(slot); return ok(); }
			if (type === 'interact_block') { assert.ok(state.anvils.some((t) => t.x === args.x && t.z === args.z), 'only an anvil is used'); state.open = { x: args.x, z: args.z }; return ok(); }
			assert.equal(args.stateId, state.stateId, 'the screen changed since it was read');
			state.stateId += 1;
			if (type === 'menu_click' && state.open === null) { const slot = ARMOUR[args.slot - 5], item = state.worn[slot]; delete state.worn[slot]; add(item); return ok(); }
			if (type === 'anvil_rename') { assert.ok(state.open); if (args.name === state.typed) return no('ANVIL_NAME_REJECTED'); state.typed = args.name; return ok('ANVIL_NAME_SET'); }
			if (type === 'menu_transfer') {
				if (args.sourceSlot === 2) {
					const { cost, out, uses } = made();
					if (out === null || state.level < cost) return no('SOURCE_LOCKED');
					if (state.bag.has(slotOf(args.destinationSlot))) return no('DESTINATION_REJECTED');
					state.level -= cost;
					const other = state.on[1];
					state.on = [null, other !== null && uses > 0 && other.n > uses ? { ...other, n: other.n - uses } : null];
					state.typed = null;
					state.bag.set(slotOf(args.destinationSlot), { ...out, prior: (out.prior ?? 0) * 2 + 1 });
					if (chip !== null) {
						const cell = state.anvils.findIndex((t) => t.x === state.open.x && t.z === state.open.z);
						if (chip === 'gone') { state.anvils.splice(cell, 1); for (const item of state.on) if (item) add(item); state.on = [null, null]; state.open = null; } else state.anvils[cell].id = chip;
					}
					return ok();
				}
				if (args.sourceSlot < 2) { const item = state.on[args.sourceSlot]; if (state.bag.has(slotOf(args.destinationSlot))) return no('DESTINATION_REJECTED'); state.on[args.sourceSlot] = null; state.bag.set(slotOf(args.destinationSlot), item); return ok(); }
				const slot = slotOf(args.sourceSlot), item = state.bag.get(slot), there = state.on[args.destinationSlot];
				if (item === undefined || mc(item.id) !== args.expectedItemId || item.n < args.count) return no('SOURCE_MISMATCH');
				if (there && there.id !== item.id) return no('DESTINATION_REJECTED');
				state.on[args.destinationSlot] = { ...item, n: (there?.n ?? 0) + args.count };
				if (item.n === args.count) state.bag.delete(slot); else item.n -= args.count;
				return ok();
			}
			throw new Error(`unexpected ${type}`);
		},
		wearAgain: async (args) => { const item = state.bag.get(args.sourceSlot); state.bag.delete(args.sourceSlot); state.worn[args.targetSlot] = item; return ok(); },
		interrupted: () => state.stop, stopped: () => false, forkStop: () => null, note: () => {},
	};
	const placed = [];
	const fetch = async (item) => {
		state.fetched.push(item);
		for (const station of placed.splice(0)) { const cell = state.anvils.findIndex((t) => t.x === station.x && t.z === station.z); assert.equal(state.anvils[cell].id, station.kind, 'broken as the block it is now'); add({ id: station.kind, n: 1 }); state.anvils.splice(cell, 1); }
		return ok('OBTAINED');
	};
	const names = async () => { assert.equal(state.open, null, 'the bag is read on its own screen'); return new Map([...state.bag].map(([slot, item]) => [slot, row(slot, item).tooltip])); };
	const before = () => JSON.stringify([[...state.bag].sort(([a], [b]) => a - b), state.worn, state.level]);
	return { state, placed, before, run: (item, anvil = {}, timeoutMs = 60_000) => runAnvil({ item, anvil, timeoutMs }, body, { obtain: fetch, placed, level: async () => state.level, names }) };
}
const held = (state, id) => [...state.bag.values()].filter((row) => row.id === id).reduce((n, row) => n + row.n, 0);
const shut = (state) => { assert.equal(state.open, null, 'no screen left open'); assert.deepEqual(state.on, [null, null], 'nothing left on the anvil'); };
const pick = { id: 'iron_pickaxe', worn: 180, ench: ['Efficiency II'], name: 'Old Faithful' };

test('asked without what may be spent it tells the price and spends nothing', async () => {
	for (const [anvil, want] of [[{}, /costs 3 experience level\(s\) and 3 iron ingot; the bot has 10 level\(s\)\. Ask again with levels:3 and with:iron_ingot/], [{ levels: 9 }, /with:iron_ingot/], [{ with: 'iron_ingot' }, /levels:3/],
		[{ name: 'Rocky' }, /naming the iron_pickaxe costs 1 experience level\(s\);/], [{ with: 'iron_ingot', name: 'Rocky' }, /costs 4 experience/]]) {
		const w = world({ bag: { 4: pick, 12: { id: 'iron_ingot', n: 9 } } }), before = w.before();
		const result = await w.run('pickaxe', anvil);
		assert.deepEqual([result.state, result.reasonCode], ['SUCCEEDED', 'ANVIL_PRICE'], JSON.stringify(result));
		assert.match(result.message, want);
		assert.equal(w.before(), before, 'everything as it was');
		shut(w.state);
	}
});

test('told what to spend it repairs, keeps name and enchantments, and puts the item back in its slot', async () => {
	const w = world({ bag: { 0: { id: 'iron_sword' }, 4: pick, 12: { id: 'iron_ingot', n: 2 }, 20: { id: 'iron_ingot', n: 7, name: 'x' } } });
	const result = await w.run('iron_pickaxe', { with: 'iron_ingot', levels: 5 });
	assert.equal(result.reasonCode, 'ANVIL_DONE', JSON.stringify(result));
	assert.deepEqual(result.price, { levels: 3, iron_ingot: 3 });
	const after = w.state.bag.get(4);
	assert.deepEqual([after.worn, after.name, after.ench], [0, 'Old Faithful', ['Efficiency II']]);
	assert.deepEqual([w.state.level, held(w.state, 'iron_ingot')], [7, 6]);
	shut(w.state);
});

test('short of levels or material it says the price first, before any walk, and spends nothing', async () => {
	const ingots = { id: 'iron_ingot', n: 9 };
	for (const [over, anvil, code, want] of [
		[{ level: 2 }, { with: 'iron_ingot', levels: 9 }, 'TOO_FEW_LEVELS', /at least 3 experience level\(s\) and 3 iron ingot; the bot has 2/],
		[{}, { with: 'iron_ingot', levels: 2 }, 'OVER_PRICE', /at least 3 .*over the 2 allowed/],
		[{}, { with: 'iron_ingot', name: 'Rocky', levels: 3 }, 'OVER_PRICE', /at least 4 .*over the 3 allowed/],
		[{ level: 3 }, { with: 'iron_ingot', name: 'Rocky', levels: 9 }, 'TOO_FEW_LEVELS', /at least 4 .*the bot has 3/],
		[{ n: 2 }, { with: 'iron_ingot', levels: 9 }, 'NO_MATERIAL', /180 of 250 worn\. A full repair takes 3 iron ingot and at least 3 .*held: 2 iron ingot\. count:2/],
		[{ n: 0 }, {}, 'NO_MATERIAL', /takes 3 iron ingot and at least 3 experience level\(s\), or another iron_pickaxe and at least 2; none is held/],
		[{ n: 0 }, { with: 'iron_pickaxe', levels: 9 }, 'NO_MATERIAL', /another iron_pickaxe/],
		[{}, { with: 'diamond', levels: 9 }, 'NOT_REPAIRABLE', /diamond does not mend the iron_pickaxe: iron ingot or another iron_pickaxe does/],
		[{ anvils: [] }, { with: 'iron_ingot', levels: 9 }, 'NO_ANVIL', /31 iron ingots; held: 9.*at least 3 experience level\(s\) and 3 iron ingot/],
		[{ worn: 0 }, { with: 'iron_ingot', levels: 9 }, 'NOT_WORN', /no wear/], [{ gone: true }, {}, 'ITEM_NOT_HELD', /No pickaxe/]]) {
		const w = world({ bag: { ...(over.gone ? {} : { 4: { ...pick, worn: over.worn ?? 180 } }), ...(over.n === 0 ? {} : { 12: { ...ingots, n: over.n ?? 9 } }) }, level: over.level ?? 10, ...(over.anvils ? { anvils: over.anvils } : {}) }), before = w.before();
		const result = await w.run('pickaxe', anvil);
		assert.deepEqual([result.state, result.reasonCode], ['FAILED', code], JSON.stringify(result));
		assert.match(result.message, want);
		assert.equal(w.before(), before);
		assert.deepEqual(w.state.calls, [], 'said before the first step');
	}
});

test('a price the screen shows higher than allowed, than held, or past the limit is said and not paid', async () => {
	for (const [prior, level, code, want] of [[4, 30, 'OVER_PRICE', /costs 7 .*over the 5 allowed/], [2, 4, 'TOO_FEW_LEVELS', /costs 5 .*the bot has 4/], [40, 99, 'TOO_EXPENSIVE', /43 experience levels/]]) {
		const w = world({ bag: { 4: { ...pick, prior }, 12: { id: 'iron_ingot', n: 9 } }, level }), before = w.before();
		const result = await w.run('iron_pickaxe', { with: 'iron_ingot', levels: 5 });
		assert.equal(result.reasonCode, code, JSON.stringify(result));
		assert.match(result.message, want);
		assert.equal(w.before(), before);
		shut(w.state);
	}
});

test('count caps the pieces, and a second item goes in instead: the plain worn one, never the enchanted one', async () => {
	const part = world({ bag: { 4: pick, 12: { id: 'iron_ingot', n: 9 } } });
	assert.match((await part.run('iron_pickaxe', { with: 'iron_ingot', count: 1, levels: 5 })).message, /not fully: that takes 3/);
	assert.deepEqual([part.state.bag.get(4).worn, held(part.state, 'iron_ingot'), part.state.level], [118, 8, 9]);
	const joined = world({ bag: { 2: { id: 'iron_pickaxe', worn: 100 }, 3: { id: 'iron_pickaxe', worn: 200, ench: ['Fortune I'] }, 4: pick, 5: { id: 'iron_pickaxe' }, 12: { id: 'iron_ingot', n: 9 } } });
	const result = await joined.run('iron_pickaxe', { with: 'iron_pickaxe', levels: 5 });
	assert.equal(result.reasonCode, 'ANVIL_DONE', JSON.stringify(result));
	assert.deepEqual([...joined.state.bag.keys()].sort((a, b) => a - b), [3, 4, 5, 12]);
	const kept = [...joined.state.bag.values()].filter((row) => row.id === 'iron_pickaxe');
	assert.equal(kept.filter((row) => row.ench).length, 2, 'both enchanted ones are there');
	assert.equal(held(joined.state, 'iron_ingot'), 9);
});

test('names one tag off a stack, and an item that has the name already costs nothing', async () => {
	const w = world({ bag: { 4: { id: 'name_tag', n: 3 } } });
	const result = await w.run('name_tag', { name: 'Rex', levels: 1 });
	assert.equal(result.reasonCode, 'ANVIL_DONE', JSON.stringify(result));
	assert.deepEqual([...w.state.bag.values()].map((row) => [row.n, row.name]).sort(), [[1, 'Rex'], [2, undefined]]);
	assert.equal(w.state.level, 9);
	const same = world({ bag: { 4: pick } });
	assert.deepEqual([(await same.run('iron_pickaxe', { name: 'Old Faithful', levels: 5 })).reasonCode, same.state.level, same.state.calls.length], ['ALREADY_NAMED', 10, 0]);
	const both = world({ bag: { 4: pick, 12: { id: 'iron_ingot', n: 9 } } });
	assert.equal((await both.run('iron_pickaxe', { name: 'Old Faithful', with: 'iron_ingot', levels: 3 })).reasonCode, 'ANVIL_DONE', 'the same name adds no level');
});

test('worn armour comes off, is mended and goes on again; asked for the price only, it goes on again too', async () => {
	for (const anvil of [{ with: 'iron_ingot', levels: 5 }, {}]) {
		const w = world({ bag: { 6: { id: 'iron_chestplate' }, 12: { id: 'iron_ingot', n: 9 } }, worn: { chest: { id: 'iron_chestplate', worn: 100, name: 'Mine' } } });
		const result = await w.run('chestplate', anvil);
		assert.equal(result.reasonCode, anvil.with ? 'ANVIL_DONE' : 'ANVIL_PRICE', JSON.stringify(result));
		assert.deepEqual([w.state.worn.chest?.name, w.state.worn.chest?.worn], ['Mine', anvil.with ? 0 : 100]);
		assert.equal(w.state.bag.has(6), true);
		shut(w.state);
	}
});

test('its own anvil comes along again as what it is after the use, and a broken one is said', async () => {
	const ground = [{ x: 1, y: 63, z: 0, blockId: 'minecraft:stone' }, { x: 2, y: 63, z: 0, blockId: 'minecraft:stone' }, { x: 0, y: 63, z: 0, blockId: 'minecraft:stone' }];
	for (const [kind, chip, want] of [['anvil', 'chipped_anvil', 'chipped_anvil'], ['damaged_anvil', null, 'damaged_anvil'], ['damaged_anvil', 'gone', null]]) {
		const w = world({ bag: { 4: pick, 12: { id: 'iron_ingot', n: 9 }, 13: { id: kind } }, anvils: [], blocks: ground, chip });
		const result = await w.run('iron_pickaxe', { with: 'iron_ingot', levels: 5 });
		assert.equal(result.reasonCode, 'ANVIL_DONE', JSON.stringify(result));
		assert.equal(w.state.bag.get(4).worn, 0);
		assert.deepEqual(w.placed, []);
		assert.equal(/The anvil broke/.test(result.message), want === null);
		if (want !== null) assert.equal(held(w.state, want), 1);
		assert.equal(held(w.state, 'iron_ingot'), 6);
	}
});

test('danger at any point of the work leaves everything in the bag, paid for or not at all', async () => {
	for (const at of ['interact_block', 'menu_transfer', 'anvil_rename']) for (let n = 1; n <= 3; n++) {
		let seen = 0;
		const w = world({ bag: { 4: pick, 12: { id: 'iron_ingot', n: 9 } }, onAct: (type, args, state) => { if (type === at && ++seen === n) { state.stop = true; return { state: 'INTERRUPTED', reasonCode: 'DANGER' }; } return null; } });
		const result = await w.run('iron_pickaxe', { with: 'iron_ingot', levels: 5 });
		const paid = result.reasonCode === 'ANVIL_DONE';
		assert.deepEqual([w.state.level, held(w.state, 'iron_ingot'), w.state.on], paid ? [7, 6, [null, null]] : [10, 9, [null, null]], `${at} ${n}: ${JSON.stringify(result)}`);
		assert.deepEqual([...w.state.bag.values()].filter((row) => row.id === 'iron_pickaxe').map((row) => row.name), ['Old Faithful']);
	}
});

test('slots, materials and pieces', () => {
	assert.deepEqual([0, 8, 9, 35].map(anvilSlot), [30, 38, 3, 29]);
	assert.deepEqual([[250, 250], [1, 250], [62, 250], [63, 250], [1561, 1561]].map(([worn, max]) => piecesFor(worn, max)), [5, 1, 1, 2, 5]);
	for (const [item, material, want] of [['wooden_axe', 'oak_planks', true], ['shield', 'birch_planks', true], ['stone_axe', 'blackstone', true], ['chainmail_boots', 'iron_ingot', true], ['golden_hoe', 'gold_ingot', true], ['bow', 'stick', false], ['diamond_axe', 'iron_ingot', false], ['elytra', 'phantom_membrane', true]]) assert.equal(mends(item, material), want, item);
});
