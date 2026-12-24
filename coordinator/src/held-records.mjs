import { unlink } from 'node:fs/promises';
import { isDiskFault } from './observed-memory-store.mjs';

const RETRY_MS = 1_000, MAX_RETRY_MS = 5_000, MAX_RECENT = 256;

/**
 * An AtomicAgentStore whose owner goes on when the disk refuses: from the first refused change on, changes are held in
 * memory and read from there, and are saved in one go as soon as the disk takes them again. Only a crash before that loses
 * them. `last` names the record that points at the others: it is saved after them, and removals come after it.
 * onHeld(error or null) hears when holding begins and when everything is saved.
 */
export class HeldRecords {
	#disk; #last; #pathOf; #onHeld; #held = new Map(); #recent = new Map(); #lane = Promise.resolve(); #timer = null; #failures = 0;
	constructor({ disk, last, pathOf, onHeld = null }) { this.#disk = disk; this.#last = last; this.#pathOf = pathOf; this.#onHeld = onHeld; }
	get holding() { return this.#held.size > 0; }
	write(key, value) { return this.#change(key, structuredClone(value), () => this.#disk.write(key, value)); }
	/** Several records [key, value, options of AtomicAgentStore.write] at once, in no order: each is saved, or held like a single one. */
	writeAll(records) {
		return this.#inTurn(async () => {
			if (this.#held.size > 0) {
				for (const [key, value] of records) this.#held.set(key, structuredClone(value));
				await this.#save().catch((error) => { if (!isDiskFault(error)) throw error; this.#retryLater(); });
			} else {
				const saved = await Promise.allSettled(records.map(([key, value, options]) => this.#disk.write(key, value, options)));
				const broken = saved.find(({ status, reason }) => status === 'rejected' && !isDiskFault(reason));
				if (broken) throw broken.reason;
				for (const [at, { status, reason }] of saved.entries()) if (status === 'rejected') this.#hold(records[at][0], structuredClone(records[at][1]), reason);
			}
			for (const [key, value] of records) this.#remember(key, structuredClone(value));
		});
	}
	remove(key) { return this.#change(key, undefined, () => this.#unlink(key)); }
	/** AtomicAgentStore.recover, from memory while a change is held or the disk will not read a record written lately. */
	async recover(key, check = (value) => value) {
		if (this.#held.has(key)) return this.#fromMemory(this.#held.get(key), check);
		try { return await this.#disk.recover(key, check); }
		catch (error) {
			if (!isDiskFault(error) || !this.#recent.has(key)) throw error;
			return this.#fromMemory(this.#recent.get(key), check);
		}
	}
	/** Saves what is held; throws the disk's fault if it still refuses. */
	flush() { return this.#inTurn(() => this.#save()); }
	stop() { clearTimeout(this.#timer); this.#timer = null; }
	#fromMemory(value, check) { return { value: value === undefined ? null : check(structuredClone(value)), damaged: false }; }
	#inTurn(task) {
		const turn = this.#lane.then(task);
		this.#lane = turn.catch(() => {});
		return turn;
	}
	#change(key, value, onDisk) {
		return this.#inTurn(async () => {
			try {
				if (this.#held.size === 0) await onDisk();
				else { this.#held.set(key, value); await this.#save(); }
			} catch (error) {
				if (!isDiskFault(error)) throw error;
				this.#hold(key, value, error);
			}
			this.#remember(key, value);
		});
	}
	#remember(key, value) {
		this.#recent.delete(key);
		if (value === undefined) return;
		this.#recent.set(key, value);
		if (this.#recent.size > MAX_RECENT) this.#recent.delete(this.#recent.keys().next().value);
	}
	#hold(key, value, error) {
		if (this.#held.size === 0) this.#onHeld?.(error);
		this.#held.set(key, value);
		this.#retryLater();
	}
	#retryLater() {
		if (this.#timer !== null) return;
		this.#timer = setTimeout(() => { this.#timer = null; this.flush().catch(() => { this.#retryLater(); }); }, Math.min(MAX_RETRY_MS, RETRY_MS * 2 ** Math.min(this.#failures++, 3)));
		this.#timer.unref?.();
	}
	async #save() {
		if (this.#held.size === 0) return;
		const order = ([key, value]) => (value === undefined ? 2 : key === this.#last ? 1 : 0);
		for (const [key, value] of [...this.#held].sort((a, b) => order(a) - order(b))) {
			if (value === undefined) await this.#unlink(key); else await this.#disk.write(key, value);
			this.#held.delete(key);
		}
		this.stop();
		this.#failures = 0;
		this.#onHeld?.(null);
	}
	async #unlink(key) { await unlink(this.#pathOf(key)).catch((error) => { if (error.code !== 'ENOENT') throw error; }); }
}
