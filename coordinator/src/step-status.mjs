import { sanitizeStepStatus, STEP_STATUS_MAX_LENGTH, WAITING_VALUES } from './protocol-v2.mjs';

/** At most one display update per agent per second: planning_state shares the urgent lane with action_command. */
export const STEP_STATUS_MIN_INTERVAL_MS = 1_000;
// Below this many characters the objective would say nothing, so the heading or route is dropped instead.
const MIN_OBJECTIVE_CHARS = 30;

/**
 * The player's short form of LiveTaskViews.doingLine: without the "Doing: " prefix and without the "last: ..." part
 * (the action bar already names the running action). When the line is too long, the objective is shortened first so
 * the route or heading still shows. Returns sanitised text, '' when there is nothing to show.
 */
export function stepStatusLine(doingLine) {
	if (typeof doingLine !== 'string') return '';
	const [objective = '', ...rest] = doingLine.replace(/^Doing:\s*/, '').split('; ');
	const tail = rest.filter(part => !part.startsWith('last: ')).join('; ');
	const full = sanitizeStepStatus(tail ? `${objective}; ${tail}` : objective);
	if (full.length < STEP_STATUS_MAX_LENGTH || !tail) return full;
	const budget = STEP_STATUS_MAX_LENGTH - sanitizeStepStatus(tail).length - 3;
	if (budget < MIN_OBJECTIVE_CHARS) return sanitizeStepStatus(objective);
	const short = sanitizeStepStatus(objective).slice(0, budget).replace(/[\uD800-\uDBFF]$/, '').trimEnd();
	return sanitizeStepStatus(`${short}…; ${tail}`);
}

/**
 * Sends the step line to Minecraft as planning_state.stepStatus. It sends nothing for a connection epoch and goal
 * revision until the coordinator's own planning_state for them went out (arm), because on servers older than this
 * change any planning_state moves a STARTING agent to PLANNING (newer servers leave the state alone when stepStatus is
 * present). A record back in STARTING (a respawn keeps its revision) disarms it until the next own
 * planning_state. Repeats of the same (epoch, revision, text) are dropped; a changed line inside the rate window waits
 * for the next update. Delivery is display only: a failed send is swallowed and retried on a later update.
 */
export class StepStatusPublisher {
	#send;
	#line;
	#waiting;
	#now;
	#minIntervalMs;
	#armed = new Map();
	#sent = new Map();

	/** waiting(record) names what the agent waits on ('' when not waiting, see WAITING_VALUES); read on every update. */
	constructor({ send, line, waiting = () => '', now = () => Date.now(), minIntervalMs = STEP_STATUS_MIN_INTERVAL_MS }) {
		if (typeof send !== 'function' || typeof line !== 'function' || typeof waiting !== 'function') throw new TypeError('StepStatusPublisher needs send, line and waiting functions');
		this.#send = send;
		this.#line = line;
		this.#waiting = waiting;
		this.#now = now;
		this.#minIntervalMs = minIntervalMs;
	}

	/**
	 * The coordinator's own planning_state for this epoch and revision was sent; status updates may follow it. The record
	 * may still read STARTING here, because it was captured before the coordinator moved it to PLANNING.
	 */
	arm(record, connectionEpoch) {
		this.#armed.set(record.agentId, { connectionEpoch, goalRevision: record.goalRevision });
		this.update(record, connectionEpoch, { force: true });
	}

	update(record, connectionEpoch, { force = false } = {}) {
		if (!force && record.state === 'STARTING') { this.#armed.delete(record.agentId); return false; }
		const armed = this.#armed.get(record.agentId);
		if (!armed || armed.connectionEpoch !== connectionEpoch || armed.goalRevision !== record.goalRevision) return false;
		let text, waiting;
		try { text = stepStatusLine(this.#line(record)); } catch { return false; }
		try { waiting = WAITING_VALUES.includes(this.#waiting(record)) ? this.#waiting(record) : ''; } catch { waiting = ''; }
		const last = this.#sent.get(record.agentId);
		const same = last && last.connectionEpoch === connectionEpoch && last.goalRevision === record.goalRevision;
		if (same && last.text === text && last.waiting === waiting) return false;
		if (!same && text === '' && waiting === '') return false;
		const now = this.#now();
		if (!force && same && now - last.at < this.#minIntervalMs) return false;
		// waiting goes out while set and once more to clear it; Minecraft keeps the last value it got for the revision.
		const sendWaiting = waiting !== '' || (same && last.waiting !== '');
		const entry = { connectionEpoch, goalRevision: record.goalRevision, text, waiting, at: now };
		this.#sent.set(record.agentId, entry);
		// A lost send keeps its time (the rate limit still holds) but not what it said, so the next update tries again.
		const lost = () => { if (this.#sent.get(record.agentId) === entry) { entry.text = null; entry.waiting = null; } };
		try {
			// Minecraft reads only goalRevision, stepStatus and waiting; PLANNING matches the coordinator's own sends. waiting always
			// rides with stepStatus, which is what keeps this send display only.
			Promise.resolve(this.#send(connectionEpoch, record.agentId, { goalRevision: record.goalRevision, state: 'PLANNING', stepStatus: text, ...(sendWaiting ? { waiting } : {}) })).catch(lost);
		} catch { lost(); }
		return true;
	}
}
