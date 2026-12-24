import { saidToBot } from './conversation-memory.mjs';

/** How long further lost messages are counted before the game is told of them together. */
const TELL_EVERY_MS = 5_000;
/** How soon a full queue is first asked again to let the bot hear a saved message. */
const ASK_AGAIN_MS = 250;
/** How often a bot that is not listed is looked for before its count is dropped: after a restart the list can come later than the loss. */
const LOOKS = 12;
const TOO_MANY = /BACKPRESSURE$/;

const LOOKING = new Set(['observe', 'inspect', 'capabilities', 'action_status', 'lookAround', 'query_memory']);
/** Whether this tool call shows nothing yet of what the bot makes of a message: it only looks or reads. */
export const onlyLooks = (tool) => LOOKING.has(tool.kind) || (tool.kind === 'task_plan' && tool.operation === 'read') || (tool.kind === 'task_memory' && tool.operation === 'query');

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
	#admit; #heard; #enqueue; #queues; #report; #tell; #known; #setTimer; #clearTimer; #lost = new Map(); #unheard = new Map(); #closed = false;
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
			if (saving === null) { this.missed(message, null); return; }
			admitted = await saving;
		} catch (error) { this.missed(message, error); return; }
		// Saved, so from here on only the waking can fail.
		const item = { message, admitted, connectionEpoch }, unheard = this.#unheard.get(agentId);
		if (unheard !== undefined) { unheard.items.push(item); return; }
		try { await this.#inTurn(agentId, connectionEpoch, () => this.#heard(message, admitted)); }
		catch (error) { if (TOO_MANY.test(error?.code)) this.#hearLater(agentId, item); }
	}
	/** The bot's queue is full. A bot at rest has no next turn that would find the message, so the queue is asked again until it has room. */
	#hearLater(agentId, item) {
		const unheard = this.#unheard.get(agentId);
		if (unheard !== undefined) unheard.items.push(item);
		else if (!this.#closed) this.#askAgain(agentId, { items: [item], timer: null }, ASK_AGAIN_MS);
	}
	#askAgain(agentId, unheard, ms) {
		this.#unheard.set(agentId, unheard);
		unheard.timer = this.#setTimer(async () => {
			const items = unheard.items.splice(0);
			let full = false;
			if (this.#known(agentId)) {
				try { await this.#inTurn(agentId, items.at(-1).connectionEpoch, () => { for (const { message, admitted } of items) this.#heard(message, admitted); }); }
				catch (error) { full = TOO_MANY.test(error?.code); }
			}
			if (full) unheard.items.unshift(...items);
			if (this.#closed || unheard.items.length === 0) this.#unheard.delete(agentId);
			else this.#askAgain(agentId, unheard, full ? Math.min(TELL_EVERY_MS, ms * 2) : ASK_AGAIN_MS);
		}, ms);
		unheard.timer?.unref?.();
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
	/** What follows a save cannot lose the message any more: a fault in it is only reported. */
	saved(agentId, remember, connectionEpoch) {
		try { remember(); } catch (error) { this.#report(agentId, error, connectionEpoch); }
		return true;
	}
	/** The queue reports what fails in it; only its refusal to take anything more is thrown at once. */
	async #inTurn(agentId, connectionEpoch, operation, holdsMessages = false) {
		let turn;
		try { turn = this.#enqueue(agentId, async () => operation(), connectionEpoch, holdsMessages); }
		catch (error) { this.#report(agentId, error, connectionEpoch); throw error; }
		await turn;
	}
	/** One message the bot will never read. What it only would have overheard is nobody's loss. */
	missed({ agentId, payload }, error) { if (saidToBot(payload)) this.lost(agentId, error); }
	/** Messages to the bot that it will never read. */
	lost(agentId, error, count = 1) {
		// STALE_PLAN: saved, but the link closed meanwhile. It is read on the next one, or counted there if the game started anew.
		if (this.#closed || error?.code === 'STALE_PLAN') return;
		let entry = this.#lost.get(agentId);
		if (entry === undefined) this.#lost.set(agentId, entry = { count: 0, codes: new Set(), timer: null, telling: false, looks: 0 });
		entry.count += count;
		entry.codes.add(String(error?.code ?? 'UNKNOWN'));
		if (!entry.telling) void this.#say(agentId, entry);
	}
	async #say(agentId, entry) {
		entry.timer = null;
		if (!this.#closed && entry.count > 0 && !this.#known(agentId) && ++entry.looks < LOOKS) { entry.telling = true; this.#sayLater(agentId, entry); return; }
		if (this.#closed || entry.count === 0 || !this.#known(agentId)) { this.#lost.delete(agentId); return; }
		entry.looks = 0;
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
		if (!this.#closed) this.#sayLater(agentId, entry);
	}
	#sayLater(agentId, entry) {
		entry.timer = this.#setTimer(() => this.#say(agentId, entry), TELL_EVERY_MS);
		entry.timer?.unref?.();
	}
	close() {
		this.#closed = true;
		for (const { timer } of this.#lost.values()) if (timer !== null) this.#clearTimer(timer);
		this.#lost.clear();
		for (const { timer } of this.#unheard.values()) this.#clearTimer(timer);
		this.#unheard.clear();
	}
}
