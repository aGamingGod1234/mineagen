/** How long further lost messages are counted before the game is told of them together. */
const TELL_EVERY_MS = 5_000;
const TOO_MANY = /BACKPRESSURE$/;

/** What the players read under the bot's name. Every lost message is in exactly one of these lines. */
export function lostMessagesLine(count, codes) {
	const one = count === 1, all = (test) => [...codes].every(test);
	const why = all((code) => TOO_MANY.test(code)) ? ' because too many came at once'
		: all((code) => code === 'CONVERSATION_STORAGE_FAILED') ? ` because ${one ? 'it' : 'they'} could not be saved` : '';
	return `${one ? 'A message to me was' : `${count} messages to me were`} lost${why}. Please say ${one ? 'it' : 'them'} again.`;
}

/**
 * Player messages on their way in (switch messages.savedTogether). A message starts to be saved when it arrives, beside
 * the bot's other work, so those that wait for the disk are saved in one go and an order's result never waits behind them.
 * What follows from a message (it wakes the bot) still takes its place in the bot's queue, after it is saved.
 * No message is lost in silence: the first is told at once, those after it are counted and told together.
 */
export class MessageIntake {
	#admit; #heard; #enqueue; #queues; #report; #tell; #known; #setTimer; #clearTimer; #lost = new Map(); #closed = false;
	/**
	 * admit(message, epoch): asks for the save before it returns, and settles when it is done. heard(message, admitted): the rest.
	 * queues: agent id to its waiting work, where holdsMessages marks what has to reach the mailbox before any later message.
	 * tell(agentId, notice): settles when the game was told.
	 */
	constructor({ admit, heard, enqueue, queues, report, tell, known, setTimer = setTimeout, clearTimer = clearTimeout }) {
		this.#admit = admit; this.#heard = heard; this.#enqueue = enqueue; this.#queues = queues; this.#report = report;
		this.#tell = tell; this.#known = known; this.#setTimer = setTimer; this.#clearTimer = clearTimer;
	}
	async take(message, connectionEpoch) {
		const { agentId } = message;
		let admitted, saving = null;
		try {
			// Behind what waits, its place is in the queue, and whatever comes later is behind it; only the saving runs beside it.
			if (this.#mustWait(agentId)) await this.#inTurn(agentId, connectionEpoch, () => { saving = this.#save(message, connectionEpoch); }, true);
			else saving = this.#save(message, connectionEpoch);
			// The link closed before its turn came, and the game does not say it again.
			if (saving === null) { this.lost(agentId, null); return; }
			admitted = await saving;
		} catch (error) { this.lost(agentId, error); return; }
		// Saved. A full queue now costs the bot the wake, not the message: it comes with the next turn.
		await this.#inTurn(agentId, connectionEpoch, () => this.#heard(message, admitted, connectionEpoch)).catch(() => {});
	}
	#mustWait(agentId) {
		const queue = this.#queues.get(agentId);
		return queue !== undefined && (queue.running?.holdsMessages === true || queue.items.some((item) => item.holdsMessages));
	}
	#save(message, connectionEpoch) {
		const saving = this.#admit(message, connectionEpoch);
		saving.catch((error) => this.#report(message.agentId, error, connectionEpoch));
		return saving;
	}
	/** The queue reports what fails in it; only its refusal to take anything more is thrown at once. */
	async #inTurn(agentId, connectionEpoch, operation, holdsMessages = false) {
		let turn;
		try { turn = this.#enqueue(agentId, async () => operation(), connectionEpoch, holdsMessages); }
		catch (error) { this.#report(agentId, error, connectionEpoch); throw error; }
		await turn;
	}
	/** A message the bot will never read. */
	lost(agentId, error) {
		// STALE_PLAN: saved, but the link closed meanwhile. It is read on the next one.
		if (this.#closed || error?.code === 'STALE_PLAN') return;
		let entry = this.#lost.get(agentId);
		if (entry === undefined) this.#lost.set(agentId, entry = { count: 0, codes: new Set(), timer: null, telling: false });
		entry.count++;
		entry.codes.add(String(error?.code ?? 'UNKNOWN'));
		if (!entry.telling) void this.#say(agentId, entry);
	}
	async #say(agentId, entry) {
		entry.timer = null;
		if (this.#closed || entry.count === 0 || !this.#known(agentId)) { this.#lost.delete(agentId); return; }
		const { count, codes } = entry;
		entry.telling = true;
		entry.count = 0;
		entry.codes = new Set();
		try { await this.#tell(agentId, { severity: 'warning', code: 'MESSAGES_NOT_TAKEN', message: lostMessagesLine(count, codes) }); }
		catch {
			// Not told, for example while the link is down: they are told with the next ones.
			entry.count += count;
			for (const code of codes) entry.codes.add(code);
		}
		if (this.#closed) return;
		entry.timer = this.#setTimer(() => this.#say(agentId, entry), TELL_EVERY_MS);
		entry.timer?.unref?.();
	}
	close() {
		this.#closed = true;
		for (const { timer } of this.#lost.values()) if (timer !== null) this.#clearTimer(timer);
		this.#lost.clear();
	}
}
