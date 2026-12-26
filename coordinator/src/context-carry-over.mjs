// Every model call re-reads the whole provider conversation, so past this many tokens a fresh session starts with a short carry-over.
export const DEFAULT_CONTEXT_ROTATION_TOKENS = 64_000;
// The event's now header carries intent, the unresolved failure and the last effect; older calls repeat it.
const CARRY_OVER_TOOL_CALLS = 6;
const CARRY_OVER_CONVERSATION = 6;
// Each manual topic's own Fields line is restated, newest first, within this many bytes (heading included).
export const CARRY_OVER_MANUAL_BYTES = 2_000;
const CARRY_OVER_MANUAL_TOPICS = 32;
const TERMINAL_RESULT_STATES = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT']);

/** One delivered message for a carry-over. Quoted, so a player's newlines cannot forge extra lines; only the server says who is an operator. */
export function conversationLine(entry) {
	const speaker = typeof entry.sourceName === 'string' ? entry.sourceName : typeof entry.sourceId === 'string' ? entry.sourceId : entry.kind ?? 'message';
	return `${JSON.stringify(truncate(String(speaker), 48))}${entry.operator === true ? ' (operator)' : ''}: ${JSON.stringify(truncate(entry.text, 200))}`;
}

/**
 * Keeps the `limit` newest delivered messages, oldest first. After a wake that went ahead of a long backlog come lines said before
 * it: they go before it. A new session counts from one again, so only an earlier time too makes a message older.
 */
export function keepRecent(recent, entry, limit) {
	const older = (kept) => kept.sequence > entry.sequence && kept.at >= entry.observedAtEpochMs;
	let to = recent.length;
	while (to > 0 && older(recent[to - 1])) to--;
	recent.splice(to, 0, { sequence: entry.sequence, at: entry.observedAtEpochMs, line: conversationLine(entry) });
	if (recent.length > limit) recent.splice(0, recent.length - limit);
}

/** A running action's ID can be cancelled and the newest finished one replaced, so both keep it; older finished IDs are dropped. */
export class ToolDigests {
	#entries = [];
	#limit;
	// The newest usable handles survive the window: reads after an action must not hide its ID.
	#handles = { terminal: null, running: new Map() };
	constructor(limit = CARRY_OVER_TOOL_CALLS) { this.#limit = limit; }
	get length() { return this.#entries.length; }

	push(name, argsText, result) {
		this.noteDelivered(result);
		const outcome = typeof result?.outcome === 'string' ? result.outcome : [result?.state, result?.reasonCode].filter((value) => typeof value === 'string').join(' ');
		const entry = { head: `${name} ${argsText} -> ${outcome || 'returned'}`, short: `${name} -> ${outcome || 'returned'}`,
			actionId: typeof result?.actionId === 'string' && result?.state !== 'UNKNOWN_ACTION' ? `actionId=${JSON.stringify(result.actionId)}` : null, terminal: TERMINAL_RESULT_STATES.has(result?.state) };
		this.#entries.push(entry);
		if (entry.actionId !== null) {
			if (entry.terminal) {
				this.#handles.running.delete(entry.actionId);
				this.#handles.terminal = entry;
			} else this.#handles.running.set(entry.actionId, entry);
		}
		if (this.#entries.length > this.#limit) this.#entries.splice(0, this.#entries.length - this.#limit);
		return this.#render(entry, true);
	}

	/** Reconcile only authoritative receipts that have reached a model input/tool reply. */
	noteDelivered(value) {
		if (value === null || typeof value !== 'object') return;
		// Receipts are JSON data. Do not invoke metadata accessors while recording a call.
		for (const key of ['lastResult', 'observation', 'postAction', 'replacedAction', 'current', 'action', 'result', '_actionReceipt']) this.noteDelivered(Object.getOwnPropertyDescriptor(value, key)?.value);
		for (const receipt of Array.isArray(value.receipts) ? value.receipts : []) this.noteDelivered(receipt);
		if (typeof value.actionId !== 'string' || !TERMINAL_RESULT_STATES.has(value.state) && value.state !== 'UNKNOWN_ACTION') return;
		const actionId = `actionId=${JSON.stringify(value.actionId)}`;
		this.#handles.running.delete(actionId);
		// Old starts must not render as current RUNNING handles, even inside the recent window.
		for (const entry of this.#entries) if (entry.actionId === actionId) entry.actionId = null;
		if (value.state === 'UNKNOWN_ACTION') {
			if (this.#handles.terminal?.actionId === actionId) this.#handles.terminal = null;
			return;
		}
		const outcome = [value.state, value.reasonCode].filter(Boolean).join(' ');
		this.#handles.terminal = { head: `actionResult -> ${outcome}`, short: `actionResult -> ${outcome}`, actionId, terminal: true };
	}

	invalidateHandles() {
		for (const entry of this.#entries) entry.actionId = null;
		this.#handles = { terminal: null, running: new Map() };
	}

	/** `everyAction` keeps every action ID (a turn resuming within the same context). */
	lines({ everyAction = false } = {}) {
		const newestTerminal = this.#entries.findLastIndex((entry) => entry.terminal && entry.actionId !== null);
		// Handles pushed out of the window come first (they are older), compact: no arguments.
		const evicted = [...this.#handles.running.values(), this.#handles.terminal].filter((entry) => entry !== null && !this.#entries.includes(entry))
			.map((entry) => `${entry.short} (${entry.actionId})`);
		return [...evicted, ...this.#entries.map((entry, index) => this.#render(entry, everyAction || !entry.terminal || index === newestTerminal))];
	}

	#render(entry, withAction) {
		return `${entry.head}${withAction && entry.actionId !== null ? ` (${entry.actionId})` : ''}`;
	}
}

/** Remembers the little a fresh provider session needs to continue: recent tool calls, delivered chat. */
export class ContextCarryOver {
	#tools = new ToolDigests();
	#conversation = [];
	#lastNote = null;
	// Manual topic -> its Fields line, oldest read first.
	#manual = new Map();

	rememberTool(tool, result, error = null) {
		if (tool === null || typeof tool !== 'object') return;
		const { kind, ...rest } = tool;
		const isAction = (kind === 'action' || kind === 'start_action') && typeof tool.actionType === 'string';
		const name = isAction ? `${kind}:${tool.actionType}` : String(kind);
		const args = isAction ? tool.arguments : rest;
		// A successor that failed after its predecessor was closed still delivers the predecessor's receipt.
		if (error !== null) this.#tools.noteDelivered(error?.replacedAction);
		const digestResult = error !== null ? { outcome: `error ${typeof error?.code === 'string' ? error.code : 'TOOL_FAILED'}` } : result;
		this.#tools.push(name, truncate(safeJson(args), 160), digestResult);
		if (kind === 'capabilities' && error === null) this.#noteManual(result);
	}

	/** Delivered conversation from a native event ("instruction\njson"). */
	noteEvent(text) {
		if (typeof text !== 'string') return;
		const separator = text.indexOf('\n');
		if (separator < 0) return;
		const lineEnd = text.indexOf('\n', separator + 1);
		let value;
		try { value = JSON.parse(text.slice(separator + 1, lineEnd < 0 ? text.length : lineEnd)); } catch { return; }
		// Merged wake envelopes were delivered too; reconcile them oldest first so the current envelope wins.
		for (const merged of Array.isArray(value?.mergedEvents) ? value.mergedEvents : []) this.#tools.noteDelivered(merged);
		this.#tools.noteDelivered(value);
		for (const entry of Array.isArray(value?.conversation?.entries) ? value.conversation.entries : []) {
			if (typeof entry?.text === 'string') keepRecent(this.#conversation, entry, CARRY_OVER_CONVERSATION);
		}
	}

	/** The model's own latest note: what it wrote down is what it chose to keep from earlier observations. */
	noteAgentMessage(text) {
		if (typeof text === 'string' && text.trim().length > 0) this.#lastNote = truncate(text.trim(), 400);
	}

	text(reason) {
		const heading = reason === 'Mid-turn continuation'
			? 'Mid-turn continuation: resume with the current event and the completed tool result below. Do not repeat completed tool calls.'
			: `${reason}: earlier turns are not shown. The current event restates goal, intent (now), task memory and facts. Continue from those facts; read more only for a missing fact that changes your action.`;
		return [
			heading,
			...(this.#tools.length === 0 ? [] : ['Your most recent tool calls (oldest first):', ...this.#tools.lines().map((entry) => `- ${entry}`)]),
			...this.#manualLines(),
			...(this.#conversation.length === 0 ? [] : ['Recent conversation already delivered to you (oldest first):', ...this.#conversation.map(({ line }) => `- ${line}`)]),
			...(this.#lastNote === null ? [] : [`Your last note: ${JSON.stringify(this.#lastNote)}`]),
		].join('\n');
	}

	#noteManual(result) {
		if (typeof result?.topic !== 'string' || typeof result.reference !== 'string') return;
		// A single-entry topic holds at most one Fields line; an aggregate page (actions, all) holds many, none its own.
		const matches = result.reference.match(/^Fields: [^\n]+/gm);
		if (matches === null || matches.length !== 1) return;
		const fields = matches[0];
		this.#manual.delete(result.topic);
		this.#manual.set(result.topic, fields);
		if (this.#manual.size > CARRY_OVER_MANUAL_TOPICS) this.#manual.delete(this.#manual.keys().next().value);
	}

	#manualLines() {
		const heading = 'Manual you read earlier, each topic\'s Fields line (newest first):';
		const lines = [];
		let bytes = Buffer.byteLength(heading);
		for (const [topic, fields] of [...this.#manual].reverse()) {
			const line = `- ${topic}: ${fields}`;
			const size = Buffer.byteLength(line) + 1;
			if (bytes + size > CARRY_OVER_MANUAL_BYTES) continue;
			bytes += size;
			lines.push(line);
		}
		return lines.length === 0 ? [] : [heading, ...lines];
	}
}

function safeJson(value) { try { return JSON.stringify(value ?? {}); } catch { return '{}'; } }
function truncate(text, max) { return text.length <= max ? text : `${text.slice(0, max - 3)}...`; }
