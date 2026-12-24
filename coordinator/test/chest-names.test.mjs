import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import test from 'node:test';
import { adaptObservation } from '../src/observation-adapter.mjs';
import { nameRank, nameWords, signedChests } from '../src/chest-names.mjs';
import { chestLedger } from '../src/chest-orders.mjs';
import { runChest } from './helpers/checked-body.mjs';

const mc = (id) => `minecraft:${id}`;
const cell = (row) => `${row.x},${row.y},${row.z}`;
const single = (id) => /pickaxe|sword/.test(id);

/**
 * A fake home: chests with signs or anvil names, doors that hide what is behind them, and players to hand things to. A row
 * is seen when no closed door hides it (`behind`), and a sign is read only once the body has looked at it from its front.
 */
function home({ bag = [], chests = [], signs = [], doors = [], entities = [], give = null, stop = null }) {
	const slots = new Array(36).fill(null);
	bag.forEach((row, i) => { slots[i] = { id: row[0], count: row[1], print: row[2] ?? row[0] }; });
	const boxes = chests.map((row) => ({ block: 'chest', facing: 'south', title: '', ...row, slots: Array.from({ length: 27 }, (_, i) => (row.holds?.[i] ? { id: row.holds[i][0], count: row.holds[i][1], print: row.holds[i][2] ?? row.holds[i][0] } : null)) }));
	const state = { at: { x: 0.5, y: 64, z: 5.5 }, open: null, stateId: 1, looked: null, opened: [], given: [], turned: 0, doors: doors.map((row) => ({ open: false, ...row })), stop: false, notes: [] };
	const ok = (reasonCode = 'ACTION_COMPLETED') => ({ state: 'SUCCEEDED', reasonCode });
	const shown = (row) => row.behind === undefined || state.doors[row.behind].open;
	const item = (row, slot) => (row === null ? { slot, itemId: 'minecraft:air', count: 0 } : { slot, itemId: mc(row.id), count: row.count, maxStackSize: single(row.id) ? 1 : 64, fingerprint: row.print });
	const near = (row, reach) => Math.hypot(row.x + 0.5 - state.at.x, row.z + 0.5 - state.at.z) <= reach;
	const body = {
		observe: async () => ({ seenResources: [], ...adaptObservation({ ready: true, view: { yaw: 0, pitch: 0 }, position: { ...state.at }, player: { health: 20 }, entities,
			blocks: state.doors.map((row) => ({ x: row.x, y: row.y, z: row.z, blockId: mc('oak_door') })),
			nearbyContainers: boxes.filter(shown).map((row) => ({ x: row.x, y: row.y, z: row.z, blockId: mc(row.block), distance: 1, withinInteractionRange: true, capabilities: [] })),
			inventory: { selectedSlot: 0, selectedItem: slots[0] ? mc(slots[0].id) : 'minecraft:air', items: slots.flatMap((row, slot) => (row === null ? [] : [{ ...item(row, slot), slot: slot === 0 ? 'mainhand' : slot }])) } }) }),
		blocksNear: async () => [...boxes.filter((row) => shown(row) && near(row, 6)).map((row) => ({ x: row.x, y: row.y, z: row.z, blockId: mc(row.block), state: { facing: row.facing, type: row.type ?? 'single' } })),
			// A wall sign is seen only from the side it faces.
			...signs.filter((row) => shown(row) && near(row, 6) && (row.facing !== 'south' || state.at.z > row.z)).map((row) => ({ x: row.x, y: row.y, z: row.z, blockId: mc(row.block ?? 'oak_wall_sign'), state: { facing: row.facing ?? 'south' } }))],
		sign: async (row) => (state.looked === cell(row) ? [...signs.find((one) => cell(one) === cell(row)).lines, '', ''] : null),
		act: async (type, args) => {
			if (stop?.(type, args, state)) { state.stop = true; return { state: 'INTERRUPTED', reasonCode: 'HOSTILE_NEAR' }; }
			if (type === 'navigate_to' || type === 'travel_to') { state.at = { x: args.x, y: args.y, z: args.z + (args.tolerance >= 1 ? 1.5 : 0) }; return ok(); }
			if (type === 'look_at') { state.looked = `${Math.floor(args.x)},${Math.floor(args.y)},${Math.floor(args.z)}`; return ok(); }
			if (type === 'set_door') { state.doors.find((row) => cell(row) === cell(args)).open = args.open; return ok(); }
			if (type === 'interact_block') { state.open = boxes.find((row) => cell(row) === cell(args)); state.opened.push(cell(args)); return ok(); }
			if (type === 'menu_click') {
				const row = state.open.slots[args.slot];
				assert.deepEqual([mc(row.id), row.count, row.print], [args.expectedItemId, args.expectedCount, args.expectedFingerprint]);
				slots[slots.indexOf(null)] = row; state.open.slots[args.slot] = null; state.stateId += 1;
				return ok('MENU_INPUT_APPLIED');
			}
			if (type === 'menu_transfer') {
				const row = state.open.slots[args.sourceSlot];
				row.count -= args.count; slots[slots.indexOf(null)] = { ...row, count: args.count }; state.stateId += 1;
				return ok('TRANSACTION_CONFIRMED');
			}
			throw new Error(`unexpected ${type}`);
		},
		give: async (args) => {
			if (give) return give(args, state);
			const at = slots.findIndex((row) => row !== null && mc(row.id) === args.itemId && row.print === args.expectedFingerprint);
			assert.ok(at >= 0, 'gives only what it holds');
			state.given.push([args.targetSelector, slots[at].print, args.count]);
			slots[at] = null;
			return ok('GIVEN');
		},
		closeMenu: async () => { state.open = null; return ok('MENU_CLOSED'); },
		menu: async (options) => (state.open === null ? { menu: { menuId: 'minecraft:inventory', containerId: 0, stateId: 0, slotCount: 46 }, entries: [] }
			: { menu: { menuId: 'minecraft:generic_9x3', containerId: 4, stateId: state.stateId, slotCount: 63, ...(options?.title ? { title: state.open.title } : {}) }, coverage: {}, entries: state.open.slots.map(item) }),
		look: async () => { state.turned += 1; return ok(); },
		interrupted: () => state.stop, stopped: () => false, forkStop: () => null, note: (text) => state.notes.push(text),
	};
	return { body, slots, boxes, state };
}
const run = (h, chest, options) => runChest({ chest, timeoutMs: 60_000 }, h.body, options);
const take = (id, named, to = 'Steve', count = null) => ({ job: 'take', items: [{ id, count }], named, ...(to === null ? {} : { to }) });

const THREE = {
	chests: [{ x: 0, y: 64, z: 0, holds: [['iron_pickaxe', 1, 'food-pick'], ['bread', 9]] }, { x: 3, y: 64, z: 0, holds: [['dirt', 5], ['iron_pickaxe', 1, 'steves-pick']] }, { x: 6, y: 64, z: 0, holds: [['iron_pickaxe', 1, 'ores-pick']] }],
	signs: [{ x: 0, y: 64, z: 1, lines: ['Food'] }, { x: 3, y: 65, z: 0, lines: ['My', 'Storage'] }, { x: 6, y: 64, z: 1, lines: ['Ores'] }],
};

test('the words of a name: case, marks, filler and a plural s do not count, a near miss does', () => {
	assert.deepEqual(nameWords('My Storage-Chest!'), ['storage']);
	assert.deepEqual(nameWords('the chest'), ['the', 'chest']);
	assert.deepEqual([nameRank('storage', 'STORAGE'), nameRank('the tools chest', 'Tool'), nameRank('storage', 'Storage 2'), nameRank('storage', 'Stone'), nameRank('storage', ''), nameRank('ore', 'store')], [2, 2, 1, 0, 0, 0]);
	assert.equal(nameRank('仓库', '仓库'), 2);
});

test('a sign speaks for the chest it hangs on, else the one under it, else the one beside it; a double chest is one', () => {
	const chests = [{ x: 0, y: 64, z: 0, blockId: 'chest', state: { facing: 'south', type: 'single' } }, { x: 1, y: 64, z: 0, blockId: 'chest', state: { facing: 'south', type: 'left' } }, { x: 2, y: 64, z: 0, blockId: 'chest', state: { facing: 'south', type: 'right' } }];
	const owners = (sign) => signedChests(sign, chests).map((row) => row.x).sort();
	assert.deepEqual(owners({ x: 0, y: 64, z: 1, blockId: 'oak_wall_sign', state: { facing: 'south' } }), [0]);
	assert.deepEqual(owners({ x: 1, y: 64, z: 1, blockId: 'oak_wall_sign', state: { facing: 'south' } }), [1, 2]);
	assert.deepEqual(owners({ x: 2, y: 65, z: 0, blockId: 'oak_wall_sign', state: { facing: 'south' } }), [1, 2]);
	assert.deepEqual(owners({ x: 0, y: 66, z: 0, blockId: 'oak_sign', state: {} }), [0]);
	assert.deepEqual(owners({ x: -1, y: 64, z: 0, blockId: 'oak_sign', state: {} }), [0]);
	assert.deepEqual(owners({ x: 5, y: 64, z: 0, blockId: 'oak_sign', state: {} }), []);
});

test('"get my pickaxe out of the chest called Storage and bring it to me": the right chest of three, the right pickaxe', async () => {
	const h = home({ ...THREE, bag: [['iron_pickaxe', 1, 'own-pick']] });
	const result = await run(h, take('pickaxe', 'storage'));
	assert.deepEqual([result.state, result.reasonCode], ['SUCCEEDED', 'HANDED_OVER'], JSON.stringify(result));
	assert.deepEqual(h.state.given, [['Steve', 'steves-pick', 1]]);
	assert.deepEqual(h.state.opened, ['3,64,0'], 'no other chest is opened');
	assert.equal(h.slots[0].print, 'own-pick', 'its own pickaxe stays');
	assert.match(result.message, /"My Storage" 3,64,0/);
	assert.match(result.message, /Steve has all of it/);
});

test('the thing is not in the named chest: nothing is taken, no other chest is opened, and it says what is there', async () => {
	const h = home(THREE);
	const result = await run(h, take('diamond', 'Storage'));
	assert.deepEqual([result.state, result.reasonCode, h.state.given, h.slots.filter(Boolean).length], ['FAILED', 'NOT_IN_CHEST', [], 0]);
	assert.deepEqual(h.state.opened, ['3,64,0']);
	assert.match(result.message, /5 dirt/);
});

test('no chest of that name: says what the chests are called and takes nothing', async () => {
	const h = home(THREE);
	const result = await run(h, take('pickaxe', 'Treasure'));
	assert.deepEqual([result.reasonCode, h.state.opened, h.slots.filter(Boolean).length], ['NO_CHEST_NAMED', [], 0], JSON.stringify(result));
	for (const name of ['Food', 'My Storage', 'Ores']) assert.ok(result.message.includes(`"${name}"`), result.message);
});

test('a chest named on an anvil is found by opening those with no sign; what it opened is remembered', async () => {
	const h = home({ chests: [{ x: 0, y: 64, z: 0, holds: [['bread', 2]] }, { x: 3, y: 64, z: 0, title: 'Storage', holds: [['iron_pickaxe', 1]] }] });
	const ledger = chestLedger(null, 'w');
	const result = await run(h, take('iron_pickaxe', 'storage', null), { chests: ledger });
	assert.equal(result.reasonCode, 'TAKEN_FROM_CHEST', JSON.stringify(result));
	assert.equal(ledger.chests.size, 2);
	h.state.opened.length = 0;
	assert.equal((await run(h, take('bread', 'storage', null), { chests: ledger })).reasonCode, 'NOT_IN_CHEST');
	assert.deepEqual(h.state.opened, ['3,64,0'], 'the second time it goes straight there');
});

test('a chest behind a door: goes in, finds it by its sign, and leaves a room without one shut', async () => {
	const h = home({ doors: [{ x: 1, y: 64, z: 3 }, { x: 9, y: 64, z: 3 }], chests: [{ x: 9, y: 64, z: 0, behind: 1, holds: [['iron_pickaxe', 1]] }], signs: [{ x: 9, y: 64, z: 1, lines: ['Storage'], behind: 1 }] });
	const result = await run(h, take('pickaxe', 'Storage'));
	assert.equal(result.reasonCode, 'HANDED_OVER', JSON.stringify(result));
	assert.deepEqual(h.state.doors.map((row) => row.open), [false, true]);
});

test('a sign on the far side is read by walking round to the front', async () => {
	const h = home({ chests: THREE.chests, signs: THREE.signs });
	h.state.at = { x: 3.5, y: 64, z: -1.5 };
	assert.equal((await run(h, take('pickaxe', 'Storage'))).reasonCode, 'HANDED_OVER');
});

test('two kinds of pickaxe in the chest: none is taken, it asks which', async () => {
	const h = home({ chests: [{ x: 0, y: 64, z: 0, holds: [['iron_pickaxe', 1], ['diamond_pickaxe', 1]] }], signs: [{ x: 0, y: 64, z: 1, lines: ['Storage'] }] });
	const result = await run(h, take('pickaxe', 'Storage'));
	assert.deepEqual([result.reasonCode, h.slots.filter(Boolean).length], ['WHICH_ONE', 0]);
	assert.match(result.message, /iron_pickaxe, diamond_pickaxe/);
});

test('two chests whose signs both hold the word: none is opened, it asks which', async () => {
	const h = home({ chests: THREE.chests, signs: [{ x: 0, y: 64, z: 1, lines: ['Old tools'] }, { x: 3, y: 64, z: 1, lines: ['New tools'] }] });
	const result = await run(h, take('pickaxe', 'tools'));
	assert.deepEqual([result.reasonCode, h.state.opened], ['WHICH_ONE', []], JSON.stringify(result));
});

test('fewer than asked: brings what there is and says so', async () => {
	const h = home({ chests: [{ x: 0, y: 64, z: 0, holds: [['iron_ingot', 7]] }], signs: [{ x: 0, y: 64, z: 1, lines: ['Storage'] }] });
	const result = await run(h, take('iron_ingot', 'Storage', 'Steve', 20));
	assert.deepEqual([result.reasonCode, h.state.given], ['NOT_IN_CHEST', [['Steve', 'iron_ingot', 7]]]);
	assert.match(result.message, /Steve has all of it now.*iron_ingot 7 of 20/);
});

test('the player is gone: the thing stays in the bag and the answer says so; danger on the way does too', async () => {
	const gone = home({ ...THREE, give: () => ({ state: 'FAILED', reasonCode: 'PLAYER_LEFT', message: 'Steve is not on the server any more' }) });
	const left = await run(gone, take('pickaxe', 'Storage'));
	assert.deepEqual([left.state, left.reasonCode, gone.slots.filter(Boolean).length], ['FAILED', 'NOT_HANDED_OVER', 1]);
	const hurt = home({ ...THREE, give: (_args, state) => { state.stop = true; return { state: 'INTERRUPTED', reasonCode: 'HOSTILE_NEAR' }; } });
	const stopped = await run(hurt, take('pickaxe', 'Storage'));
	assert.equal(stopped.state, 'INTERRUPTED');
	assert.match(stopped.message, /1 of it still in your bag for Steve/);
});

test('the tool reads called and to only when both orders are offered', () => {
	const read = (give) => execFileSync(process.execPath, ['--input-type=module', '-e', `const { normalizeMinecraftToolCall: n } = await import('./src/native-minecraft-tools.mjs');
		const out = (target) => { try { return n('do_step', { verb: 'chest', target, why: 'x' }); } catch (error) { return error.message; } };
		console.log(JSON.stringify([out({ do: 'take', items: ['pickaxe'], called: ' Storage ', to: 'Steve' }), out({ do: 'put', to: 'Steve' }), out({ do: 'look', called: 'Storage' })]));`],
	{ cwd: new URL('..', import.meta.url), env: { ...process.env, MINEAGEN_PLAYERS_CHESTS: 'on', MINEAGEN_PLAYERS_FOLLOW_GIVE: give } }).toString();
	const on = read('on'), off = read('off');
	assert.match(on, /"named":"Storage","to":"Steve"/);
	assert.match(on, /to goes with take/);
	assert.doesNotMatch(off, /"to":"Steve"/);
	assert.match(off, /"named":"Storage"/);
});
