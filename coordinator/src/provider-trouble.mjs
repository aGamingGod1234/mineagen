import { mergePlannerRequest } from './observation-facts.mjs';
import { TroubleNotices } from './provider-blocked-notice.mjs';
import { ProviderWait } from './provider-wait.mjs';

const FAILOVER_RESTART_DELAY_MS = 1_000;
/** Someone may buy more or sign in long before the reset the provider named, so a blocked account is asked this often. */
const BLOCKED_ASK_AGAIN_MS = 10 * 60_000;
const ACCOUNT_TROUBLES = ['RATE_LIMITED', 'PROVIDER_NOT_AUTHENTICATED'];

/**
 * What one server's bots do while their AI provider turns them away: when each bot asks again, the wake it keeps until
 * then, and what its players are told. Two troubles: the provider refuses everyone for a moment (see provider-wait.mjs),
 * or an account is used up or signed out.
 */
export class ProviderTrouble {
	/** What players have been told (see provider-blocked-notice.mjs). */
	notices;
	#askAgainAt = new Map();
	#kept = new Map();
	#wait;
	#epochNow;
	#usageLedger;
	#failover;
	#trace;
	#atWork;
	#hasKeptTalk;
	#recoverAt;

	/**
	 * `epochNow` may give null; `usageLedger` returns the ledger. `atWork(agentId)` is true while the bot has a turn under
	 * way, `hasKeptTalk(agentId)` while a resting bot has a kept message with a timer of its own, and
	 * `recoverAt(record, request, epochMs)` starts the bot's timer, keeping the request itself when it is a resting bot's.
	 */
	constructor({ epochNow, usageLedger, failover, trace, atWork, hasKeptTalk, recoverAt, reaches, send }) {
		this.#epochNow = epochNow;
		this.#usageLedger = usageLedger;
		this.#failover = failover;
		this.#trace = trace;
		this.#atWork = atWork;
		this.#hasKeptTalk = hasKeptTalk;
		this.#recoverAt = recoverAt;
		const now = () => this.#now();
		this.#wait = new ProviderWait({ now });
		this.notices = new TroubleNotices({ reaches, send, now });
	}

	/** The request the bot may ask now, with what was kept for it; null when it has to wait, and then it is kept. */
	admit(record, request) {
		const { agentId, provider } = record;
		const wait = this.#askAgainAt.get(agentId), askAgainAt = wait?.at;
		const now = this.#epochNow();
		// No wait is longer than this, unless the computer's clock was set back: then the bot goes on.
		// A player who speaks may just have bought more allowance: that is worth one try. The shared wait below still holds.
		const worthATry = request.playerSpoke === true && wait?.account === true;
		if (askAgainAt !== undefined && now !== null && now < askAgainAt && askAgainAt - now <= BLOCKED_ASK_AGAIN_MS && !worthATry) {
			// Nothing else wakes a resting bot, so what was said to it keeps its own timer until the wait is over.
			if (request.conversationOnly === true && !this.#hasKeptTalk(agentId)) {
				this.#keep(record, request, askAgainAt);
				this.#askAgainAt.set(agentId, wait); // Still the same trouble.
			} else this.#kept.set(agentId, mergePlannerRequest(this.#kept.get(agentId), request));
			return null;
		}
		// One try for one message: kept for later, it waits like any other.
		if (request.playerSpoke === true) request = { ...request, playerSpoke: false };
		if (askAgainAt !== undefined) {
			this.#askAgainAt.delete(agentId);
			const kept = this.#kept.get(agentId);
			this.#kept.delete(agentId);
			request = mergePlannerRequest(kept, request);
		}
		if (this.#atWork(agentId)) return request;
		const retryAt = this.#wait.hold(provider, agentId);
		if (retryAt === null) return request;
		this.#keep(record, request, retryAt);
		return null;
	}

	/** Null when an order may be read by the provider now, otherwise how many milliseconds to wait. */
	holdOrder({ agentId, provider, connectionEpoch }, asker) {
		const retryAt = this.#wait.hold(provider, asker);
		if (retryAt === null) return null;
		this.#tellWhenLasting(agentId, provider, connectionEpoch);
		return Math.max(0, retryAt - this.#now());
	}

	answered(provider, turn) { this.#wait.answered(provider, turn); }

	/** True when the provider refused the asker itself. All bots of this server now wait together. */
	refused({ agentId, provider, connectionEpoch }, error, asker = agentId) {
		if (error?.providerRefused !== true) { this.#wait.gaveUp(provider, asker); return false; }
		error.nextProbeAtEpochMs = this.#wait.refused(provider, asker);
		this.#trace('provider_refused', { agentId, provider, code: error.code, nextProbeAtEpochMs: error.nextProbeAtEpochMs });
		this.#tellWhenLasting(agentId, provider, connectionEpoch);
		return true;
	}

	/** A used-up allowance or an expired login: the Usage view shows it, and recovery waits for the reset instead of 2 s. */
	blocked({ agentId, provider, connectionEpoch }, error) {
		if (!ACCOUNT_TROUBLES.includes(error?.code)) return;
		const now = this.#now(), ledger = this.#usageLedger();
		ledger.recordBlocked(provider, error.code, now);
		const retryAt = Number.isFinite(error.nextProbeAtEpochMs) ? error.nextProbeAtEpochMs : ledger.blockedRetryAt(provider, error.code, now);
		// Account failover: with a second sign-in configured, the provider moves to it and the goal restarts almost at once
		// instead of waiting for this account's reset. With every sign-in blocked, the wait runs to the earliest reset.
		const failover = this.#failover(provider, { agentId, code: error.code, retryAtEpochMs: retryAt, now })
			?? { switched: false, alreadySwitched: false, sources: 1, retryAtEpochMs: retryAt };
		if (failover.switched) ledger.accountChanged(provider);
		error.nextProbeAtEpochMs = failover.switched || failover.alreadySwitched
			? now + FAILOVER_RESTART_DELAY_MS
			: Math.min(now + BLOCKED_ASK_AGAIN_MS, Math.max(retryAt, Number.isFinite(failover.retryAtEpochMs) ? failover.retryAtEpochMs : retryAt));
		this.#trace('provider_blocked', { agentId, provider, code: error.code, nextProbeAtEpochMs: error.nextProbeAtEpochMs,
			signIns: failover.sources ?? 1, ...(failover.switched ? { switchedFrom: failover.from, switchedTo: failover.to } : {}),
			...(failover.alreadySwitched ? { alreadySwitched: true } : {}) });
		if (failover.switched || failover.alreadySwitched) return;
		// With several sign-ins the earliest one back counts, and only its try will tell.
		this.notices.blocked(agentId, provider, error, (failover.sources ?? 1) > 1 ? null : ledger.usedUpUntil(provider, now), connectionEpoch);
	}

	/** The bot's next try waits until then because of `code`; null lets it ask at once. */
	setAskAgainAt(agentId, epochMs, code) {
		if (epochMs === null) this.#askAgainAt.delete(agentId);
		else this.#askAgainAt.set(agentId, { at: epochMs, account: ACCOUNT_TROUBLES.includes(code) });
	}

	/** Drops the bot's wait and what was kept for it. What its players were told stays. */
	drop(agentId) {
		this.#askAgainAt.delete(agentId);
		this.#kept.delete(agentId);
	}

	dropAll() {
		this.#askAgainAt.clear();
		this.#kept.clear();
	}

	#keep(record, request, epochMs) {
		if (request.conversationOnly !== true) this.#kept.set(record.agentId, request);
		this.#recoverAt(record, request, epochMs);
		this.#tellWhenLasting(record.agentId, record.provider, request.connectionEpoch);
	}

	#tellWhenLasting(agentId, provider, connectionEpoch) {
		if (this.#wait.lasts(provider)) this.notices.blocked(agentId, provider, { code: 'PROVIDER_UNAVAILABLE' }, null, connectionEpoch);
	}

	#now() { return this.#epochNow() ?? Date.now(); }
}
