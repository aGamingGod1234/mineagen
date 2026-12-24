import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import test from 'node:test';
import { adaptObservation } from '../src/observation-adapter.mjs';
import { bagSlots, chestLedger, spareStacks, tidyMoves } from '../src/chest-orders.mjs';
import { runChest } from './helpers/checked-body.mjs';

const mc = (id) => `minecraft:${id}`;
const LIMIT = { ender_pearl: 16, iron_pickaxe: 1, bucket: 16, white_bed: 1, shield: 1, iron_sword: 1 };
const max = (id) => LIMIT[id] ?? 64;
const print = (id) => `print-${id}`;
const sum = (slots, id) => slots.reduce((n, row) => n + (row?.id === id ? row.count : 0), 0);

/**
 * A fake home on the chest screen's own rules: a shift click fills part stacks, then free slots (the bag from the hotbar's
 * end back), and leaves what does not fit; an exact transfer moves its count or nothing. Every change moves the screen's number.
 */
function home({ bag = [], chests = [], at = { x: 0.5, y: 64, z: 0.5 }, onAct = null, seen = [], entities = [], inView = () => true, world = {}, says = true }) {
	const slots = new Array(36).fill(null);
	bag.forEach((row, i) => { if (row) slots[i] = { id: row[0], count: row[1] }; });
	const boxes = chests.map((row) => ({ block: 'chest', size: 27, ...row, slots: Array.from({ length: row.size ?? 27 }, (_, i) => (row.holds?.[i] ? { id: row.holds[i][0], count: row.holds[i][1] } : null)) }));
	const state = { at: { ...at }, open: null, stateId: 5, stop: false, calls: [], opened: [] };
	const ok = (reasonCode = 'ACTION_COMPLETED', message) => ({ state: 'SUCCEEDED', reasonCode, ...(message ? { message } : {}) });
	const screen = (index) => { const box = state.open; if (index < box.size) return [box.slots, index]; const i = index - box.size; return [slots, i < 27 ? i + 9 : i - 27]; };
	const pour = (row, into, order) => {
		const before = row.count;
		for (const free of [false, true]) for (const i of order) {
			if (row.count === 0) break;
			if (free ? into[i] !== null : into[i]?.id !== row.id || into[i].count >= max(row.id)) continue;
			const n = Math.min(row.count, max(row.id) - (into[i]?.count ?? 0));
			into[i] = { id: row.id, count: (into[i]?.count ?? 0) + n };
			row.count -= n;
		}
		return before !== row.count;
	};
	const body = {
		observe: async () => ({ seenResources: seen, ...adaptObservation({ ready: true, view: { yaw: 0, pitch: 0 }, position: { ...state.at }, ...(Object.keys(world).length > 0 ? { world } : {}), player: { health: 20 }, entities,
			blocks: [], nearbyContainers: boxes.filter((box) => inView(box, state)).map((box) => ({ x: box.x, y: box.y, z: box.z, blockId: mc(box.block), distance: 1, withinInteractionRange: true, capabilities: [] })),
			inventory: { selectedSlot: 0, selectedItem: slots[0] ? mc(slots[0].id) : 'minecraft:air', items: slots.flatMap((row, slot) => (row === null ? [] : [{ itemId: mc(row.id), count: row.count, maxStackSize: max(row.id), fingerprint: print(row.id), slot: slot === 0 ? 'mainhand' : slot }])) } }) }),
		act: async (type, args) => {
			state.calls.push([type, args]);
			const forced = onAct?.(type, args, state, boxes);
			if (forced) return forced;
			if (type === 'navigate_to' || type === 'travel_to') { state.at = { x: args.x + 1, y: args.y, z: args.z }; return ok(); }
			if (type === 'interact_block') { state.open = boxes.find((box) => box.x === args.x && box.y === args.y && box.z === args.z); state.opened.push(`${args.x},${args.y},${args.z}`); return ok(); }
			assert.ok(state.open, `${type} with no chest open`);
			if (type === 'menu_click') {
				if (args.stateId !== state.stateId) return { state: 'FAILED', reasonCode: 'MENU_STATE_CHANGED' };
				const [side, i] = screen(args.slot);
				if (side[i] === null || mc(side[i].id) !== args.expectedItemId || side[i].count !== args.expectedCount) return { state: 'FAILED', reasonCode: 'SOURCE_MISMATCH' };
				const into = side === slots ? state.open.slots : slots;
				const order = side === slots ? [...into.keys()] : [8, 7, 6, 5, 4, 3, 2, 1, 0, ...Array.from({ length: 27 }, (_, n) => 35 - n)];
				const changed = pour(side[i], into, order);
				if (side[i].count === 0) side[i] = null;
				state.stateId += 3;
				return ok(changed ? 'MENU_INPUT_APPLIED' : 'MENU_INPUT_NO_CHANGE', says ? `Vanilla QUICK_MOVE input applied once; containerId=4, stateId=${state.stateId}` : undefined);
			}
			if (type === 'menu_transfer') {
				const [a, i] = screen(args.sourceSlot), [b, j] = screen(args.destinationSlot);
				assert.equal(mc(a[i].id), args.expectedItemId);
				if (a[i].count < args.count || b[j] !== null && (b[j].id !== a[i].id || b[j].count + args.count > max(b[j].id))) return { state: 'FAILED', reasonCode: 'DESTINATION_REJECTED' };
				b[j] = { id: a[i].id, count: (b[j]?.count ?? 0) + args.count };
				a[i].count -= args.count;
				if (a[i].count === 0) a[i] = null;
				state.stateId += 4;
				return ok('TRANSACTION_CONFIRMED');
			}
			throw new Error(`unexpected ${type}`);
		},
		closeMenu: async (args) => { state.calls.push(['menu_close', args]); assert.equal(args.stateId, state.stateId); state.open = null; return ok('MENU_CLOSED'); },
		menu: async () => (state.open === null ? { menu: { menuId: 'minecraft:inventory', containerId: 0, stateId: 0, slotCount: 46 }, entries: [] }
			: { menu: { menuId: `minecraft:generic_9x${state.open.size / 9}`, containerId: 4, stateId: state.stateId, slotCount: state.open.size + 36 }, coverage: {},
				entries: state.open.slots.map((row, slot) => (row === null ? { slot, itemId: 'minecraft:air', count: 0 } : { slot, itemId: mc(row.id), count: row.count, maxStackSize: max(row.id), fingerprint: print(row.id) })) }),
		look: async ({ untilSeen }) => { state.turned = true; untilSeen(await body.observe()); return ok(); },
		interrupted: () => state.stop, stopped: () => false, forkStop: () => null, note: () => {},
	};
	return { body, slots, boxes, state };
}
const items = (...rows) => rows.map((row) => { const [id, n] = row.split('*'); return { id, count: n === undefined ? null : Number(n) }; });
const run = (h, chest, options, timeoutMs = 60_000) => runChest({ chest, timeoutMs }, h.body, options);
const types = (h) => h.state.calls.map(([type]) => type);

test('puts the named things in the chest, all of each, and closes it', async () => {
	const h = home({ bag: [['iron_pickaxe', 1], ['cobblestone', 64], ['cobblestone', 30], ['oak_log', 12], ['birch_log', 3], ['bread', 5]], chests: [{ x: 6, y: 64, z: 0 }] });
	const result = await run(h, { job: 'put', items: items('cobblestone', 'log') });
	assert.equal(result.reasonCode, 'PUT_IN_CHEST', JSON.stringify(result));
	assert.deepEqual(result.moved, { cobblestone: 94, oak_log: 12, birch_log: 3 });
	assert.deepEqual([sum(h.boxes[0].slots, 'cobblestone'), sum(h.slots, 'cobblestone'), sum(h.slots, 'bread'), sum(h.slots, 'iron_pickaxe')], [94, 0, 5, 1]);
	assert.equal(h.state.open, null);
	assert.ok(!types(h).some((type) => /dig|place|break/.test(type)));
});

test('puts and takes an exact count', async () => {
	const h = home({ bag: [null, ['cobblestone', 64], ['cobblestone', 10]], chests: [{ x: 2, y: 64, z: 0, holds: [['cobblestone', 60], ['iron_ingot', 40], ['iron_ingot', 7]] }] });
	const put = await run(h, { job: 'put', items: items('cobblestone*20') });
	assert.deepEqual([put.reasonCode, put.moved.cobblestone, sum(h.boxes[0].slots, 'cobblestone'), sum(h.slots, 'cobblestone')], ['PUT_IN_CHEST', 20, 80, 54], JSON.stringify(put));
	const take = await run(h, { job: 'take', items: items('iron_ingot*12') });
	assert.deepEqual([take.reasonCode, sum(h.slots, 'iron_ingot'), sum(h.boxes[0].slots, 'iron_ingot')], ['TAKEN_FROM_CHEST', 12, 35], JSON.stringify(take));
});

test('with nothing named, tools, armour, food, torches and one building stack stay in the bag', async () => {
	const h = home({ bag: [['iron_pickaxe', 1], ['shield', 1], ['bread', 6], ['torch', 20], ['cobblestone', 64], ['cobblestone', 64], ['diorite', 33], ['raw_iron', 9], ['white_bed', 1]], chests: [{ x: 2, y: 64, z: 0 }] });
	const result = await run(h, { job: 'put' });
	assert.equal(result.reasonCode, 'PUT_IN_CHEST', JSON.stringify(result));
	assert.deepEqual(result.moved, { cobblestone: 64, diorite: 33, raw_iron: 9 });
	assert.deepEqual(h.slots.filter(Boolean).map((row) => row.id).sort(), ['bread', 'cobblestone', 'iron_pickaxe', 'shield', 'torch', 'white_bed']);
	assert.equal((await run(h, { job: 'put' })).reasonCode, 'NOTHING_TO_PUT');
});

test('goes on to a second chest when the first is full, and says so when none has room', async () => {
	const full = Array.from({ length: 27 }, (_, i) => (i === 0 ? ['cobblestone', 40] : ['dirt', 64]));
	const h = home({ bag: [null, ['cobblestone', 64]], chests: [{ x: 2, y: 64, z: 0, holds: full }, { x: 9, y: 64, z: 0 }] });
	const result = await run(h, { job: 'put', items: items('cobblestone') });
	assert.deepEqual([result.reasonCode, result.moved.cobblestone, sum(h.boxes[1].slots, 'cobblestone')], ['PUT_IN_CHEST', 64, 40], JSON.stringify(result));
	const one = home({ bag: [null, ['cobblestone', 64]], chests: [{ x: 2, y: 64, z: 0, holds: full }] });
	const short = await run(one, { job: 'put', items: items('cobblestone') });
	assert.deepEqual([short.state, short.reasonCode, short.moved.cobblestone, sum(one.slots, 'cobblestone')], ['FAILED', 'CHEST_FULL', 24, 40]);
	assert.equal(one.state.open, null);
});

test('a take opens chests until it has the count, and the next one goes straight to the chest that held the rest', async () => {
	const chests = [{ x: 2, y: 64, z: 0, holds: [['dirt', 5]] }, { x: 8, y: 64, z: 0, holds: [['iron_ingot', 30], ['coal', 11]] }];
	const h = home({ chests });
	const ledger = chestLedger(null, 'w');
	const first = await run(h, { job: 'take', items: items('iron_ingot*20') }, { chests: ledger });
	assert.deepEqual([first.reasonCode, sum(h.slots, 'iron_ingot')], ['TAKEN_FROM_CHEST', 20], JSON.stringify(first));
	assert.deepEqual(h.state.opened, ['2,64,0', '8,64,0']);
	h.state.opened.length = 0;
	h.state.at = { x: 0.5, y: 64, z: 0.5 };
	const second = await run(h, { job: 'take', items: items('coal') }, { chests: ledger });
	assert.equal(second.reasonCode, 'TAKEN_FROM_CHEST', JSON.stringify(second));
	assert.deepEqual(h.state.opened, ['8,64,0']);
	const none = await run(h, { job: 'take', items: items('diamond') }, { chests: ledger });
	assert.equal(none.reasonCode, 'NOT_IN_CHEST');
	assert.match(none.message, /10 iron_ingot/);
	assert.equal(chestLedger(ledger, 'other').chests.size, 0, 'a new world has new chests');
});

test('a full bag stops a take and leaves the rest in the chest', async () => {
	const h = home({ bag: Array.from({ length: 36 }, (_, i) => (i === 7 ? ['iron_ingot', 60] : ['dirt', 64])), chests: [{ x: 2, y: 64, z: 0, holds: [['iron_ingot', 30]] }] });
	const result = await run(h, { job: 'take' });
	assert.deepEqual([result.reasonCode, result.moved.iron_ingot, sum(h.boxes[0].slots, 'iron_ingot')], ['BAG_FULL', 4, 26], JSON.stringify(result));
});

test('danger in the middle stops the moving, closes the chest and counts what had moved', async () => {
	let clicks = 0;
	const h = home({ bag: [null, ['cobblestone', 64], ['dirt', 64], ['diorite', 64]], chests: [{ x: 2, y: 64, z: 0 }],
		onAct: (type, _args, state) => { if (type === 'menu_click' && ++clicks === 2) state.stop = true; return state.stop ? { state: 'INTERRUPTED', reasonCode: 'DANGER' } : null; } });
	const result = await run(h, { job: 'put', items: items('cobblestone', 'dirt', 'diorite') });
	assert.deepEqual([result.state, result.reasonCode], ['INTERRUPTED', 'DANGER'], JSON.stringify(result));
	assert.equal(Object.values(result.moved).reduce((a, b) => a + b, 0), 64);
	assert.equal(h.state.open, null);
	assert.equal(types(h).at(-1), 'menu_close');
});

test('danger that comes with the opening click, or a screen that never reads, still leaves no chest open', async () => {
	const h = home({ bag: [null, ['dirt', 64]], chests: [{ x: 2, y: 64, z: 0 }],
		onAct: (type, args, state, boxes) => { if (type !== 'interact_block') return null; state.open = boxes[0]; state.stop = true; return { state: 'SUCCEEDED', reasonCode: 'ACTION_COMPLETED' }; } });
	const result = await run(h, { job: 'put', items: items('dirt') });
	assert.deepEqual([result.reasonCode, h.state.open, types(h).at(-1)], ['DANGER', null, 'menu_close'], JSON.stringify(result));
	const blind = home({ bag: [null, ['dirt', 64]], chests: [{ x: 2, y: 64, z: 0 }] });
	const menu = blind.body.menu;
	let reads = 0;
	blind.body.menu = async () => { if (blind.state.open !== null && ++reads <= 2) throw new Error('no page'); return menu(); };
	const unread = await run(blind, { job: 'put', items: items('dirt') });
	assert.deepEqual([unread.state, blind.state.open], ['FAILED', null], JSON.stringify(unread));
});

test('what moved is counted in the bag: a hopper under the chest or another hand in it changes nothing', async () => {
	// The hopper empties the chest after every move.
	const hopper = (type, _args, state) => { if (/^menu_(click|transfer)$/.test(type)) state.open.slots.fill(null); return null; };
	const h = home({ bag: [null, ['oak_log', 64], ['oak_log', 64]], chests: [{ x: 2, y: 64, z: 0 }], onAct: hopper });
	const put = await run(h, { job: 'put', items: items('log*20') });
	assert.deepEqual([put.reasonCode, put.moved, sum(h.slots, 'oak_log')], ['PUT_IN_CHEST', { oak_log: 20 }, 108], JSON.stringify(put));
	// Another player takes the bread while the bot takes the logs: the bot did not take it.
	const other = home({ bag: [], chests: [{ x: 2, y: 64, z: 0, holds: [['oak_log', 64], ['bread', 10]] }], onAct: (type, _args, state) => { if (type === 'menu_click') state.open.slots[1] = null; return null; } });
	const took = await run(other, { job: 'take', items: items('oak_log', 'bread') });
	assert.deepEqual(took.moved, { oak_log: 64 }, JSON.stringify(took));
	assert.equal(sum(other.slots, 'bread'), 0);
});

test('no chest is opened with a calm piglin in sight, which would attack for it', async () => {
	const piglin = (distance) => ({ uuid: '00000000-0000-4000-8000-000000000008', type: 'minecraft:piglin', name: 'Piglin', distance, position: { x: distance, y: 64, z: 0 }, alive: true, hostile: false });
	const go = async (distance) => { const h = home({ bag: [null, ['dirt', 64]], chests: [{ x: 2, y: 64, z: 0 }], entities: [piglin(distance)] }); return [h, await run(h, { job: 'put', items: items('dirt') })]; };
	const [near, stopped] = await go(15);
	assert.equal(stopped.reasonCode, 'HOSTILE_NEAR');
	assert.match(stopped.message, /piglin 15 blocks away/);
	assert.equal(near.state.opened.length, 0);
	const [, far] = await go(30);
	assert.equal(far.reasonCode, 'PUT_IN_CHEST');
});

test('no chest is opened with a hostile mob near', async () => {
	const zombie = { uuid: '00000000-0000-4000-8000-000000000009', type: 'minecraft:zombie', name: 'Zombie', distance: 4, position: { x: 4, y: 64, z: 0 }, alive: true, hostile: true };
	const h = home({ bag: [null, ['dirt', 64]], chests: [{ x: 2, y: 64, z: 0 }], entities: [zombie] });
	const result = await run(h, { job: 'put', items: items('dirt') });
	assert.deepEqual([result.state, result.reasonCode, h.state.opened.length], ['INTERRUPTED', 'HOSTILE_NEAR', 0], JSON.stringify(result));
});

test('a screen that changed under the hand is read again, not clicked blind', async () => {
	let once = true;
	const h = home({ bag: [null, ['dirt', 64], ['cobblestone', 64]], chests: [{ x: 2, y: 64, z: 0 }], onAct: (type, _args, state) => { if (type === 'menu_click' && once) { once = false; state.stateId += 1; } return null; } });
	const result = await run(h, { job: 'put', items: items('dirt', 'cobblestone') });
	assert.deepEqual([result.reasonCode, result.moved], ['PUT_IN_CHEST', { cobblestone: 64, dirt: 64 }], JSON.stringify(result));
	const quiet = home({ bag: [null, ...Array.from({ length: 20 }, () => ['dirt', 64])], chests: [{ x: 2, y: 64, z: 0 }], says: false });
	assert.equal((await run(quiet, { job: 'put', items: items('dirt') })).moved.dirt, 1280, 'an answer without the screen number still ends with everything moved');
});

test('a chest that refuses an exact move, or cannot be read again, ends the order with the truth', async () => {
	const h = home({ bag: [null, ['dirt', 64]], chests: [{ x: 2, y: 64, z: 0 }], onAct: (type) => (type === 'menu_transfer' ? { state: 'FAILED', reasonCode: 'DESTINATION_REJECTED' } : null) });
	const refused = await run(h, { job: 'put', items: items('dirt*5') });
	assert.equal(refused.state, 'FAILED', JSON.stringify(refused));
	assert.ok(types(h).filter((type) => type === 'menu_transfer').length <= 6);
	const blind = home({ bag: [null, ['dirt', 64]], chests: [{ x: 2, y: 64, z: 0 }] });
	const menu = blind.body.menu;
	blind.body.menu = async () => { if (types(blind).includes('menu_click')) throw new Error('no page'); return menu(); };
	blind.body.closeMenu = async () => { blind.state.open = null; return { state: 'SUCCEEDED', reasonCode: 'MENU_CLOSED' }; };
	const ledger = chestLedger(null, 'w');
	const unread = await run(blind, { job: 'put', items: items('dirt') }, { chests: ledger });
	assert.deepEqual([unread.reasonCode, ledger.chests.size, blind.state.open], ['CHEST_UNREAD', 0, null], JSON.stringify(unread));
});

test('a named place is the only one gone to, and a block that is no chest is never clicked', async () => {
	const h = home({ bag: [null, ['dirt', 64]], chests: [{ x: 2, y: 64, z: 0 }, { x: 12, y: 64, z: 0, block: 'furnace' }] });
	const result = await run(h, { job: 'put', items: items('dirt'), at: { x: 12, y: 64, z: 0 } });
	assert.equal(result.reasonCode, 'CHEST_NOT_OPENED', JSON.stringify(result));
	assert.match(result.message, /furnace/);
	assert.equal(h.state.opened.length, 0);
	const none = await run(home({ bag: [null, ['dirt', 64]] }), { job: 'put', items: items('dirt') });
	assert.equal(none.reasonCode, 'NO_CHEST');
	assert.equal((await run(home({ chests: [{ x: 2, y: 64, z: 0 }] }), { job: 'put', items: items('dirt') })).reasonCode, 'NOTHING_TO_PUT');
});

test('a trapped chest is opened only when it is named', async () => {
	const h = home({ chests: [{ x: 2, y: 64, z: 0, block: 'trapped_chest', holds: [['coal', 3]] }] });
	assert.equal((await run(h, { job: 'look' })).reasonCode, 'NO_CHEST');
	const named = await run(h, { job: 'look', at: { x: 2, y: 64, z: 0 } });
	assert.equal(named.reasonCode, 'CHEST_READ', JSON.stringify(named));
	assert.match(named.message, /3 coal/);
});

test('tidying joins part stacks, sets kinds together and loses nothing', async () => {
	const holds = [['oak_log', 10], null, ['cobblestone', 50], ['iron_pickaxe', 1], ['birch_log', 5], ['cobblestone', 50], null, ['oak_log', 60], ['iron_pickaxe', 1]];
	const h = home({ chests: [{ x: 2, y: 64, z: 0, holds }] });
	const result = await run(h, { job: 'tidy' });
	assert.equal(result.reasonCode, 'CHEST_TIDIED', JSON.stringify(result));
	const after = h.boxes[0].slots;
	assert.deepEqual([sum(after, 'oak_log'), sum(after, 'birch_log'), sum(after, 'cobblestone'), sum(after, 'iron_pickaxe')], [70, 5, 100, 2]);
	assert.deepEqual(after.filter(Boolean).map((row) => `${row.id}*${row.count}`), ['cobblestone*64', 'cobblestone*36', 'birch_log*5', 'oak_log*64', 'oak_log*6', 'iron_pickaxe*1', 'iron_pickaxe*1']);
	assert.equal(after.findIndex((row) => row === null), 7);
	const calls = h.state.calls.length;
	assert.equal((await run(h, { job: 'tidy' })).message.startsWith('0 moves'), true);
	assert.ok(h.state.calls.length - calls <= 3);
});

test('any chest can be tidied: 300 random ones keep every item and end in order', () => {
	let seed = 7;
	const random = (n) => { seed = (seed * 1103515245 + 12345) % 2147483648; return Math.floor(seed / 65536) % n; };
	const kinds = ['oak_log', 'birch_log', 'cobblestone', 'dirt', 'iron_pickaxe', 'ender_pearl'];
	for (let game = 0; game < 300; game++) {
		const rows = [];
		for (let slot = 0; slot < 27; slot++) if (random(10) < game % 11) { const id = kinds[random(kinds.length)]; rows.push({ slot, id, itemId: mc(id), count: 1 + random(max(id)), max: max(id), fingerprint: print(id) }); }
		const slots = new Array(27).fill(null);
		for (const row of rows) slots[row.slot] = { id: row.id, count: row.count };
		const before = kinds.map((id) => sum(slots, id));
		for (const [from, to, count, itemId] of tidyMoves(rows, 27)) {
			assert.equal(mc(slots[from].id), itemId);
			assert.ok(slots[from].count >= count && (slots[to] === null || slots[to].id === slots[from].id && slots[to].count + count <= max(slots[to].id)));
			slots[to] = { id: slots[from].id, count: (slots[to]?.count ?? 0) + count };
			slots[from] = slots[from].count === count ? null : { ...slots[from], count: slots[from].count - count };
		}
		assert.deepEqual(kinds.map((id) => sum(slots, id)), before);
		if (slots.includes(null)) {
			const last = slots.findLastIndex(Boolean);
			assert.ok(slots.slice(0, last + 1).every(Boolean), 'no gaps');
			const ids = slots.filter(Boolean).map((row) => row.id);
			assert.equal(ids.filter((id, i) => id !== ids[i - 1]).length, new Set(ids).size, 'each kind stands together');
		}
	}
});

test('the bag reads the held stack by its slot, and leaves worn things out', () => {
	const bag = bagSlots({ inventory: { selectedSlot: 3, items: [{ slot: 'head', itemId: 'minecraft:iron_helmet', count: 1 }, { slot: 'mainhand', itemId: 'minecraft:dirt', count: 9 }, { slot: 12, itemId: 'minecraft:stone', count: 4 }] } });
	assert.deepEqual([...bag.keys()], [3, 12]);
	assert.deepEqual(spareStacks(bag).map((row) => row.id), ['stone']);
});

test('off, the tool the model reads has no chest verb; on, it reads the target', () => {
	const code = `const m = await import('./src/native-minecraft-tools.mjs'); const step = m.MINECRAFT_DYNAMIC_TOOLS.find(row => row.name === 'do_step');
		let call; try { call = m.normalizeMinecraftToolCall('do_step', { verb: 'chest', target: { do: 'take', items: ['minecraft:iron_ingot*20', 'log'], at: { x: 1, y: 2, z: 3 } }, why: 'fetch' }); } catch (error) { call = String(error.code); }
		console.log(JSON.stringify({ verb: 'chest' in m.STEP_VERBS, line: JSON.stringify(step).includes('put|take|tidy'), call }));`;
	const ask = (value) => JSON.parse(execFileSync(process.execPath, ['--input-type=module', '-e', code], { cwd: new URL('..', import.meta.url), env: { ...process.env, MINEAGEN_PLAYERS_CHESTS: value }, encoding: 'utf8' }));
	const off = ask('off'), on = ask('on');
	assert.deepEqual([off.verb, off.line, typeof off.call], [false, false, 'string']);
	assert.deepEqual([on.verb, on.line], [true, true]);
	assert.match(JSON.stringify(on.call), /"chest":\{"job":"take","items":\[\{"id":"iron_ingot","count":20\},\{"id":"log","count":null\}\],"at":\{"x":1,"y":2,"z":3\}\}/);
});
