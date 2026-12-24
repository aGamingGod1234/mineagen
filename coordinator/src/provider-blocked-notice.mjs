const REPEAT_MS = 10 * 60_000;
const PROGRAM = Object.freeze({ codex: 'Codex', claude: 'Claude Code' });
const MINUTE = 60_000;
const HOUR = 60 * MINUTE;
const DAY = 24 * HOUR;

/**
 * What the player reads when the bot's AI cannot be used: why, whether it passes by itself, and what to do if not.
 * `backAt` is when a used-up allowance resets, when the provider said so.
 */
export function blockedNoticeText({ provider, code, errorInfo = null, backAt = null, now }) {
	const program = PROGRAM[provider] ?? 'My AI';
	if (code === 'PROVIDER_NOT_AUTHENTICATED') {
		return `${program} won't let me in. Sign it in again or check its API key on the computer running this world, then restart Minecraft there too.`;
	}
	if (typeof errorInfo === 'string' && errorInfo.endsWith('SpendLimitExceeded')) {
		return `${program} has reached its spending limit. Raise the limit, and I'll carry on by myself.`;
	}
	if (Number.isFinite(backAt) && backAt > now) return `${program} has no usage left right now. It should be back in about ${span(backAt - now)}, and I'll carry on by myself then.`;
	if (errorInfo === 'usageLimitExceeded') return `${program} has no usage left right now. I'll carry on by myself when it's back.`;
	return `${program} is turning me away for now. I'll keep trying by myself.`;
}

export function notStartedText(provider) {
	return `${PROGRAM[provider] ?? 'My AI'} hasn't started yet. I'll keep trying and carry on by myself once it has.`;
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

	/** True when players should be told now. It then counts as told; `saidByProgram` marks the AI program's own words. */
	due(agentId, trouble, connectionEpoch, now, { saidByProgram = false } = {}) {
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

	/** The line never went out. */
	unsent(agentId, trouble) { this.#agents.get(agentId)?.told.delete(trouble); }

	forget(agentId) { this.#agents.delete(agentId); }
}
