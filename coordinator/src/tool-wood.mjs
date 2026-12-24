// kit.toolWood: the wood for the next pickaxes is taken while a tree is at hand. A player with little wood left cuts the tree
// beside the path before going down; the bot went down with the last planks and climbed back at night for two logs.
import { getSwitch } from './switches.mjs';
import { shortId } from './obtain-plan.mjs';
import { WOOD_FLOOR } from './skill-fits.mjs';
import { nightFor } from './night-cover.mjs';
import { isNightTime } from './danger-contexts.mjs';

const LOG = /_(log|stem)$/;
const WOOD = /_(log|wood|stem|hyphae)$/;
// Under this many logs' worth a tree at hand is cut, up to TOP_UP_TO: a table, its spare and four pickaxes' sticks.
const LOW_WOOD = 4;
const TOP_UP_TO = 8;
const TREE_REACH = 24;
const TREE_HEIGHT = 12;
const VILLAGE = /(^|:)(villager|iron_golem)$/;
const STOP_MS = 45_000;
// An order with less time than this left goes on with its own work.
const ORDER_MS = 120_000;
const HUNGRY = 6;
// A tree that gave nothing is no reason to try again at every order made beside it.
const RETRY_MS = 300_000;

export const toolWoodEnabled = (environment = process.env) => getSwitch('kit.toolWood', environment).value;

/** Logs' worth of wood held: whole logs, four planks, or eight sticks each. */
export function woodWorth(counts) {
	return [...counts].reduce((sum, [id, n]) => sum + (WOOD.test(id) ? n : /_planks$/.test(id) ? n / 4 : shortId(id) === 'stick' ? n / 8 : 0), 0);
}

/** Logs a stop at the trees brings so that the bag holds the trip's wood; 0 with the switch off. */
export function tripLogs(counts, environment = process.env) {
	return toolWoodEnabled(environment) ? Math.max(0, Math.ceil(WOOD_FLOOR - woodWorth(counts))) : 0;
}

/** Known logs in walking distance, nearest first: the same sources a gather picks from (gather-targets.mjs). None where a village lives. */
export function treesAtHand(observation) {
	const p = observation?.position ?? observation?.player;
	if (!p || ![p.x, p.y, p.z].every(Number.isFinite)) return [];
	if ((observation.entities ?? []).some((row) => VILLAGE.test(String(row?.type)))) return [];
	const dimension = observation.world?.dimension;
	return [...(observation.blocks ?? []), ...(observation.world?.landmarks ?? observation.landmarks ?? []), ...(observation.routeMemory?.seenResources ?? [])]
		.filter((row) => LOG.test(String(row?.blockId)) && [row.x, row.y, row.z].every(Number.isSafeInteger) && (row.dimension ?? dimension) === dimension && Math.abs(row.y - p.y) <= TREE_HEIGHT)
		.map((row) => ({ x: row.x, y: row.y, z: row.z, blockId: row.blockId, d: Math.hypot(row.x + 0.5 - p.x, row.z + 0.5 - p.z) }))
		.filter((row) => row.d <= TREE_REACH)
		.sort((a, b) => a.d - b.d);
}

/** Why not now, or null: only by day, in the open, in the Overworld, with a pickaxe to look after and nothing more urgent. */
export function notNow({ observation, counts, left }) {
	const { world, player } = observation ?? {};
	if (shortId(world?.dimension ?? '') !== 'overworld' || player?.skyOpen !== true) return 'not in the open Overworld';
	if (isNightTime(world.dayTime) !== false || nightFor(observation) !== null) return 'night';
	if (!(left > ORDER_MS)) return 'little time left';
	if (Number.isFinite(player.foodLevel) && player.foodLevel <= HUNGRY) return 'hungry';
	if (![...counts].some(([id, n]) => /_pickaxe$/.test(id) && n > 0)) return 'no pickaxe yet';
	return woodWorth(counts) < LOW_WOOD ? null : 'wood enough';
}

/** One order's stops at a tree: cut(...) resolves true when it moved the body, and the order then looks and plans again. */
export function toolWoodStops({ gather, step, now, missed = MISSED }) {
	let tried = false;
	return async function cut({ observation, counts, left }) {
		if (tried || !toolWoodEnabled() || notNow({ observation, counts, left }) !== null) return false;
		const trees = treesAtHand(observation), tree = trees[0];
		const place = tree && `${observation.world.worldId ?? ''}:${tree.x >> 4},${tree.z >> 4}`;
		if (tree === undefined || now() - (missed.get(place) ?? -Infinity) < RETRY_MS) return false;
		tried = true;
		const kinds = [...new Set(trees.map((row) => row.blockId))].slice(0, 8);
		const held = kinds.reduce((sum, id) => sum + (counts.get(shortId(id)) ?? 0), 0);
		const more = Math.ceil(TOP_UP_TO - woodWorth(counts));
		step(`tool wood: ${woodWorth(counts).toFixed(1)} logs' worth left, ${more} more from the tree at ${tree.x},${tree.y},${tree.z} first`);
		const cut = await gather({ itemIds: kinds, blockIds: kinds, count: held + more, radius: TREE_REACH, timeoutMs: STOP_MS });
		if (cut?.state !== 'SUCCEEDED' && !(cut?.broken > 0)) {
			missed.set(place, now());
			step(`tool wood: none taken (${cut?.reasonCode ?? cut?.state ?? 'no result'})`);
		}
		return true;
	};
}

const MISSED = new Map();
