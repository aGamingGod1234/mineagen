import index from '../config/howto-index.json' with { type: 'json' };
import { deadSample, unreadySample } from './fact-provenance.mjs';
import { heldCounts, resolveObtainItem } from './obtain-plan.mjs';
import { parsePlanCheck } from './plan-checks.mjs';

const fights = new Set(['fight_until', 'fight_target', 'use_ranged']);
const positive = n => Number.isSafeInteger(n) && n > 0;

function itemId(value) {
	if (typeof value !== 'string' || !/^(?:minecraft:)?[a-z0-9_]+$/.test(value)) return null;
	return value.includes(':') ? value : `minecraft:${value}`;
}

// Use the same tag and suffix-family members as the runner. A fuzzy suggestion is not a count.
const groups = new Map();
function obtainGoal(name, asked) {
	if (typeof name !== 'string' || !/^#?(?:minecraft:)?[a-z0-9_]+$/.test(name)) return null;
	const key = name.replace(/^(#?)minecraft:/, '$1');
	if (key === 'water_bucket' || [index.recipes, index.blockDrops, index.mobDrops].some(table => Object.hasOwn(table, key)))
		return { item: itemId(key), asked };
	if (!groups.has(key)) {
		const { ids, label } = resolveObtainItem(key, index);
		if (!ids.length || !(label?.startsWith('#') && label === '#' + key.replace(/^#/, '')
			|| label === key && ids.length > 1 && ids.every(id => id.endsWith('_' + key)))) return null;
		groups.set(key, { item: label, members: ids });
	}
	return { ...groups.get(key), asked };
}

// A gather quantity is additional work. Only a separate, single has: term states a held total.
export function goalOf({ verb, target, until }) {
	if (typeof verb !== 'string' || !verb || !target || typeof target !== 'object' || Array.isArray(target)) return null;
	let goal;
	if (verb === 'obtain') {
		const asked = target.count === undefined ? 1 : target.count;
		if (!positive(asked) || asked > 64) return null;
		goal = obtainGoal(target.item, asked);
		if (!goal) return null;
	} else if (fights.has(verb) && (verb === 'fight_until' || target.untilItem !== undefined || target.untilCount !== undefined)) {
		const item = itemId(target.untilItem), asked = target.untilCount;
		if (!item || !positive(asked) || asked > 2304 || target.single === true) return null;
		goal = { item, asked };
	}
	if (typeof until === 'string' && until.startsWith('has:')) {
		let terms;
		try { ({ terms } = parsePlanCheck(until)); } catch { return null; }
		if (terms.length !== 1 || terms[0].ids.length !== 1) return null;
		const item = itemId(terms[0].ids[0]), asked = terms[0].count;
		if (!item || (goal && (goal.item !== item || goal.asked !== asked))) return null;
		return { item, asked };
	}
	return goal;
}

export function completeInventory(o) {
	if (!o) return false;
	const inventory = o.inventory, rows = inventory?.items;
	const remembered = o.continuity?.rememberedSections ?? [];
	if (!Array.isArray(rows) || !Array.isArray(remembered) || remembered.includes('inventory')
		|| deadSample(o) || unreadySample(o) || o.resultCoverage !== undefined) return false;
	if ([o, inventory].some(v => v.partial || v.truncated || v.incomplete || v.complete === false)) return false;
	const slots = new Set();
	for (const row of rows) {
		if (!itemId(row?.itemId) || !positive(row.count) || slots.has(row.slot)) return false;
		if (row.slot !== undefined) slots.add(row.slot);
	}
	return true;
}

/** The caller supplies a current raw observation. A partial sample never falls back to an earlier receipt. */
export function verifyOrder(order, result, observation) {
	const goal = goalOf(order ?? {});
	if (!goal) return { status: 'unknown' };
	const { item, asked } = goal;
	let held;
	if (observation != null) {
		if (!completeInventory(observation)) return { status: 'unknown' };
		if (order.verb === 'obtain') {
			const counts = heldCounts(observation);
			held = (goal.members ?? [item.slice('minecraft:'.length)]).reduce((n, id) => n + (counts.get(id) ?? 0), 0);
		} else held = observation.inventory.items.reduce((n, row) => n + (itemId(row.itemId) === item ? row.count : 0), 0);
	} else {
		// Failed or interrupted obtains can retain an earlier count when the final observation failed.
		if (order.verb !== 'obtain' || result?.state !== 'SUCCEEDED' || result.reasonCode !== 'OBTAINED'
			|| (goal.members ? result.item : itemId(result.item)) !== item || result.asked !== asked || !positive(result.held) || result.held < asked) return { status: 'unknown' };
		held = result.held;
	}
	if (!Number.isSafeInteger(held)) return { status: 'unknown' };
	return { status: held >= asked ? 'met' : 'short', item, held, asked };
}

// Offer only a simple interrupted walk. A heading is relative to the old position, and dropping a
// boundary, health floor or other authored option would silently change the meaning of the route.
export function suggestedWalk(row, observation) {
	const { verb, target, why, until, state, stoppedBy } = row;
	if (verb !== 'travel_to' || !['CANCELLED', 'INTERRUPTED'].includes(state)
		|| !['temporary', 'danger', 'reflex'].includes(stoppedBy)
		|| typeof why !== 'string' || !why.trim() || why.length > 100 || /[\x00-\x1f\x7f]/.test(why)
		|| typeof until !== 'string' || until.length > 100 || /[\x00-\x1f\x7f]/.test(until)
		|| Object.keys(target).some(key => !['x', 'y', 'z', 'tolerance'].includes(key))) return;
	const { x, y, z, tolerance = 3 } = target;
	const p = observation.position ?? observation.player?.position ?? observation.player;
	if (!(observation.player?.health > 10 && observation.player.foodLevel >= 7)
		|| observation.continuity?.rememberedSections?.some(s => s === 'position' || s === 'player')
		|| ![x, z, p?.x, p?.z].every(Number.isFinite) || Math.max(Math.abs(x), Math.abs(z)) > 30_000_000
		|| (y !== undefined && !(Number.isFinite(y) && Math.abs(y) <= 2048))
		|| !Number.isFinite(tolerance) || tolerance < 1 || tolerance > 64
		|| Math.hypot(x - p.x, z - p.z) <= tolerance) return;
	return { verb, target: { ...target }, why, until };
}
