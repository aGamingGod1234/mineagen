import { randomUUID } from 'node:crypto';
import { isDeepStrictEqual } from 'node:util';
import { AtomicAgentStore, UNKNOWN_DIMENSION, observationDimension, observationWorldId } from './observed-memory-store.mjs';
import { isLeanDangerWake } from './wake-input.mjs';
import { nativeSteerInterruption } from './danger-lines.mjs';
import { liveSample } from './fact-provenance.mjs';
import { goalOf, suggestedWalk, verifyOrder } from './order-evidence.mjs';

// Only an acknowledged offer spends a chance. The clock is the server observation time, so a
// coordinator restart cannot reset the allowance or turn a paused observation into progress.
const FOLLOW_UP_MS = [15_000, 45_000];
const MAX_PENDING = 32, PER_WAKE = 4;
const defense = new Set(['fight_target', 'fight_until', 'use_ranged', 'flee_from', 'block_with_shield']);
const selection = new Set(['select_item', 'select_tool', 'equip_item']);
const carry = new Set(['goal_stop', 'goal_resume', 'goal_disconnect', 'goal_dead', 'goal_respawn']);
const suspended = row => row.reminder || row.stoppedBy === 'temporary';
const targetView = target => {
	const text = JSON.stringify(target ?? null);
	return text.length <= 200 ? target : { partial: true, summary: text.slice(0, 200) };
};

function actionable(book, row, observation = book.observation) {
	return !row.completed && !row.takenUp && row.dimension === book.dimension && (!book.latestStep || book.latestStep === row.id)
		&& row.reasonCode !== 'DISPATCH_RESULT_UNKNOWN'
		&& (goalOf(row) ? verifyOrder(row, null, observation).status === 'short' : Boolean(row.stoppedBy));
}

function due(book, row) {
	if (!row || !freshFor(book, row) || !actionable(book, row)) return false;
	const elapsed = book.at - row.endedAt;
	const held = verifyOrder(row, null, book.observation).held;
	return elapsed >= FOLLOW_UP_MS[row.followUps ?? 0] || (elapsed >= 5000 && held > row.bestHeld);
}

// A rejected steer stays owed to any independent input. Limit only the extra turns we request.
function retryDue(book, row) {
	if (!row.rejections) return true;
	const wait = FOLLOW_UP_MS[row.rejections - 1];
	return wait !== undefined && book.at - row.rejectedAt >= wait;
}

function afterDetour(book) {
	const fence = book.detourEnd;
	return !fence || (book.sample > fence.after && (!Number.isSafeInteger(fence.eventSequence) || book.sequence > fence.eventSequence));
}

function freshFor(book, row) {
	if (Number.isFinite(row.endedAt) && !(book.at >= row.endedAt)) return false;
	const receipt = book.receipts.get(row.actionId);
	if (Number.isSafeInteger(receipt?.eventSequence) && !(book.sequence > receipt.eventSequence)) return false;
	const last = book.observation.lastResult;
	return row.after === undefined || book.sample > row.after ||
		(row.actionId && last?.actionId === row.actionId && last.state === row.state && row.state !== 'UNKNOWN');
}

// Retire a satisfied purpose even if there is no wake, or its earlier delivery is still in flight.
// Spending the items later must not resurrect a completed trip.
function retireCompleted(book) {
	if (book.stale || book.interruption || !afterDetour(book)) return false;
	const complete = row => freshFor(book, row) && verifyOrder(row, null, book.observation).status === 'met';
	let changed = false;
	if (book.purpose && (book.purpose.dimension !== book.dimension || complete(book.purpose))) {
		delete book.purpose;
		changed = true;
	}
	const keep = book.pending.filter(row => {
		if (suspended(row) && (row.takenUp || row.dimension !== book.dimension)) return false;
		if (row.completed || !complete(row)) return true;
		if (suspended(row) || row.state === 'SUCCEEDED') return false;
		// An interrupted action still owes a historical receipt. Fence its purpose separately.
		row.completed = true;
		changed = true;
		return true;
	});
	if (keep.length === book.pending.length) return changed;
	book.pending = keep;
	return true;
}

// The actual body action and the desired outcome are separate facts. Never dispatch from this queue.
// A missing ending after a crash must prompt inspection, even if the old action probably succeeded.
export class OrderRecovery {
	#store;
	#books = new Map();
	#resumeFrom = new Map();
	#trace;
	#writes = new Set();

	constructor({ directory = null, trace = () => {} } = {}) {
		this.#store = new AtomicAgentStore({ directory, namespace: 'order-recovery' });
		this.#trace = trace;
	}

	#write(agentId, value) {
		const write = this.#store.write(agentId, value).catch(error => this.#trace('order_recovery_write_failed', { agentId, code: error.code }));
		this.#writes.add(write);
		void write.finally(() => this.#writes.delete(write));
	}

	#save(book) {
		if (book.loading || this.#books.get(book.agentId) !== book) return;
		while (book.pending.length > MAX_PENDING) {
			const index = book.pending.findIndex(row => !row.token);
			const [lost] = book.pending.splice(index < 0 ? 0 : index, 1);
			this.#trace('order_recovery_overflow', { agentId: book.agentId, orderId: lost.id });
			book.omitted++;
		}
		const pending = book.pending.map(({ token, after, ...row }) => row);
		this.#write(book.agentId, { version: 1, scope: book.scope, pending, purpose: book.purpose, latestStep: book.latestStep, omitted: book.omitted, active: [...book.active.values()] });
	}

	observe(record, observation, eventSequence) {
		if (!liveSample(observation)) return;
		const { agentId, goalRevision, currentGoal, createdAtEpochMs } = record;
		const scope = { world: observationWorldId(observation), goalRevision, goal: currentGoal ?? null, created: createdAtEpochMs ?? null };
		const old = this.#books.get(agentId);
		const previousRevision = this.#resumeFrom.get(agentId);
		this.#resumeFrom.delete(agentId);
		const dimension = observationDimension(observation);
		const at = observation.observedAtEpochMs;
		if (old && isDeepStrictEqual(old.scope, scope)) {
			// Forced refreshes and delayed inspection replies may carry an older server clock.
			old.stale = (Number.isFinite(old.at) && !(at >= old.at))
				|| (Number.isSafeInteger(old.sequence) && eventSequence <= old.sequence);
			if (!old.stale) {
				old.sample++;
				Object.assign(old, { dimension, at, sequence: eventSequence, observation });
				if (retireCompleted(old)) this.#save(old);
			}
			return;
		}
		const book = { agentId, scope, dimension, at, observation, sequence: eventSequence, receipts: new Map(), uncertain: new Map(), sample: 1, active: new Map(), pending: [], omitted: 0, loading: !old };
		this.#books.set(agentId, book);
		if (old) { this.#save(book); return; }
		book.ready = this.#store.read(agentId).then(saved => {
			if (!saved || saved.version !== 1) return;
			// A paused agent may resume immediately after restart, before its first live observation.
			if (!isDeepStrictEqual(saved.scope, scope) && !(previousRevision !== undefined &&
				isDeepStrictEqual(saved.scope, { ...scope, goalRevision: previousRevision }))) return;
			if (!Array.isArray(saved.pending) || !Array.isArray(saved.active) || !Number.isSafeInteger(saved.omitted)
				|| [...saved.pending, ...saved.active].some(row => !row || typeof row.id !== 'string' || typeof row.verb !== 'string')) return;
			if (!book.latestStep && typeof saved.latestStep === 'string') book.latestStep = saved.latestStep;
			if (saved.purpose && typeof saved.purpose.id === 'string' && (goalOf(saved.purpose) || saved.purpose.stoppedBy) &&
				saved.purpose.dimension === book.dimension && !book.active.size && !book.pending.length) {
				if (book.interruption) book.pending.push({ ...saved.purpose, reminder: true });
				else book.purpose = saved.purpose;
			}
			const recovered = saved.active.map(row => ({ ...row, state: 'UNKNOWN', stoppedBy: 'restart' }));
			book.pending.unshift(...saved.pending, ...recovered);
			book.omitted += saved.omitted;
			retireCompleted(book);
		}).catch(error => this.#trace('order_recovery_read_failed', { agentId, code: error.code })).finally(() => {
			book.loading = false;
			this.#save(book);
		});
	}

	ready(agentId) { const book = this.#books.get(agentId); return book?.loading ? book.ready : null; }

	async flush() {
		await Promise.all([...this.#books.values()].map(book => book.ready));
		await Promise.all(this.#writes);
	}

	// Only a self-care or combat detour preserves a model-replaced step. A plain cancel still retires it.
	replacementCause(tool, consumes) {
		const actions = tool.actions ?? [tool];
		const last = actions.at(-1);
		if (!last || !actions.slice(0, -1).every(action => selection.has(action.actionType))) return 'model';
		return defense.has(last.actionType) || (last.actionType === 'use_item' && consumes(last)) ? 'temporary' : 'model';
	}

	// A new detour advances the next check. Nested detours share one pending reminder.
	interrupt(record, active) {
		const book = this.#books.get(record.agentId);
		if (!book || book.scope.goalRevision !== record.goalRevision) return;
		book.interruption = active.actionId;
		// A tool can start during a turn, before the provider acknowledges the input that led to it.
		for (const row of book.pending) {
			if (row.token && !row.completed && !row.takenUp && (goalOf(row) || row.stoppedBy) && row.reasonCode !== 'DISPATCH_RESULT_UNKNOWN') {
				delete row.token;
				row.reminder = true;
			}
		}
		if (book.purpose) {
			book.pending.push({ ...book.purpose, reminder: true });
			delete book.purpose;
		}
		if (book.pending.length) this.#save(book);
	}

	begin(agentId, order) {
		const book = this.#books.get(agentId);
		if (!book || book.scope.goalRevision !== order.goalRevision) return;
		const { verb, target, why, until, goalRevision } = order;
		book.active.set(order.id, { id: randomUUID(), verb, target, why, until, goalRevision, dimension: book.dimension });
		this.#save(book);
	}

	admit(agentId, id, actionId) {
		const book = this.#books.get(agentId), row = book?.active.get(id);
		if (!row) return;
		if (actionId) row.actionId = actionId;
		const goal = goalOf(row);
		if (!defense.has(row.verb) || goal) {
			delete book.purpose;
			book.latestStep = row.id;
		}
		// Acceptance moves an uncertain dispatch out of pending. A later
		// correction still describes the old trip, even after acknowledgement.
		for (const prior of [...book.pending, ...book.uncertain.values()]) {
			if (prior.dimension !== row.dimension) continue;
			if ((suspended(prior) || goalOf(prior)) && book.latestStep === row.id) prior.takenUp = true;
			if ((prior.verb === row.verb && prior.until === row.until && isDeepStrictEqual(prior.target, row.target))
				|| (goal && isDeepStrictEqual(goal, goalOf(prior)))) prior.takenUp = true;
		}
		this.#save(book);
	}

	// The server sequence fences inventory even when an earlier inspection arrives after this receipt.
	receipt(record, payload, stoppedBy) {
		const book = this.#books.get(record.agentId);
		if (!book || book.scope.goalRevision !== record.goalRevision) return;
		const { actionId, eventSequence, observedAtEpochMs, state, reasonCode } = payload;
		book.receipts.set(actionId, { eventSequence, at: observedAtEpochMs ?? payload.actionObservation?.observedAtEpochMs });
		while (book.receipts.size > 64) book.receipts.delete(book.receipts.keys().next().value);
		if (actionId && book.interruption === actionId) {
			delete book.interruption;
			book.detourEnd = { after: book.sample, ...book.receipts.get(actionId) };
			for (const row of book.pending) row.endedAt = Math.max(row.endedAt ?? 0, book.detourEnd.at ?? book.at ?? 0);
			if (book.pending.length) this.#save(book);
		}
		let row = book.pending.find(r => r.actionId === actionId && r.goalRevision === record.goalRevision && r.reasonCode === 'DISPATCH_RESULT_UNKNOWN');
		if (!row) {
			row = book.uncertain.get(actionId);
			if (!row || row.goalRevision !== record.goalRevision) return;
			book.uncertain.delete(actionId);
			book.pending.push(row);
		}
		// A late server receipt supersedes the uncertain version, even if that version is in flight.
		Object.assign(row, { state, reasonCode, stoppedBy, after: book.sample, token: undefined, endedAt: book.receipts.get(actionId).at ?? book.at });
		this.#save(book);
	}

	end(agentId, id, { result, by, reasonCode, actionId } = {}) {
		const book = this.#books.get(agentId), row = book?.active.get(id);
		if (!row) return;
		book.active.delete(id);
		if (by !== 'model' && (result || by)) {
			const state = ['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT', 'INTERRUPTED'].includes(result?.state) ? result.state : 'UNKNOWN';
			const ended = { ...row, actionId: actionId ?? result?.actionId ?? row.actionId, state, reasonCode, after: book.sample };
			ended.endedAt = book.receipts.get(ended.actionId)?.at ?? book.at;
			if (by) ended.stoppedBy = by;
			book.pending.push(ended);
			this.#trace('order_recovery_ended', { agentId, orderId: row.id, actionId: ended.actionId, state, goalRevision: row.goalRevision });
		}
		this.#save(book);
	}

	dispose(agentId, reason, next, previous) {
		const book = this.#books.get(agentId);
		if (reason === 'agent_removed' || reason === 'server_replaced' || reason === 'dead_registration_replaced'
			|| (reason.startsWith('goal_') && !carry.has(reason))) {
			this.#books.delete(agentId);
			this.#resumeFrom.delete(agentId);
			this.#write(agentId, null);
			return;
		}
		if (!book) {
			if (previous && carry.has(reason) && !this.#resumeFrom.has(agentId)) this.#resumeFrom.set(agentId, previous.goalRevision);
			return;
		}
		book.sequence = undefined;
		book.receipts.clear();
		delete book.interruption;
		delete book.detourEnd;
		if (next && carry.has(reason)) book.scope = { ...book.scope, goalRevision: next.goalRevision };
		for (const row of book.pending) delete row.token;
		for (const id of book.active.keys()) this.end(agentId, id, { by: reason === 'goal_dead' ? 'death' : 'lifecycle', reasonCode: reason });
		this.#save(book);
	}

	// Use the latest raw sample only after the order ended, or a sample bearing that exact terminal action.
	#eligible(record, observation, active) {
		const book = this.#books.get(record.agentId);
		if (!book || book.loading || book.stale || book.scope.goalRevision !== record.goalRevision || !liveSample(observation)
			|| observationWorldId(observation) !== book.scope.world || observationDimension(observation) !== book.dimension
			// Losing sight of a mob can precede the end of the escape. Keep the order owed until the body yields.
			|| observation.reflexes?.firing != null || isLeanDangerWake({ observation }) || nativeSteerInterruption({ observation }) === 'danger'
			|| observation.player?.suffocating || observation.player?.air <= 0 || observation.player?.inLava) return null;
		if (observation !== book.observation || book.scope.goal !== (record.currentGoal ?? null) || book.scope.created !== (record.createdAtEpochMs ?? null) ||
			(active && active.actionId === book.interruption) || !afterDetour(book)) return null;
		// A failed dispatch can leave no terminal receipt. The runtime confirms the detour no longer owns the body.
		const busy = active || observation.currentAction?.active || book.active.size;
		if (busy && (book.interruption || book.pending.some(suspended))) return null;
		delete book.interruption;
		if (retireCompleted(book)) this.#save(book);
		if (!busy && due(book, book.purpose)) {
			book.pending.push({ ...book.purpose, reminder: true });
			delete book.purpose;
			this.#save(book);
		}
		const rows = book.pending.filter(row => !row.token && freshFor(book, row) &&
			(!goalOf(row) || verifyOrder(row, null, observation).status !== 'unknown'));
		if (!rows.length) return null;
		// A backlog of unrelated receipts must not hide the latest shortage from the idle wake.
		if (rows.length > PER_WAKE) {
			const next = rows.findIndex(row => (suspended(row) || goalOf(row)) && actionable(book, row));
			if (next >= PER_WAKE) rows.unshift(...rows.splice(next, 1));
		}
		return { book, rows: rows.slice(0, PER_WAKE), busy };
	}

	needsContinuation(record, observation, active) {
		const eligible = this.#eligible(record, observation, active);
		return Boolean(eligible && !eligible.busy && eligible.rows.some(row => retryDue(eligible.book, row) && actionable(eligible.book, row)));
	}

	reserve(record, observation, active) {
		const eligible = this.#eligible(record, observation, active);
		if (!eligible) return null;
		const { book, rows, busy } = eligible;
		const token = Symbol(), omitted = book.omitted;
		const outcomes = rows.map(row => {
			const { after, target, endedAt, token: _token, followUps, bestHeld, rejectedAt, rejections, ...facts } = row;
			const otherDimension = row.dimension !== book.dimension;
			const inventory = verifyOrder(row, null, observation);
			const reconsider = !otherDimension && !row.completed && !row.takenUp && inventory.status !== 'met' && (Boolean(row.stoppedBy) || inventory.status === 'short' || row.state === 'UNKNOWN');
			const suggestedStep = !busy && book.dimension !== UNKNOWN_DIMENSION && inventory.status === 'short' && actionable(book, row) && suggestedWalk(row, observation);
			return { ...facts, ...(otherDimension ? { otherDimension: true } : row.state === 'UNKNOWN' ? {} : { target: targetView(target) }),
				inventory, reconsider, ...(suggestedStep ? { suggestedStep } : {}) };
		});
		for (const row of rows) row.token = token;
		const payload = { note: 'Check unknown outcomes first. If still needed and safe, choose the next step toward the missing total. Arrival only ends the walk. Check any suggestedStep before calling do_step. Never repeat blindly.',
			outcomes, ...(omitted ? { earlierOutcomesLost: omitted } : {}) };
		return { payload, settle: accepted => {
			if (this.#books.get(record.agentId) !== book) return;
			const matched = book.pending.filter(row => row.token === token);
			if (!matched.length) return;
			for (const row of matched) this.#trace('order_recovery_delivery', { agentId: record.agentId, orderId: row.id, accepted });
			if (!accepted) {
				for (const row of matched) {
					delete row.token;
					row.rejections = (row.rejections ?? 0) + 1;
					row.rejectedAt = book.at;
				}
				this.#save(book);
				return;
			}
			for (const row of matched) {
				const followUps = row.followUps === undefined ? 0 : row.followUps + 1;
				if (actionable(book, row, observation) && followUps < (goalOf(row) ? FOLLOW_UP_MS.length : 1)) {
					const { token, after, rejectedAt, rejections, ...purpose } = row;
					const held = verifyOrder(row, null, observation).held;
					book.purpose = { ...purpose, followUps, bestHeld: Math.max(row.bestHeld ?? 0, held ?? 0),
						endedAt: book.at ?? purpose.endedAt };
				}
				if (row.reasonCode === 'DISPATCH_RESULT_UNKNOWN') book.uncertain.set(row.actionId, row);
			}
			// Match the runtime's retained receipt limit. A confirmed correction can arrive after acceptance.
			while (book.uncertain.size > 64) book.uncertain.delete(book.uncertain.keys().next().value);
			book.pending = book.pending.filter(row => row.token !== token);
			book.omitted = Math.max(0, book.omitted - omitted);
			this.#save(book);
		} };
	}
}
