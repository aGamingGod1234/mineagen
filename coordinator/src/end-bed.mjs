import { FRAME_EYES } from './eye-plan.mjs';
import { placeOf } from './haul-facts.mjs';
import { notNow } from './haul-chest.mjs';
import { END_ARRIVAL, dropLoss } from './respawn-recovery.mjs';
import { getSwitch } from './switches.mjs';

/**
 * end.bedByPortal: with the eyes to open the End portal in the bag, the body puts the bed it carries on the portal room's
 * floor and uses it once, so a death in the End wakes it beside the open portal. There is no other quick way back: in the
 * recorded games it died there 20 times, woke 717 to 2,573 blocks away, and got back in 9 times, after 15 to 24 minutes. The body does not walk
 * for it: in about 20 of 23 recorded visits it stood still on that floor, where the bed fits, before it stepped in.
 */

const OVERWORLD = 'minecraft:overworld', EYE = 'minecraft:ender_eye', FRAME = 'minecraft:end_portal_frame', PORTAL = 'minecraft:end_portal';
const BED = /^minecraft:[a-z_]+_bed$/;
/** A frame this near is the room the body stands in. */
const FRAME_NEAR = 12, FRAME_HIGH = 4;
/** A respawn set this near needs no second bed. */
const SPAWN_NEAR = 24;
const FOOT_FAR = 2;
// Vanilla sets no respawn from further than this off a bed's cell.
const USE_FLAT = 3, USE_HIGH = 2;
// The room's own pools lie behind a rim one block wide: next to the rim is as near as the bed may stand.
const LAVA_CLEAR = 1;
/** How far round the body the bed may not cut one part of the floor off from another. */
const WAY_FAR = 5;
export const BED_MS = 20_000;
const MAX_PLACES = 3;
const SIDES = [[1, 0], [-1, 0], [0, 1], [0, -1]];
const OPEN = /(^|_)(air|water|lava)$/;
// Not a whole floor: a bed on it stands askew or the player finds no footing.
const UNEVEN = /(_slab|_stairs|_wall|_fence|_fence_gate|_door|_trapdoor|_bars|_bed|_carpet|_button|_pressure_plate|torch|spawner|chest|portal|portal_frame|cobweb|ladder|vine)$/;
/** What the bed keeps clear of: the steps up to the frame, the frame itself and the spawner. */
const KEEP_CLEAR = /(_stairs|spawner|end_portal_frame|end_portal)$/;
const ORDERS = new Set(['action', 'start_action', 'sequence']);
const MOVES = new Set(['travel_to', 'move_to', 'navigate_to', 'interact_block', 'dig_to', 'place_block']);

export const bedByPortalOn = (environment = process.env) => getSwitch('end.bedByPortal', environment).value === true;

const key = (x, y, z) => `${x},${y},${z}`;
const near = (a, b, most) => Math.hypot(a.x + 0.5 - b.x, a.z + 0.5 - b.z) <= most;
const reaches = (at, bed) => Math.abs(bed.x + 0.5 - at.x) <= USE_FLAT && Math.abs(bed.z + 0.5 - at.z) <= USE_FLAT && Math.abs(bed.y - at.y) <= USE_HIGH;
/** Orders with a place of their own: they still lead there after the bed has turned the head. */
const placesNamed = tool => ORDERS.has(tool?.kind) && tool.after === undefined && (tool.kind === 'sequence' ? tool.actions : [tool]).some(a => MOVES.has(a?.actionType));

/** Where a bed fits within reach of the body: [{ x, y, z }] for its foot, nearest first. Only seen, whole floor counts. */
export function bedCells(o, blocks) {
	const at = placeOf(o), rows = [...blocks, ...(o.blocks ?? [])].filter(b => b?.visible !== false);
	if (at === null) return [];
	const cells = new Map(rows.map(b => [key(b.x, b.y, b.z), b]));
	const floor = (x, y, z) => { const b = cells.get(key(x, y, z)); return b !== undefined && b.replaceable !== true && !OPEN.test(b.blockId ?? '') && !UNEVEN.test(b.blockId ?? ''); };
	const free = (x, y, z) => { const b = cells.get(key(x, y, z)); return b === undefined || /(^|_)air$/.test(b.blockId ?? ''); };
	const stands = (x, y, z) => floor(x, y - 1, z) && free(x, y, z) && free(x, y + 1, z);
	const lava = rows.filter(b => /lava$/.test(b.blockId ?? '')), kept = rows.filter(b => KEEP_CLEAR.test(b.blockId ?? ''));
	const clear = (x, y, z) => !lava.some(b => Math.abs(b.x - x) <= LAVA_CLEAR && Math.abs(b.z - z) <= LAVA_CLEAR && Math.abs(b.y - y) <= LAVA_CLEAR)
		&& !kept.some(b => Math.abs(b.x - x) <= 1 && Math.abs(b.z - z) <= 1 && Math.abs(b.y - y) <= 2);
	const offBody = (x, z) => Math.abs(x + 0.5 - at.x) > 0.9 || Math.abs(z + 0.5 - at.z) > 0.9;
	const feet = { x: Math.floor(at.x), y: Math.floor(at.y + 0.01), z: Math.floor(at.z) }, found = [];
	// The floor that can be walked from the body's cell, round what a bed would cover.
	const walked = (y, covered) => {
		const seen = new Set([key(feet.x, y, feet.z)]), queue = [[feet.x, feet.z]];
		for (const [x, z] of queue) for (const [sx, sz] of SIDES) {
			const k = key(x + sx, y, z + sz);
			if (seen.has(k) || covered.includes(k) || Math.max(Math.abs(x + sx - feet.x), Math.abs(z + sz - feet.z)) > WAY_FAR || !stands(x + sx, y, z + sz)) continue;
			seen.add(k); queue.push([x + sx, z + sz]);
		}
		return seen;
	};
	const before = new Map([0, -1].map(dy => [feet.y + dy, walked(feet.y + dy, [])]));
	const leavesWay = (y, covered) => { const after = walked(y, covered); return [...before.get(y)].every(k => after.has(k) || covered.includes(k)); };
	for (let dx = -FOOT_FAR; dx <= FOOT_FAR; dx++) for (let dz = -FOOT_FAR; dz <= FOOT_FAR; dz++) for (const dy of [0, -1]) {
		const x = feet.x + dx, y = feet.y + dy, z = feet.z + dz, ax = x + 0.5 - at.x, az = z + 0.5 - at.z;
		// The head goes one further the way the body faces: that must be plain from where it stands.
		if (Math.abs(Math.abs(ax) - Math.abs(az)) < 0.4) continue;
		const [hx, hz] = Math.abs(ax) > Math.abs(az) ? [x + Math.sign(ax), z] : [x, z + Math.sign(az)];
		if (![[x, z], [hx, hz]].every(([cx, cz]) => stands(cx, y, cz) && clear(cx, y, cz) && offBody(cx, cz))) continue;
		// Room to wake up on beside it.
		if (!SIDES.some(([sx, sz]) => [[x + sx, z + sz], [hx + sx, hz + sz]].some(([cx, cz]) => !(cx === x && cz === z) && !(cx === hx && cz === hz) && stands(cx, y, cz) && clear(cx, y, cz)))) continue;
		// On the body's own side of the wall; a bed in the room's only doorway, or right before it, would shut it.
		if (![key(x, y, z), key(hx, y, hz)].every(k => before.get(y).has(k)) || !leavesWay(y, [key(x, y, z), key(hx, y, hz)])) continue;
		found.push({ x, y, z, far: Math.hypot(ax, az) + Math.abs(dy) });
	}
	return found.sort((a, b) => a.far - b.far).map(({ x, y, z }) => ({ x, y, z }));
}

/**
 * { bed: the item held, or null, at: a bed already standing in reach, or null } when this order finds the body in the portal
 * room with the eyes to open it, or null. view: { spawn, frame } from plan memory (frame: end.frameCount's, or null).
 */
export function bedStep(tool, o, view, environment = process.env) {
	if (!bedByPortalOn(environment) || o?.world?.dimension !== OVERWORLD || !Array.isArray(o.inventory?.items) || !placesNamed(tool)) return null;
	if ([o.continuity?.rememberedSections].flat().some(section => ['inventory', 'blocks'].includes(section)) || notNow(o) !== null) return null;
	const at = placeOf(o), rows = [...(o.blocks ?? []), ...(o.landmarks ?? [])].filter(b => b?.visible !== false && b?.remembered !== true);
	if (at === null) return null;
	const frames = [...new Map(rows.filter(b => b.blockId === FRAME && near(b, at, FRAME_NEAR) && Math.abs(b.y - at.y) <= FRAME_HIGH).map(b => [key(b.x, b.y, b.z), b])).values()];
	if (frames.length === 0) return null;
	const spawn = view?.spawn;
	if (spawn?.kind === 'set' && spawn.dimension === OVERWORLD && near(spawn, at, SPAWN_NEAR)) return null;
	const held = o.inventory.items.filter(i => i?.count > 0), eyes = held.filter(i => i.itemId === EYE).reduce((n, i) => n + i.count, 0);
	const set = Math.max(view?.frame?.set ?? 0, frames.filter(b => [true, 'true'].includes(b.state?.eye)).length);
	if (eyes + set < FRAME_EYES && view?.frame?.open !== true && !rows.some(b => b.blockId === PORTAL)) return null;
	const standing = rows.find(b => BED.test(b.blockId ?? '') && reaches(at, b)) ?? null;
	const bed = held.find(i => BED.test(i.itemId))?.itemId ?? null;
	if (standing === null && bed === null) return null;
	// Whether the bed fits is read page by page (runBed): a sample lists 8 blocks of a kind, never the floor.
	return { bed, at: standing === null ? null : { x: standing.x, y: standing.y, z: standing.z }, stand: key(Math.floor(at.x), Math.floor(at.y + 0.01), Math.floor(at.z)) };
}

const handOf = o => o.inventory?.selectedItem ?? (o.inventory?.items ?? []).find(row => row.slot === 'mainhand' || row.slot === o.inventory?.selectedSlot)?.itemId ?? 'minecraft:air';
const respawnSet = (o, since) => (o.perception?.events ?? []).some(e => e?.type === 'system_message' && e.text === 'Respawn point set' && !(e.observedAtEpochMs <= since));

/**
 * Puts the bed down, uses it, and takes back in hand what was held. body: the chest body (haul-chest.mjs). Returns
 * { ok, at, why, moved }; moved false: nothing was tried, a bed fits nowhere here. The order goes on whatever comes of it.
 */
export async function runBed(plan, body) {
	let o = await body.observe(), at = plan.at, why = notNow(o) ?? (body.interrupted() ? 'danger' : null);
	if (why !== null) return { ok: false, at: null, why, moved: false };
	const hand = handOf(o);
	if (at === null) {
		const cells = bedCells(o, await body.blocksNear({ whole: true })).slice(0, MAX_PLACES);
		if (cells.length === 0) return { ok: false, at: null, why: 'no place here takes the bed', moved: false };
		for (const cell of cells) {
			const placed = await body.act('place_block', { ...cell, face: 'up', itemId: plan.bed });
			if (placed?.state === 'SUCCEEDED') { at = cell; break; }
			why = placed?.reasonCode ?? 'not placed';
			if (body.interrupted()) break;
		}
	}
	let ok = false;
	if (at !== null) {
		const since = Math.max(o.observedAtEpochMs ?? 0, ...(o.perception?.events ?? []).map(e => e?.observedAtEpochMs).filter(Number.isFinite));
		for (let click = 0; click < 2 && !ok && !body.interrupted(); click++) {
			o = await body.observe();
			const used = await body.act('interact_block', { ...at, face: 'up', hand: 'main', expectedItemId: handOf(o) });
			o = await body.observe();
			ok = respawnSet(o, since);
			why = ok ? null : used?.state === 'SUCCEEDED' ? 'no respawn set' : used?.reasonCode ?? 'not used';
		}
		// By night the click lays the body down; the portal does not wait for the morning.
		if (ok && !body.interrupted()) await body.act('wake_up', {});
	}
	if (hand !== 'minecraft:air' && handOf(await body.observe()) !== hand && !body.interrupted()) await body.act('select_item', { itemId: hand });
	return { ok, at, why, moved: true };
}

/** One sentence for the model once the respawn is set. */
export const bedNote = done => done.ok ? `Set the bed at ${done.at.x},${done.at.y},${done.at.z} and used it first: a death in the End now wakes you here, beside the portal. Leave it there.` : null;

/** Whether the respawn is set by the End portal the body stands at: the bed belongs there, not in the bag. */
export function bedStandsByPortal(o, known, environment = process.env) {
	const spawn = known?.spawn, at = placeOf(o);
	return bedByPortalOn(environment) && o?.world?.dimension === OVERWORLD && at !== null && spawn?.kind === 'set' && spawn.dimension === OVERWORLD && near(spawn, at, SPAWN_NEAR)
		&& [...(o.blocks ?? []), ...(o.landmarks ?? [])].some(b => [FRAME, PORTAL].includes(b?.blockId));
}

/** Worth going back in for with an empty bag; without such a thing the route makes tools first, as after any death. */
const GEAR = /_(pickaxe|sword|chestplate)$|^minecraft:bow$/;
/** Why a body woken by its bed at the End portal goes straight back in: its things lie in the End. Null when they do not, or it woke elsewhere. */
export function endDropsBy(o, known, environment = process.env) {
	if (!bedByPortalOn(environment) || o?.world?.dimension !== OVERWORLD) return null;
	const death = o.recovery?.lastDeath;
	if (death?.dimensionId !== 'minecraft:the_end' || ![death.x, death.z].every(Number.isFinite) || !(o.recovery.lastLostInventory ?? []).some(i => i?.count > 0 && GEAR.test(i.itemId ?? '')) || dropLoss(death) === 'void') return null;
	if (o.recovery.dropTicking?.tickedSeconds >= 300 || !bedStandsByPortal(o, known, environment)) return null;
	return `what you carried lies in the End, ${Math.round(Math.hypot(death.x - END_ARRIVAL.x, death.z - END_ARRIVAL.z))} blocks from where the portal puts you`;
}
