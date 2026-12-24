import { FRAME_EYES } from './eye-plan.mjs';
import { getSwitch } from './switches.mjs';

// plan.haulChest's facts: what the eyes are made of, in the bag and in the chests kept in plan memory (known.hauls). No body here.

export const HAUL = Object.freeze({ blaze_rod: 'rods', blaze_powder: 'powder', ender_pearl: 'pearls', ender_eye: 'eyes' });
export const HAUL_IDS = Object.keys(HAUL);
export const NOTHING = Object.freeze({ rods: 0, powder: 0, pearls: 0, eyes: 0 });
export const NETHER = 'minecraft:the_nether';
export const MAX_HAULS = 4;

export const haulChestOn = (environment = process.env) => getSwitch('plan.haulChest', environment).value === true;

export const bare = value => String(value ?? '').replace(/^minecraft:/, '');
export const placeOf = o => { const at = o?.position ?? o?.player; return [at?.x, at?.y, at?.z].every(Number.isFinite) ? at : null; };
export const away = (at, cell) => Math.hypot(cell.x + 0.5 - at.x, cell.y - at.y, cell.z + 0.5 - at.z);
export const haulCounts = rows => {
	const held = { ...NOTHING };
	for (const row of rows) if (row?.count > 0 && Object.hasOwn(HAUL, bare(row.itemId))) held[HAUL[bare(row.itemId)]] += row.count;
	return held;
};
export const haulTotal = haul => haul.rods + haul.powder + haul.pearls + haul.eyes;
/** "7 blaze_rods, 4 ender_pearls". */
export const haulText = haul => HAUL_IDS.filter(id => haul[HAUL[id]] > 0).map(id => `${haul[HAUL[id]]} ${id === 'blaze_powder' ? id : `${id}s`}`).join(', ');
export const haulHeld = o => haulCounts(o?.inventory?.items ?? []);

/** Known rows a saved file may hold; anything else is dropped. */
export function restoreHauls(rows, isId) {
	return (Array.isArray(rows) ? rows : []).filter(row => isId(row?.dimension) && [row.x, row.y, row.z].every(Number.isSafeInteger)
		&& Object.keys(NOTHING).every(key => Number.isSafeInteger(row[key]) && row[key] >= 0)).slice(-MAX_HAULS)
		.map(({ dimension, x, y, z, rods, powder, pearls, eyes }) => ({ dimension, x, y, z, rods, powder, pearls, eyes }));
}

/** What the chests in one dimension hold together; nothing with the switch off. */
export function haulStored(known, dimension = NETHER, environment = process.env) {
	const stored = { ...NOTHING };
	if (!haulChestOn(environment)) return stored;
	for (const row of known?.hauls ?? []) if (row.dimension === dimension) for (const key of Object.keys(NOTHING)) stored[key] += row[key];
	return stored;
}

/** Items of these ids lying in the chests, for a plan step that counts them. */
export const haulCount = (known, ids, environment = process.env) => !(known?.hauls?.length > 0) || !haulChestOn(environment) ? 0
	: known.hauls.reduce((n, row) => n + ids.reduce((m, id) => m + (row[HAUL[bare(id)]] ?? 0), 0), 0);

/** The chest to go to: the nearest one of this dimension with something in it. */
export const fullestNear = (hauls, o) => {
	const at = placeOf(o);
	const rows = (hauls ?? []).filter(row => row.dimension === o?.world?.dimension && haulTotal(row) > 0);
	return at === null ? rows[0] ?? null : rows.sort((a, b) => away(at, a) - away(at, b))[0] ?? null;
};

/** Rods and pearls still to be got for the eye plan, with the chests' share counted as got. */
export function haulShort(held, stored, target) {
	const got = held.eyes + stored.eyes, eyes = got >= FRAME_EYES ? 0 : Math.max(0, target - got);
	return { rods: Math.max(0, Math.ceil(Math.max(0, eyes - held.powder - stored.powder) / 2) - held.rods - stored.rods), pearls: Math.max(0, eyes - held.pearls - stored.pearls) };
}
