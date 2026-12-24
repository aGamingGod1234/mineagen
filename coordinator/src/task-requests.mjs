import { randomUUID } from 'node:crypto';
import { sideJobs } from './chat-lines.mjs';

const MAX_LATE = 32;

// Keep the question to Minecraft separate from activation. Only a goal_control event
// starts work, even when the server reply arrives late or out of order.
export class TaskRequests {
	#pending = new Map();
	// Timed-out questions whose answer may still come, oldest first.
	#late = new Map();
	// chat.sideJobs: per agent, the operators' messages that came with one that changed the task and were not acted on yet.
	#left = new Map();
	#timeoutMs;
	#send;
	#trace;

	constructor({ timeoutMs, send, trace }) {
		this.#timeoutMs = timeoutMs;
		this.#send = send;
		this.#trace = trace;
	}

	answer({ agentId, payload }) {
		const late = this.#late.get(payload.requestId);
		if (late?.agentId === agentId) {
			this.#late.delete(payload.requestId);
			late.settle(payload);
			return;
		}
		const pending = this.#pending.get(payload.requestId);
		if (!pending || pending.agentId !== agentId) return;
		this.#pending.delete(payload.requestId);
		clearTimeout(pending.timer);
		pending.resolve(payload);
	}

	/**
	 * The model chose to adopt a player's request. Only a conversation-only turn (no active task)
	 * may do so, and only for a player message delivered in this turn, so neither the model nor a
	 * player talking to it can credit someone else. Minecraft owns the decision: it starts or
	 * resumes the goal through its normal lifecycle (goal_control follows), stages a translation
	 * draft, or refuses with a reason the model can relay. Nothing here starts work on its own.
	 * With chat.sideJobs an operator's message may also change the running task (tool.change).
	 */
	async adopt(work, tool) {
		// With no running task there is nothing to do first; a paused one can still be corrected or followed.
		const idle = work.request.conversationOnly === true;
		const change = idle && tool.change === 'first' ? undefined : tool.change;
		if (!idle && change === undefined) {
			return { state: 'REJECTED', reasonCode: 'TASK_ALREADY_ACTIVE', executed: false,
				message: `You already have a task. takeTask only adopts an operator request when you have none; treat an operator message as input to your current task and act on it now (awaiting operator confirmation never blocks this).${sideJobs() ? ' Pass change:"first" to do it now and go on after.' : ''}` };
		}
		if ((change === undefined || idle && change !== 'after') && work.taskAdopted !== undefined) return { ...work.taskAdopted, executed: false };
		const received = [...(work.request.deliveredPlayerRequests ?? []), ...(work.steeredPlayerRequests ?? [])];
		// Only the operator gives tasks; Minecraft enforces this too.
		const delivered = received.filter((entry) => entry.operator === true);
		const senders = [...new Set(delivered.map((entry) => entry.sourceId))];
		if (tool.requesterId !== undefined && !senders.includes(tool.requesterId)) {
			const notOperator = received.some((entry) => entry.sourceId === tool.requesterId);
			return { state: 'REJECTED', reasonCode: notOperator ? 'NOT_OPERATOR' : 'UNKNOWN_REQUESTER', executed: false,
				message: notOperator ? 'That player is not the operator; only the operator gives you tasks.'
					: 'That player did not ask you anything in this conversation. Use the sourceId of a message you received.' };
		}
		if (tool.requesterId === undefined && senders.length !== 1) {
			return { state: 'REJECTED', reasonCode: senders.length === 0 ? (received.length > 0 ? 'NOT_OPERATOR' : 'NO_PLAYER_REQUEST') : 'REQUESTER_REQUIRED', executed: false,
				message: senders.length === 0
					? (received.length > 0 ? 'Only the operator gives you tasks; no operator message is in this conversation.' : 'No player asked you anything in this conversation. Only adopt a task the operator requested.')
					: `Several operators messaged you; pass requesterId (one of ${senders.join(', ')}) for the request you adopt.` };
		}
		const requesterId = tool.requesterId ?? senders[0];
		// A model paraphrase could launder another sender's directive through an operator greeting.
		const asked = delivered.filter((entry) => entry.sourceId === requesterId
			&& (tool.request === undefined || entry.text === tool.request)).at(-1);
		if (asked === undefined) return { state: 'REJECTED', reasonCode: 'REQUEST_MISMATCH', executed: false,
			message: 'request must exactly match delivered operator words; omit it for their latest message. Never credit another sender to the operator.' };
		if (change === 'first') {
			this.#taken(work, asked);
			return { state: 'SUCCEEDED', reasonCode: 'SIDE_JOB', requesterId,
				message: 'Your goal stays as it is. Do what they ask now, in this turn and the next ones, then go on with the goal.' };
		}
		// Someone else spoke too, so touching the goal needs the operator's own words quoted, not just the fact that they spoke.
		if (change !== undefined && tool.request === undefined
			&& (received.length > delivered.length || work.request.othersSpoke === true || work.othersSpoke === true)) {
			return { state: 'REJECTED', reasonCode: 'REQUEST_MISMATCH', executed: false,
				message: 'Another player spoke too. Only the operator changes your goal: pass request with their exact words that ask for it, or keep your goal.' };
		}
		// A timeout leaves this operator message unresolved until the late answer replaces it here.
		// Repeating the call reads that answer and sends nothing. Only goal_control starts the task.
		const previous = work.timedOutTaskRequests?.get(asked.sequence);
		if (previous !== undefined) return { ...previous, executed: false };
		// Tool calls from the same model turn can overlap. Share only the answer to
		// this exact message. A different message must not get credit for it.
		if (work.submittingTask) {
			const active = work.submittingTask;
			if (active.sequence === asked.sequence && active.requesterId === requesterId && active.resume === tool.resume && active.change === change)
				return { ...await active.answer, executed: false };
			return { state: 'PENDING', reasonCode: 'TASK_REQUEST_PENDING', executed: false,
				message: 'Minecraft is deciding another request. This one was not sent. Check the current goal first.' };
		}
		const answer = this.#submit(work, tool, asked, requesterId, change);
		work.submittingTask = { sequence: asked.sequence, requesterId, resume: tool.resume, change, answer };
		try { return await answer; }
		finally { delete work.submittingTask; }
	}

	async #submit(work, tool, asked, requesterId, change) {
		const requestId = randomUUID();
		if (change !== 'after') this.#keepRest(work, asked);
		const outcome = new Promise((resolve) => {
			const timer = setTimeout(() => this.#fail(requestId, 'TASK_REQUEST_TIMEOUT',
				'Minecraft did not answer in time. The task status is unknown. Do not resubmit: takeTask for the same message only reads a late answer. End this turn and check the current goal on your next turn.',
				'timed_out'), this.#timeoutMs);
			timer.unref?.();
			this.#pending.set(requestId, { agentId: work.agentId, resolve, timer });
		});
		try {
			await this.#send(work.connectionEpoch, 'task_request', work.agentId, {
				requestId, goalRevision: work.goalRevision, requesterId, conversationSequence: asked.sequence,
				request: asked.text, resume: tool.resume === true, ...(change === undefined ? {} : { change }),
			});
		} catch (error) {
			this.#fail(requestId, 'TASK_REQUEST_UNSENT', 'The request could not be sent to Minecraft.');
			throw error;
		}
		const result = await outcome;
		if (result.status !== 'timed_out') return this.#settle(work, asked, requesterId, result, change);
		this.#traceResult(work, result);
		const timeout = { state: 'PENDING', reasonCode: result.reasonCode, requesterId, message: result.message };
		work.timedOutTaskRequests ??= new Map();
		work.timedOutTaskRequests.set(asked.sequence, timeout);
		this.#late.set(requestId, { agentId: work.agentId,
			settle: (late) => work.timedOutTaskRequests.set(asked.sequence, this.#settle(work, asked, requesterId, late, change)) });
		if (this.#late.size > MAX_LATE) this.#late.delete(this.#late.keys().next().value);
		return timeout;
	}

	#traceResult(work, result) {
		this.#trace('native_task_request', { agentId: work.agentId, goalRevision: work.goalRevision, status: result.status, reasonCode: result.reasonCode });
	}

	#taken(work, asked) {
		work.takenRequests = (work.takenRequests ?? new Set()).add(asked.sequence);
		const left = this.#left.get(work.agentId)?.filter((entry) => entry.sequence !== asked.sequence);
		if (left !== undefined) this.#left.set(work.agentId, left);
	}

	/** Changing the task ends this turn, so what the operators said along with it goes to the next one. Kept before
	 * Minecraft is asked: its goal_control may start that turn before its answer is read here. */
	#keepRest(work, asked) {
		if (!sideJobs()) return;
		const rest = [...(work.request.deliveredPlayerRequests ?? []), ...(work.steeredPlayerRequests ?? [])]
			.filter((entry) => entry.operator === true && entry.sequence !== asked.sequence && !work.takenRequests?.has(entry.sequence));
		if (rest.length === 0) this.#left.delete(work.agentId);
		else this.#left.set(work.agentId, rest);
	}

	/** Those messages, for the agent's next turn; empty while chat.sideJobs is off. */
	leftOver(agentId) { return this.#left.get(agentId) ?? []; }

	/** The turn that showed them was read by the AI: they are not shown again. */
	leftOverRead(agentId, shown) { if (this.#left.get(agentId) === shown) this.#left.delete(agentId); }

	#settle(work, asked, requesterId, result, change) {
		this.#traceResult(work, result);
		if (result.status === 'rejected') {
			// This turn goes on and still has them.
			if (change !== 'after') this.#left.delete(work.agentId);
			return { state: 'REJECTED', reasonCode: result.reasonCode, executed: false,
				message: `${result.message} Tell the player with say.` };
		}
		this.#taken(work, asked);
		if (change === 'after' && (work.request.conversationOnly !== true || result.reasonCode === 'TASK_QUEUED')) {
			return { state: result.status === 'pending' ? 'PENDING' : 'SUCCEEDED', reasonCode: result.reasonCode, requesterId,
				message: `${result.message} Tell the player briefly with say and go on with your current task.` };
		}
		if (change === 'stop') {
			return { state: 'SUCCEEDED', reasonCode: result.reasonCode, requesterId,
				message: `${result.message} End this turn; resume:true takes it up again when they ask.` };
		}
		work.taskAdopted = result.status === 'pending'
			? { state: 'PENDING', reasonCode: result.reasonCode, goalRevision: result.goalRevision, requesterId,
				message: `${result.message} You may tell the player briefly with say, then end this turn; your task turn starts when the goal does.` }
			: { state: 'SUCCEEDED', reasonCode: result.reasonCode, goalRevision: result.goalRevision, requesterId,
				message: 'Minecraft accepted this as your task. End this turn now: your task turn starts immediately with every tool.' };
		return work.taskAdopted;
	}

	#fail(requestId, reasonCode, message, status = 'rejected') {
		const pending = this.#pending.get(requestId);
		if (pending === undefined) return;
		this.#pending.delete(requestId);
		clearTimeout(pending.timer);
		pending.resolve({ requestId, status, reasonCode, message, goalRevision: 0 });
	}

	cancel(agentId, reasonCode, message) {
		if (agentId === undefined) this.#left.clear();
		else this.#left.delete(agentId);
		for (const [requestId, late] of this.#late) if (agentId === undefined || late.agentId === agentId) this.#late.delete(requestId);
		for (const [requestId, pending] of this.#pending) {
			if (agentId === undefined || pending.agentId === agentId) this.#fail(requestId, reasonCode, message);
		}
	}
}
