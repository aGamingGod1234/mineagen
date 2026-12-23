import { FAILURE_CODES } from './failure-codes.mjs';
import { getSwitch } from './switches.mjs';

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
// Replaying the 20 Dec games through the ledger: an offer from the moment of the stop sat in 27% of the model's views,
// mostly orders it took up again itself within a minute. Waiting until it has begun GRACE_ORDERS other steps without
// taking the order up keeps all 3 of the hand-read drops a do_step can carry and 45 of the 80 never-picked-up orders,
// at 11% of views; waiting minutes or turns instead lost drops or barely cut the self-restarts.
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
const LIFECYCLE_CODES = new Set(['NATIVE_ACTION_CANCELLED', 'STALE_NATIVE_TOOL']);
const NEAR_BLOCKS = 12;
const NEAR_Y = 8;
// An action the body is still running (the tool runtime's running states).
const RUNNING_STATES = new Set(['RUNNING', 'PREPARING', 'CANCELLING', 'CANCELLATION_UNCONFIRMED']);
const DEATH_REASONS = /^(?:goal_dead|goal_respawn|dead_registration_replaced)$/;

/** Who stopped a step that ended with this result, or null when nothing else stopped it. */
export function stoppedBy(result) {
	if (result === null || typeof result !== 'object') return null;
	// A reflex firing that takes the body names itself on the cancel it sends.
	const canceller = typeof result.cancelledBy === 'string' ? /^(reflex):/.exec(result.cancelledBy)?.[1] : undefined;
	if (canceller !== undefined) return canceller;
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

// The thing a step is for, by the fields the do_step verbs use: obtain item, gather and barter itemId, craft recipeId, a
// furnace load expectedItemId, find and fight mob, and the block, structure or biome a find or mine names.
function item(target) {
	const name = target?.item ?? target?.itemId ?? target?.recipeId ?? target?.expectedItemId ?? target?.mob ?? target?.block ?? target?.blockId
		?? target?.entity ?? target?.structure ?? target?.biome ?? target?.target ?? null;
	return typeof name === 'string' ? name.replace(/^minecraft:/, '') : null;
}

/**
 * The same verb toward the same thing: one item, recipe, block or mob whatever the count or radius, at a place within a
 * few blocks when both name one (a craft at the same table, a mine at the same vein).
 */
export function sameOrder(left, right) {
	if (left.verb !== right.verb) return false;
	const a = point(left.target), b = point(right.target);
	const near = a === null || b === null || Math.hypot(a.x - b.x, a.z - b.z) <= NEAR_BLOCKS && (a.y === null || b.y === null || Math.abs(a.y - b.y) <= NEAR_Y);
	const x = item(left.target), y = item(right.target);
	if (x !== null || y !== null) return x === y && near;
	if (a !== null && b !== null) return near;
	// A dig straight down names only its depth.
	if (a === null && b === null && Number.isFinite(left.target?.y) && Number.isFinite(right.target?.y)) return Math.abs(left.target.y - right.target.y) <= NEAR_Y;
	return JSON.stringify(left.target ?? null) === JSON.stringify(right.target ?? null);
}

function compactTarget(target) {
	if (target === null || typeof target !== 'object') return null;
	const text = JSON.stringify(target);
	return text.length <= TARGET_TEXT ? structuredClone(target) : { summary: text.slice(0, TARGET_TEXT) };
}

export class OrderLedger {
	recovery = null;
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

	// A direct attack may inherit a held count from the plan after normalization.
	// Bind the purpose to the final body action, including its eventual failure.
	trackCountedFight({ agentId, goalRevision }, active, result, status) {
		if (!this.recovery) return;
		const { actionId, actionType, arguments: target } = active;
		const id = this.begin(agentId, { goalRevision, verb: actionType, target, why: `Collect ${target.untilCount} ${target.untilItem}` });
		active.orderId = id;
		this.admit(agentId, id, actionId);
		result.then(ended => this.end(agentId, id, { actionId, result: ended }),
			error => this.end(agentId, id, { actionId, error, result: status() }));
	}

	/** A step the model called. Returns the order's id, or null when unrecorded. It counts once admitted. */
	begin(agentId, { goalRevision, verb, target = null, why = null, until }) {
		if (UNRECORDED_VERBS.has(verb)) return null;
		const book = this.#book(agentId);
		// The whole target is kept for matching; only the view gets the compacted copy.
		const order = { id: ++this.#sequence, goalRevision, verb, target: target !== null && typeof target === 'object' ? structuredClone(target) : null, why, ...(until === undefined ? {} : { until }), startedAt: this.#now(), status: 'running', by: null, cancelBy: null, admitted: false };
		book.current.set(order.id, order);
		this.recovery?.begin(agentId, order);
		return order.id;
	}

	/**
	 * The step went to the body (not refused, not NOT_STARTED): a stopped step it names again is taken up, and every other
	 * stopped step of its goal counts one more step begun since.
	 */
	admit(agentId, id, actionId) {
		const book = this.#agents.get(agentId);
		const order = book?.current.get(id);
		if (order === undefined || order.admitted) return;
		order.admitted = true;
		this.recovery?.admit(agentId, id, actionId);
		for (const entry of book.entries) {
			if (entry.status !== 'stopped' || entry.goalRevision !== order.goalRevision) continue;
			if (sameOrder(entry, order)) entry.status = 'taken_up';
			else entry.laterOrders += 1;
		}
	}

	/** Who is about to stop the running order (a cancel or a replacement): its end is put down to them. */
	stopping(agentId, id, by, reasonCode = undefined) {
		const order = this.#agents.get(agentId)?.current.get(id);
		if (order !== undefined && order.by === null) Object.assign(order, { by }, reasonCode === undefined ? {} : { byCode: reasonCode });
	}

	/** The order ended with result (a terminal receipt), or with error when its call threw. Returns how it was filed. */
	end(agentId, id, { result = null, error = null, actionId } = {}) {
		const book = this.#agents.get(agentId);
		const order = book?.current.get(id);
		if (order === undefined) return null;
		book.current.delete(id);
		// A hand-back that put the order down names it, even with no code: not the ACTION_CANCELLED its action ended with.
		const reasonCode = order.byCode !== undefined ? order.byCode : result?.reasonCode ?? error?.code ?? null;
		// A cancel counts only when the step ended cancelled: one that failed or lost the race to another end left it running.
		// A reflex that sent the cancel the step ended with names itself, ahead of an earlier cancel.
		const named = result?.state === 'CANCELLED' && /^reflex:/.test(result.cancelledBy ?? '');
		const stopper = order.by ?? (named ? null : result === null || result.state === 'CANCELLED' ? order.cancelBy : null);
		let by;
		if (result?.state === 'SUCCEEDED' || Number.isFinite(result?.held) && Number.isFinite(result?.asked) && result.held >= result.asked) by = null;
		else if (stopper === 'model') { this.recovery?.end(agentId, id); return 'changed'; }
		else by = stopper ?? (error !== null && LIFECYCLE_CODES.has(error?.code) ? 'lifecycle' : stoppedBy(result));
		this.recovery?.end(agentId, id, { result, by: result?.state === 'SUCCEEDED' ? null : by ?? stoppedBy(result), reasonCode, actionId });
		if (by === null) return result?.state === 'SUCCEEDED' || result?.held >= result?.asked ? 'finished' : 'failed';
		const { admitted: _admitted, cancelBy: _cancelBy, byCode: _byCode, ...kept } = order;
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
		return { verb: entry.verb, ...(entry.target === null ? {} : { target: compactTarget(entry.target) }), ...(entry.why === null ? {} : { why: entry.why }),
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

	// The tool runtime's hooks. Each is a no-op for a step begun with the switch off (orderId null).

	/** A step the model called, when orders.ledger is on (read once per step: it is filed when it ends either way). */
	beginStep(agentId, order) {
		return this.recovery || getSwitch('orders.ledger').value ? this.begin(agentId, order) : null;
	}

	/**
	 * The step's call returned result; returns admitted. A background step the body is running (admitted) ends later. A
	 * foreground step that is one body action (craft, smelt: active is the runtime's running action, null for any other
	 * step) handed back by a stop while that action runs on (danger, an ore lead) is put down to that stop, with its code,
	 * and filed when the action ends, so a craft that then finishes is not offered. A find, gather, obtain or repair hands
	 * back one leg of a larger step, which ends here like any other call: the leg finishing does not finish the step. A refused call threw instead; a NOT_STARTED one never reached the body, so it is dropped:
	 * it is not a step begun and not an order to offer back.
	 */
	called(agentId, id, result, admitted, active = null) {
		if (id === null) return admitted;
		const answered = result !== null && typeof result === 'object';
		// A local retreat refusal is an interruption to the caller, but never became a new body order.
		if (answered && (result.state === 'NOT_STARTED' || result.reasonCode === 'RETREAT_RECOVERY' && result.executionStarted === false && !result.actionId)) {
			this.#agents.get(agentId)?.current.delete(id);
			this.recovery?.end(agentId, id);
			return false;
		}
		if (admitted || answered) this.admit(agentId, id, result?.actionId);
		if (admitted) return admitted;
		const by = answered ? stoppedBy(result) : null;
		if (by !== null && RUNNING_STATES.has(result.state) && typeof result.actionId === 'string' && active?.actionId === result.actionId && typeof active.result?.then === 'function') {
			this.stopping(agentId, id, by, typeof result.reasonCode === 'string' ? result.reasonCode : null);
			active.result.then((ended) => this.end(agentId, id, { result: ended }), (error) => this.end(agentId, id, { error }));
			return admitted;
		}
		this.end(agentId, id, { result });
		return admitted;
	}

	/**
	 * A cancel past every refusal is stopping the running step (step, the runtime's entry) whose action is actionId: if
	 * the step ends cancelled, it is put down to by.
	 */
	cancelling(agentId, step, actionId, by) {
		const order = by === null || step?.orderId == null || step.actionId !== actionId ? undefined : this.#agents.get(agentId)?.current.get(step.orderId);
		if (order !== undefined && order.cancelBy === null) order.cancelBy = by;
	}

	/** The agent's lifecycle ends: its running steps end with it, a death keeping them to offer back in the next life. */
	disposing(agentId, steps, reason, forget) {
		if (forget) { this.forget(agentId); return; }
		for (const step of steps) if (step?.orderId != null) this.stopping(agentId, step.orderId, DEATH_REASONS.test(String(reason)) ? 'death' : 'lifecycle');
	}

	/** The view's stoppedOrder field when orders.ledger is on and an order is worth offering, else nothing. */
	view(agentId, goalRevision) {
		const stoppedOrder = !this.recovery && getSwitch('orders.ledger').value ? this.stoppedOrder(agentId, goalRevision) : null;
		return stoppedOrder === null ? {} : { stoppedOrder };
	}
}
