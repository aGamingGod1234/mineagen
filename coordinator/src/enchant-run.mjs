// enchant: put one enchantment on an item in the bag, as a player does: stand at an enchanting table, lay the item and
// lapis in, read the three offers, press the best one it can pay, take everything back and shut the screen.
// A carried table is set down and picked up again; lapis it lacks is mined first (obtain). What an offer costs is only
// known on the open screen. Reached through do_step enchant, which exists with skills.enchant on.
import { pageRows } from './loot-step.mjs';
import { bare, heldOf, id, rowsOf, stationVisit } from './station-visit.mjs';

export const ENCHANT_DEFAULT_TIMEOUT_MS = 300_000;
export const ENCHANT_MIN_TIMEOUT_MS = 30_000;
export const ENCHANT_MAX_TIMEOUT_MS = 900_000;
const MENU = 'minecraft:enchantment';
const TABLE = 'enchanting_table';
const LAPIS = 'lapis_lazuli';
const ITEM_SLOT = 0, LAPIS_SLOT = 1;
const MAX_ITEMS = 4;
const MENU_MS = 5_000;
// What the end of the order keeps for itself: the walk to the table, the screen and picking the table up.
const TABLE_MS = 60_000;
const MATERIALS = ['netherite', 'diamond', 'iron', 'golden', 'chainmail', 'copper', 'turtle', 'stone', 'leather', 'wooden'];
const WORN = { helmet: 'head', chestplate: 'chest', leggings: 'legs', boots: 'feet' };
/** InventoryMenu's armour slots, by the name a worn piece's row carries. */
const ARMOUR_SLOT = { head: 5, chest: 6, legs: 7, feet: 8 };

const material = (itemId) => { const at = MATERIALS.findIndex((name) => itemId.startsWith(`${name}_`)); return at < 0 ? MATERIALS.length : at; };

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
	let offers = [], current = null, off = null, offRow = null, laid = null;
	// The item goes back in its own slot first; the game itself puts whatever is left on the table back in the bag.
	const beforeShut = async (visit) => {
		const back = laid;
		laid = null;
		if (back !== null) await visit.move(ITEM_SLOT, screenSlot(back.slot), 1, back.itemId);
	};
	const visit = stationVisit({ kind: TABLE, menuId: MENU, named: enchant, placed, beforeShut }, body, { now, deadline: now() + timeoutMs });
	const { over, left, step, act, read } = visit;
	const end = (state, reasonCode, message, extra = {}) => ({ state, reasonCode, item: bare(current?.itemId ?? item), asked: bare(item),
		...(offers.length > 0 ? { offers: offers.map(offerText) } : {}), ...extra, message, ...(visit.running === null ? {} : { running: visit.running }) });
	const halted = () => { const stop = visit.halted(); return end(stop.state, stop.reasonCode ?? 'ENCHANT_TIMED_OUT', `${stop.why}; nothing enchanted yet.`); };
	/** Lays in lapis, as much as the dearest offer takes, from as many stacks as that needs. */
	const layLapis = async (o) => {
		let need = most;
		for (const row of rowsOf(o).filter((one) => one.itemId === LAPIS && one.slot !== null)) {
			if (need <= 0) break;
			const n = Math.min(need, row.count);
			if (await visit.move(screenSlot(row.slot), LAPIS_SLOT, n, LAPIS)) need -= n;
			else return false;
		}
		return need < most;
	};
	const inBag = (sample, itemId) => rowsOf(sample).filter((one) => one.itemId === itemId && one.slot !== null);
	/** A worn piece comes off first, never with danger near; the table takes only what is in the bag. Returns its bag row, or null. */
	const takeOff = async (row) => {
		const before = await visit.unsafe(`before taking off the ${row.itemId}`);
		if (before === null || !await visit.quickMove(ARMOUR_SLOT[row.name], row.itemId, 1, 'minecraft:inventory')) return null;
		// A spare of the same kind may lie in the bag: ours is the one in a slot that held none.
		const had = new Set(inBag(before, row.itemId).map((one) => one.slot));
		off = row;
		return offRow = inBag(await body.observe(), row.itemId).find((one) => !had.has(one.slot)) ?? null;
	};
	const putOn = async (row) => {
		const kind = Object.keys(WORN).find((name) => row.itemId.endsWith(`_${name}`));
		const bag = inBag(await body.observe(), row.itemId), own = bag.find((one) => one.slot === offRow?.slot) ?? bag[0];
		return own !== undefined && (await body.wearAgain({ sourceSlot: own.slot, targetSlot: WORN[kind], expectedItemId: id(row.itemId) }))?.state === 'SUCCEEDED';
	};

	const o = await body.observe();
	const all = enchantCandidates(o, item);
	const usable = (rows) => rows.filter((row) => row.slot !== null || Object.hasOwn(ARMOUR_SLOT, row.name)).slice(0, MAX_ITEMS);
	let candidates = usable(all);
	if (candidates.length === 0) return end('FAILED', 'ITEM_NOT_HELD', all.length > 0 ? `The ${all[0].itemId} is in the off hand: put it in the bag first.` : `No ${bare(item)} in the bag to enchant.`);
	const levelBefore = await level().catch(() => null);
	if (levelBefore === 0 || Number.isSafeInteger(levelBefore) && levelBefore < (enchant.minLevel ?? 1)) return end('FAILED', 'TOO_FEW_LEVELS', `Experience level ${levelBefore}: ${levelBefore === 0 ? 'any enchantment needs at least level 1' : `an offer of level ${enchant.minLevel} needs that level`}. Kill mobs, mine coal, lapis, redstone or diamond ore, or smelt for more.`);

	// A table first in the mind, lapis first in the hand: with no table to be had there is no reason to dig for lapis.
	visit.at = visit.seen(o);
	if (visit.at === null && heldOf(o, TABLE) === 0) {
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

	/** Null once the body stands at a table, else the ending. */
	const approach = async () => {
		const why = await visit.approach();
		return why !== null ? end('FAILED', 'NO_TABLE', why) : over() ? halted() : null;
	};
	const work = async () => {
		let refused = false;
		// Digging for lapis and setting the table down move things about in the bag: which slot holds what is read at the table.
		const first = await approach();
		if (first !== null) return first;
		candidates = usable(enchantCandidates(await body.observe(), item));
		if (candidates.length === 0) return end('FAILED', 'ITEM_NOT_HELD', `The ${bare(item)} is no longer in the bag at the table.`);
		for (const row of candidates) {
			const away = await approach();
			if (away !== null) return away;
			current = row;
			let from = row;
			if (row.slot === null) {
				from = await takeOff(row) ?? undefined;
				if (from === undefined) { if (over()) return halted(); visit.lastWhy = `the worn ${row.itemId} did not come off (${visit.lastWhy ?? 'no room in the bag'})`; if (off === null) continue; }
			}
			while (from !== undefined && !await visit.open()) {
				if (over()) return halted();
				if (!await visit.shut()) return end('FAILED', 'NOT_ENCHANTED', 'Another screen stayed open.');
				visit.giveUp();
				const next = await approach();
				if (next !== null) return next;
			}
			// A second table's walk may have moved it once more.
			if (from !== undefined) { const bag = inBag(await body.observe(), from.itemId); from = bag.find((one) => one.slot === from.slot) ?? bag[0]; }
			if (from === undefined || !await visit.move(screenSlot(from.slot), ITEM_SLOT, 1, from.itemId)) { if (over()) return halted(); }
			else {
				// A slot still holding the rest of a stack takes no other item: that one is left to the closing screen.
				if (from.count === 1) laid = { slot: from.slot, itemId: from.itemId };
				if (!await layLapis(await body.observe())) return over() ? halted() : end('FAILED', 'NO_LAPIS', `The lapis did not go into the table (${visit.lastWhy ?? 'none held'}).`);
				const open = await read();
				const before = pageRows(open?.page).find((one) => one.slot === ITEM_SLOT);
				if (open?.menu.type !== MENU || before === undefined) return over() ? halted() : end('FAILED', 'NOT_ENCHANTED', `The table's offers could not be read (${visit.lastWhy ?? 'the screen closed'}).`);
				offers = enchantOffers(open.page);
				const best = offers.filter((offer) => offer.payable && offer.levels <= most).at(-1);
				if (offers.length > 0 && best === undefined) return end('FAILED', offers[0].lapis > (open.menu.details?.materialCount ?? 0) ? 'NO_LAPIS' : 'TOO_FEW_LEVELS',
					`Cannot pay any offer for the ${from.itemId}${Number.isSafeInteger(levelBefore) ? ` at experience level ${levelBefore}` : ''}: ${offers.map(offerText).join('; ')}.`);
				if (best !== undefined && best.level < (enchant.minLevel ?? 1)) return end('FAILED', 'OFFER_TOO_LOW',
					`The best offer it can pay is level ${best.level}, under the ${enchant.minLevel} asked. Bookshelves two blocks from the table, with air between, raise the offers (15 of them give level 30).`);
				if (best !== undefined) {
					step(`take the offer of ${offerText(best)}`);
					const pressed = await act('menu_button', { menuId: open.menu.type, containerId: open.menu.containerId, stateId: open.menu.stateId, buttonId: best.button, timeoutMs: MENU_MS });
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
			if (!await visit.shut()) break;
			if (off !== null && await putOn(off)) off = null;
		}
		if (over()) return halted();
		return refused ? end('FAILED', 'NOT_ENCHANTABLE', `The table makes no offer for ${[...new Set(candidates.map((row) => row.itemId))].join(', ')}: already enchanted, or not a thing a table enchants.`)
			: end('FAILED', 'NOT_ENCHANTED', `The enchantment did not happen (${visit.lastWhy ?? 'the screen did not answer'}).`);
	};
	let result;
	try { result = await work(); }
	finally { if (!await visit.shut()) step('the enchanting screen may still be open'); }
	if (off !== null && (body.stopped?.() === true || !await putOn(off))) result.message += ` The ${off.itemId} is in the bag, not worn.`;
	result.message += await visit.pickUp(obtain);
	if (visit.running !== null) result.running = visit.running;
	return result;
}
