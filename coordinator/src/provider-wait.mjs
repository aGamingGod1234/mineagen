const FIRST_WAIT_MS = 6_000;
const LONGEST_WAIT_MS = 60_000;
/** The random part, as a share of the wait: servers that were refused together do not all come back together. */
const RANDOM_SHARE = 0.5;
/** How long one bot's try holds the others back when nothing is heard of it. */
const TRIAL_MS = 30_000;
const ASK_AGAIN_MS = 3_000;
/** Refusals further apart than this are separate troubles. */
const FORGET_MS = 5 * 60_000;
/** Shorter troubles pass without a word to the player. */
export const LASTING_MS = 30_000;

/**
 * The wait that all bots of a server share while an AI provider refuses for a moment (HTTP 503, overloaded, no
 * connection). Each refusal makes the wait longer. When it ends, one bot tries; the first answer lets the others go on.
 */
export class ProviderWait {
	#providers = new Map();
	#answered = new WeakSet();
	#now;
	#random;

	constructor({ now = Date.now, random = Math.random } = {}) {
		this.#now = now;
		this.#random = random;
	}

	/** Null when `asker` may ask the provider now, otherwise when to come back. The asker that may go after a wait is the one trying. */
	hold(provider, asker) {
		const state = this.#providers.get(provider);
		if (state === undefined || !state.shut) return null;
		const now = this.#now();
		// A computer clock set back must not stretch the wait.
		if (now < state.until && state.until - now <= LONGEST_WAIT_MS * (1 + RANDOM_SHARE)) return state.until;
		if (this.#othersTry(state, asker, now)) return this.#askAgain(now);
		state.trial = { asker, at: now };
		return null;
	}

	/** The provider refused `asker`: when to come back. */
	refused(provider, asker) {
		const now = this.#now();
		let state = this.#providers.get(provider);
		if (state === undefined || now - state.lastAt >= FORGET_MS) {
			state = { refusals: 0, until: 0, shut: false, since: null, lastAt: now, trial: null };
			this.#providers.set(provider, state);
		}
		state.since ??= now;
		state.lastAt = now;
		// Turns that were already under way are refused by the same trouble and join its wait.
		if (state.shut && now < state.until) return state.until;
		if (state.shut && this.#othersTry(state, asker, now)) return this.#askAgain(now);
		const wait = Math.min(LONGEST_WAIT_MS, FIRST_WAIT_MS * 2 ** Math.min(state.refusals, 10));
		state.refusals += 1;
		state.shut = true;
		state.trial = null;
		state.until = now + Math.round(wait * (1 + RANDOM_SHARE * this.#random()));
		return state.until;
	}

	/** The provider answered `turn` (any object; counted once). Each answer takes one refusal back, so one good call among many refused ones does not start the rush again. */
	answered(provider, turn) {
		const state = this.#providers.get(provider);
		if (state === undefined || this.#answered.has(turn)) return;
		this.#answered.add(turn);
		state.shut = false;
		state.trial = null;
		state.since = null;
		state.refusals -= 1;
		if (state.refusals <= 0) this.#providers.delete(provider);
	}

	/** `asker` stopped trying for a reason of its own, so another may try. */
	gaveUp(provider, asker) {
		const state = this.#providers.get(provider);
		if (state?.trial?.asker === asker) state.trial = null;
	}

	/** True once the provider has refused for long enough that players should know. */
	lasts(provider) {
		const since = this.#providers.get(provider)?.since ?? null;
		return since !== null && this.#now() - since >= LASTING_MS;
	}

	#othersTry(state, asker, now) {
		return state.trial !== null && state.trial.asker !== asker && now >= state.trial.at && now - state.trial.at < TRIAL_MS;
	}

	#askAgain(now) { return now + Math.round(ASK_AGAIN_MS * (1 + this.#random())); }
}
