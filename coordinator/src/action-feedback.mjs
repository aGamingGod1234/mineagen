import { triedText } from './failure-schema.mjs';
import { liveSample } from './fact-provenance.mjs';
import { observationDimension, observationWorldId } from './observed-memory-store.mjs';
import { isLeanDangerWake } from './wake-input.mjs';
import { nativeSteerInterruption } from './danger-lines.mjs';

/** Java-side clocks of a terminal result for the latency trace: accepted, started and ended. Never shown to the model. */
export function serverTimingTraceFields(payload) {
	const timing = payload?.timing ?? {};
	const fields = { javaElapsedMs: payload?.elapsedMs, javaEndedAtEpochMs: payload?.observedAtEpochMs, javaAcceptedAtEpochMs: timing.acceptedAtEpochMs,
		javaStartedAtEpochMs: timing.startedAtEpochMs, javaStartedTick: timing.startedTick, javaEndedTick: timing.endedTick };
	return Object.fromEntries(Object.entries(fields).filter(([, value]) => Number.isSafeInteger(value)));
}

/** Grounding, teleports and break-attribution evidence stay coordinator-side; travel and observed resources carry the facts. */
export function modelActionObservation(value) {
	const { onGround: _onGround, teleportTick: _teleportTick, revealedBlocks: _revealedBlocks, ...rest } = structuredClone(value);
	return rest;
}

export function terminalReceipt(active, payload) {
	return {
		worldId: active.worldId, actionId: active.actionId, goalRevision: active.goalRevision, actionType: active.actionType,
		state: payload.state, reasonCode: String(payload.reasonCode ?? '').slice(0, 128),
		...(payload.cause === undefined ? {} : { cause: payload.cause }),
		...(typeof payload.executionStarted === 'boolean' ? { executionStarted: payload.executionStarted } : {}),
		...(typeof payload.physicalAttempted === 'boolean' ? { physicalAttempted: payload.physicalAttempted } : {}),
		...(payload.actionObservation === undefined ? {} : { actionObservation: structuredClone(payload.actionObservation) }),
		...(Number.isSafeInteger(payload.actionObservation?.worldTick) ? { tick: payload.actionObservation.worldTick } : {}),
	};
}

// Command IDs are unique per player and revision. Progress, a terminal result
// and a late correction must still name the action the coordinator issued.
export function matchesAction(active, record, payload) {
	return active !== undefined && active.actionId === payload.actionId && active.goalRevision === record.goalRevision
		&& (payload.goalRevision === undefined || payload.goalRevision === active.goalRevision)
		&& (payload.actionType === undefined || payload.actionType === active.actionType)
		&& (payload.commandId === undefined || payload.commandId === active.actionId);
}

// A background action returns a handle before it finishes. A later observation can overwrite
// lastResult even while the provider is still deciding whether to take the first update.
// Keep only compact facts, never an executable request. The notebook owns durable dispatch history.
const LIMIT = 64, BATCH = 4;

export class ActionFeedback {
	#agents = new Map();
	#trace;
	constructor(trace = () => {}) { this.#trace = trace; }

	dispose(agentId) { this.#agents.delete(agentId); }

	record({ agentId, goalRevision }, active, receipt) {
		if ((active.awaited && !active.handedBack && receipt.state !== 'UNKNOWN') || active.actionType === 'chat' || active.goalRevision !== goalRevision ||
			receipt.reasonCode === 'DISPATCH_NOT_SENT') return;
		let book = this.#agents.get(agentId);
		if (book && book.goalRevision > goalRevision) return;
		if (book?.goalRevision !== goalRevision) {
			book = { goalRevision, rows: new Map(), omitted: 0 };
			this.#agents.set(agentId, book);
		}
		const { actionId, state, reasonCode, executionStarted, physicalAttempted } = receipt;
		// Replace the object as well as the facts. An acknowledgement for UNKNOWN must
		// never settle the server's later correction, even when both have the same id.
		book.rows.set(actionId, { world: active.worldId, dimension: active.dimension,
			facts: { actionId, goalRevision, tried: triedText(active.actionType, active.arguments),
				state, reasonCode, executionStarted, physicalAttempted } });
		if (book.rows.size > LIMIT) {
			const oldest = [...book.rows.values()].find(row => !row.token);
			book.rows.delete(oldest.facts.actionId);
			book.omitted++;
			this.#trace('action_feedback_overflow', { agentId, goalRevision, actionId: oldest.facts.actionId });
		}
	}

	reserve({ agentId, goalRevision }, observation, orders) {
		const book = this.#agents.get(agentId);
		if (!book || book.goalRevision !== goalRevision || !liveSample(observation)
			|| isLeanDangerWake({ observation }) || nativeSteerInterruption({ observation }) === 'danger'
			|| observation.player?.suffocating || observation.player?.air <= 0 || observation.player?.inLava) return orders;
		const world = observationWorldId(observation), dimension = observationDimension(observation);
		const rows = [...book.rows.values()].filter(row => !row.token && (row.world == null || world === row.world)).slice(0, BATCH);
		if (!rows.length) return orders;
		const payload = orders?.payload ?? { note: 'Action results describe past attempts only. Check the goal against current facts before acting.', outcomes: [] };
		const token = Symbol();
		for (const row of rows) {
			row.token = token;
			const facts = row.facts;
			// The same update can carry a higher-level order and its physical result.
			// Join only on exact identity and state, never on a generic reason such as ARRIVED.
			const order = payload.outcomes.find(o => o.actionId === facts.actionId && o.goalRevision === goalRevision
				&& o.state === facts.state && o.reasonCode === facts.reasonCode);
			if (order) {
				if (facts.executionStarted !== undefined) order.executionStarted = facts.executionStarted;
				if (facts.physicalAttempted !== undefined) order.physicalAttempted = facts.physicalAttempted;
			} else {
				const other = row.dimension != null && row.dimension !== dimension;
				(payload.actions ??= []).push(other ? { ...facts, tried: facts.tried.split(' ')[0], otherDimension: true } : { ...facts });
			}
		}
		const omitted = book.omissionToken ? 0 : book.omitted;
		if (omitted) { book.omissionToken = token; payload.earlierActionsLost = omitted; }
		let settled = false;
		return { payload, settle: accepted => {
			if (settled) return;
			settled = true;
			orders?.settle(accepted);
			if (this.#agents.get(agentId) !== book) return;
			if (book.omissionToken === token) {
				delete book.omissionToken;
				if (accepted) book.omitted -= omitted;
			}
			for (const row of rows) {
				const { actionId, state } = row.facts;
				if (book.rows.get(actionId) !== row || row.token !== token) continue;
				if (accepted) book.rows.delete(actionId);
				else delete row.token;
				this.#trace('action_feedback_delivery', { agentId, goalRevision, actionId, state, accepted });
			}
		} };
	}
}
