import assert from 'node:assert/strict';
import test from 'node:test';
import { adaptObservation } from '../src/observation-adapter.mjs';
import { enchantmentsOf, screenSlot } from '../src/enchant-run.mjs';
import { runEnchant } from './helpers/checked-body.mjs';

const mc = (id) => `minecraft:${id}`;
const ARMOUR = ['head', 'chest', 'legs', 'feet'];

/**
 * A fake world with the enchanting screen's own rules: an enchanted item gets no offer, an offer needs its level and its
 * lapis, pressing takes both, and closing gives item and lapis back. bag: slot -> { id, n, ench }.
 */
function world({ bag, worn = {}, level = 10, costs = [3, 6, 8], tables = [{ x: 3, y: 64, z: 0 }], at = { x: 0.5, y: 64, z: 0.5 }, onAct = null, obtain = null, blocks = [], player = {}, time = 1000 }) {
	const state = { at: { ...at }, bag: new Map(Object.entries(bag).map(([slot, row]) => [Number(slot), { n: 1, ...row }])), worn: { ...worn }, level, tables: tables.map((t) => ({ ...t })), open: null, table: [null, null], stateId: 1, stop: false, calls: [], fetched: [] };
	const print = (row) => (row ? `${row.id}:${(row.ench ?? []).join()}` : 'empty');
	const add = (row) => {
		const same = [...state.bag.values()].find((one) => print(one) === print(row) && row.id === 'lapis_lazuli');
		if (same) { same.n += row.n; return true; }
		for (let slot = 0; slot < 36; slot++) if (!state.bag.has(slot)) { state.bag.set(slot, row); return true; }
		return false;
	};
	const ok = (reasonCode = 'ACTION_COMPLETED') => ({ state: 'SUCCEEDED', reasonCode });
	const no = (reasonCode) => ({ state: 'FAILED', reasonCode });
	const slotOf = (n) => (n < 2 ? null : n >= 29 ? n - 29 : n + 7);
	const row = (slot, item) => ({ slot, itemId: mc(item?.id ?? 'air'), count: item?.n ?? 0, fingerprint: print(item), tooltip: item ? [item.id, ...(item.ench ?? []), '', 'When in Main Hand:'] : [] });
	const body = {
		observe: async () => adaptObservation({ ready: true, view: { yaw: 0, pitch: 0 }, position: { ...state.at }, world: { dimension: 'minecraft:overworld', gameTime: time, dayTime: time, raining: false, thundering: false },
			player: { health: 20, foodLevel: 20, onGround: true, ...player }, entities: [], blocks: [...state.tables.map((t) => ({ ...t, blockId: mc('enchanting_table') })), ...blocks],
			inventory: { selectedSlot: 0, items: [...ARMOUR.filter((slot) => state.worn[slot]).map((slot) => ({ slot, itemId: mc(state.worn[slot].id), count: 1 })),
				...[...state.bag].map(([slot, item]) => ({ slot: slot === 0 ? 'mainhand' : slot, itemId: mc(item.id), count: item.n }))] } }),
		menu: async () => {
			if (state.open === null) return { menu: { menuId: 'minecraft:inventory', containerId: 0, stateId: state.stateId, slotCount: 46, details: {} }, entries: [] };
			const [item, lapis] = state.table;
			const offers = item !== null && (item.ench ?? []).length === 0 && !item.plain ? costs : [0, 0, 0];
			return { menu: { menuId: 'minecraft:enchantment', containerId: 5, stateId: state.stateId, slotCount: 38, details: { materialCount: lapis?.n ?? 0,
				options: offers.map((cost, i) => ({ buttonId: i, requiredLevel: cost, levelCost: i + 1, materialCost: i + 1, clueLevel: 1, clueEnchantmentId: mc('unbreaking'), enabled: cost > 0 && state.level >= cost && (lapis?.n ?? 0) >= i + 1 })) } },
			entries: [row(0, item), row(1, lapis)] };
		},
		blocksNear: async () => [],
		closeMenu: async (args) => {
			assert.equal(args.stateId, state.stateId);
			state.calls.push('menu_close');
			for (const item of state.table) if (item) add(item);
			state.table = [null, null]; state.open = null; state.stateId += 1;
			return ok('MENU_CLOSED');
		},
		act: async (type, args) => {
			state.calls.push(type);
			const forced = onAct?.(type, args, state);
			if (forced) return forced;
			if (type === 'navigate_to' || type === 'travel_to') { state.at = { x: args.x - 1.5, y: args.y, z: args.z }; return ok(); }
			if (type === 'place_block') { state.tables.push({ x: args.x, y: args.y, z: args.z }); for (const [slot, item] of state.bag) if (item.id === 'enchanting_table') state.bag.delete(slot); return ok(); }
			if (type === 'interact_block') {
				assert.equal(args.expectedItemId, mc(state.bag.get(0)?.id ?? 'air'));
				assert.ok(state.tables.some((t) => t.x === args.x && t.y === args.y && t.z === args.z), 'only a table is used');
				state.open = args; return ok();
			}
			assert.equal(args.stateId, state.stateId, 'the screen changed since it was read');
			state.stateId += 1;
			if (type === 'menu_click') { const slot = ARMOUR[args.slot - 5], item = state.worn[slot]; assert.equal(state.open, null); delete state.worn[slot]; add(item); return ok(); }
			if (type === 'menu_transfer') {
				if (args.sourceSlot < 2) { const item = state.table[args.sourceSlot]; if (state.bag.has(slotOf(args.destinationSlot))) return no('DESTINATION_REJECTED'); state.table[args.sourceSlot] = null; state.bag.set(slotOf(args.destinationSlot), item); return ok(); }
				const slot = slotOf(args.sourceSlot), item = state.bag.get(slot);
				if (item === undefined || mc(item.id) !== args.expectedItemId || item.n < args.count) return no('SOURCE_MISMATCH');
				const there = state.table[args.destinationSlot];
				state.table[args.destinationSlot] = { ...item, n: (there?.n ?? 0) + args.count };
				if (item.n === args.count) state.bag.delete(slot); else item.n -= args.count;
				return ok();
			}
			if (type === 'menu_button') {
				const [item, lapis] = state.table;
				if (state.level < costs[args.buttonId] || lapis.n < args.buttonId + 1) return no('MENU_BUTTON_REJECTED');
				state.level -= args.buttonId + 1; lapis.n -= args.buttonId + 1; if (lapis.n === 0) state.table[1] = null;
				item.ench = [`Efficiency ${'I'.repeat(args.buttonId + 1)}`]; if (item.id === 'book') item.id = 'enchanted_book';
				return ok('MENU_BUTTON_ACCEPTED');
			}
			throw new Error(`unexpected ${type}`);
		},
		// Put back on also once danger has latched, as the runtime does.
		wearAgain: async (args) => { const item = state.bag.get(args.sourceSlot); state.bag.delete(args.sourceSlot); state.worn[args.targetSlot] = item; return ok(); },
		interrupted: () => state.stop, stopped: () => false, forkStop: () => null, note: () => {},
	};
	const placed = [];
	const fetch = async (item, count) => {
		state.fetched.push(item);
		const forced = obtain?.(item, count, state, add, placed);
		if (forced) return forced;
		for (const station of placed.splice(0)) { state.tables = state.tables.filter((t) => t.x !== station.x || t.z !== station.z); add({ id: 'enchanting_table', n: 1 }); }
		return ok('OBTAINED');
	};
	return { state, run: (item, enchant = {}, timeoutMs = 60_000) => runEnchant({ item, enchant, timeoutMs }, body, { obtain: fetch, placed, level: async () => state.level }) };
}
const holds = (state, id) => [...state.bag.values()].filter((row) => row.id === id);
const nothingLeft = (state) => { assert.equal(state.open, null, 'no screen left open'); assert.deepEqual(state.table, [null, null], 'nothing left in the table'); };

test('enchants the pickaxe with the best offer, puts it back where it was and takes the spare lapis along', async () => {
	const w = world({ bag: { 0: { id: 'iron_sword' }, 4: { id: 'iron_pickaxe' }, 12: { id: 'lapis_lazuli', n: 9 } } });
	const result = await w.run('iron_pickaxe');
	assert.equal(result.reasonCode, 'ENCHANTED', JSON.stringify(result));
	assert.deepEqual(result.enchantments, ['Efficiency III']);
	assert.deepEqual(w.state.bag.get(4).ench, ['Efficiency III']);
	assert.equal(holds(w.state, 'lapis_lazuli')[0].n, 6);
	assert.equal(w.state.level, 7);
	nothingLeft(w.state);
});

test('levels caps what is spent, and too little lapis or level takes the offer below', async () => {
	for (const [over, enchant, want] of [[{}, { levels: 1 }, 'I'], [{ level: 7 }, {}, 'II'], [{ lapis: 1 }, {}, 'I']]) {
		const w = world({ bag: { 4: { id: 'iron_pickaxe' }, 5: { id: 'lapis_lazuli', n: over.lapis ?? 5 } }, level: over.level ?? 10 });
		const result = await w.run('pickaxe', enchant);
		assert.deepEqual(result.enchantments, [`Efficiency ${want}`], JSON.stringify(result));
		nothingLeft(w.state);
	}
});

test('a kind means the best one held, and an enchanted one gives way to the next', async () => {
	const w = world({ bag: { 1: { id: 'iron_pickaxe' }, 2: { id: 'diamond_pickaxe', ench: ['Fortune I'] }, 3: { id: 'stone_pickaxe' }, 5: { id: 'lapis_lazuli', n: 5 } } });
	const result = await w.run('pickaxe');
	assert.equal(result.item, 'iron_pickaxe', JSON.stringify(result));
	assert.deepEqual(w.state.bag.get(2).ench, ['Fortune I']);
	assert.equal(w.state.bag.get(3).ench, undefined);
	nothingLeft(w.state);
});

test('says why nothing was enchanted, spends nothing and leaves nothing in the table', async () => {
	const lapis = { 5: { id: 'lapis_lazuli', n: 5 } }, pick = { 4: { id: 'iron_pickaxe' } };
	for (const [name, options, enchant, code, opened] of [
		['no item', { bag: lapis }, {}, 'ITEM_NOT_HELD', false],
		['no level', { bag: { ...pick, ...lapis }, level: 0 }, {}, 'TOO_FEW_LEVELS', false],
		['too few levels', { bag: { ...pick, ...lapis }, level: 2 }, {}, 'TOO_FEW_LEVELS', true],
		['under the asked level', { bag: { ...pick, ...lapis }, level: 40 }, { minLevel: 30 }, 'OFFER_TOO_LOW', true],
		['already enchanted', { bag: { 4: { id: 'iron_pickaxe', ench: ['Unbreaking I'] }, ...lapis } }, {}, 'NOT_ENCHANTABLE', true],
		['no table', { bag: { ...pick, ...lapis }, tables: [] }, {}, 'NO_TABLE', false],
	]) {
		const w = world(options), level = w.state.level;
		const result = await w.run('iron_pickaxe', enchant);
		assert.deepEqual([result.state, result.reasonCode], ['FAILED', code], `${name}: ${JSON.stringify(result)}`);
		assert.equal(w.state.calls.includes('interact_block'), opened, name);
		assert.equal(w.state.calls.includes('menu_button'), false, name);
		assert.equal(w.state.level, level, name);
		assert.equal(holds(w.state, 'lapis_lazuli')[0].n, 5, name);
		nothingLeft(w.state);
	}
});

test('a carried table is set down, used and picked up again', async () => {
	const w = world({ bag: { 1: { id: 'enchanting_table' }, 4: { id: 'iron_pickaxe' }, 5: { id: 'lapis_lazuli', n: 3 } }, tables: [], blocks: [{ x: 1, y: 63, z: 0, blockId: 'minecraft:stone' }, { x: 2, y: 63, z: 0, blockId: 'minecraft:stone' }] });
	const result = await w.run('iron_pickaxe');
	assert.equal(result.reasonCode, 'ENCHANTED', JSON.stringify(result));
	assert.equal(holds(w.state, 'enchanting_table').length, 1);
	assert.equal(w.state.tables.length, 0);
});

test('fetches lapis when none is held, and hands back why when there is none to be had', async () => {
	const found = world({ bag: { 4: { id: 'iron_pickaxe' } }, obtain: (item, _n, _s, add) => { if (item === 'lapis_lazuli') { add({ id: item, n: 4 }); return { state: 'SUCCEEDED' }; } } });
	assert.equal((await found.run('iron_pickaxe')).reasonCode, 'ENCHANTED');
	assert.deepEqual(found.state.fetched, ['lapis_lazuli']);
	const none = world({ bag: { 4: { id: 'iron_pickaxe' } }, obtain: () => ({ state: 'INTERRUPTED', reasonCode: 'DANGER', message: 'a creeper' }) });
	const result = await none.run('iron_pickaxe');
	assert.deepEqual([result.state, result.reasonCode], ['INTERRUPTED', 'DANGER']);
	assert.match(result.message, /creeper/);
});

test('a pickaxe the lapis trip moved to another slot is still the one enchanted', async () => {
	const w = world({ bag: { 0: { id: 'iron_pickaxe' }, 1: { id: 'iron_sword' } }, obtain: (item, count, state, add) => {
		const [pick, sword] = [state.bag.get(0), state.bag.get(1)];
		state.bag.set(0, sword); state.bag.delete(1); state.bag.set(14, pick); add({ id: item, n: count });
		return { state: 'SUCCEEDED', reasonCode: 'OBTAINED' };
	} });
	const result = await w.run('iron_pickaxe');
	assert.equal(result.reasonCode, 'ENCHANTED', JSON.stringify(result));
	assert.deepEqual(w.state.bag.get(14).ench, ['Efficiency III']);
	assert.equal(w.state.bag.get(0).ench, undefined);
	nothingLeft(w.state);
});

test('worn armour comes off, is enchanted and is worn again, and also when the table has no offer for it', async () => {
	for (const ench of [undefined, ['Protection I']]) {
		const w = world({ bag: { 5: { id: 'lapis_lazuli', n: 5 } }, worn: { chest: { id: 'iron_chestplate', n: 1, ench } } });
		const result = await w.run('chestplate');
		assert.equal(result.reasonCode, ench ? 'NOT_ENCHANTABLE' : 'ENCHANTED', JSON.stringify(result));
		assert.deepEqual(w.state.worn.chest?.ench, ench ?? ['Efficiency III']);
		nothingLeft(w.state);
	}
});

test('worn armour stays on with danger near, and goes back on when danger lands during the order', async () => {
	const worn = { chest: { id: 'iron_chestplate', n: 1 } };
	const fire = world({ bag: { 5: { id: 'lapis_lazuli', n: 5 } }, worn, player: { onFire: true } });
	assert.equal((await fire.run('chestplate')).reasonCode, 'DANGER');
	assert.equal(fire.state.calls.includes('menu_click'), false);
	const late = world({ bag: { 5: { id: 'lapis_lazuli', n: 5 } }, worn, onAct: (type, _args, state) => { if (type === 'menu_transfer') { state.stop = true; return { state: 'INTERRUPTED', reasonCode: 'DANGER' }; } return null; } });
	const result = await late.run('chestplate');
	assert.equal(result.reasonCode, 'DANGER', JSON.stringify(result));
	assert.equal(late.state.worn.chest?.id, 'iron_chestplate');
	assert.doesNotMatch(result.message, /not worn/);
	nothingLeft(late.state);
});

test('the piece taken off is the one enchanted and worn again, not a spare in the bag', async () => {
	const w = world({ bag: { 0: { id: 'iron_chestplate', ench: ['Spare I'] }, 5: { id: 'lapis_lazuli', n: 5 } }, worn: { chest: { id: 'iron_chestplate', n: 1 } } });
	// The bag's own piece comes first by name; its enchantment makes the table refuse it, so the worn one is next.
	assert.equal((await w.run('chestplate')).reasonCode, 'ENCHANTED');
	assert.deepEqual(w.state.worn.chest.ench, ['Efficiency III']);
	assert.deepEqual(w.state.bag.get(0).ench, ['Spare I']);
});

test('a stopped order says where its own table stands', async () => {
	const w = world({ bag: { 1: { id: 'enchanting_table' }, 4: { id: 'iron_pickaxe' }, 5: { id: 'lapis_lazuli', n: 3 } }, tables: [], blocks: [{ x: 1, y: 63, z: 0, blockId: 'minecraft:stone' }, { x: 2, y: 63, z: 0, blockId: 'minecraft:stone' }, { x: 0, y: 63, z: 0, blockId: 'minecraft:stone' }],
		onAct: (type, _args, state) => { if (type === 'menu_transfer') { state.stop = true; return { state: 'INTERRUPTED', reasonCode: 'DANGER' }; } return null; } });
	const result = await w.run('iron_pickaxe'), [table] = w.state.tables;
	assert.equal(result.reasonCode, 'DANGER');
	assert.match(result.message, new RegExp(`still stands at ${table.x},${table.y},${table.z}`));
});

test('one book of a stack is enchanted and both come back', async () => {
	const w = world({ bag: { 4: { id: 'book', n: 3 }, 5: { id: 'lapis_lazuli', n: 5 } } });
	const result = await w.run('book');
	assert.equal(result.reasonCode, 'ENCHANTED', JSON.stringify(result));
	assert.equal(holds(w.state, 'book')[0].n, 2);
	assert.equal(holds(w.state, 'enchanted_book').length, 1);
	nothingLeft(w.state);
});

test('danger with the item in the table still shuts the screen, which gives everything back', async () => {
	for (const at of [1, 2]) {
		let seen = 0;
		const w = world({ bag: { 4: { id: 'iron_pickaxe' }, 5: { id: 'lapis_lazuli', n: 5 } }, onAct: (type, _args, state) => { if (type === 'menu_transfer' && ++seen === at + 1 || type === 'menu_button') { state.stop = true; return { state: 'INTERRUPTED', reasonCode: 'DANGER' }; } } });
		const result = await w.run('iron_pickaxe');
		assert.deepEqual([result.state, result.reasonCode], ['INTERRUPTED', 'DANGER'], JSON.stringify(result));
		assert.equal(holds(w.state, 'iron_pickaxe').length, 1);
		nothingLeft(w.state);
	}
});

test('a table it cannot reach or that is gone gives way to the next one', async () => {
	const w = world({ bag: { 4: { id: 'iron_pickaxe' }, 5: { id: 'lapis_lazuli', n: 5 } }, tables: [{ x: 9, y: 64, z: 0 }, { x: 14, y: 64, z: 0 }],
		onAct: (type, args) => (type === 'navigate_to' && Math.floor(args.x) === 9 ? { state: 'FAILED', reasonCode: 'NO_ROUTE' } : null) });
	const result = await w.run('iron_pickaxe', { x: 0, y: 64, z: 2 });
	assert.equal(result.reasonCode, 'ENCHANTED', JSON.stringify(result));
	assert.equal(w.state.calls.filter((type) => type === 'interact_block').length, 1);
});

test('no walk over open ground at night, and none in danger', async () => {
	const lapis = { 4: { id: 'iron_pickaxe' }, 5: { id: 'lapis_lazuli', n: 5 } };
	const night = world({ bag: lapis, tables: [{ x: 30, y: 64, z: 0 }], time: 15_000, player: { skyOpen: true, armor: 0 } });
	assert.equal((await night.run('iron_pickaxe')).reasonCode, 'NIGHT');
	const fire = world({ bag: lapis, player: { onFire: true } });
	assert.equal((await fire.run('iron_pickaxe')).reasonCode, 'DANGER');
	assert.equal(fire.state.calls.includes('interact_block'), false);
});

test('screen slots and tooltips', () => {
	assert.deepEqual([screenSlot(0), screenSlot(8), screenSlot(9), screenSlot(35)], [29, 37, 2, 28]);
	assert.deepEqual(enchantmentsOf({ tooltip: ['Iron Pickaxe', 'Efficiency II', 'Unbreaking I', '', 'When in Main Hand:'] }), ['Efficiency II', 'Unbreaking I']);
	assert.deepEqual(enchantmentsOf({ tooltip: ['Iron Pickaxe', '', 'When in Main Hand:'] }), []);
});
