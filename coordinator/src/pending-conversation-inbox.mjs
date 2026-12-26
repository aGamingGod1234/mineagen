import { createHash, randomUUID } from 'node:crypto';
import { mkdtemp, rm, opendir, stat } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { AtomicAgentStore, isDiskFault } from './observed-memory-store.mjs';
import { HeldRecords } from './held-records.mjs';
import { canonicalConversationEntry, conversationWakes, saidToBot } from './conversation-memory.mjs';
import { MAX_IDENTIFIER_LENGTH } from './constants.mjs';
import { getSwitch } from './switches.mjs';

const PREFIX_ENTRIES = 32;
// The most messages saved in one go.
const TOGETHER = 32;
// The key of a record known only by its file name.
const FILE = 'file:';
const hash = (value) => createHash('sha256').update(value).digest('hex');
const failure = (code) => Object.assign(new Error(code), { code });
const position = (value) => Number.isSafeInteger(value) && value >= 0;
const LOST = Object.freeze({ entry: null, delivered: true, lost: true });
/** A saved page as it may be used, or an error: the caller then counts its text as lost. */
function usablePage(page) {
	if (typeof page.delivered !== 'boolean') throw failure('INVALID_PENDING_PAGE');
	if (page.lost !== true) canonicalConversationEntry(page.entry);
	return page;
}
const usableReceipt = (receipt) => {
	if (!position(receipt.position) || !digest(receipt.digest)) throw failure('INVALID_PENDING_RECEIPT');
	return receipt;
};
/** Whether a page left in an old session is a loss to whoever spoke. */
const unread = (page) => !page.delivered && page.order !== true && saidToBot(page.entry);
const digest = (value) => typeof value === 'string' && /^[a-f0-9]{64}$/.test(value);
const range = (value) => value && typeof value.generation === 'string' && value.generation.length > 0
	&& position(value.head) && position(value.tail) && value.head <= value.tail;
// One changed character in the scope or generation still reads as an index, of another mailbox. Builds before the sums
// saved none, or carry ours along unchanged while they move head and tail: `stale` then has the pages decide. The pages
// cannot vouch for the last message and the wake, so both are only believed until the server says otherwise: `doubt`.
const mailbox = ({ scope, generation }) => hash(JSON.stringify([scope, generation]));
const summed = (index) => ({ ...index, sum: hash(JSON.stringify(index)), mailbox: mailbox(index) });
function usableIndex({ sum, mailbox: owner, ...index }) {
	if (!validIndex(index) || (owner !== undefined && owner !== mailbox(index))) throw failure('INVALID_PENDING_INBOX');
	return { index, stale: sum !== undefined && sum !== hash(JSON.stringify(index)) };
}
function validIndex(saved) {
	return saved?.version === 1 && range(saved)
		&& (saved.scope === null || typeof saved.scope === 'string')
		&& (saved.tail === 0 ? saved.last === null : saved.last && position(saved.last.sequence) && digest(saved.last.digest))
		&& (saved.wake == null || typeof saved.wake.transactionId === 'string' && saved.wake.transactionId.length > 0
			&& saved.wake.transactionId.length <= MAX_IDENTIFIER_LENGTH && position(saved.wake.sequence) && digest(saved.wake.digest)
			&& digest(saved.wake.eventDigest) && saved.last && saved.wake.sequence <= saved.last.sequence)
		&& (saved.staged == null || position(saved.staged.position) && saved.staged.position === saved.tail
			&& position(saved.staged.sequence) && (saved.staged.more === undefined || Array.isArray(saved.staged.more) && saved.staged.more.length < TOGETHER && saved.staged.more.every(position))
			&& (saved.staged.receipt == null || position(saved.staged.receipt.position) && digest(saved.staged.receipt.digest))
			&& (saved.staged.receipt != null || saved.rebuilt === true || saved.doubt != null || !saved.last || saved.staged.sequence > saved.last.sequence))
		&& (saved.acted === undefined || Array.isArray(saved.acted) && saved.acted.every(position))
		&& (saved.garbage === null || range(saved.garbage)
			&& (saved.garbage.generation !== saved.generation || saved.garbage.tail <= saved.head));
}

function storageFailure(error) {
	return /^(E[A-Z]+|INVALID_PENDING|MEMORY_FILE)/.test(error?.code ?? error?.message ?? '')
		? Object.assign(failure('CONVERSATION_STORAGE_FAILED'), { cause: error }) : error;
}

/**
 * Single-owner paged mailbox. One bounded message per page; no backlog-sized index.
 * Damage costs only the messages whose own page is unreadable: the file is set aside and reported, the rest is delivered.
 * While the disk refuses, messages are taken, delivered and marked in memory and saved once it works again (HeldRecords).
 * together (switch messages.savedTogether): messages that wait for the disk are saved in one go, and so is the mark that a
 * turn has heard them; a message still counts as taken only once it and the index are saved.
 * onUnread(count) hears of messages to the bot that it will never read: those a new session leaves behind in the old one, and
 * those whose text is damaged. A message counts as read once the turn that carried it was accepted, or acts (`acted`), not only looks around. An order
 * is never left behind: the game keeps it until it is taken, and then the goal it became.
 * A turn is handed the oldest unread messages, PREFIX_ENTRIES at most. A message that wakes the bot can pass overheard
 * chat, but never older messages to the bot. The older chat stays unread and is read by later turns, so read
 * pages can lie behind unread ones. The page alone says whether it was read; what is remembered of the pages only saves looking.
 * A null directory uses isolated temporary disk pages, deleted on close and written without sync.
 */
export class PendingConversationInbox {
	#directory; #temporary; #disk; #records; #index; #onDamaged; #onHeld; #onUnread; #lane = Promise.resolve();
	#epoch = 0; #reservations = new Map(); #scan = 0; #closed = false; #closing = false; #together; #gathering = null;
	// Of the pages from head to #looked: which unread ones were said to the bot (and whether they wake it), and which are read.
	#looked = 0; #told = new Map(); #heard = new Set();
	constructor({ directory = null, agentId, onDamaged = null, onHeld = null, onUnread = null, together = getSwitch('messages.savedTogether').value, storeFactory = (options) => new AtomicAgentStore(options) }) {
		this.#directory = directory === null ? null : join(directory, `pending-${hash(agentId)}`);
		this.#temporary = directory === null;
		this.#onDamaged = onDamaged;
		this.#onHeld = onHeld;
		this.#onUnread = onUnread;
		this.#together = together;
		this.storeFactory = storeFactory;
	}
	#run(operation) {
		// What is asked for after this must not be saved before it: later messages start a new batch.
		this.#gathering = null;
		const pending = this.#lane.then(operation).catch((error) => { throw storageFailure(error); });
		this.#lane = pending.catch(() => {});
		return pending;
	}
	/** scope: the session that opens the mailbox; without one a damaged index is left for the next open to repair. */
	async #load(scope) {
		if (this.#closed) throw failure('INBOX_CLOSED');
		if (!this.#disk) {
			this.#directory ??= await mkdtemp(join(tmpdir(), 'arena-pending-'));
			// Temporary pages are deleted on close and never outlive this process, so syncing them protects nothing
			// and only ties delivery latency to disk flushes.
			this.#disk = this.storeFactory({ directory: this.#directory, namespace: 'pending', sync: !this.#temporary, onDamaged: this.#onDamaged });
			this.#records = new HeldRecords({ disk: this.#disk, last: 'index', pathOf: (key) => this.#path(key), onHeld: this.#onHeld });
		}
		if (this.#index) return;
		const { value } = await this.#records.recover('index', usableIndex);
		let saved = value?.index ?? null;
		if (value?.stale && !await this.#pagesFit(saved)) {
			await this.#disk.setAside('index', failure('INVALID_PENDING_INBOX'));
			saved = null;
		} else if (value?.stale) saved = { ...saved, doubt: { last: saved.last !== null, wake: saved.wake != null } };
		// Records without an index are evidence of a damaged mailbox, never a fresh scope.
		if (saved === null && await this.#hasRecords()) {
			if (scope === undefined) throw failure('INVALID_PENDING_INBOX');
			saved = await this.#rebuild(scope);
		}
		this.#index = saved;
		this.#forget();
	}
	#forget() { this.#scan = this.#looked = this.#index?.head ?? 0; this.#told.clear(); this.#heard.clear(); }
	#note(at, { entry, delivered }) {
		this.#told.delete(at);
		if (delivered) this.#heard.add(at);
		else {
			this.#heard.delete(at);
			if (saidToBot(entry)) this.#told.set(at, conversationWakes(entry));
		}
	}
	/** A new page. While older ones were not looked at yet, its turn comes behind them. */
	#noteNew(at, entry) { if (this.#looked === at) { this.#note(at, { entry, delivered: false }); this.#looked++; } }
	async #look() { this.#note(this.#looked, await this.#page(this.#looked)); this.#looked++; }
	/** Whether head and tail are where the kept pages start and end. */
	async #pagesFit({ head, tail, generation, staged, garbage }) {
		const exists = (at) => stat(this.#path(this.#key(at, generation))).then(() => true, (error) => { if (error.code !== 'ENOENT') throw error; return false; });
		if (head < tail && !(await exists(head) && await exists(tail - 1))) return false;
		if (!staged && await exists(tail)) return false;
		return head === 0 || garbage?.generation === generation || !await exists(head - 1);
	}
	async #hasRecords() {
		const directory = await opendir(this.#directory).catch((error) => {
			if (error.code !== 'ENOENT') throw error;
			return null;
		});
		if (directory) for await (const file of directory) {
			if (file.name.startsWith('pending-') && file.name.endsWith('.json')) return true;
		}
		return false;
	}
	/**
	 * A mailbox whose index is gone: every readable unread page of this session goes into a new generation, in order.
	 * The old files leave only after the new index is saved, so an interrupted rebuild starts over with nothing lost.
	 */
	async #rebuild(scope) {
		// Every message gets a new position: a turn that still holds old ones must not mark them.
		this.fence();
		const records = [], pages = new Map(), left = new Set();
		let last = null;
		for (const record of await this.#disk.readAll()) {
			const { name, value } = record;
			let page;
			try { page = usablePage(value); }
			catch {
				if (position(value?.position) && digest(value.digest)) records.push(name);
				// Before the new index is saved: afterwards nobody would look at this page again, or tell of it.
				else await this.#disk.setRecordAside(record, failure('INVALID_PENDING_PAGE'));
				continue;
			}
			records.push(name);
			// Pages from builds before the scope was saved with them could belong to this session: better twice than lost.
			if (page.lost || (page.scope !== undefined && page.scope !== scope)) { if (unread(page)) left.add(page.entry.sequence); continue; }
			if (last === null || page.entry.sequence > last.sequence) last = { sequence: page.entry.sequence, digest: hash(JSON.stringify(page.entry)) };
			if (!page.delivered) pages.set(page.entry.sequence, page);
		}
		const entries = [...pages.values()].sort((a, b) => a.entry.sequence - b.entry.sequence), generation = randomUUID();
		for (const [at, { entry, order }] of entries.entries()) {
			await this.#records.write(`${generation}:${at}`, { entry, delivered: false, scope, ...(order === true && { order }) });
			await this.#records.write(`${generation}:sequence:${entry.sequence}`, { position: at, digest: hash(JSON.stringify(entry)) });
		}
		const index = { version: 1, scope, generation, head: 0, tail: entries.length, last: entries.length === 0 ? null : last, garbage: null, rebuilt: true };
		await this.#records.write('index', summed(index));
		if (scope !== null && left.size > 0) this.#onUnread?.(left.size);
		// The old files are the only copy on the disk until the new ones are saved: a refusing disk holds the removals back too.
		for (const name of records) await this.#records.remove(`${FILE}${name}`);
		this.#onDamaged?.({ store: 'pending', file: 'index', reason: `rebuilt with ${entries.length} unread` });
		return index;
	}
	#key(position, generation = this.#index.generation) { return `${generation}:${position}`; }
	async #save(next) {
		try { await this.#records.write('index', summed(next)); this.#index = next; this.#looked = Math.max(this.#looked, next.head); }
		catch (error) { this.#index = null; throw error; }
	}
	#path(key) { return join(this.#directory, key.startsWith(FILE) ? key.slice(FILE.length) : `pending-${hash(key)}.json`); }
	#delete(key) { return this.#records.remove(key); }
	async #garbage() {
		// The durable cursor is advanced only after deletion; repeating a delete is safe.
		while (this.#index?.garbage) {
			const garbage = this.#index.garbage;
			if (this.#together) {
				for (let at = garbage.head; at < garbage.tail; at++) await this.#deletePage(this.#key(at, garbage.generation), garbage.generation);
				this.#cleared();
				break;
			}
			if (garbage.head === garbage.tail) { await this.#save({ ...this.#index, garbage: null }); break; }
			const key = this.#key(garbage.head, garbage.generation);
			await this.#deletePage(key, garbage.generation);
			await this.#save({ ...this.#index, garbage: { ...garbage, head: garbage.head + 1 } });
		}
	}
	/** Not saved for itself: until the next save the index asks for deletions that are done, and deleting again is safe. */
	#cleared() { this.#index = { ...this.#index, garbage: null }; }
	async #deletePage(key, generation) {
		const { value: page } = await this.#records.recover(key, usablePage);
		if (page?.entry) await this.#delete(`${generation}:sequence:${page.entry.sequence}`);
		await this.#delete(key);
	}
	async #staged() {
		const staged = this.#index?.staged;
		if (!staged) return;
		const receipt = `${this.#index.generation}:sequence:${staged.sequence}`;
		// The receipt of a lost message is what lets the server send it again.
		if (staged.receipt) await this.#records.write(receipt, staged.receipt); else await this.#delete(receipt);
		await this.#delete(this.#key(staged.position));
		for (const [at, sequence] of (staged.more ?? []).entries()) {
			await this.#delete(`${this.#index.generation}:sequence:${sequence}`);
			await this.#delete(this.#key(staged.position + 1 + at));
		}
		await this.#save({ ...this.#index, staged: null });
	}
	async #scope(scope) {
		await this.#load(scope);
		await this.#staged();
		await this.#garbage();
		if (this.#index?.scope === scope) return;
		this.fence();
		const old = this.#index, left = this.#onUnread !== null && scope !== null && old !== null && old.scope !== null ? await this.#countUnread() : 0;
		await this.#save({ version: 1, scope, generation: randomUUID(), head: 0, tail: 0, last: null,
			garbage: old ? { generation: old.generation, head: old.head, tail: old.tail } : null });
		this.#forget();
		if (left > 0) this.#onUnread(left);
		await this.#garbage();
	}
	async #countUnread() {
		let count = 0;
		for (let at = this.#index.head; at < this.#index.tail; at++) {
			// A page that cannot be read now was not read by the bot either. One marked as lost was told of then.
			const page = (await this.#records.recover(this.#key(at), usablePage).catch(() => null))?.value;
			if (page ? unread(page) && !this.#index.acted?.includes(at) : true) count++;
		}
		return count;
	}
	open(scope) { return this.#run(() => this.#scope(scope)); }
	#matchWake(entry, wake) {
		const retained = this.#index.wake;
		if (!wake || !retained || (retained.transactionId !== wake.transactionId && retained.sequence !== entry.sequence)) return false;
		const same = retained.eventDigest === hash(JSON.stringify(entry)) && retained.transactionId === wake.transactionId && retained.digest === hash(wake.fingerprint);
		if (!same && this.#index.doubt?.wake) return false;
		if (retained.eventDigest !== hash(JSON.stringify(entry))) throw failure('CONVERSATION_COLLISION');
		if (retained.transactionId !== wake.transactionId || retained.digest !== hash(wake.fingerprint)) throw failure('TRANSACTION_COLLISION');
		return true;
	}
	checkWake(scope, value, wake) {
		const entry = { ...canonicalConversationEntry(value), text: value.text };
		return this.#run(async () => { await this.#scope(scope); return this.#matchWake(entry, wake); });
	}
	append(scope, value, wake = null) {
		// Validate before queuing; retain admitted text exactly, including whitespace.
		const entry = { ...canonicalConversationEntry(value), text: value.text };
		const digest = hash(JSON.stringify(entry));
		// Java retains one replayable wake per agent. Keep its exact transaction
		// independently of page reclamation, bounded by that same ownership rule.
		const wakeReceipt = wake === null ? null : { transactionId: wake.transactionId, sequence: entry.sequence,
			digest: hash(wake.fingerprint), eventDigest: digest };
		if (this.#together && wake === null) return this.#gather({ scope, entry, digest });
		return this.#run(() => this.#append({ scope, entry, digest, wake, wakeReceipt }));
	}
	/** Joins the messages that already wait for their turn at the disk, or is the first of the next ones. */
	#gather(message) {
		if (this.#gathering === null || this.#gathering.length >= TOGETHER) {
			const batch = [];
			this.#run(async () => {
				// From here on it is being saved; the next message waits for the next turn.
				if (this.#gathering === batch) this.#gathering = null;
				await this.#appendAll(batch);
			}).catch(() => {});
			this.#gathering = batch;
		}
		const { promise, resolve, reject } = Promise.withResolvers();
		this.#gathering.push({ ...message, resolve, reject });
		return promise;
	}
	async #appendAll(batch) {
		for (let at = 0, count; at < batch.length; at += count) {
			count = 1;
			try {
				await this.#scope(batch[at].scope);
				count = this.#newInARow(batch.slice(at));
				let taken = true;
				if (count === 1) taken = await this.#append({ ...batch[at], wake: null, wakeReceipt: null });
				else await this.#appendNew(batch.slice(at, at + count));
				for (const { resolve } of batch.slice(at, at + count)) resolve(taken);
			} catch (error) {
				// The index names none of these, so none was taken. Those behind them still get their own try.
				for (const { reject } of batch.slice(at, at + count)) reject(storageFailure(error));
			}
		}
	}
	/** How many from the first on are plain new messages of this session. Everything else goes through #append, one by one. */
	#newInARow(batch) {
		const { scope, last, doubt, tail } = this.#index;
		if (doubt != null || !Number.isSafeInteger(tail + batch.length)) return 1;
		let sequence = last?.sequence ?? -1, count = 0;
		for (const message of batch) {
			if (message.scope !== scope || message.entry.sequence <= sequence) break;
			sequence = message.entry.sequence;
			count++;
		}
		return Math.max(1, count);
	}
	/** Three steps however many there are: name them, save them side by side, count them in. A receipt only tells a repeat, so it waits for no disk. */
	async #appendNew(messages) {
		const { generation, scope, tail } = this.#index, [first, ...more] = messages.map(({ entry }) => entry.sequence), newest = messages.at(-1);
		await this.#save({ ...this.#index, staged: { position: tail, sequence: first, more } });
		await this.#records.writeAll(messages.flatMap(({ entry, digest }, at) => [
			[this.#key(tail + at), { entry, delivered: false, scope }],
			[`${generation}:sequence:${entry.sequence}`, { position: tail + at, digest }, { sync: false }],
		]));
		await this.#save({ ...this.#index, tail: tail + messages.length, staged: null, last: { sequence: newest.entry.sequence, digest: newest.digest } });
		for (const [at, { entry }] of messages.entries()) this.#noteNew(tail + at, entry);
	}
	async #append({ scope, entry, digest, wake, wakeReceipt }) {
		await this.#scope(scope);
		const order = this.#together && wake !== null ? { order: true } : {};
		let late = false, lost = null;
		if (this.#matchWake(entry, wake)) {
			const receipt = await this.#receipt(entry.sequence);
			if (receipt?.digest === digest && await this.#restoreLost(receipt.position, entry, order)) return true;
			// A read page takes its receipt along when it is cleared away. A receipt left behind the head is of a lost one.
			if (receipt?.digest !== digest || receipt.position >= this.#index.head) return false;
			late = true; lost = receipt;
		}
		const last = this.#index.last, doubt = this.#index.doubt;
		if (!late && last && entry.sequence <= last.sequence) {
			const receipt = await this.#receipt(entry.sequence);
			if (receipt?.digest === digest && await this.#restoreLost(receipt.position, entry, order)) return true;
			if (entry.sequence === last.sequence && digest === last.digest) return false;
			if (receipt && receipt.position >= this.#index.head && receipt.position < this.#index.tail) {
				const page = await this.#page(receipt.position);
				if (receipt.digest === digest && hash(JSON.stringify(page.entry)) === digest) return false;
				throw failure('CONVERSATION_COLLISION');
			}
			// A rebuilt mailbox cannot tell a read message from a lost one. The server still waits for this wake: take it again.
			late = receipt === null && (wake !== null && (doubt?.wake || this.#index.rebuilt === true && entry.sequence !== last.sequence) || doubt?.last === true);
			if (!late) throw failure(entry.sequence === last.sequence ? 'CONVERSATION_COLLISION' : 'CONVERSATION_OUT_OF_ORDER');
		}
		if (!Number.isSafeInteger(this.#index.tail + 1)) throw failure('INBOX_POSITION_EXHAUSTED');
		// A bounded staging receipt lets recovery remove a partially appended page/index.
		await this.#save({ ...this.#index, staged: { position: this.#index.tail, sequence: entry.sequence, ...(lost === null ? {} : { receipt: lost }) } });
		await this.#records.write(this.#key(this.#index.tail), { entry, delivered: false, scope, ...order });
		await this.#records.write(`${this.#index.generation}:sequence:${entry.sequence}`, { position: this.#index.tail, digest });
		// A doubted last message that would refuse this one was wrong: this one is the newest known.
		const newest = late && !doubt?.last ? last : { sequence: entry.sequence, digest };
		const known = wakeReceipt ?? (this.#index.wake?.sequence > newest.sequence ? null : this.#index.wake);
		const doubted = doubt?.wake === true && wakeReceipt === null && known != null;
		await this.#save({ ...this.#index, tail: this.#index.tail + 1, staged: null, last: newest, ...(known === undefined ? {} : { wake: known }),
			...(doubt == null ? {} : { doubt: doubted ? { last: false, wake: true } : null }) });
		this.#noteNew(this.#index.tail - 1, entry);
		return true;
	}
	needsDelivery(sequence) {
		return this.#run(async () => {
			await this.#load();
			// A missing receipt cannot be interpreted as successful consumption: the page itself still tells.
			const receipt = await this.#receipt(sequence) ?? await this.#findPage(sequence);
			if (!receipt) return false;
			if (receipt.position < this.#index.head || receipt.position >= this.#index.tail) return false;
			if ([...this.#reservations.values()].some((token) => token.positions.includes(receipt.position))) return false;
			return !(await this.#page(receipt.position)).delivered;
		});
	}
	async #receipt(sequence) {
		return (await this.#records.recover(`${this.#index.generation}:sequence:${sequence}`, usableReceipt)).value;
	}
	async #findPage(sequence) {
		for (let at = this.#index.head; at < this.#index.tail; at++) if ((await this.#page(at)).entry?.sequence === sequence) return { position: at };
		return null;
	}
	async #page(at, saidAgain = false) {
		const { value, damaged } = await this.#records.recover(this.#key(at), usablePage);
		if (value !== null) return value;
		// The text is gone. A page that says so lets everything behind it through.
		if (!damaged) this.#onDamaged?.({ store: 'pending', file: 'page', reason: 'missing' });
		await this.#records.write(this.#key(at), LOST);
		if (!saidAgain) this.#onUnread?.(1);
		return LOST;
	}
	/** The server sent a lost message again: its page gets its text back and is unread. */
	async #restoreLost(at, entry, order) {
		if (at < this.#index.head || at >= this.#index.tail || (await this.#page(at, true)).lost !== true) return false;
		await this.#records.write(this.#key(at), { entry, delivered: false, scope: this.#index.scope, ...order });
		if (at < this.#looked) this.#note(at, { entry, delivered: false });
		this.#scan = Math.min(this.#scan, at);
		return true;
	}
	/** Pagination is a delivery limit, never evidence that pending context can wake a model. */
	hasUnreadWake() {
		return this.#run(async () => {
			await this.#load();
			return await this.#oldestWake() !== null;
		});
	}
	/** Unread messages to the bot that no turn holds, oldest first. */
	#toldOf(include) {
		const held = this.#heldPages();
		return [...this.#told].filter(([at, wake]) => include(at, wake) && !held.has(at)).map(([at]) => at).sort((a, b) => a - b);
	}
	#heldPages() { return new Set([...this.#reservations.values()].flatMap(({ positions }) => positions)); }
	/** A cached message can have been damaged since it was looked at. Never spend a slot on its lost page. */
	async #unreadEntry(at) {
		const page = await this.#page(at);
		if (!page.delivered) return page.entry;
		this.#note(at, page);
		return null;
	}
	/** Each page is looked at once, however many turns ask. */
	async #oldestWake() {
		if (this.#index === null) return null;
		for (;;) {
			let [at = null] = this.#toldOf((_, wakes) => wakes);
			for (const held = this.#heldPages(); at === null && this.#looked < this.#index.tail;) {
				await this.#look();
				if (this.#told.get(this.#looked - 1) === true && !held.has(this.#looked - 1)) at = this.#looked - 1;
			}
			if (at === null) return null;
			if (await this.#unreadEntry(at) !== null) return at;
		}
	}
	/**
	 * Take messages to the bot in order through the last nearby wake, then fill any room with chat just before it.
	 * When earlier messages fill the page, the wake stays unread and starts the next turn.
	 */
	async #pagesWith(wake, start) {
		while (this.#looked < Math.min(this.#index.tail, wake + PREFIX_ENTRIES)) await this.#look();
		const directed = this.#toldOf((at) => at < wake + PREFIX_ENTRIES);
		const end = directed.findLast((at) => this.#told.get(at)), held = this.#heldPages();
		const chosen = new Map();
		const take = async (at) => {
			const entry = await this.#unreadEntry(at);
			if (entry !== null) chosen.set(at, entry);
		};
		for (const at of directed) {
			if (at > end || chosen.size === PREFIX_ENTRIES) break;
			await take(at);
		}
		let at = end;
		for (; at >= start && chosen.size < PREFIX_ENTRIES; at--) {
			if (!held.has(at) && !this.#heard.has(at) && !chosen.has(at)) await take(at);
		}
		return { messages: [...chosen].sort(([a], [b]) => a - b), more: at >= start || end + 1 < this.#index.tail };
	}
	reserve() {
		const epoch = this.#epoch;
		return this.#run(async () => {
			await this.#load();
			if (epoch !== this.#epoch) throw failure('STALE_PLAN');
			if (this.#reservations.size >= 2) throw failure('INBOX_RESERVATION_BUSY');
			// A fence may reset scan before an accepted commit advances the head.
			const token = { id: randomUUID(), epoch, positions: [], entries: [], next: Math.max(this.#scan, this.#index.head), returned: Infinity, generation: this.#index.generation };
			this.#reservations.set(token.id, token);
			try {
				let start = token.next, inspected = 0;
				const wake = this.#index.tail - start > PREFIX_ENTRIES ? await this.#oldestWake() : null;
				// Pages with nothing left to read cost no turn.
				while (this.#index.tail - start > PREFIX_ENTRIES && Array.from({ length: PREFIX_ENTRIES }, (_, n) => start + n).every((at) => this.#heard.has(at))) start += PREFIX_ENTRIES;
				const first = wake !== null && wake >= start + PREFIX_ENTRIES ? await this.#pagesWith(wake, start) : null;
				if (first !== null) for (const [at, entry] of first.messages) {
					token.positions.push(at); token.entries.push(entry);
				}
				else for (let at = start; at < this.#index.tail && inspected < PREFIX_ENTRIES; at++, inspected++) {
					token.next = at + 1;
					if ([...this.#reservations.values()].some((other) => other !== token && other.positions.includes(at))) continue;
					const entry = await this.#unreadEntry(at);
					if (entry !== null) { token.positions.push(at); token.entries.push(entry); }
				}
				if (epoch !== this.#epoch) throw failure('STALE_PLAN');
				// Behind a wake that went first the search goes on where it was.
				if (first === null) this.#scan = Math.min(token.next, token.returned);
				return { token, conversation: { mode: 'unread', baseSequence: null,
					nextSequence: token.entries.at(-1)?.sequence ?? -1, entries: structuredClone(token.entries) },
					more: first?.more ?? token.next < this.#index.tail };
			} catch (error) { this.rollback(token); throw error; }
		});
	}
	/** Release the suffix removed by the actual event serializer, before provider delivery. */
	trim(token, count) {
		if (this.#reservations.get(token?.id) !== token) return;
		if (!Number.isInteger(count) || count < 0 || count > token.positions.length) throw failure('INVALID_INBOX_PREFIX');
		this.keep(token, token.entries.slice(0, count).map(({ sequence }) => sequence));
	}
	/** Release whatever else the serializer removed, including overheard lines before a direct message. */
	keep(token, sequences) {
		if (this.#reservations.get(token?.id) !== token) return;
		const kept = token.entries.map(({ sequence }) => sequences.includes(sequence)), dropped = kept.indexOf(false);
		if (dropped === -1) return;
		this.#offerAgain(token.positions[dropped]);
		token.positions = token.positions.filter((_, n) => kept[n]);
		token.entries = token.entries.filter((_, n) => kept[n]);
	}
	rollback(token) {
		if (this.#reservations.get(token?.id) !== token) return;
		this.#reservations.delete(token.id);
		if (token.positions.length) this.#offerAgain(token.positions[0]);
	}
	/** From this message on. A reservation that still reads its pages passed over it, so it must not end the search behind it. */
	#offerAgain(at) {
		this.#scan = Math.min(this.#scan, at);
		for (const other of this.#reservations.values()) other.returned = Math.min(other.returned, at);
	}
	fence() { this.#epoch++; this.#reservations.clear(); this.#scan = this.#index?.head ?? 0; }
	commit(token) {
		// Asked for while the turn still held them: a link or mailbox that closes before the disk gets to it takes nothing back. Whoever could offer them again waits behind this.
		const asked = this.#together && token !== undefined && token.asked !== true && this.#reservations.get(token.id) === token;
		if (asked) token.asked = true;
		return this.#run(async () => {
			if (this.#reservations.get(token?.id) !== token && !(asked && token.generation === this.#index?.generation)) return this.#acceptedLate(token);
			await this.#load();
			try {
				if (this.#together && await this.#passAll(token)) return true;
				const marks = token.positions.map((at, i) => [this.#key(at), { entry: token.entries[i], delivered: true, scope: this.#index.scope }]);
				if (this.#together) {
					await this.#records.writeAll(marks);
					for (const at of token.positions) this.#note(at, { delivered: true });
				} else for (const [i, mark] of marks.entries()) {
					if (!asked && token.epoch !== this.#epoch) return this.#acceptedLate(token);
					await this.#records.write(...mark);
					this.#note(token.positions[i], { delivered: true });
				}
				this.#reservations.delete(token.id);
				await this.#reclaim();
				return true;
			} catch (error) { this.rollback(token); throw error; }
		});
	}
	/** The link closed before the mark was saved: this session offers them again, but to a new one they are read. */
	async #acceptedLate(token) { await this.#noteActed(token); return false; }
	/** The model acts in the turn that carries these. If the turn fails they are offered again, but in a new session nobody has to say them again. */
	acted(token) {
		if (token === undefined || token.acted === true || this.#onUnread === null) return;
		token.acted = true;
		// Only the count of what is lost hangs on it.
		this.#run(() => this.#noteActed(token)).catch(() => {});
	}
	async #noteActed(token) {
		// From the last tidying on the folder may be another program's: a late mark would write over its index.
		if (this.#closing || this.#onUnread === null || token === undefined || token.generation !== this.#index?.generation) return;
		const { head, acted = [] } = this.#index, fresh = token.positions.filter((at) => at >= head && !acted.includes(at));
		// A page marked as read needs no second mark.
		if (fresh.length > 0) await this.#save({ ...this.#index, acted: [...acted.filter((at) => at >= head && !this.#heard.has(at)), ...fresh] });
	}
	/** Heard messages at the front leave with one save: the index moves past them all, then their files go. */
	async #passAll(token) {
		const { head, tail, generation } = this.#index, count = token.positions.length;
		if (count === 0 || token.positions.some((at, n) => at !== head + n) || head + count > tail) return false;
		await this.#garbage();
		await this.#save({ ...this.#index, head: head + count, garbage: { generation, head, tail: head + count } });
		this.#reservations.delete(token.id);
		for (const at of token.positions) this.#told.delete(at);
		// The turn knows what its pages held: a disk that will not read them again stops nothing.
		for (const [at, { sequence }] of token.entries.entries()) {
			await this.#delete(`${generation}:sequence:${sequence}`);
			await this.#delete(this.#key(head + at, generation));
		}
		this.#cleared();
		// They are heard. What else could be tidied away is left for later on a disk that refuses.
		await this.#reclaim().catch((error) => { if (!isDiskFault(error)) throw error; });
		return true;
	}
	async #reclaim() {
		await this.#garbage();
		// Work per successful prefix is bounded even when a long-held start or a wake that went first left a large gap.
		if (this.#together) {
			const { head, tail, generation } = this.#index;
			let to = head;
			while (to < tail && to < head + PREFIX_ENTRIES && (await this.#page(to)).delivered) to++;
			if (to === head) return;
			await this.#save({ ...this.#index, head: to, garbage: { generation, head, tail: to } });
			for (let at = head; at < to; at++) { this.#heard.delete(at); this.#told.delete(at); }
			await this.#garbage();
			return;
		}
		for (let n = 0; n < PREFIX_ENTRIES && this.#index.head < this.#index.tail; n++) {
			const at = this.#index.head;
			if (!(await this.#page(at)).delivered) break;
			// Retain a cleanup receipt in the index across a failed unlink or interruption.
			await this.#save({ ...this.#index, head: at + 1,
				garbage: { generation: this.#index.generation, head: at, tail: at + 1 } });
			this.#heard.delete(at); this.#told.delete(at);
			await this.#garbage();
		}
	}
	remove(isCurrent = () => true) {
		this.fence();
		return this.#run(async () => {
			if (!isCurrent()) return;
			await this.#load(null);
			if (isCurrent() && this.#index) await this.#scope(null);
		});
	}
	/** Closing only tidies up: a mailbox damaged since its last use waits for the next open. */
	async #loadedOrDamaged() {
		try { await this.#load(); return true; }
		catch (error) { if (error.code === 'INVALID_PENDING_INBOX') return false; throw error; }
	}
	async close() {
		this.fence();
		await this.#lane;
		this.#closing = true;
		try {
			if (!this.#temporary && await this.#loadedOrDamaged()) {
				// A file that cannot be read stops the tidying, not the saving of messages held in memory.
				try {
					if (this.#index) {
						await this.#staged(); await this.#garbage();
						let previous;
						do { previous = this.#index.head; await this.#reclaim(); } while (this.#index.head > previous);
					}
				} finally { await this.#records.flush(); }
			}
		} finally {
			this.#closed = true;
			this.#records?.stop();
			// This path was created exclusively by mkdtemp above, never supplied by a caller.
			if (this.#temporary && this.#directory) await rm(this.#directory, { recursive: true, force: true });
		}
	}
}
