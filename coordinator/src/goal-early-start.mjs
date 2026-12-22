/** The keys the goal itself needs; the translator writes them before the optional plan. */
const GOAL_KEYS = ['requestId', 'summary', 'predicate'];
const MAX_GOAL_CHARS = 65_536;

/**
 * Reads the translator's answer as it is written and hands back the goal (request id, summary, completion check) once
 * those are complete, while the plan behind them is still being written. `push` returns it once, else null; an answer
 * that puts the plan first, or is not the expected JSON, never yields an early goal and the whole answer decides.
 */
export class EarlyGoalReader {
	#text = '';
	#at = 0;
	#depth = 0;
	#inString = false;
	#escaped = false;
	#closed = false;

	push(delta) {
		if (this.#closed || typeof delta !== 'string') return null;
		this.#text += delta;
		for (; this.#at < this.#text.length; this.#at++) {
			const char = this.#text[this.#at];
			if (this.#inString) {
				if (this.#escaped) this.#escaped = false;
				else if (char === '\\') this.#escaped = true;
				else if (char === '"') this.#inString = false;
				continue;
			}
			if (char === '"') this.#inString = true;
			else if (char === '{' || char === '[') this.#depth++;
			else if (char === '}' || char === ']') { if (--this.#depth === 0) return this.#close(); }
			else if (char === ',' && this.#depth === 1) {
				const goal = this.#goalSoFar();
				if (goal === undefined) return this.#close();
				if (goal !== null) { this.#close(); return goal; }
			}
		}
		return this.#text.length > MAX_GOAL_CHARS ? this.#close() : null;
	}

	/** The goal when all its keys are written, null while one is missing, undefined when this answer cannot give one early. */
	#goalSoFar() {
		let value;
		try { value = JSON.parse(`${this.#text.slice(0, this.#at)}}`); } catch { return undefined; }
		if (Object.keys(value).some((key) => !GOAL_KEYS.includes(key))) return undefined;
		return GOAL_KEYS.every((key) => Object.hasOwn(value, key)) ? value : null;
	}

	#close() {
		this.#closed = true;
		this.#text = '';
		return null;
	}
}

/** The requests of an agent that are played or queued after a goal control; a stopped or ended one is no longer wanted. */
export function requestsStillWanted(record, operation) {
	const current = ['stop', 'complete', 'fail', 'disconnect'].includes(operation) ? [] : [{ goal: record.currentGoal, goalSpec: record.currentGoalSpec }];
	return [...current, ...record.queue].map(({ goal, goalSpec }) => goalSpec?.originalRequest ?? goal).filter((goal) => typeof goal === 'string');
}

/** goal.startBeforePlan: goals sent ahead of their plan, and the plans still being written for goals already accepted. */
export class GoalsBeforePlans {
	#coming = new Set();
	#send; #adopt; #forget; #cancel; #trace;

	/**
	 * send(entry) sends entry.proposal; adopt(entry) resolves to whether the suggested plan was taken; forget(entry)
	 * drops a plan suggested earlier for the same words; cancel(entry) stops the translation. */
	constructor({ send, adopt, forget, cancel, trace }) {
		this.#send = send; this.#adopt = adopt; this.#forget = forget; this.#cancel = cancel; this.#trace = trace;
	}

	/** Takes the goal of one translation of an entry, once, while `waiting()` says the entry still waits for it. */
	listener(entry, waiting) {
		const translation = entry.translation;
		return (goal) => {
			if (!waiting() || entry.translation !== translation || entry.proposal !== null) return;
			// The same words asked again: only this request's plan may join it.
			this.#stopOlder(entry);
			this.#forget(entry);
			entry.proposal = goal;
			this.#record('goal_sent_before_plan', entry);
			this.#send(entry);
		};
	}

	/** The goal is accepted or already played while its plan is still being written. */
	expect(entry) { this.#coming.add(entry); }

	/** The whole answer is in. A suggested plan: a goal being played takes it now, any other takes it when it starts. */
	async arrived(entry, planned) {
		this.#stopOlder(entry);
		if (planned && this.#coming.has(entry)) this.#record('goal_late_plan', entry, { adopted: await this.#adopt(entry) });
	}

	lost(entry, error) { this.#record('goal_late_plan_lost', entry, { reason: error?.code ?? null }); }

	ended(entry) { this.#coming.delete(entry); }

	/** Stops the plans of one agent, or of all, except for the `wanted` requests. */
	drop(agentId, wanted) {
		this.#stop((entry) => (agentId === null || entry.agentId === agentId) && !wanted.includes(entry.request.originalRequest));
	}

	#stopOlder(entry) {
		this.#stop((other) => other !== entry && other.agentId === entry.agentId && other.request.originalRequest === entry.request.originalRequest);
	}

	#stop(unwanted) {
		for (const entry of [...this.#coming].filter(unwanted)) {
			this.#coming.delete(entry);
			entry.translation = null;
			this.#cancel(entry);
		}
	}

	#record(event, entry, fields = {}) { this.#trace(event, { agentId: entry.agentId, requestId: entry.requestId, ...fields }); }
}
