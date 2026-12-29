import { DynamicAgentState } from './agent-registry.mjs';
import { sanitizeDiagnosticText } from './diagnostic-sanitizer.mjs';

const REPEAT_MS = 10 * 60_000;
const PROGRAM = Object.freeze({ codex: 'Codex', claude: 'Claude Code' });
const AT_WORK = new Set([DynamicAgentState.STARTING, DynamicAgentState.PLANNING, DynamicAgentState.ACTING]);
const MINUTE = 60_000;
const HOUR = 60 * MINUTE;
const DAY = 24 * HOUR;

/**
 * What the player reads when the bot's AI cannot be used: why, whether it passes by itself, and what to do if not.
 * `backAt` is when a used-up allowance resets, when the provider said so.
 */
export function blockedNoticeText({ provider, code, errorInfo = null, backAt = null, now }) {
	const program = PROGRAM[provider] ?? 'My AI';
	const trouble = blockedTrouble(code, errorInfo);
	if (trouble === 'login') {
		return `${program} won't let me in. Sign it in again or check its API key on the computer running this world, then restart Minecraft there too.`;
	}
	if (trouble === 'spending limit') return `${program} has reached its spending limit. Raise the limit, and I'll carry on by myself.`;
	if (Number.isFinite(backAt) && backAt > now) return `${program} has no usage left right now. It should be back in about ${span(backAt - now)}, and I'll carry on by myself then.`;
	if (errorInfo === 'usageLimitExceeded') return `${program} has no usage left right now. I'll carry on by myself when it's back.`;
	return `${program} is turning me away for now. I'll keep trying by myself.`;
}

/** What someone has to do about it: the same thing is told once, another thing is news even when the error code is the same. */
function blockedTrouble(code, errorInfo) {
	if (code === 'PROVIDER_NOT_AUTHENTICATED') return 'login';
	if (code === 'PROVIDER_UNAVAILABLE') return 'refused';
	return typeof errorInfo === 'string' && errorInfo.endsWith('SpendLimitExceeded') ? 'spending limit' : 'allowance';
}

function span(ms) {
	const [size, name] = ms < 90 * MINUTE ? [MINUTE, 'minute'] : ms < 2 * DAY ? [HOUR, 'hour'] : [DAY, 'day'];
	const count = Math.max(1, Math.round(ms / size));
	return `${count} ${name}${count === 1 ? '' : 's'}`;
}

/**
 * Which troubles with its AI each bot's players have been told of. A refused turn is tried again for hours, so the same
 * trouble is told once, and again only after a turn has worked in between, and never more often than every ten minutes.
 */
export class TroubleNotices {
	#agents = new Map();
	#reaches;
	#send;
	#now;

	/** `reaches(agentId, connectionEpoch, provider)` is false once the bot or that connection is gone, or the bot runs on another provider; `send` hands one notice to Minecraft. */
	constructor({ reaches, send, now }) {
		this.#reaches = reaches;
		this.#send = send;
		this.#now = now;
	}

	/** The provider refused the bot's turn. */
	blocked(agentId, provider, error, backAt, connectionEpoch) {
		this.#tell(agentId, blockedTrouble(error.code, error.codexErrorInfo), 'PROVIDER_BLOCKED', connectionEpoch,
			blockedNoticeText({ provider, code: error.code, errorInfo: error.codexErrorInfo, backAt, now: this.#now() }), { provider });
	}

	/** The AI program has not come up yet. False for a bot without an order, whose players miss nothing. */
	notStarted({ agentId, provider, state }, connectionEpoch) {
		if (!AT_WORK.has(state)) return false;
		this.#tell(agentId, 'NOT_STARTED', 'PROVIDER_BLOCKED', connectionEpoch,
			`${PROGRAM[provider] ?? 'My AI'} hasn't started yet. I'll keep trying and carry on by myself once it has.`);
		return true;
	}

	/**
	 * The AI program gave its own reason, such as used-up credit or an expired login. Minecraft shows it to operators and a
	 * plain line to everyone else.
	 */
	said(agentId, reason, connectionEpoch) {
		const message = sanitizeDiagnosticText(reason, { maxBytes: 400 });
		if (message.length === 0) return;
		// Request ids and times change from one failure to the next.
		this.#tell(agentId, `said ${message.replace(/[^a-z ]+/gi, '').slice(0, 40)}`, 'PROVIDER_ACCOUNT_PROBLEM', connectionEpoch, message, { saidByProgram: true });
	}

	#tell(agentId, trouble, code, connectionEpoch, message, { saidByProgram = false, provider } = {}) {
		if (!this.#reaches(agentId, connectionEpoch, provider) || !this.#due(agentId, trouble, connectionEpoch, saidByProgram)) return;
		// A line that never went out does not count as told.
		void this.#send(connectionEpoch, agentId, { severity: 'warning', code, message }).catch(() => this.#agents.get(agentId)?.told.delete(trouble));
	}

	/** True when players should be told now. It then counts as told; `saidByProgram` marks the AI program's own words. */
	#due(agentId, trouble, connectionEpoch, saidByProgram) {
		const now = this.#now();
		let agent = this.#agents.get(agentId);
		if (agent === undefined || agent.connectionEpoch !== connectionEpoch) {
			agent = { connectionEpoch, saidByProgram: false, told: new Map() };
			this.#agents.set(agentId, agent);
		}
		// The program gave its own reason for the refused turn; a second line would only repeat it.
		if (saidByProgram) agent.saidByProgram = true;
		else if (agent.saidByProgram) return false;
		const last = agent.told.get(trouble);
		if (last !== undefined && (last.standing || now >= last.at && now - last.at < REPEAT_MS)) return false;
		agent.told.set(trouble, { at: now, standing: true });
		return true;
	}

	/** A turn got through: the next trouble is a new one. */
	worked(agentId) {
		const agent = this.#agents.get(agentId);
		if (agent === undefined) return;
		agent.saidByProgram = false;
		for (const told of agent.told.values()) told.standing = false;
	}

	forget(agentId) { this.#agents.delete(agentId); }
}
