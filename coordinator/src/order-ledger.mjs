import { FAILURE_CODES } from './failure-codes.mjs';

/**
 * The order ledger (memory layer): the model's current step, and every step something else stopped before it finished,
 * with who stopped it, why, and how far it got. Until now a stopped step was echoed once and forgotten: the 20 Dec
 * from-scratch games (10 games) had 387 plan orders cut, 80 never picked up again, about 21 of them really dropped by a
 * hand read. The ledger lives in the tool runtime outside its lifecycle state, so a failed turn, a session refresh or a
 * death does not wipe it; only removing the agent does.
 *
 * What is offered back (stoppedOrder): the oldest stopped step of the current goal that the model has not taken up
 * again, once GRACE_ORDERS other steps have begun since it stopped, while it is at most KEEP_MS old and fewer than
 * LATER_ORDERS steps have begun since. A step the model cancelled or replaced itself is its own change of plan and is
 * never offered; neither is a plain failure (the model reads that as its lastResult) nor a step that already held what
 * it asked for.
 */
// Replaying the 20 Dec games through the ledger: an offer from the moment of the stop sat in 28% of the model's views,
// mostly orders it took up again itself within a minute. Waiting until it has begun GRACE_ORDERS other steps without
// taking the order up keeps all 3 of the hand-read drops a do_step can carry and 45 of the 80 never-picked-up orders,
// at 12% of views; waiting minutes or turns instead lost drops or barely cut the self-restarts.
export const GRACE_ORDERS = 2;
export const KEEP_MS = 5 * 60_000;
export const LATER_ORDERS = 3;
const KEPT = 16;
const TARGET_TEXT = 160;
// Steps that are not plan work: escape is the answer to the stop, never an order to offer back.
const UNRECORDED_VERBS = new Set(['escape']);
// Coordinator and body stops that are not in the failure table's threat category.
const STOP_CODES = new Map([['NEEDED_ORE_IN_REACH', 'ore_lead'], ['SEARCH_STALLED', 'stall_stop'], ['DANGER', 'danger'], ['HELD_BY_REFLEX', 'reflex'],
	['NIGHT', 'night'], ['FIND_NIGHT', 'night'], ['AGENT_DEAD', 'death']]);
// A walk or dig that will not go on into water or lava is a route the model has to change, read as its lastResult.
const ROUTE_CODES = new Set(['WATER_AHEAD', 'LAVA_AHEAD', 'TUNNEL_FLOODED']);
const LIFECYCLE_CODES = new Set(['NATIVE_ACTION_CANCELLED', 'STALE_NATIVE_TOOL', 'NATIVE_PROGRAM_CANCELLED']);
const NEAR_BLOCKS = 12;
const NEAR_Y = 8;

/** Who stopped a step that ended with this result, or null when nothing else stopped it. */
export function stoppedBy(result) {
	if (result === null || typeof result !== 'object') return null;
	const code = typeof result.reasonCode === 'string' ? result.reasonCode : null;
	if (code !== null && ROUTE_CODES.has(code)) return null;
	if (code !== null && STOP_CODES.has(code)) return STOP_CODES.get(code);
	if (code !== null && FAILURE_CODES[code]?.[0] === 'threat') return 'danger';
	// A blocking step danger handed back early (RUNNING, interruptedBy) is stopped even when it carries no stop code.
	if (result.state === 'INTERRUPTED' || result.interruptedBy === 'danger') return 'danger';
	if (result.state === 'CANCELLED') return 'coordinator';
	return null;
}

function point(target) {
	return [target?.x, target?.z].every(Number.isFinite) ? { x: target.x, y: Number.isFinite(target.y) ? target.y : null, z: target.z } : null;
}

function item(target) {
	const name = target?.item ?? target?.block ?? target?.blockId ?? target?.entity ?? target?.structure ?? target?.biome ?? target?.target ?? null;
	return typeof name === 'string' ? name.replace(/^minecraft:/, '') : null;
}

/** The same verb toward the same thing: one item, block or mob, or a place within a few blocks. */
export function sameOrder(left, right) {
	if (left.verb !== right.verb) return false;
	const a = point(left.target), b = point(right.target);
	if (a !== null && b !== null) return Math.hypot(a.x - b.x, a.z - b.z) <= NEAR_BLOCKS && (a.y === null || b.y === null || Math.abs(a.y - b.y) <= NEAR_Y);
	const x = item(left.target), y = item(right.target);
	if (x !== null || y !== null) return x === y;
	return JSON.stringify(left.target ?? null) === JSON.stringify(right.target ?? null);
}

function compactTarget(target) {
	if (target === null || typeof target !== 'object') return null;
	const text = JSON.stringify(target);
	return text.length <= TARGET_TEXT ? structuredClone(target) : { summary: text.slice(0, TARGET_TEXT) };
}

export class OrderLedger {
	#now;
	#agents = new Map();
	#sequence = 0;

	constructor({ now = Date.now } = {}) {
		if (typeof now !== 'function') throw new TypeError('now must be a function');
		this.#now = now;
	}

	#book(agentId) {
		let book = this.#agents.get(agentId);
		if (book === undefined) this.#agents.set(agentId, book = { current: new Map(), entries: [] });
		return book;
	}

	/** A step the model called. Returns the order's id, or null when unrecorded. It counts once admitted. */
	begin(agentId, { goalRevision, verb, target = null, why = null }) {
		if (UNRECORDED_VERBS.has(verb)) return null;
		const book = this.#book(agentId);
		const order = { id: ++this.#sequence, goalRevision, verb, target: compactTarget(target), why, startedAt: this.#now(), status: 'running', by: null, admitted: false };
		book.current.set(order.id, order);
		return order.id;
	}

	/**
	 * The step went to the body (not refused, not NOT_STARTED): a stopped step it names again is taken up, and every other
	 * stopped step of its goal counts one more step begun since.
	 */
	admit(agentId, id) {
		const book = this.#agents.get(agentId);
		const order = book?.current.get(id);
		if (order === undefined || order.admitted) return;
		order.admitted = true;
		for (const entry of book.entries) {
			if (entry.status !== 'stopped' || entry.goalRevision !== order.goalRevision) continue;
			if (sameOrder(entry, order)) entry.status = 'taken_up';
			else entry.laterOrders += 1;
		}
	}

	/** Who is about to stop the running order (a cancel or a replacement): its end is put down to them. */
	stopping(agentId, id, by) {
		const order = this.#agents.get(agentId)?.current.get(id);
		if (order !== undefined && order.by === null) order.by = by;
	}

	/** The order ended with result (a terminal receipt), or with error when its call threw. Returns how it was filed. */
	end(agentId, id, { result = null, error = null } = {}) {
		const book = this.#agents.get(agentId);
		const order = book?.current.get(id);
		if (order === undefined) return null;
		book.current.delete(id);
		const reasonCode = result?.reasonCode ?? error?.code ?? null;
		let by;
		if (result?.state === 'SUCCEEDED' || Number.isFinite(result?.held) && Number.isFinite(result?.asked) && result.held >= result.asked) by = null;
		else if (order.by === 'model') return 'changed';
		else by = order.by ?? (error !== null && LIFECYCLE_CODES.has(error?.code) ? 'lifecycle' : stoppedBy(result));
		if (by === null) return result?.state === 'SUCCEEDED' || result?.held >= result?.asked ? 'finished' : 'failed';
		const { admitted: _admitted, ...kept } = order;
		book.entries.push({ ...kept, status: 'stopped', by, reasonCode, stoppedAt: this.#now(), laterOrders: 0,
			...(Number.isFinite(result?.held) && Number.isFinite(result?.asked) ? { held: result.held, asked: result.asked } : {}) });
		while (book.entries.length > KEPT) book.entries.shift();
		return 'stopped';
	}

	/** The oldest stopped order of this goal still worth offering back, as the model reads it, or null. */
	stoppedOrder(agentId, goalRevision) {
		const now = this.#now();
		const entry = this.#agents.get(agentId)?.entries.find(row => row.status === 'stopped' && row.goalRevision === goalRevision
			&& now - row.stoppedAt <= KEEP_MS && row.laterOrders >= GRACE_ORDERS && row.laterOrders < LATER_ORDERS);
		if (entry === undefined) return null;
		return { verb: entry.verb, ...(entry.target === null ? {} : { target: structuredClone(entry.target) }), ...(entry.why === null ? {} : { why: entry.why }),
			stoppedBy: entry.by, ...(entry.reasonCode === null ? {} : { reasonCode: entry.reasonCode }),
			...(entry.held === undefined ? {} : { held: entry.held, asked: entry.asked }),
			secondsAgo: Math.max(0, Math.round((now - entry.stoppedAt) / 1000)) };
	}

	/** Every order kept for the agent, oldest first (running ones last), for traces and tests. */
	entries(agentId) {
		const book = this.#agents.get(agentId);
		return book === undefined ? [] : structuredClone([...book.entries, ...book.current.values()]);
	}

	forget(agentId) {
		this.#agents.delete(agentId);
	}
}
