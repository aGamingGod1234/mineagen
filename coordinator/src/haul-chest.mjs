import { bodyDanger } from './fork-rule.mjs';
import { facesToward, lootChest, pageRows } from './loot-step.mjs';
import { placementCells } from './obtain-runner.mjs';
import { HAUL, HAUL_IDS, NETHER, NOTHING, away, bare, haulChestOn, haulCounts, haulHeld, haulShort, haulStored, haulText, haulTotal, placeOf } from './haul-facts.mjs';

/**
 * plan.haulChest: what the eyes are made of is put in a chest before each hunt for pearls, as a player leaves the
 * valuables behind before a risky fight. Recorded hunts gave 63 pearls and 16 deaths in 421 minutes, a whole set asks for
 * 14 pearls, and each death lost the rods with the pearls. The body puts the haul away before the hunt order, asks for a
 * few pearls a hunt, and takes everything out once bag and chest hold the set. The chests are kept in plan memory
 * (known.hauls), which a death does not clear.
 */

const PLAYER_SLOTS = 36;
/** Pearls one hunt asks for beyond those held: a full set in one order would carry the whole haul through the whole hunt. */
export const PEARLS_A_HUNT = 4;
// One or two pearls are not worth the walk; a rod or an eye is.
const PEARLS_WORTH = 3;
// A chest this near is walked to; further off a new one is placed.
export const CHEST_NEAR = 32;
const REACH = 4;
const WALK_MS = 45_000;
export const HAUL_MS = 90_000;
const MIN_HEALTH = 12;
// Piglins that see a chest opened turn on the body, gold worn or not.
const PIGLIN = /^minecraft:piglin(_brute)?$/;
const PIGLIN_SIGHT = 24;
const CHEST = /^minecraft:chest$/;
const LAVA_CLEAR = 3;
const MAX_MOVES = 12;
// A chest takes eight planks; with no table held or in view one more log.
const CHEST_LOGS = 2;
const FUNGUS_FOREST = /^minecraft:(warped|crimson)_forest$/;

const eyeDistance = (at, cell) => Math.hypot(cell.x + 0.5 - at.x, cell.y + 0.5 - (at.y + 1.62), cell.z + 0.5 - at.z);
const isHunt = tool => ['action', 'start_action'].includes(tool?.kind) && tool.actionType === 'fight_until' && tool.after === undefined
	&& bare(tool.arguments?.untilItem) === 'ender_pearl';
// Orders that move the body; a look, a chat or a menu click is not a moment to go through a chest.
const MOVES = new Set(['travel_to', 'move_to', 'navigate_to', 'interact_block', 'dig_to', 'fight_until', 'fight_target']);
const isMove = tool => tool?.after === undefined && (['action', 'start_action'].includes(tool?.kind) && MOVES.has(tool.actionType) || ['find', 'obtain', 'gather'].includes(tool?.kind));

/** Why the body does not stop at a chest now, or null. */
export function notNow(o) {
	const p = o?.player ?? {};
	if (o?.ready !== true || p.dead === true || o.death != null) return 'no live view';
	if (placeOf(o) === null || p.onGround === false) return 'not on the ground';
	if (!(p.health >= MIN_HEALTH)) return `health ${p.health ?? '?'}`;
	const danger = bodyDanger(o);
	if (danger !== null) return danger;
	const threats = [p.threats, o.threats?.entries, o.threats].flatMap(rows => Array.isArray(rows) ? rows : []);
	if (threats.some(row => row?.targeting === true)) return 'a mob is after the body';
	if ((o.entities ?? []).some(row => row?.alive !== false && PIGLIN.test(row?.type ?? '') && !(row.distance > PIGLIN_SIGHT))) return 'a piglin would see the chest opened';
	return null;
}

/**
 * What this order asks of the haul, or null: { step: 'store' | 'take' | 'chest' }. hauls: known.hauls; target: the eye plan.
 * store: a pearl hunt with something worth keeping in the bag. chest: the same with no chest near or held, where the wood
 * for one is at hand. take: bag and chest hold the set and the body stands at the chest.
 */
export function haulStep(tool, o, { hauls = [], target }, environment = process.env) {
	if (!haulChestOn(environment) || o?.world?.dimension !== NETHER || !Array.isArray(o.inventory?.items) || !isMove(tool) || notNow(o) !== null) return null;
	const at = placeOf(o), held = haulHeld(o), stored = haulStored({ hauls }, NETHER, environment);
	const short = haulShort(held, stored, target);
	const here = hauls.filter(row => row.dimension === NETHER).sort((a, b) => away(at, a) - away(at, b));
	if (short.rods === 0 && short.pearls === 0) {
		const full = here.find(row => haulTotal(row) > 0);
		return full !== undefined && eyeDistance(at, full) <= REACH + 2 ? { step: 'take', row: full } : null;
	}
	if (!isHunt(tool) || short.pearls === 0) return null;
	const row = here.find(place => away(at, place) <= CHEST_NEAR) ?? null;
	const count = re => o.inventory.items.filter(i => i?.count > 0 && re.test(i.itemId ?? '')).reduce((n, i) => n + i.count, 0);
	const chestHeld = count(CHEST) > 0;
	const worth = held.rods > 0 || held.eyes > 0 || held.powder > 1 || held.pearls >= PEARLS_WORTH;
	const most = Math.min(PEARLS_A_HUNT, short.pearls);
	if (row !== null || chestHeld) return { step: 'store', row, put: worth, most };
	if (!worth) return null;
	const wood = count(/^minecraft:[a-z_]+_(log|stem|wood|hyphae)$/) + count(/^minecraft:[a-z_]+_planks$/) / 4;
	const table = count(/^minecraft:crafting_table$/) > 0 || (o.blocks ?? []).some(b => b?.blockId === 'minecraft:crafting_table' && b.visible !== false);
	return wood >= CHEST_LOGS + (table ? 0 : 1) || FUNGUS_FOREST.test(o.world?.biome ?? '') ? { step: 'chest' } : null;
}

/** The hunt order asking for a few pearls beyond those held, or the order as it was when it asks for no more than that. */
export function shortHunt(tool, o, most) {
	const count = haulHeld(o).pearls + most;
	return tool.arguments.untilCount <= count ? tool : { ...tool, arguments: { ...tool.arguments, untilCount: count } };
}

const solid = row => row !== undefined && row.replaceable !== true && !/(water|lava|air)$/.test(row.blockId ?? '');

/** Cells for the chest: on the ground, open above (a full block there keeps it shut) and away from lava. */
function chestCells(o, blocks, tried) {
	const rows = [...blocks, ...(o.blocks ?? [])], at = new Map(rows.map(row => [`${row.x},${row.y},${row.z}`, row]));
	const lava = rows.filter(row => /lava$/.test(row.blockId ?? ''));
	return placementCells({ ...o, blocks: rows }, tried, { ground: true }).filter(cell => !solid(at.get(`${cell.x},${cell.y + 1},${cell.z}`))
		&& !lava.some(row => Math.max(Math.abs(row.x - cell.x), Math.abs(row.y - cell.y), Math.abs(row.z - cell.z)) <= LAVA_CLEAR));
}

const heldItem = o => o.inventory?.selectedItem ?? (o.inventory?.items ?? []).find(row => row.slot === 'mainhand' || row.slot === o.inventory?.selectedSlot)?.itemId ?? 'minecraft:air';

/** Puts every haul stack from the bag into the chest at cell. Returns { put, holds (what the chest shows), why }. */
async function putAway(body, cell, o) {
	let opened = null;
	for (const face of facesToward(cell, placeOf(o))) {
		opened = await body.act('interact_block', { x: cell.x, y: cell.y, z: cell.z, face, hand: 'main', expectedItemId: heldItem(o) });
		if (opened?.reasonCode !== 'TARGET_OBSTRUCTED') break;
	}
	if (opened?.state !== 'SUCCEEDED') return { put: { ...NOTHING }, holds: null, why: opened?.reasonCode ?? 'not opened' };
	const put = { ...NOTHING }, stuck = new Set();
	let menu = null, holds = null, why = null;
	try {
		for (let turn = 0; turn < MAX_MOVES; turn++) {
			const page = await body.menu({ player: true });
			menu = page?.menu ? { ...page.menu, type: page.menu.menuId ?? page.menu.type } : null;
			if (menu === null || !/chest|generic_9x/.test(String(menu.type ?? ''))) { why = 'no chest menu open'; menu = null; break; }
			const chestSlots = menu.slotCount - PLAYER_SLOTS, rows = pageRows(page).filter(row => Number.isSafeInteger(row.slot));
			if (!(chestSlots > 0)) { why = 'chest menu not read'; break; }
			holds = haulCounts(rows.filter(row => row.slot < chestSlots));
			const next = rows.find(row => row.slot >= chestSlots && row.count > 0 && Object.hasOwn(HAUL, bare(row.itemId)) && !stuck.has(row.slot));
			if (next === undefined) break;
			const moved = await body.act('menu_click', { menuId: menu.type, containerId: menu.containerId, stateId: menu.stateId, slot: next.slot, button: 0,
				clickType: 'QUICK_MOVE', expectedItemId: next.itemId, expectedCount: next.count, ...(next.fingerprint ? { expectedFingerprint: next.fingerprint } : {}) });
			if (['INTERRUPTED', 'CANCELLED', 'TIMED_OUT'].includes(moved?.state)) { why = moved.reasonCode ?? moved.state; break; }
			if (moved?.state !== 'SUCCEEDED' || moved.reasonCode === 'MENU_INPUT_NO_CHANGE') { stuck.add(next.slot); why = 'the chest took no more'; continue; }
			const key = HAUL[bare(next.itemId)];
			put[key] += next.count; holds[key] += next.count;
		}
	} finally {
		if (menu !== null) await shut(body, menu);
	}
	return { put, holds, why };
}

async function shut(body, menu) {
	try {
		const last = await body.menu(), m = last?.menu ? { ...last.menu, type: last.menu.menuId ?? last.menu.type } : menu;
		await body.closeMenu({ menuId: m.type, containerId: m.containerId, stateId: m.stateId });
	} catch { /* the next order's own screen check still holds */ }
}

/**
 * Runs one store or take. body: the search body plus menu, blocksNear, closeMenu and interrupted. note(row, gone) keeps
 * the chest and what it holds, called as soon as either is known. Returns { ok, row, moved, why }; a hunt goes on whatever comes of it.
 */
export async function runHaul(plan, body, note) {
	const end = (why, row = null, moved = { ...NOTHING }) => ({ ok: why === null, row, moved, why });
	let o = await body.observe();
	let why = notNow(o) ?? (body.interrupted() ? 'danger' : null);
	if (why !== null) return end(why);
	let row = plan.row;
	if (row !== null && eyeDistance(placeOf(o), row) > REACH) {
		await body.act('travel_to', { x: row.x + 0.5, y: row.y, z: row.z + 0.5, tolerance: 2, timeoutMs: WALK_MS });
		if (body.interrupted()) return end('danger on the way');
		o = await body.observe();
		if (eyeDistance(placeOf(o) ?? { x: Infinity, y: 0, z: 0 }, row) > REACH + 0.4) {
			if (plan.step === 'take') return end('no way to the chest');
			row = null;
		}
	}
	const near = await body.blocksNear();
	const seen = cell => [...near, ...(o.blocks ?? []), ...(o.nearbyContainers ?? [])].find(b => b?.x === cell.x && b?.y === cell.y && b?.z === cell.z);
	// Only a chest is clicked: another block now in its cell means it is gone.
	if (row !== null && seen(row) !== undefined && !CHEST.test(seen(row).blockId ?? '')) {
		note(row, true);
		if (plan.step === 'take') return end('the chest is gone');
		row = null;
	}
	const listed = row !== null && seen(row) !== undefined;
	if (row === null) {
		if (!(o.inventory?.items ?? []).some(i => i?.count > 0 && CHEST.test(i.itemId ?? ''))) return end('no chest held');
		for (const cell of chestCells(o, near, new Set()).slice(0, 6)) {
			const placed = await body.act('place_block', { x: cell.x, y: cell.y, z: cell.z, face: cell.face, itemId: 'minecraft:chest' });
			if (placed?.state === 'SUCCEEDED') { row = { dimension: o.world.dimension, x: cell.x, y: cell.y, z: cell.z, ...NOTHING }; note(row, false); break; }
			if (body.interrupted()) return end('danger');
		}
		if (row === null) return end('no place here takes the chest');
		o = await body.observe();
	}
	// Opening a chest takes the screen for a moment, so the view is judged again right before it.
	why = notNow(o) ?? (body.interrupted() ? 'danger' : null);
	if (why !== null) return end(why, row);
	if (plan.step === 'take') {
		const got = await lootChest({ menu: body.menu, act: (type, args) => type === 'menu_close' ? body.closeMenu(args) : body.act(type, args) }, row,
			{ wanted: HAUL_IDS, heldItem: heldItem(o), from: placeOf(o) });
		if (!got.read) { if (!listed) note(row, true); return end(got.why ?? 'the chest was not read', row); }
		const moved = haulCounts(Object.entries(got.taken).map(([itemId, count]) => ({ itemId, count })));
		// A whole read with every stack taken leaves none, whatever was remembered.
		const left = got.ok ? { ...NOTHING } : Object.fromEntries(Object.keys(NOTHING).map(key => [key, Math.max(0, row[key] - moved[key])]));
		row = { ...row, ...left };
		note(row, false);
		return end(got.ok ? null : got.why, row, moved);
	}
	const kept = await putAway(body, row, o);
	if (kept.holds === null) { if (plan.row !== null && !listed) note(row, true); return end(kept.why, row); }
	row = { ...row, ...kept.holds };
	note(row, false);
	return end(kept.why, row, kept.put);
}

/** One sentence for the model after a store or a take. */
export function haulNote(step, done) {
	if (done.row === null || haulTotal(done.moved) === 0) return null;
	const at = `${done.row.x},${done.row.y},${done.row.z}`;
	return step === 'take' ? `Took ${haulText(done.moved)} out of the chest at ${at} first.`
		: `Put ${haulText(done.moved)} in the chest at ${at} first, safe from a death; it holds ${haulText(done.row)}. They count as got: the body takes them out when the set is whole.`;
}
