// anvil: repair an item, name it, or both, as a player does: stand at an anvil, lay the item and what mends it in, type
// the name, read the price, take the result back where it was. Nothing is spent that was not allowed by name: levels is
// the most experience to pay, with is what may be used up. Without them the order only reads the price.
// Reached through do_step anvil, which exists with skills.anvil on.
import { enchantCandidates, enchantmentsOf } from './enchant-run.mjs';
import { pageRows } from './loot-step.mjs';
import { bare, cellKey, heldOf, id, rowsOf, stationVisit } from './station-visit.mjs';

export const ANVIL_DEFAULT_TIMEOUT_MS = 180_000;
export const ANVIL_MIN_TIMEOUT_MS = 30_000;
export const ANVIL_MAX_TIMEOUT_MS = 600_000;
export const ANVIL_NAME_LENGTH = 50;
const MENU = 'minecraft:anvil';
const ANVILS = ['anvil', 'chipped_anvil', 'damaged_anvil'];
const ITEM_SLOT = 0, WITH_SLOT = 1, RESULT_SLOT = 2;
const MENU_MS = 5_000;
// From this price on the game gives a repair no result ("Too Expensive!").
const TOO_EXPENSIVE = 40;
const PLANKS = /_planks$/;
const say = (item) => item.replaceAll('_', ' ');
const MENDS = { stone: ['cobblestone', 'cobbled_deepslate', 'blackstone'], iron: ['iron_ingot'], chainmail: ['iron_ingot'], golden: ['gold_ingot'], copper: ['copper_ingot'], diamond: ['diamond'], netherite: ['netherite_ingot'],
	leather: ['leather'], turtle: ['turtle_scute'], elytra: ['phantom_membrane'], mace: ['breeze_rod'], wolf: ['armadillo_scute'] };

/** A bag slot's place on the anvil screen: item, mender, result, then the 27 of the bag, then the hotbar. */
export const anvilSlot = (slot) => (slot < 9 ? slot + 30 : slot - 6);
/** Whether this material mends the item, a quarter of its life a piece. A second one of the same kind mends every item. */
export const mends = (itemId, material) => (/^wooden_|^shield$/.test(itemId) ? PLANKS.test(material) : (MENDS[itemId.split('_')[0]] ?? []).includes(material));
/** What mends the item, in words, without the second one of its kind. */
const menders = (itemId) => (/^wooden_|^shield$/.test(itemId) ? ['planks'] : MENDS[itemId.split('_')[0]] ?? []).map(say).join(' or ');
/** How many pieces of material a full repair takes. */
export function piecesFor(damage, maxDamage) {
	let left = damage, pieces = 0;
	const each = Math.floor(maxDamage / 4);
	while (left > 0 && each > 0) { left -= Math.min(left, each); pieces += 1; }
	return pieces;
}
const wearOf = (row) => `${row.damage} of ${row.maxDamage} worn`;

/**
 * anvil: { name?, with?: material or item that may be used up, count?: the most pieces of it, levels?: the most levels to
 * pay, x?, y?, z?: an anvil it knows }. No name and no with asks what a repair costs.
 * obtain picks a set-down anvil up again; placed is the ledger of those; level() reads the experience level, or null;
 * names() reads the tooltip of every item in the bag, Map slot -> lines.
 * Returns { state, reasonCode, item, price?, message }.
 */
export async function runAnvil({ item, anvil = {}, timeoutMs = ANVIL_DEFAULT_TIMEOUT_MS }, body, { now = Date.now, obtain, placed = [], level = async () => null, names = async () => new Map() } = {}) {
	const repair = anvil.with !== undefined || anvil.name === undefined;
	// Allowed to spend: the levels, and for a repair what it uses up, both said by the one who asks.
	const told = anvil.levels !== undefined && (!repair || anvil.with !== undefined);
	let current = null, laid = null, price = null;
	const beforeShut = async (visit) => {
		const back = laid;
		laid = null;
		// The game itself puts whatever else lies on the anvil back in the bag.
		if (back !== null) await visit.move(ITEM_SLOT, anvilSlot(back.slot), 1, back.itemId);
	};
	const visit = stationVisit({ kind: ANVILS[0], kinds: ANVILS, menuId: MENU, named: anvil, placed, beforeShut }, body, { now, deadline: now() + timeoutMs });
	const { over, step, act, read } = visit;
	const end = (state, reasonCode, message, extra = {}) => ({ state, reasonCode, item: bare(current?.itemId ?? item), asked: bare(item), ...(price === null ? {} : { price }), ...extra, message, ...(visit.running === null ? {} : { running: visit.running }) });
	const halted = () => { const stop = visit.halted(); return end(stop.state, stop.reasonCode ?? 'ANVIL_TIMED_OUT', `${stop.why}; nothing was spent.`); };

	/** What to work on and what mends it, from the bag as it is: { row, mender: { itemId, pieces, slots }, need } or { why: [code, message] }. */
	const choose = async () => {
		const o = await body.observe(), called = await names();
		const lines = (row) => (row.slot === null ? 0 : enchantmentsOf({ tooltip: called.get(row.slot) }).length);
		const all = enchantCandidates(o, item);
		const usable = all.filter((row) => row.slot !== null || visit.worn(row));
		if (usable.length === 0) return { why: ['ITEM_NOT_HELD', all.length > 0 ? `The ${all[0].itemId} is in the off hand: put it in the bag first.` : `No ${bare(item)} in the bag.`] };
		if (!repair) {
			const row = usable[0];
			return called.get(row.slot)?.[0] === anvil.name ? { why: ['ALREADY_NAMED', `The ${row.itemId} is called "${anvil.name}" already; nothing was spent.`] } : { row };
		}
		// The best one worth keeping first: of the best material, with the most on it, then the most worn.
		const best = usable.filter((row) => row.damage > 0).sort((a, b) => usable.findIndex((one) => one.itemId === a.itemId) - usable.findIndex((one) => one.itemId === b.itemId)
			|| lines(b) - lines(a) || Number(a.slot !== null) - Number(b.slot !== null) || b.damage - a.damage);
		const wanted = bare(anvil.with);
		const row = best.find((one) => anvil.with === undefined || mends(one.itemId, wanted) || one.itemId === wanted);
		if (best.length === 0) return { why: ['NOT_WORN', `The ${usable[0].itemId} has no wear to repair; nothing was spent.`] };
		if (row === undefined) return { why: ['NOT_REPAIRABLE', `${say(wanted)} does not mend the ${best[0].itemId}: ${[menders(best[0].itemId), `another ${best[0].itemId}`].filter(Boolean).join(' or ')} does.`] };
		const bag = rowsOf(o).filter((one) => one.slot !== null && one.slot !== row.slot);
		const need = piecesFor(row.damage, row.maxDamage);
		const held = new Map();
		for (const one of bag) if (mends(row.itemId, one.itemId)) held.set(one.itemId, (held.get(one.itemId) ?? 0) + one.count);
		// A spare goes in whole and what is on it is lost or merged: the plainest, then the most worn one.
		const spare = bag.filter((one) => one.itemId === row.itemId).sort((a, b) => lines(a) - lines(b) || b.damage - a.damage)[0];
		const material = anvil.with === undefined ? [...held].sort((a, b) => b[1] - a[1])[0]?.[0] : wanted === row.itemId ? undefined : wanted;
		const takes = (n, what) => `${n} ${what} and at least ${n} experience level(s)`;
		const present = called.get(row.slot)?.[0], renames = anvil.name !== undefined && present !== undefined && present !== anvil.name;
		const facts = `The ${row.itemId} is ${wearOf(row)}`;
		if (material === undefined) {
			if (spare === undefined) return { why: ['NO_MATERIAL', `${facts}. A full repair takes ${menders(row.itemId) === '' ? '' : `${takes(need, menders(row.itemId))}, or `}another ${row.itemId} and at least 2; none is held. Nothing was spent.`] };
			return { row, renames, mender: { itemId: spare.itemId, pieces: 1, from: [spare] }, loses: lines(spare) };
		}
		const has = held.get(material) ?? 0;
		if (has === 0 || has < need && anvil.count === undefined && anvil.with !== undefined) return { why: ['NO_MATERIAL', `${facts}. A full repair takes ${takes(need, say(material))}; held: ${has} ${say(material)}.${has > 0 ? ` count:${has} repairs with only those.` : ''} Nothing was spent.`] };
		return { row, renames, mender: { itemId: material, pieces: Math.min(need, has, anvil.count ?? need), from: bag.filter((one) => one.itemId === material) }, need };
	};
	/** What the work costs beyond what the screen says: a floor of the price, for before the walk. */
	const floor = (plan) => (plan.mender === undefined ? 1 : plan.need === undefined ? 2 : plan.mender.pieces) + (plan.renames ? 1 : 0);
	const uses = (plan) => (plan.mender === undefined ? '' : ` and ${plan.mender.pieces} ${say(plan.mender.itemId)}${plan.loses > 0 ? ' (which has enchantments of its own)' : ''}`);
	const doing = (plan) => (plan.mender === undefined ? `naming the ${plan.row.itemId}` : `repairing the ${plan.row.itemId} (${wearOf(plan.row)}${plan.need > plan.mender.pieces ? `, not fully: that takes ${plan.need}` : ''})${anvil.name === undefined ? '' : ' and naming it'}`);

	const first = await choose();
	if (first.why) return end(first.why[0] === 'ALREADY_NAMED' ? 'SUCCEEDED' : 'FAILED', ...first.why);
	current = first.row;
	const levelBefore = await level().catch(() => null);
	const least = floor(first);
	if (told && anvil.levels < least) return end('FAILED', 'OVER_PRICE', `${doing(first)} costs at least ${least} experience level(s)${uses(first)}, over the ${anvil.levels} allowed. Nothing was spent.`);
	if (told && Number.isSafeInteger(levelBefore) && levelBefore < least) return end('FAILED', 'TOO_FEW_LEVELS', `${doing(first)} costs at least ${least} experience level(s)${uses(first)}; the bot has ${levelBefore}. Nothing was spent.`);
	const o = await body.observe();
	visit.at = visit.seen(o);
	if (visit.at === null && !ANVILS.some((kind) => heldOf(o, kind) > 0)) return end('FAILED', 'NO_ANVIL', `No anvil in view, none carried and none named (x,y,z). One takes 31 iron ingots; held: ${heldOf(o, 'iron_ingot')}. ${doing(first)} would cost at least ${least} experience level(s)${uses(first)}. Nothing was spent.`);

	const approach = async () => { const why = await visit.approach(); return why !== null ? end('FAILED', 'NO_ANVIL', `${why} Nothing was spent.`) : over() ? halted() : null; };
	const work = async () => {
		let plan = null;
		while (visit.screen === null) {
			const away = await approach();
			if (away !== null) return away;
			// Walking and setting the anvil down move things about in the bag, which can be read on its own screen only.
			plan = await choose();
			if (plan.why) return end('FAILED', ...plan.why);
			current = plan.row;
			if (plan.row.slot === null) {
				const { damage, maxDamage } = plan.row;
				const from = await visit.takeOff(plan.row);
				if (from === null) return over() ? halted() : end('FAILED', 'ANVIL_NOT_DONE', `The worn ${plan.row.itemId} did not come off (${visit.lastWhy ?? 'no room in the bag'}). Nothing was spent.`);
				plan = { ...plan, row: { damage, maxDamage, ...from }, called: (await names()).get(from.slot)?.[0] };
			} else plan.called = (await names()).get(plan.row.slot)?.[0];
			if (await visit.open()) break;
			if (over()) return halted();
			if (!await visit.shut()) return end('FAILED', 'ANVIL_NOT_DONE', 'Another screen stayed open. Nothing was spent.');
			visit.giveUp();
			if (visit.off !== null) await visit.putOn();
		}
		const { row, mender } = plan;
		const put = async () => {
			if (!await visit.move(anvilSlot(row.slot), ITEM_SLOT, 1, row.itemId)) return false;
			// A slot still holding the rest of a stack takes no other item: that one is left to the closing screen.
			if (row.count === 1) laid = { slot: row.slot, itemId: row.itemId };
			let need = mender?.pieces ?? 0;
			for (const from of mender?.from ?? []) {
				if (need <= 0) break;
				const n = Math.min(need, from.count);
				if (!await visit.move(anvilSlot(from.slot), WITH_SLOT, n, from.itemId)) return false;
				need -= n;
			}
			// An anvil without a name typed in takes the old one off, so the present name is typed in again.
			const name = anvil.name ?? plan.called;
			return name === undefined || name.length > ANVIL_NAME_LENGTH || (await visit.press('anvil_rename', { name, timeoutMs: MENU_MS }))?.state === 'SUCCEEDED';
		};
		if (repair && anvil.name === undefined && (plan.called === undefined || plan.called.length > ANVIL_NAME_LENGTH)) return end('FAILED', 'ANVIL_NOT_DONE', `The name of the ${row.itemId} could not be read, and a repair without it could take the name off. Nothing was spent.`);
		if (!await put()) return over() ? halted() : end('FAILED', 'ANVIL_NOT_DONE', `The ${row.itemId} did not go into the anvil (${visit.lastWhy ?? 'no answer'}). Nothing was spent.`);
		const open = await read();
		if (open?.menu.type !== MENU) return over() ? halted() : end('FAILED', 'ANVIL_NOT_DONE', `The anvil's price could not be read (${visit.lastWhy ?? 'the screen closed'}). Nothing was spent.`);
		const result = pageRows(open.page).find((one) => one.slot === RESULT_SLOT && one.count > 0 && bare(one.itemId) !== 'air');
		const cost = open.menu.details?.levelCost;
		if (result === undefined || !(cost > 0)) return cost >= TOO_EXPENSIVE ? end('FAILED', 'TOO_EXPENSIVE', `${doing(plan)} would cost ${cost} experience levels, and an anvil refuses ${TOO_EXPENSIVE} or more: too much was done to it before. Nothing was spent.`)
			: end('FAILED', 'NOT_REPAIRABLE', `The anvil gives nothing for ${doing(plan)}. Nothing was spent.`);
		price = { levels: cost, ...(mender === undefined ? {} : { [mender.itemId]: mender.pieces }) };
		const costs = `${doing(plan)} costs ${cost} experience level(s)${uses(plan)}`;
		const has = Number.isSafeInteger(levelBefore) ? `; the bot has ${levelBefore} level(s)` : '';
		if (!told) return end('SUCCEEDED', 'ANVIL_PRICE', `Only the price, nothing done or spent: ${costs}${has}. Ask again with levels:${cost}${mender === undefined ? '' : ` and with:${mender.itemId}`} to do it.`);
		if (cost > anvil.levels) return end('FAILED', 'OVER_PRICE', `${costs}, over the ${anvil.levels} allowed. Nothing was spent.`);
		if (open.menu.details?.canTakeResult !== true) return end('FAILED', 'TOO_FEW_LEVELS', `${costs}${has}. Nothing was spent.`);
		step(`${costs}: take it`);
		const at = visit.at;
		const taken = new Set(rowsOf(await body.observe()).map((one) => one.slot));
		// Its own slot is free while it lies on the anvil; one off a stack takes an empty slot.
		const into = row.count === 1 ? row.slot : [...Array(36).keys()].find((slot) => !taken.has(slot));
		const back = laid;
		const moved = into === undefined ? await visit.quickMove(RESULT_SLOT, result.itemId, result.count) : await visit.move(RESULT_SLOT, anvilSlot(into), result.count, result.itemId);
		// What lies on the anvil decides, whatever the hand answered: a stop can land after the take. The last use breaks an anvil and shuts it.
		const after = await read();
		const gone = after?.menu.type === MENU && !pageRows(after.page).some((one) => one.slot === ITEM_SLOT && one.count > 0 && bare(one.itemId) !== 'air');
		const paid = !moved && !gone && Number.isSafeInteger(levelBefore) && (await level().catch(() => null) ?? levelBefore) < levelBefore;
		if (!moved && !gone && !paid) { laid = back; return over() ? halted() : end('FAILED', 'ANVIL_NOT_DONE', `The anvil did not hand the ${row.itemId} over (${visit.lastWhy ?? 'no answer'}).`); }
		laid = null;
		return end('SUCCEEDED', 'ANVIL_DONE', `Done: ${costs}.${anvil.name === undefined ? '' : ` It is called "${anvil.name}" now.`}${await wornAnvil(at, after?.menu.type !== MENU)}`);
	};
	/** An anvil chips with use: the ledger of set-down ones follows, so that it is picked up as what it is now. */
	const wornAnvil = async (at, closed) => {
		const seen = await body.observe(), here = (rows) => rows.find((row) => cellKey(row) === cellKey(at));
		const there = bare((here(seen.blocks ?? []) ?? here(typeof body.blocksNear === 'function' ? await body.blocksNear() : []))?.blockId);
		const own = placed.findIndex((station) => ANVILS.includes(station.kind) && cellKey(station) === cellKey(at));
		if (own >= 0 && ANVILS.includes(there)) placed[own].kind = there;
		if (there === '' ? closed : !ANVILS.includes(there)) { if (own >= 0) placed.splice(own, 1); return ' The anvil broke.'; }
		return '';
	};
	let result;
	try { result = await work(); }
	finally { if (!await visit.shut()) step('the anvil screen may still be open'); }
	if (visit.off !== null && (body.stopped?.() === true || !await visit.putOn())) result.message += ` The ${visit.off.itemId} is in the bag, not worn.`;
	result.message += await visit.pickUp(obtain);
	if (visit.running !== null) result.running = visit.running;
	return result;
}
