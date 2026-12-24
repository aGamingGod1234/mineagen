// kit.toolWood: the wood for the next pickaxes is taken while a tree is at hand. A player with little wood left cuts the tree
// beside the path before going down; the bot went down with the last planks and climbed back at night for two logs.
import { getSwitch } from './switches.mjs';
import { shortId } from './obtain-plan.mjs';
import { WOOD_FLOOR } from './skill-fits.mjs';
import { nightFor } from './night-cover.mjs';
import { isNightTime } from './danger-contexts.mjs';

// A tree's own log: stems are crops and mushrooms in the Overworld, and only people and villages have stripped ones.
const LOG = /(^|:)(?!stripped_)[a-z_]+_log$/;
const WOOD = /_(log|wood|stem|hyphae)$/;
// Under this many logs' worth a tree at hand is cut, up to TOP_UP_TO: a table, its spare and four pickaxes' sticks.
const LOW_WOOD = 4;
const TOP_UP_TO = 8;
const TREE_REACH = 24;
const TREE_HEIGHT = 12;
const VILLAGE = /(^|:)(villager|iron_golem)$/;
// A log near one of these can be somebody's wall, and a gather picks its own log.
const HOUSE = /(_planks|_door|_bed|glass|glass_pane|(^|:)bell)$/;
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

/** Known logs in walking distance, nearest first: the same sources a gather picks from (gather-targets.mjs). None where a village lives or a house stands. */
export function treesAtHand(observation) {
	const p = observation?.position ?? observation?.player;
	if (!p || ![p.x, p.y, p.z].every(Number.isFinite)) return [];
	if ((observation.entities ?? []).some((row) => VILLAGE.test(String(row?.type)))) return [];
	const dimension = observation.world?.dimension;
	const known = [...(observation.blocks ?? []), ...(observation.world?.landmarks ?? observation.landmarks ?? []), ...(observation.routeMemory?.seenResources ?? [])]
		.filter((row) => [row?.x, row.y, row.z].every(Number.isSafeInteger) && (row.dimension ?? dimension) === dimension && Math.abs(row.y - p.y) <= TREE_HEIGHT)
		.map((row) => ({ x: row.x, y: row.y, z: row.z, blockId: row.blockId, d: Math.hypot(row.x + 0.5 - p.x, row.z + 0.5 - p.z) }))
		.filter((row) => row.d <= TREE_REACH);
	if (known.some((row) => HOUSE.test(String(row.blockId)))) return [];
	return known.filter((row) => LOG.test(String(row.blockId))).sort((a, b) => a.d - b.d);
}

/** Why no wood beyond the order's own now, or null: only in the Overworld by day, with time left and nothing more urgent. */
function noExtra({ observation, left }) {
	const { world, player } = observation ?? {};
	if (shortId(world?.dimension ?? '') !== 'overworld') return 'not in the open Overworld';
	if (isNightTime(world.dayTime) !== false || nightFor(observation) !== null) return 'night';
	if (!(left > ORDER_MS)) return 'little time left';
	return Number.isFinite(player?.foodLevel) && player.foodLevel <= HUNGRY ? 'hungry' : null;
}

/** Why the order does not stop at a tree on its way, or null: in the open, with a pickaxe to look after and little wood. */
export function notNow({ observation, counts, left }) {
	const why = observation?.player?.skyOpen === true ? noExtra({ observation, left }) : 'not in the open Overworld';
	if (why !== null) return why;
	if (![...counts].some(([id, n]) => /_pickaxe$/.test(id) && n > 0)) return 'no pickaxe yet';
	return woodWorth(counts) < LOW_WOOD ? null : 'wood enough';
}

/**
 * One order's stops at a tree, each resolving true when it moved the body.
 * cut: a tree beside the way, before the order's own work. fill: after a trip for logs, the rest up to the trip's twelve
 * (the body can stand under the leaves then, so the open sky is not asked).
 */
export function toolWoodStops({ gather, step, now, missed = MISSED }) {
	const done = new Set();
	const stop = async (name, upTo, { observation, counts }) => {
		const trees = treesAtHand(observation), tree = trees[0], more = Math.ceil(upTo - woodWorth(counts));
		const place = tree && `${observation.world.worldId ?? ''}:${tree.x >> 4},${tree.z >> 4}`;
		if (tree === undefined || more <= 0 || now() - (missed.get(place) ?? -Infinity) < RETRY_MS) return false;
		done.add(name);
		const kinds = [...new Set(trees.map((row) => row.blockId))].slice(0, 8);
		const held = kinds.reduce((sum, id) => sum + (counts.get(shortId(id)) ?? 0), 0);
		step(`tool wood: ${woodWorth(counts).toFixed(1)} logs' worth ${name === 'fill' ? 'after the trip' : 'left'}, ${more} more from the tree at ${tree.x},${tree.y},${tree.z}${name === 'fill' ? '' : ' first'}`);
		const cut = await gather({ itemIds: kinds, blockIds: kinds, count: held + more, radius: TREE_REACH, timeoutMs: STOP_MS });
		if (cut?.state !== 'SUCCEEDED' && !(cut?.broken > 0)) {
			missed.set(place, now());
			step(`tool wood: none taken (${cut?.reasonCode ?? cut?.state ?? 'no result'})`);
		}
		return true;
	};
	return {
		cut: async (at) => !done.has('cut') && toolWoodEnabled() && notNow(at) === null && stop('cut', TOP_UP_TO, at),
		fill: async (at) => !done.has('fill') && toolWoodEnabled() && noExtra(at) === null && stop('fill', WOOD_FLOOR, at),
	};
}

const MISSED = new Map();
