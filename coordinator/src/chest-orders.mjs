// do_step chest: put things in a chest, take them out, tidy one, or read what it holds, each as one order. The body walks
// to the chest, opens it, moves the stacks with ordinary clicks and closes it. What each chest held when it was last open is
// kept for this world (chestLedger), so a later take goes to the right one. The verb exists with players.chests on.
import { facesToward, pageRows } from './loot-step.mjs';
import { nightMoveStop } from './night-cover.mjs';
import { hostileOn, isDanger } from './obtain-runner.mjs';
import { labelOf, namedChestSearch } from './chest-names.mjs';

export const CHEST_JOBS = Object.freeze(['put', 'take', 'tidy', 'look']);
export const CHEST_DEFAULT_TIMEOUT_MS = 180_000;
// Finding a chest by its name and carrying things to somebody take longer than one known chest.
export const CHEST_FETCH_TIMEOUT_MS = 420_000;
const MIN_GIVE_MS = 45_000;
export const CHEST_MIN_TIMEOUT_MS = 15_000;
export const CHEST_MAX_TIMEOUT_MS = 600_000;
const PLAYER_SLOTS = 36;
const MAX_CHESTS = 8;
const MAX_MOVES = 120;
// Reads in a row after which nothing had moved: somebody else keeps changing the chest.
const MAX_REREADS = 6;
// A chest farther off than this is only gone to when the order names its place.
const SEARCH = 48;
const NEAR = 24;
const REACH = 4;
const KEPT_CHESTS = 32;
const CONTAINER = /(^|_)(chest|barrel|shulker_box)$/;
// Opening a trapped chest gives a redstone signal: only one the order names is opened.
const PLAIN = /^(chest|barrel)$/;
const SCREEN = /generic_9x|shulker_box/;
// A word for a whole kind: "log" is any log. Everything else must be the item's own name.
const FAMILY = /^(log|planks|wool|sapling|ore|dye|seeds|leaves|slab|stairs|carpet|terracotta|flower)$/;
// "My pickaxe" is any pickaxe, and one of them: these words serve a take only, so a put never gives away the bot's own by kind.
const TOOL = /^(pickaxe|axe|shovel|hoe|sword|spear|helmet|chestplate|leggings|boots|bed|boat|bucket|potion|bundle|shulker_box)$/;
// What a player keeps on it when it puts "its things" away and nothing is named.
const KEPT = /(_pickaxe|_axe|_sword|_shovel|_hoe|_helmet|_chestplate|_leggings|_boots|_bed|_boat|_raft|bucket|_arrow|potion|shulker_box)$|^(cooked_.*|beef|porkchop|mutton|chicken|rabbit|cod|salmon|tropical_fish|.*_stew|beetroot_soup|pumpkin_pie|cookie|melon_slice|sweet_berries|glow_berries|dried_kelp|honey_bottle|chorus_fruit|shield|bow|crossbow|trident|mace|.*_?spear|arrow|torch|bread|apple|golden_apple|enchanted_golden_apple|carrot|golden_carrot|baked_potato|potato|beetroot|flint_and_steel|shears|fishing_rod|compass|recovery_compass|clock|spyglass|filled_map|map|totem_of_undying|elytra|firework_rocket|ender_pearl|ender_eye|blaze_rod|blaze_powder|crafting_table)$/;
// Of these one stack stays too: what a player bridges, pillars and walls itself in with.
const BUILDING = new Set(['cobblestone', 'cobbled_deepslate', 'dirt', 'netherrack', 'stone']);

// A piglin that sees a chest, a barrel or a shulker box opened attacks, gold worn or not.
const PIGLIN_SIGHT = 24;
const piglinNear = (o) => {
	const near = (o?.entities ?? []).filter((row) => bare(row.type) === 'piglin' && row.alive !== false && row.distance <= PIGLIN_SIGHT).sort((a, b) => a.distance - b.distance)[0];
	return near ? `a piglin ${Math.round(near.distance)} blocks away attacks whoever opens a chest` : null;
};

const bare = (value) => String(value ?? '').replace(/^minecraft:/, '');
const finite = (row) => [row?.x, row?.y, row?.z].every(Number.isFinite);
const bodyAt = (o) => [o?.position, o?.player].find(finite) ?? null;
const cellText = (row) => `${row.x},${row.y},${row.z}`;
const eyeDistance = (at, cell) => Math.hypot(cell.x + 0.5 - at.x, cell.y + 0.5 - (at.y + 1.62), cell.z + 0.5 - at.z);
const listed = (counts) => [...counts].filter(([, n]) => n > 0).map(([id, n]) => `${n} ${id}`).join(', ');
const total = (counts) => [...counts.values()].reduce((sum, n) => sum + n, 0);
const matches = (want, id) => id === want || FAMILY.test(want) && id.endsWith(`_${want}`);
const oneOfKind = (want, id) => id === want || TOOL.test(want) && id.endsWith(`_${want}`);
const sameStack = (a, b) => a.id === b.id && a.fingerprint === b.fingerprint;

function countsOf(rows) {
	const counts = new Map();
	for (const row of rows) counts.set(row.id, (counts.get(row.id) ?? 0) + row.count);
	return counts;
}

/** The chests this agent has read in this world. A replacement world's chests are new. */
export function chestLedger(ledger, worldId) {
	if (!ledger || (worldId !== null && ledger.worldId !== null && ledger.worldId !== worldId)) return { worldId, chests: new Map() };
	if (worldId !== null) ledger.worldId ??= worldId;
	return ledger;
}

/** Keeps what an open chest showed. Both halves of a double chest show the same slots: only the half last opened is kept. */
export function rememberChest(ledger, chest) {
	const key = (row) => `${row.dimension}|${cellText(row)}`;
	if (chest.size === 54) for (const [other, row] of ledger.chests) {
		if (row.size === 54 && row.dimension === chest.dimension && row.y === chest.y && Math.abs(row.x - chest.x) + Math.abs(row.z - chest.z) === 1) ledger.chests.delete(other);
	}
	ledger.chests.delete(key(chest));
	ledger.chests.set(key(chest), chest);
	if (ledger.chests.size > KEPT_CHESTS) ledger.chests.delete(ledger.chests.keys().next().value);
}

/** The bag's 36 slots from an observation: Map slot -> { slot, id, count, max }. Worn armour and the off hand are not in it. */
export function bagSlots(o) {
	const selected = o?.inventory?.selectedSlot;
	const bag = new Map();
	for (const row of o?.inventory?.items ?? []) {
		const slot = Number.isSafeInteger(row.slot) ? row.slot : row.slot === 'mainhand' ? selected : null;
		if (Number.isSafeInteger(slot) && slot >= 0 && slot < PLAYER_SLOTS && row.count > 0) {
			bag.set(slot, { slot, id: bare(row.itemId), itemId: row.itemId, count: row.count, max: row.maxStackSize ?? 64, fingerprint: row.fingerprint });
		}
	}
	return bag;
}

/** The bag stacks to put away when none is named: all but tools, armour, food, torches and one stack to build with. */
export function spareStacks(bag) {
	const rows = [...bag.values()].filter((row) => !KEPT.test(row.id));
	const stay = rows.filter((row) => BUILDING.has(row.id)).sort((a, b) => b.count - a.count)[0];
	return rows.filter((row) => row !== stay);
}

/** Kinds stand together (oak_log beside birch_log, all pickaxes in a row), then names, then full stacks first. */
const shelfOrder = (a, b) => {
	const key = (row) => row.id.split('_').reverse().join(' ');
	return key(a) < key(b) ? -1 : key(a) > key(b) ? 1 : String(a.fingerprint) < String(b.fingerprint) ? -1 : String(a.fingerprint) > String(b.fingerprint) ? 1 : b.count - a.count;
};

/**
 * The moves that tidy a chest, each [from, to, count, id] and each leaving the cursor empty, so a stop between two loses
 * nothing: part stacks are joined, then stacks are set in shelf order through one free slot. A chest with none is only joined.
 */
export function tidyMoves(rows, size) {
	const slots = new Array(size).fill(null);
	for (const row of rows) if (row.count > 0 && row.id !== 'air') slots[row.slot] = { ...row };
	const moves = [];
	const move = (from, to, count) => {
		moves.push([from, to, count, slots[from].itemId]);
		if (slots[to] === null) slots[to] = { ...slots[from], count }; else slots[to].count += count;
		slots[from].count -= count;
		if (slots[from].count === 0) slots[from] = null;
	};
	for (let to = 0; to < size; to++) for (let from = size - 1; from > to; from--) {
		if (slots[to] === null || slots[from] === null || !sameStack(slots[to], slots[from])) continue;
		const room = slots[to].max - slots[to].count;
		if (room > 0) move(from, to, Math.min(room, slots[from].count));
	}
	if (!slots.includes(null)) return moves;
	const order = slots.filter(Boolean).sort(shelfOrder);
	for (let to = 0; to < order.length; to++) {
		if (slots[to] === order[to]) continue;
		const from = slots.indexOf(order[to]);
		if (slots[to] !== null) {
			const free = slots.lastIndexOf(null);
			const parked = slots[to];
			move(to, free, parked.count);
			order[order.indexOf(parked)] = slots[free];
		}
		move(from, to, slots[from].count);
		order[to] = slots[to];
	}
	return moves;
}

/**
 * job: put, take, tidy or look; items: [{ id, count|null }] (empty: put what is spare, take all); at: the chest's cell;
 * named: what the chest is called; to: the player a take is carried to. chests: the ledger kept between orders.
 * Returns { state, reasonCode, message, moved, chests }.
 */
export async function runChest({ chest: { job, items = [], at = null, named = null, to = null }, timeoutMs = CHEST_DEFAULT_TIMEOUT_MS }, body, { now = Date.now, chests: ledger = chestLedger(null, null) } = {}) {
	const deadline = now() + timeoutMs;
	const left = () => deadline - now();
	const step = (text) => body.note?.(text);
	const wants = items.map((row) => ({ id: bare(row.id), count: row.count ?? null, got: 0 }));
	const fits = (want, id) => matches(want.id, id) || job === 'take' && oneOfKind(want.id, id);
	const wantOf = (id) => wants.find((want) => fits(want, id) && (want.count === null || want.got < want.count)) ?? null;
	const moved = new Map();
	const used = [];
	const tried = new Set();
	let stop = null, running = null, lastWhy = null, full = false, bagFull = false, unsure = false, looked = false, tidied = 0, search = null, found = null, which = null, given = 0;
	const gifts = new Map();

	const known = () => [...ledger.chests.values()].reverse();
	const nameOf = (row) => { const label = labelOf(ledger, row); return label === null ? '' : `"${label.text.slice(0, 60)}" `; };
	const told = (row) => `${nameOf(row)}${cellText(row)}: ${listed(row.items) || 'empty'} (${row.size - row.free} of ${row.size} slots used)`;
	const end = (state, reasonCode, message) => ({ state, reasonCode, ...(running === null ? {} : { running: { actionId: running.actionId, ...(running.recoveryHint === undefined ? {} : { recoveryHint: running.recoveryHint }) } }),
		moved: Object.fromEntries(moved), chests: used.map((row) => ({ x: row.x, y: row.y, z: row.z, items: Object.fromEntries(row.items), freeSlots: row.free })),
		message: `${message}` });
	const done = () => (total(moved) === 0 ? 'nothing moved' : `${job === 'put' ? 'put in' : 'took'} ${listed(moved)}`);
	const over = () => stop !== null || body.interrupted?.() === true || body.stopped?.() === true;
	const halted = () => {
		const fork = body.forkStop?.() ?? null;
		const held = to !== null && total(moved) > given ? ` ${total(moved) - given} of it still in your bag for ${to}: do_step give hands it over.` : '';
		return end('INTERRUPTED', fork?.reasonCode ?? stop?.code ?? 'DANGER', `${fork?.message ?? stop?.why ?? 'Danger stopped the chest order'}; ${done()} so far.${held}`);
	};

	const walk = async (type, args, o, ms) => {
		const night = nightMoveStop(o, type, args, { openSky: body.openSky?.() ?? null });
		if (night !== null) { stop = { code: 'NIGHT', why: `Waiting for morning: ${night}` }; return null; }
		const result = await body.act(type, { ...args, timeoutMs: Math.max(1_000, Math.min(ms, left())) });
		if (result?.state === 'RUNNING' && typeof result.actionId === 'string') running = result;
		if (body.interrupted?.() !== true && isDanger(result, result?.reasonCode === 'HOSTILE_NEAR' ? await body.observe() : null)) stop = { code: 'DANGER', why: `${result.reasonCode}: ${String(result.message ?? '').slice(0, 160)}` };
		return result;
	};
	/** Beside the chest, within arm's reach. It never digs or builds: the chest stands in somebody's home. */
	const goTo = async (cell, close = false) => {
		const spot = { x: cell.x + 0.5, y: cell.y, z: cell.z + 0.5 };
		let last = null;
		for (const type of ['far', 'navigate_to', 'travel_to']) {
			const o = await body.observe(), at = bodyAt(o);
			if (at === null) return false;
			const there = eyeDistance(at, cell) <= (close ? 2.2 : REACH) && Math.abs(at.y - cell.y) <= 2;
			if (there) return true;
			const away = Math.hypot(at.x - spot.x, at.z - spot.z);
			if (type === 'far' && away <= NEAR) continue;
			if (left() <= 0) return false;
			last = type === 'navigate_to' ? await walk(type, { ...spot, tolerance: close ? 1.2 : 2, sprint: false }, o, 20_000)
				: await walk('travel_to', { ...spot, tolerance: type === 'far' ? 8 : 2, build: false }, o, type === 'far' ? 120_000 : 60_000);
			if (over()) return false;
		}
		const at = bodyAt(await body.observe());
		if (at !== null && eyeDistance(at, cell) <= REACH + 0.4 && Math.abs(at.y - cell.y) <= 2.5) return true;
		lastWhy = `no way to the chest at ${cellText(cell)}: ${last?.reasonCode ?? 'out of reach'}`;
		return false;
	};

	/** The open chest: { menu, size, rows }, or null when none is open or it could not be read whole. */
	const read = async () => {
		for (let tries = 0; tries < 2; tries++) {
			let page;
			try { page = await body.menu(named === null ? undefined : { title: true }); } catch { continue; }
			const menuId = page?.menu?.menuId ?? page?.menu?.type;
			if (!SCREEN.test(String(menuId ?? ''))) return null;
			const size = page.menu.slotCount - PLAYER_SLOTS;
			const rows = pageRows(page).filter((row) => Number.isSafeInteger(row.slot) && row.slot >= 0 && row.slot < size);
			const menu = { menuId, containerId: page.menu.containerId, stateId: page.menu.stateId };
			const title = page.menu.title ?? '';
			if (page.coverage !== undefined && new Set(rows.map((row) => row.slot)).size !== size) { if (tries === 0) continue; return { menu, size, title, rows: null }; }
			return { menu, size, title, rows: rows.filter((row) => row.count > 0 && bare(row.itemId) !== 'air')
				.map((row) => ({ slot: row.slot, id: bare(row.itemId), itemId: row.itemId, count: row.count, max: row.maxStackSize ?? 64, fingerprint: row.fingerprint })) };
		}
		return null;
	};
	const close = async (menu) => {
		for (let tries = 0; tries < (menu === null ? 4 : 2); tries++) {
			let latest = menu;
			// A read that fails still leaves the screen to close: the last known numbers are tried.
			try { const page = await body.menu(); if (page?.menu) { latest = { menuId: page.menu.menuId ?? page.menu.type, containerId: page.menu.containerId, stateId: page.menu.stateId }; if (!SCREEN.test(String(latest.menuId))) return; } } catch { if (menu === null) continue; }
			if (latest === null) return;
			const shut = await (body.closeMenu ?? ((args) => body.act('menu_close', args)))(latest);
			if (shut?.state === 'SUCCEEDED') return;
		}
	};

	/** One shift click: the whole stack goes to the other side. The game's answer carries the screen's next number, so no new read is needed. */
	const shift = async (open, slot, row) => {
		const result = await body.act('menu_click', { ...open.menu, slot, button: 0, clickType: 'QUICK_MOVE', expectedItemId: row.itemId, expectedCount: row.count, ...(row.fingerprint ? { expectedFingerprint: row.fingerprint } : {}) });
		const state = /stateId=(\d+)/.exec(String(result?.message ?? ''))?.[1];
		if (state !== undefined) open.menu.stateId = Number(state);
		return result?.state !== 'SUCCEEDED' ? (/^(INTERRUPTED|CANCELLED|TIMED_OUT|RUNNING)$/.test(result?.state) ? 'stopped' : 'changed') : result.reasonCode === 'MENU_INPUT_NO_CHANGE' ? 'no room' : 'moved';
	};
	const exact = async (open, from, to, count, itemId) => (await body.act('menu_transfer',
		{ menuId: open.menu.menuId, sourceSlot: from, destinationSlot: to, count, expectedItemId: itemId, timeoutMs: 5_000 }))?.state === 'SUCCEEDED';
	const menuSlot = (size, slot) => (slot < 9 ? size + 27 + slot : size + slot - 9);

	/**
	 * Moves what is wanted between the bag and the open chest. What moved is counted in the bot's own bag: a hopper or another
	 * player may take from the chest or fill it meanwhile, and that is neither put in nor taken by this order.
	 */
	const moveStacks = async (open) => {
		// "My pickaxe" with two kinds in the chest: none is taken, the person says which.
		if (job === 'take') for (const want of wants) {
			if (!TOOL.test(want.id) || want.got > 0) continue;
			const kinds = [...countsOf(open.rows).keys()].filter((id) => oneOfKind(want.id, id));
			if (kinds.length > 1) { which = { want: want.id, kinds }; return { open, noRoom: false }; }
			if (kinds.length === 1) want.count ??= 1;
		}
		const printed = (bag) => { const counts = new Map(); for (const row of bag.values()) { const key = `${row.itemId}|${row.fingerprint ?? ''}`; counts.set(key, (counts.get(key) ?? 0) + row.count); } return counts; };
		const putting = job === 'put';
		const first = bagSlots(await body.observe()), before = countsOf(first.values()), prints = printed(first);
		const base = new Map(wants.map((want) => [want, want.got]));
		const settle = (bag) => {
			const after = countsOf(bag.values());
			const delta = new Map();
			for (const id of new Set([...before.keys(), ...after.keys()])) {
				const n = ((after.get(id) ?? 0) - (before.get(id) ?? 0)) * (putting ? -1 : 1);
				if (n > 0 && (wants.length === 0 || wants.some((want) => matches(want.id, id)))) delta.set(id, n);
			}
			for (const want of wants) want.got = base.get(want);
			for (const [id, n] of delta) {
				let rest = n;
				for (const want of wants.filter((row) => fits(row, id))) { const part = want.count === null ? rest : Math.min(rest, want.count - want.got); want.got += part; rest -= part; }
			}
			return delta;
		};
		let current = open, noRoom = false, fresh = true;
		const spare = putting && wants.length === 0 ? new Set(spareStacks(first).map((row) => row.slot)) : null;
		rounds: for (let idle = 0; idle < MAX_REREADS && !over() && left() > 0;) {
			const bag = bagSlots(await body.observe());
			settle(bag);
			const from = putting ? [...bag.values()] : current.rows;
			const slotOf = (row) => (putting ? menuSlot(current.size, row.slot) : row.slot);
			// The largest stacks first, so a count is met with the fewest clicks.
			const stacks = from.filter((row) => (wants.length === 0 ? spare === null || spare.has(row.slot) : wantOf(row.id) !== null)).sort((a, b) => b.count - a.count);
			if (stacks.length === 0) break;
			let clicks = 0, changed = false, part = null;
			noRoom = false;
			const blocked = new Set();
			fresh = false;
			for (const row of stacks) {
				const want = wantOf(row.id);
				if (wants.length > 0 && want === null) continue;
				const need = want?.count == null ? row.count : want.count - want.got;
				if (row.count > need) { part ??= { row, need }; continue; }
				// Whatever goes only in part leaves the rest in its slot: found by the read after this round.
				if (blocked.has(row.id)) continue;
				const outcome = await shift(current, slotOf(row), row);
				if (outcome === 'stopped') break rounds;
				if (outcome === 'no room') { noRoom = true; blocked.add(row.id); continue; }
				if (outcome === 'changed') { changed = true; break; }
				if (want !== null) want.got += row.count;
				if (++clicks >= MAX_MOVES) break;
			}
			if (clicks === 0 && !changed && part !== null) {
				// Less than a stack: onto a part stack of the same thing, else into a free slot, by the exact number.
				const side = putting ? current.rows : [...bag.values()], room = putting ? current.size : PLAYER_SLOTS;
				const taken = new Set(side.map((row) => row.slot));
				const onto = side.find((row) => sameStack(row, part.row) && row.count < row.max);
				const free = Array.from({ length: room }, (_, slot) => slot).find((slot) => !taken.has(slot));
				const to = onto?.slot ?? free;
				if (to === undefined) { noRoom = true; break; }
				const count = Math.min(part.need, onto === undefined ? part.row.count : onto.max - onto.count);
				if (!(await exact(current, slotOf(part.row), putting ? to : menuSlot(current.size, to), count, part.row.itemId))) { if (over()) break; changed = true; } else clicks = 1;
			}
			const next = await read();
			if (next === null || next.rows === null) break;
			current = next;
			fresh = true;
			if (clicks === 0 && !changed) break;
			idle = clicks > 0 ? 0 : idle + 1;
		}
		// A stop cut the round short: the bag says what had moved by then, and the chest is read once more before it is closed.
		const last = bagSlots(await body.observe()), delta = settle(last);
		if (!fresh) { const page = await read(); if (page?.rows) current = page; else unsure = true; }
		for (const [id, n] of delta) moved.set(id, (moved.get(id) ?? 0) + n);
		if (to !== null) for (const [key, n] of printed(last)) {
			const came = n - (prints.get(key) ?? 0);
			if (came > 0 && delta.has(bare(key.split('|')[0]))) gifts.set(key, (gifts.get(key) ?? 0) + came);
		}
		return { open: current, noRoom };
	};
	const tidy = async (open) => {
		for (const [from, to, count, itemId] of tidyMoves(open.rows, open.size)) {
			if (over() || left() <= 0) break;
			if (!(await exact(open, from, to, count, itemId))) { lastWhy = 'the chest changed while it was being tidied'; break; }
			tidied += 1;
		}
		return (await read()) ?? open;
	};

	/** Opens the chest at a cell, does the job there and closes it. nameOnly: only reads what it holds and gives its own name. */
	const visit = async (cell, nameOnly = false) => {
		if (!nameOnly) tried.add(cellText(cell));
		step(`${nameOnly ? 'read' : job}: go to the ${cell.id ?? 'chest'} at ${cellText(cell)}`);
		if (!(await goTo(cell))) return;
		let open = null, clicked = false;
		// Whatever comes back from the click, danger too, no screen is left open.
		try {
			for (const nearer of [false, true]) {
				if (nearer && !(await goTo(cell, true))) return;
				const o = await body.observe();
				const here = [...(o.blocks ?? []), ...(o.nearbyContainers ?? [])].find((row) => cellText(row) === cellText(cell));
				// A use on another block could be anything (a bed, TNT): only a chest seen there now is clicked.
				if (!here || !CONTAINER.test(bare(here.blockId))) { lastWhy = `no chest seen at ${cellText(cell)}${here ? ` (${bare(here.blockId)})` : ''}`; continue; }
				const risk = hostileOn(o) ?? piglinNear(o);
				if (risk !== null) { stop = { code: 'HOSTILE_NEAR', why: `Stopped before opening the chest: ${risk}` }; return; }
				cell.id = bare(here.blockId);
				let opened = null;
				for (const face of facesToward(cell, bodyAt(o))) {
					clicked = true;
					opened = await body.act('interact_block', { x: cell.x, y: cell.y, z: cell.z, face, hand: 'main', expectedItemId: o.inventory?.selectedItem ?? 'minecraft:air' });
					if (opened?.reasonCode !== 'TARGET_OBSTRUCTED') break;
				}
				if (over()) return;
				if (opened?.state !== 'SUCCEEDED') { lastWhy = `the chest at ${cellText(cell)} did not open: ${opened?.reasonCode ?? 'failed'}`; if (opened?.reasonCode === 'TARGET_OBSTRUCTED') continue; return; }
				open = await read();
				if (open === null) lastWhy = `the chest at ${cellText(cell)} did not open: something may stand on its lid`;
				break;
			}
			if (open === null) return;
			if (open.rows === null) { lastWhy = `the chest at ${cellText(cell)} could not be read whole`; return; }
			if (nameOnly) { /* read above */ } else if (job === 'put' || job === 'take') {
				const result = await moveStacks(open);
				open = result.open;
				if (job === 'put') full = result.noRoom; else bagFull = result.noRoom;
			} else if (job === 'tidy') open = await tidy(open);
			if (unsure) ledger.chests.delete(`${cell.dimension}|${cellText(cell)}`);
			else if (open.rows !== null) {
				const entry = { x: cell.x, y: cell.y, z: cell.z, dimension: cell.dimension, id: cell.id, size: open.size, free: open.size - open.rows.length, items: countsOf(open.rows) };
				rememberChest(ledger, entry);
				if (nameOnly) return open.title;
				used.push(entry);
			}
		} finally { if (clicked) await close(open?.menu ?? null); }
	};

	/** The next chest to go to, or null. One the order names is the only one. */
	const next = (o) => {
		const here = bodyAt(o), dimension = o.world?.dimension ?? 'minecraft:overworld';
		if (at !== null) return tried.has(cellText(at)) ? null : { ...at, dimension };
		if (found !== null) return found.chests.find((row) => !tried.has(cellText(row))) ?? null;
		if (tried.size >= MAX_CHESTS || here === null) return null;
		const rows = new Map();
		for (const row of [...(o.seenResources ?? []).filter((one) => one.kind === 'container' && one.enclosed !== true), ...(o.blocks ?? []), ...(o.nearbyContainers ?? [])]) {
			const id = bare(row.id ?? row.blockId);
			if (finite(row) && PLAIN.test(id) && (row.dimension ?? dimension) === dimension) rows.set(cellText(row), { x: row.x, y: row.y, z: row.z, dimension, id, structure: rows.get(cellText(row))?.structure ?? row.structure });
		}
		for (const row of known()) if (row.dimension === dimension && PLAIN.test(row.id)) rows.set(cellText(row), { ...rows.get(cellText(row)), x: row.x, y: row.y, z: row.z, dimension, id: row.id, known: row });
		const away = (row) => Math.hypot(row.x + 0.5 - here.x, row.y - here.y, row.z + 0.5 - here.z);
		// A take goes first to a chest remembered to hold it; a put to one used before, and to a village's or a temple's last.
		const rank = (row) => {
			if (job === 'take' && wants.length > 0 && row.known) return [...row.known.items.keys()].some((id) => wantOf(id) !== null) ? 0 : 3;
			if (job === 'put' && row.known) return row.known.free > 0 ? 0 : 3;
			return row.structure ? 2 : 1;
		};
		return [...rows.values()].filter((row) => !tried.has(cellText(row)) && away(row) <= SEARCH).sort((a, b) => rank(a) - rank(b) || away(a) - away(b))[0] ?? null;
	};
	/** Whether another chest should be opened after the ones so far. */
	const unfinished = async () => {
		if (unsure || which !== null) return false;
		if (used.length === 0) return true;
		if (job === 'put') return full;
		if (job !== 'take' || wants.length === 0 || bagFull) return false;
		return wants.some((want) => (want.count === null ? want.got === 0 : want.got < want.count));
	};

	const first = await body.observe();
	if (bodyAt(first) === null) return end('FAILED', 'OBSERVATION_UNAVAILABLE', 'Own position unknown.');
	if (job === 'put') {
		const bag = bagSlots(first);
		const have = wants.length === 0 ? spareStacks(bag) : [...bag.values()].filter((row) => wantOf(row.id) !== null);
		if (have.length === 0) return end('FAILED', 'NOTHING_TO_PUT', wants.length === 0 ? 'Nothing spare in the bag: tools, armour, food, torches and one stack to build with stay. Name items to put them away too.'
			: `Not in the bag: ${wants.map((want) => want.id).join(', ')}. Worn armour and the off hand are not put away by this.`);
	}
	if (named !== null && at === null) {
		search = await namedChestSearch(named, { body, ledger, goTo, over, left, step, walk: async (type, args, ms) => walk(type, args, await body.observe(), ms),
			openForName: async (cell) => (await visit(cell, true)) ?? null });
		found = await search();
		if (over()) return halted();
	}
	while (!over() && left() > 0 && await unfinished()) {
		const o = await body.observe();
		const cell = next(o);
		if (cell === null) {
			if (found !== null) {
				if (used.length === 0 && tried.size === 0 || job !== 'take') break;
				found = { ...found, ...await search(tried) };
				if (found.chests.length === 0) break;
				continue;
			}
			if (looked || at !== null || used.length > 0 && job !== 'take') break;
			looked = true;
			step('look round for a chest');
			await body.look?.({ pitch: 10, untilSeen: () => null });
			continue;
		}
		await visit(cell);
	}
	if (over()) return halted();

	/** Carries what the chest gave to the player who asked: each thing by its own mark, so the bot's own like it stays. */
	let handed = null;
	if (to !== null && gifts.size > 0) {
		for (const [key, count] of gifts) {
			const [itemId, print] = key.split('|');
			step(`bring ${count} ${bare(itemId)} to ${to}`);
			const result = await body.give({ targetSelector: to, itemId, count, ...(print === '' ? {} : { expectedFingerprint: print }), timeoutMs: Math.max(MIN_GIVE_MS, left()) });
			if (result?.reasonCode === 'GIVEN') { given += count; continue; }
			if (result?.state === 'RUNNING' && typeof result.actionId === 'string') running = result;
			if (body.interrupted?.() !== true && isDanger(result, result?.reasonCode === 'HOSTILE_NEAR' ? await body.observe() : null)) stop = { code: 'DANGER', why: `${result.reasonCode}: ${String(result.message ?? '').slice(0, 160)}` };
			if (over()) return halted();
			handed = `${count} ${bare(itemId)} not handed to ${to}: ${result?.reasonCode ?? 'failed'}${result?.message ? `, ${String(result.message).slice(0, 200)}` : ''}`;
			break;
		}
	}

	const why = lastWhy === null ? '' : ` Last: ${lastWhy}.`;
	const now1 = used.length === 0 ? '' : ` Now in the chest at ${used.map(told).join('; ')}.`;
	const others = known().filter((row) => !used.some((one) => cellText(one) === cellText(row) && one.dimension === row.dimension)).slice(0, 4);
	const rest = others.length === 0 ? '' : ` Other chests as last seen: ${others.map(told).join('; ')}.`;
	if (unsure) return end('FAILED', 'CHEST_UNREAD', `The chest could not be read again after the moves; by your bag you ${done()}.${now1}`);
	if (used.length === 0 && found !== null && tried.size === 0 && left() > 0) {
		const names = found.choices.slice(0, 8).map((row) => `${nameOf(row)}${cellText(row)}`).join('; ');
		if (found.several) return end('FAILED', 'WHICH_ONE', `More than one chest fits "${named}": ${names}. Nothing opened for it; ask which, or name its place with at.`);
		return end('FAILED', 'NO_CHEST_NAMED', `No chest called "${named}" found within ${SEARCH} blocks or behind the doors near. ${names === '' ? 'No chest met has a sign or a name.' : `Chests met: ${names}.`} Nothing taken; ask where it stands.${rest}`);
	}
	if (which !== null) return end('FAILED', 'WHICH_ONE', `The chest holds more than one ${which.want}: ${which.kinds.join(', ')}. ${done()[0].toUpperCase()}${done().slice(1)}; ask which one, then take it by its full id.${now1}`);
	if (used.length === 0) {
		if (left() <= 0) return end('TIMED_OUT', 'CHEST_TIMED_OUT', `Time ran out before a chest was open.${why}`);
		if (tried.size > 0) return end('FAILED', 'CHEST_NOT_OPENED', `No chest opened.${why}${rest}`);
		return end('FAILED', 'NO_CHEST', `No chest or barrel seen within ${SEARCH} blocks. Name its place with at, or craft one (8 planks) and place it.${rest}`);
	}
	if (job === 'look') return end('SUCCEEDED', 'CHEST_READ', `In the chest at ${used.map(told).join('; ')}.${rest}`);
	if (job === 'tidy') return end(lastWhy === null && left() > 0 ? 'SUCCEEDED' : 'FAILED', lastWhy === null && left() > 0 ? 'CHEST_TIDIED' : 'CHEST_NOT_TIDIED', `${tidied} moves.${why}${now1}`);
	const short = wants.filter((want) => (want.count === null ? want.got === 0 : want.got < want.count)).map((want) => `${want.id} ${want.got}${want.count === null ? '' : ` of ${want.count}`}`);
	const did = `${done()[0].toUpperCase()}${done().slice(1)}.`;
	if (handed !== null) return end('FAILED', 'NOT_HANDED_OVER', `${did} ${handed}.${now1}`);
	const gave = given === 0 ? '' : ` ${to} has ${given === total(moved) ? 'all of it' : `${given} of it`} now.`;
	if (left() <= 0 && (given === 0 || short.length > 0)) return end('TIMED_OUT', 'CHEST_TIMED_OUT', `Time ran out. ${did}${gave}${now1}`);
	if (job === 'put') {
		if (full) return end('FAILED', 'CHEST_FULL', `${did} The rest did not fit: place another chest or tidy this one.${now1}`);
		if (total(moved) === 0) return end('FAILED', 'NOTHING_TO_PUT', `${did}${why}${now1}`);
		return end('SUCCEEDED', 'PUT_IN_CHEST', `${did}${short.length > 0 ? ` The bag held no more: ${short.join(', ')}.` : ''}${now1}`);
	}
	if (bagFull) return end('FAILED', 'BAG_FULL', `${did}${gave} No room in the bag for the rest: put something away first.${now1}`);
	if (short.length > 0) return end('FAILED', 'NOT_IN_CHEST', `${did}${gave} Not found: ${short.join(', ')}; opened ${used.length} ${used.length === 1 ? 'chest' : 'chests'}.${why}${now1}${rest}`);
	return total(moved) === 0 ? end('FAILED', 'NOT_IN_CHEST', `The chest is empty.${now1}${rest}`) : end('SUCCEEDED', given > 0 ? 'HANDED_OVER' : 'TAKEN_FROM_CHEST', `${did}${gave}${now1}`);
}
