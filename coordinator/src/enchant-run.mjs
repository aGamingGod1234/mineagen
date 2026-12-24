// enchant: put one enchantment on an item in the bag, as a player does: stand at an enchanting table, lay the item and
// lapis in, read the three offers, press the best one it can pay, take everything back and shut the screen.
// A carried table is set down and picked up again; lapis it lacks is mined first (obtain). What an offer costs is only
// known on the open screen. Reached through do_step enchant, which exists with skills.enchant on.
import { bodyDanger } from './fork-rule.mjs';
import { facesToward, pageRows } from './loot-step.mjs';
import { nightMoveStop } from './night-cover.mjs';
import { hostileOn, isDanger, placementCells } from './obtain-runner.mjs';

export const ENCHANT_DEFAULT_TIMEOUT_MS = 300_000;
export const ENCHANT_MIN_TIMEOUT_MS = 30_000;
export const ENCHANT_MAX_TIMEOUT_MS = 900_000;
const MENU = 'minecraft:enchantment';
const TABLE = 'enchanting_table';
const LAPIS = 'lapis_lazuli';
const ITEM_SLOT = 0, LAPIS_SLOT = 1;
const REACH = 4.4;
// A table in view farther than this is no errand for one enchantment; the order's own table may lie anywhere it names.
const TABLE_WALK = 48;
const NEAR = 24;
const MAX_ITEMS = 4;
const MENU_MS = 5_000;
// What the end of the order keeps for itself: the walk to the table, the screen and picking the table up.
const TABLE_MS = 60_000;
const MATERIALS = ['netherite', 'diamond', 'iron', 'golden', 'chainmail', 'copper', 'turtle', 'stone', 'leather', 'wooden'];
const WORN = { helmet: 'head', chestplate: 'chest', leggings: 'legs', boots: 'feet' };
/** InventoryMenu's armour slots, by the name a worn piece's row carries. */
const ARMOUR_SLOT = { head: 5, chest: 6, legs: 7, feet: 8 };

const bare = (value) => String(value ?? '').replace(/^minecraft:/, '');
const id = (value) => `minecraft:${bare(value)}`;
const finite = (row) => [row?.x, row?.y, row?.z].every(Number.isFinite);
const bodyAt = (o) => (finite(o?.position) ? o.position : finite(o?.player) ? o.player : null);
const eyeDistance = (body, cell) => Math.hypot(cell.x + 0.5 - body.x, cell.y + 0.5 - body.y - 1.62, cell.z + 0.5 - body.z);
const material = (itemId) => { const at = MATERIALS.findIndex((name) => itemId.startsWith(`${name}_`)); return at < 0 ? MATERIALS.length : at; };

/** Bag and armour rows with a real inventory slot number (null for a worn or offhand piece). */
function rowsOf(o) {
	const selected = o?.inventory?.selectedSlot;
	return (o?.inventory?.items ?? []).filter((row) => row?.count > 0).map((row) => ({ itemId: bare(row.itemId), count: row.count, name: row.slot,
		slot: Number.isSafeInteger(row.slot) && row.slot >= 0 && row.slot < 36 ? row.slot : row.slot === 'mainhand' && Number.isSafeInteger(selected) ? selected : null }));
}
const heldOf = (o, itemId) => rowsOf(o).filter((row) => row.itemId === itemId).reduce((n, row) => n + row.count, 0);

/** The rows an asked item means, best material first: an id, or the kind of thing it is ("pickaxe", "helmet"). */
export function enchantCandidates(o, item) {
	const want = bare(item);
	return rowsOf(o).filter((row) => row.itemId === want || row.itemId.endsWith(`_${want}`))
		.sort((a, b) => material(a.itemId) - material(b.itemId) || Number(a.slot === null) - Number(b.slot === null));
}

/** A bag slot's place on the enchanting screen: item, lapis, then the 27 of the bag, then the hotbar. */
export const screenSlot = (slot) => (slot < 9 ? slot + 29 : slot - 7);

/** The offers an open enchanting screen shows: [{ button, level, levels, lapis, payable, clue }], cheapest first. */
export function enchantOffers(page) {
	const options = page?.menu?.details?.options;
	return pageRows({ entries: options }).filter((row) => Number.isSafeInteger(row?.buttonId) && row.requiredLevel > 0)
		.map((row) => ({ button: row.buttonId, level: row.requiredLevel, levels: row.levelCost, lapis: row.materialCost, payable: row.enabled === true,
			clue: row.clueEnchantmentId === undefined ? null : `${bare(row.clueEnchantmentId)}${row.clueLevel > 0 ? ` ${row.clueLevel}` : ''}` }))
		.sort((a, b) => a.button - b.button);
}
const offerText = (offer) => `level ${offer.level} for ${offer.levels} level(s) and ${offer.lapis} lapis${offer.clue === null ? '' : ` (${offer.clue} and maybe more)`}`;

/** The enchantment lines of an item's own tooltip: under its name, before the first empty line. */
export function enchantmentsOf(row) {
	const lines = Array.isArray(row?.tooltip) ? row.tooltip.slice(1) : [];
	const end = lines.findIndex((line) => String(line).trim() === '');
	return (end < 0 ? lines : lines.slice(0, end)).map(String);
}

/**
 * enchant: { levels?: the most levels to spend (1 to 3), minLevel?: the lowest offer worth taking, x?, y?, z?: a table it knows }.
 * obtain(item, count, timeoutMs) fetches what is missing; placed is the ledger of stations to pick up again; level()
 * reads the experience level, or null. Returns { state, reasonCode, item, enchantments, offers, message }.
 */
export async function runEnchant({ item, enchant = {}, timeoutMs = ENCHANT_DEFAULT_TIMEOUT_MS }, body, { now = Date.now, obtain, placed = [], level = async () => null } = {}) {
	const most = enchant.levels ?? 3;
	const deadline = now() + timeoutMs;
	const left = () => deadline - now();
	let stop = null, running = null, screen = null, lastWhy = null, offers = [], current = null, off = null, laid = null;
	const step = (text) => body.note?.(text);
	const end = (state, reasonCode, message, extra = {}) => ({ state, reasonCode, item: bare(current?.itemId ?? item), asked: bare(item),
		...(offers.length > 0 ? { offers: offers.map(offerText) } : {}), ...extra, message,
		...(running === null ? {} : { running: { actionId: running.actionId, ...(running.recoveryHint === undefined ? {} : { recoveryHint: running.recoveryHint }) } }) });
	const over = () => stop !== null || body.interrupted?.() === true || body.stopped?.() === true || left() <= 0;
	const halted = () => {
		if (body.stopped?.() === true) return end('CANCELLED', 'CANCELLED', 'Cancelled.');
		const fork = body.forkStop?.() ?? null;
		if (stop === null && body.interrupted?.() !== true) return end('TIMED_OUT', 'ENCHANT_TIMED_OUT', `The time ran out before the enchantment${lastWhy === null ? '' : `; last: ${lastWhy}`}.`);
		return end('INTERRUPTED', stop?.code ?? fork?.reasonCode ?? 'DANGER', `${stop?.why ?? fork?.message ?? 'Danger stopped the order'}; nothing enchanted yet.`);
	};
	const act = async (type, args) => {
		if (over()) return { state: 'INTERRUPTED', reasonCode: 'DANGER' };
		const result = await body.act(type, Number.isFinite(args.timeoutMs) ? { ...args, timeoutMs: Math.max(1_000, Math.min(args.timeoutMs, left())) } : args);
		if (result?.state === 'RUNNING' && typeof result.actionId === 'string') running = result;
		if (result?.state !== 'SUCCEEDED') lastWhy = `${type} ${result?.reasonCode ?? 'failed'}`;
		if (body.interrupted?.() !== true && isDanger(result, result?.reasonCode === 'HOSTILE_NEAR' ? await body.observe() : null)) stop = { code: 'DANGER', why: `${result.reasonCode}: ${String(result.message ?? '').slice(0, 160)}` };
		return result;
	};
	const read = async () => {
		for (let tries = 0; ; tries++) {
			try {
				const page = await body.menu();
				const type = page?.menu?.menuId ?? page?.menu?.type;
				return page?.menu ? { page, menu: { ...page.menu, type } } : null;
			} catch (error) { if (tries >= 2) { lastWhy = `screen unreadable: ${String(error?.message ?? error).slice(0, 80)}`; return null; } }
		}
	};
	const session = (menu) => ({ menuId: menu.type, containerId: menu.containerId, stateId: menu.stateId });
	/** Shuts our screen, the item first back in its own slot; the game itself puts whatever is left on the table back in the bag. */
	const shut = async () => {
		if (screen === null) return true;
		const back = laid;
		laid = null;
		if (back !== null) await move(ITEM_SLOT, screenSlot(back.slot), 1, back.itemId);
		const open = await read();
		if (open?.menu.type === 'minecraft:inventory') { screen = null; return true; }
		const result = await body.closeMenu(session(open?.menu ?? screen));
		if (result?.state === 'SUCCEEDED') screen = null;
		return screen === null;
	};

	const walkTo = async (cell) => {
		let o = await body.observe(), at = bodyAt(o);
		if (at === null) return false;
		if (eyeDistance(at, cell) <= REACH) return true;
		const spot = { x: cell.x + 0.5, y: cell.y, z: cell.z + 0.5 };
		const legs = Math.hypot(spot.x - at.x, spot.z - at.z) > NEAR ? [['travel_to', { ...spot, tolerance: 6, build: false, timeoutMs: 180_000 }], ['navigate_to', { ...spot, tolerance: 2, sprint: false, timeoutMs: 30_000 }]]
			: [['navigate_to', { ...spot, tolerance: 2, sprint: false, timeoutMs: 30_000 }]];
		for (const [type, args] of legs) {
			const night = nightMoveStop(o, type, args, { openSky: body.openSky?.() ?? null });
			if (night !== null) { stop = { code: 'NIGHT', why: `Waiting for morning: ${night}` }; return false; }
			await act(type, args);
			if (over()) return false;
			o = await body.observe();
		}
		at = bodyAt(o);
		return at !== null && eyeDistance(at, cell) <= REACH;
	};
	const passed = new Set();
	const key = (cell) => `${cell.x},${cell.y},${cell.z}`;
	/** The tables to try: the one the order names, then those in view, nearest first. */
	const tableSeen = (o) => {
		const at = bodyAt(o);
		if (at === null) return null;
		const named = finite(enchant) ? [{ x: enchant.x, y: enchant.y, z: enchant.z }] : [];
		const seen = (o.continuity?.rememberedSections ?? []).includes('blocks') ? [] : (o.blocks ?? []).filter((row) => bare(row?.blockId) === TABLE && finite(row) && eyeDistance(at, row) <= TABLE_WALK)
			.sort((a, b) => eyeDistance(at, a) - eyeDistance(at, b));
		const cell = [...named, ...seen].find((one) => !passed.has(key(one)));
		return cell === undefined ? null : { x: cell.x, y: cell.y, z: cell.z };
	};
	/** A carried table is set down beside the body. */
	const placeTable = async () => {
		const o = await body.observe();
		const near = typeof body.blocksNear === 'function' ? await body.blocksNear() : [];
		for (const cell of placementCells({ ...o, blocks: [...near, ...(o.blocks ?? [])] }).slice(0, 8)) {
			const result = await act('place_block', { x: cell.x, y: cell.y, z: cell.z, face: cell.face, itemId: id(TABLE) });
			if (result?.state === 'SUCCEEDED') {
				placed.push({ kind: TABLE, x: cell.x, y: cell.y, z: cell.z, dimension: o.world?.dimension ?? null });
				step(`placed the enchanting table at ${key(cell)}`);
				return { x: cell.x, y: cell.y, z: cell.z };
			}
			if (over()) return null;
		}
		return null;
	};
	const openTable = async (cell) => {
		const o = await body.observe();
		const risk = bodyDanger(o) ?? hostileOn(o);
		if (risk) { stop = { code: 'DANGER', why: `before opening the table: ${risk}` }; return false; }
		// Only a table seen there is used: a cell the order names could by now hold anything.
		const at = (rows) => rows.find((row) => row?.x === cell.x && row.y === cell.y && row.z === cell.z);
		const there = at(o.blocks ?? []) ?? at(typeof body.blocksNear === 'function' ? await body.blocksNear() : []);
		if (bare(there?.blockId) !== TABLE) { lastWhy = `no enchanting table seen at ${key(cell)}${there ? ` (${bare(there.blockId)})` : ''}`; return false; }
		const hand = id(rowsOf(o).find((row) => row.slot !== null && row.slot === o.inventory?.selectedSlot)?.itemId ?? 'air');
		for (const face of facesToward(cell, bodyAt(o))) {
			const opened = await act('interact_block', { ...cell, face, hand: 'main', expectedItemId: hand });
			if (opened?.state === 'SUCCEEDED') {
				const open = await read();
				screen = open?.menu ?? null;
				return open?.menu.type === MENU;
			}
			if (opened?.reasonCode !== 'TARGET_OBSTRUCTED' || over()) return false;
		}
		return false;
	};
	const move = async (from, to, count, itemId) => {
		const open = await read();
		if (open?.menu.type !== MENU) { lastWhy ??= 'the screen closed'; return false; }
		return (await act('menu_transfer', { ...session(open.menu), sourceSlot: from, destinationSlot: to, count, expectedItemId: id(itemId), timeoutMs: MENU_MS }))?.state === 'SUCCEEDED';
	};
	/** Lays in lapis, as much as the dearest offer takes, from as many stacks as that needs. */
	const layLapis = async (o) => {
		let need = most;
		for (const row of rowsOf(o).filter((one) => one.itemId === LAPIS && one.slot !== null)) {
			if (need <= 0) break;
			const n = Math.min(need, row.count);
			if (await move(screenSlot(row.slot), LAPIS_SLOT, n, LAPIS)) need -= n;
			else return false;
		}
		return need < most;
	};
	/** A worn piece comes off first; the table takes only what is in the bag. */
	const takeOff = async (row) => {
		const open = await read();
		if (open === null || open.menu.type !== 'minecraft:inventory' || !Object.hasOwn(ARMOUR_SLOT, row.name)) return false;
		const result = await act('menu_click', { ...session(open.menu), slot: ARMOUR_SLOT[row.name], button: 0, clickType: 'QUICK_MOVE', expectedItemId: id(row.itemId), expectedCount: 1 });
		return result?.state === 'SUCCEEDED' && result.reasonCode !== 'MENU_INPUT_NO_CHANGE';
	};
	const putOn = async (row) => {
		const kind = Object.keys(WORN).find((name) => row.itemId.endsWith(`_${name}`));
		const bag = rowsOf(await body.observe()).find((one) => one.itemId === row.itemId && one.slot !== null);
		return bag !== undefined && (await body.act('equip_item', { sourceSlot: bag.slot, targetSlot: WORN[kind], expectedItemId: id(row.itemId) }))?.state === 'SUCCEEDED';
	};

	const o = await body.observe();
	const all = enchantCandidates(o, item);
	const candidates = all.filter((row) => row.slot !== null || Object.hasOwn(ARMOUR_SLOT, row.name)).slice(0, MAX_ITEMS);
	if (candidates.length === 0) return end('FAILED', 'ITEM_NOT_HELD', all.length > 0 ? `The ${all[0].itemId} is in the off hand: put it in the bag first.` : `No ${bare(item)} in the bag to enchant.`);
	const levelBefore = await level().catch(() => null);
	if (levelBefore === 0 || Number.isSafeInteger(levelBefore) && levelBefore < (enchant.minLevel ?? 1)) return end('FAILED', 'TOO_FEW_LEVELS', `Experience level ${levelBefore}: ${levelBefore === 0 ? 'any enchantment needs at least level 1' : `an offer of level ${enchant.minLevel} needs that level`}. Kill mobs, mine coal, lapis, redstone or diamond ore, or smelt for more.`);

	// A table first in the mind, lapis first in the hand: with no table to be had there is no reason to dig for lapis.
	let table = tableSeen(o);
	if (table === null && heldOf(o, TABLE) === 0) {
		if (heldOf(o, 'obsidian') < 4) return end('FAILED', 'NO_TABLE', `No enchanting table in view, none carried and none named (x,y,z). One takes 4 obsidian, 2 diamonds and 1 book; held: ${heldOf(o, 'obsidian')} obsidian, ${heldOf(o, 'diamond')} diamonds, ${heldOf(o, 'book')} books.`);
		step('no table: make one from the obsidian held');
		const made = await obtain(TABLE, 1, Math.max(ENCHANT_MIN_TIMEOUT_MS, left() - TABLE_MS));
		if (made?.state !== 'SUCCEEDED') return end(made?.state ?? 'FAILED', made?.reasonCode ?? 'NO_TABLE', `No enchanting table: ${made?.message ?? 'it could not be made'}`, made?.running ? { running: made.running } : {});
	}
	if (over()) return halted();
	if (heldOf(await body.observe(), LAPIS) === 0) {
		step('no lapis: fetch some first');
		const got = await obtain(LAPIS, most, Math.max(ENCHANT_MIN_TIMEOUT_MS, left() - TABLE_MS));
		if (got?.state !== 'SUCCEEDED' && heldOf(await body.observe(), LAPIS) === 0) return end(got?.state ?? 'FAILED', got?.reasonCode ?? 'NO_LAPIS', `No lapis lazuli for the table: ${got?.message ?? 'none was found'}`, got?.running ? { running: got.running } : {});
	}

	const noTable = (why) => end('FAILED', 'NO_TABLE', why);
	/** Stands the body at a table it has not given up on, setting the carried one down when none is there. Null once there, else the ending. */
	const approach = async () => {
		while (true) {
			if (over()) return halted();
			const seen = await body.observe();
			if (table === null || passed.has(key(table))) table = tableSeen(seen);
			if (table === null) {
				if (heldOf(seen, TABLE) === 0) return noTable(`No enchanting table could be used${lastWhy === null ? '' : `; last: ${lastWhy}`}.`);
				table = await placeTable();
				if (over()) return halted();
				if (table === null) return noTable(`The carried enchanting table found no place here (${lastWhy ?? 'no free cell'}): stand on open ground.`);
			}
			step(`to the enchanting table at ${key(table)}`);
			if (await walkTo(table)) return null;
			if (over()) return halted();
			lastWhy ??= 'no way to it';
			passed.add(key(table));
		}
	};
	const work = async () => {
		let refused = false;
		for (const row of candidates) {
			const away = await approach();
			if (away !== null) return away;
			current = row;
			let from = row;
			if (row.slot === null) {
				if (!await takeOff(row)) { if (over()) return halted(); lastWhy = `the worn ${row.itemId} did not come off (${lastWhy ?? 'no room in the bag'})`; continue; }
				off = row;
				from = rowsOf(await body.observe()).find((one) => one.itemId === row.itemId && one.slot !== null);
			}
			while (from !== undefined && !await openTable(table)) {
				if (over()) return halted();
				if (!await shut()) return end('FAILED', 'NOT_ENCHANTED', 'Another screen stayed open.');
				passed.add(key(table));
				const next = await approach();
				if (next !== null) return next;
			}
			if (from === undefined || !await move(screenSlot(from.slot), ITEM_SLOT, 1, from.itemId)) { if (over()) return halted(); }
			else {
				// A slot still holding the rest of a stack takes no other item: that one is left to the closing screen.
				if (from.count === 1) laid = { slot: from.slot, itemId: from.itemId };
				if (!await layLapis(await body.observe())) return over() ? halted() : end('FAILED', 'NO_LAPIS', `The lapis did not go into the table (${lastWhy ?? 'none held'}).`);
				const open = await read();
				const before = pageRows(open?.page).find((one) => one.slot === ITEM_SLOT);
				if (open?.menu.type !== MENU || before === undefined) return over() ? halted() : end('FAILED', 'NOT_ENCHANTED', `The table's offers could not be read (${lastWhy ?? 'the screen closed'}).`);
				offers = enchantOffers(open.page);
				const best = offers.filter((offer) => offer.payable && offer.levels <= most).at(-1);
				if (offers.length > 0 && best === undefined) return end('FAILED', offers[0].lapis > (open.menu.details?.materialCount ?? 0) ? 'NO_LAPIS' : 'TOO_FEW_LEVELS',
					`Cannot pay any offer for the ${from.itemId}${Number.isSafeInteger(levelBefore) ? ` at experience level ${levelBefore}` : ''}: ${offers.map(offerText).join('; ')}.`);
				if (best !== undefined && best.level < (enchant.minLevel ?? 1)) return end('FAILED', 'OFFER_TOO_LOW',
					`The best offer it can pay is level ${best.level}, under the ${enchant.minLevel} asked. Bookshelves two blocks from the table, with air between, raise the offers (15 of them give level 30).`);
				if (best !== undefined) {
					step(`take the offer of ${offerText(best)}`);
					const pressed = await act('menu_button', { ...session(open.menu), buttonId: best.button, timeoutMs: MENU_MS });
					const after = pageRows((await read())?.page).find((one) => one.slot === ITEM_SLOT);
					// What the item now is decides, whatever the button answered: a stop can land after the press.
					if (after === undefined || after.itemId === before.itemId && after.fingerprint === before.fingerprint) return over() ? halted() : end('FAILED', 'NOT_ENCHANTED', `The table did not take the offer (${pressed?.reasonCode ?? 'no answer'}).`);
					const enchantments = enchantmentsOf(after);
					if (laid !== null) laid.itemId = after.itemId;
					return end('SUCCEEDED', 'ENCHANTED', `Enchanted the ${from.itemId}${enchantments.length > 0 ? `: ${enchantments.join(', ')}` : ''}, for ${best.levels} level(s) and ${best.lapis} lapis.`, { enchantments });
				}
				// No offer at all: already enchanted, or of a kind no table takes. The next one of the same name may do.
				refused = true;
			}
			if (!await shut()) break;
			if (off !== null && await putOn(off)) off = null;
		}
		if (over()) return halted();
		return refused ? end('FAILED', 'NOT_ENCHANTABLE', `The table makes no offer for ${[...new Set(candidates.map((row) => row.itemId))].join(', ')}: already enchanted, or not a thing a table enchants.`)
			: end('FAILED', 'NOT_ENCHANTED', `The enchantment did not happen (${lastWhy ?? 'the screen did not answer'}).`);
	};
	let result;
	try { result = await work(); }
	finally { if (!await shut()) step('the enchanting screen may still be open'); }
	if (off !== null && (body.stopped?.() === true || !await putOn(off))) result.message += ` The ${off.itemId} is in the bag, not worn.`;
	// Our own table comes along again when a pickaxe is there to break it; without one it would be lost.
	if (placed.some((station) => station.kind === TABLE) && !over()) {
		const pickaxe = rowsOf(await body.observe()).find((row) => row.itemId.endsWith('_pickaxe'));
		const cleaned = pickaxe === undefined ? null : await obtain(pickaxe.itemId, 1, Math.max(ENCHANT_MIN_TIMEOUT_MS, left()));
		if (placed.some((station) => station.kind === TABLE)) result.message += ` The table stands at ${key(table)}${pickaxe === undefined ? ': no pickaxe to take it along' : ''}.`;
		if (cleaned?.running) result.running = cleaned.running;
	}
	return result;
}
