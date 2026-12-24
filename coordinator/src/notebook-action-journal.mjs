import { createHash } from 'node:crypto';
import { mkdir, open, readFile } from 'node:fs/promises';
import { basename, join, resolve } from 'node:path';
import { performance } from 'node:perf_hooks';
import { AtomicAgentStore, isDiskFault, setFileAside } from './observed-memory-store.mjs';

const CHECKPOINT_RECORDS = 128;
const CHECKPOINT_BYTES = 1_048_576;
const MAX_RECORD_BYTES = 262_144;
const COLLECTIONS = ['notes', 'receipts', 'recovery'];
const persistent = entry => !entry.worldId.startsWith('session:');
const digest = bytes => createHash('sha256').update(bytes).digest('hex');

/**
 * Single notebook owner, serialized by ModelNotebook. A synced newline commits one checksummed delta.
 * Checkpoint publication precedes log truncation, so either side of a crash replays the same committed revisions.
 */
export class NotebookActionJournal {
	#directory; #disk; #logs = new Map(); #directoryReady = false; #onDamaged;
	constructor({ directory = null, onDamaged = null } = {}) {
		this.#onDamaged = onDamaged;
		this.#directory = directory === null ? null : resolve(directory);
		this.#disk = new AtomicAgentStore({ directory, namespace: 'notebook', onDamaged });
	}
	/**
	 * The saved notebook, or null. check(state) returns the usable state or throws. Damage never stops the owner: every
	 * entry that is readable and passes check is kept, the rest is set aside and reported.
	 */
	async read(agentId, check = (state) => state) {
		let refused = null;
		const saved = await this.#disk.recover(agentId, (value) => {
			try { return check(value); }
			catch (error) { refused = error; return usableEntries(value, check, error); }
		});
		if (saved.value !== null && refused !== null) {
			await this.#disk.setAside(agentId, refused, { keep: true });
			saved.damaged = true;
		}
		let state = saved.value;
		if (this.#directory === null) return state;
		let bytes;
		try { bytes = await readFile(this.#path(agentId)); }
		catch (error) { if (error.code !== 'ENOENT') throw error; bytes = Buffer.alloc(0); }
		const checkpointRevision = state?.revision ?? 0;
		let offset = 0, records = 0, previousRevision = -1, damage = bytes.length > CHECKPOINT_BYTES + MAX_RECORD_BYTES ? 'ACTION_JOURNAL_TOO_LARGE' : null;
		while (offset < bytes.length) {
			const end = bytes.indexOf(10, offset);
			if (end === -1) {
				// An unterminated final record is an ordinary torn tail; bytes no append could have started are not.
				if (!/^[0-9a-f]{1,64}( [^\x00-\x1f]*)?$/.test(bytes.toString('latin1', offset))) damage ??= 'INVALID_ACTION_JOURNAL';
				// A whole record with one wrong byte behind it was committed: its newline is what broke.
				if (decodeRecord(bytes.subarray(offset, -1), previousRevision) === null) break;
				damage ??= 'INVALID_ACTION_JOURNAL';
			}
			const line = end === -1 ? bytes.subarray(offset, -1) : bytes.subarray(offset, end);
			offset = end === -1 ? bytes.length : end + 1; records++;
			const event = decodeRecord(line, previousRevision);
			if (event === null) { damage ??= 'INVALID_ACTION_JOURNAL'; continue; }
			previousRevision = event.revision;
			if (event.revision > checkpointRevision) {
				state ??= emptyNotebook();
				if (event.revision !== state.revision + 1) damage ??= 'ACTION_JOURNAL_REVISION_GAP';
				state = applyDelta(state, event);
			}
		}
		if (state !== null && records > 0) {
			if (damage !== null || saved.damaged) state = newestOnly(state);
			try { state = check(state); }
			catch (error) { damage ??= error.message; state = newestOnly(usableEntries(state, check, error)); }
		}
		if (damage !== null || saved.damaged) return this.#restart(agentId, state ?? emptyNotebook(), damage);
		// A previous owner's sync/rollback may have failed after a complete write.
		// Re-sync recovery before any idempotent retry can release a send or ACK.
		let unsynced = null;
		if (bytes.length > 0) await this.#truncate(agentId, offset).catch((error) => { if (!isDiskFault(error)) throw error; unsynced = error; });
		this.#logs.set(agentId, { bytes: offset, records, poisoned: false, unsynced });
		return state;
	}
	/** The disk's fault when the last read() got everything but could not make the log safe to append to: startOver() first. */
	unsynced(agentId) { return this.#logs.get(agentId)?.unsynced ?? null; }
	/** Publishes what survived as the new checkpoint before the log is moved away, so a crash in between repeats this read. */
	async #restart(agentId, state, damage) {
		// A log holds at most CHECKPOINT_RECORDS revisions, so none that a lost record used is used again, as long as the checkpoint is readable.
		state = { ...state, revision: state.revision + CHECKPOINT_RECORDS };
		const path = this.#path(agentId);
		// Told first: once the checkpoint is saved, a restart may find nothing wrong any more.
		if (damage !== null) this.#onDamaged?.({ store: 'notebook-actions', file: basename(path), reason: damage });
		await this.checkpoint(agentId, state);
		if (damage !== null) await setFileAside(path);
		else await this.#truncate(agentId, 0).catch((error) => { if (error.code !== 'ENOENT') throw error; });
		this.#logs.set(agentId, { bytes: 0, records: 0, poisoned: false });
		return state;
	}
	/** Everything as one checkpoint and an empty log, for an owner whose appends the disk refused: no part of them counts any more. */
	async startOver(agentId, state) {
		await this.checkpoint(agentId, state);
		await this.#truncate(agentId, 0).catch((error) => { if (error.code !== 'ENOENT') throw error; });
		this.#logs.set(agentId, { bytes: 0, records: 0, poisoned: false });
	}
	/** True after an append whose outcome on disk is uncertain; the owner must replay the log before mutating again. */
	requiresReload(agentId) { return this.#logs.get(agentId)?.poisoned === true; }
	// Old log records are harmless: replay skips revisions covered by this atomically published file.
	checkpoint(agentId, state) { return this.#disk.write(agentId, persistentSnapshot(state)); }
	async append(agentId, previous, state, { onWritten = null, timing = {} } = {}) {
		if (this.#directory === null) { onWritten?.(); return; }
		const startedAt = performance.now(), loop = performance.eventLoopUtilization();
		setImmediate(() => { timing.eventLoopScheduleMs = performance.now() - startedAt; });
		// These wall times include thread-pool and callback scheduling, not pure disk service time.
		const measure = async (field, operation) => {
			const start = performance.now();
			try { return await operation(); } finally { timing[field] = (timing[field] ?? 0) + performance.now() - start; }
		};
		const log = this.#logs.get(agentId);
		if (!log || log.poisoned) throw new Error('ACTION_JOURNAL_RELOAD_REQUIRED');
		const encoded = JSON.stringify(delta(previous, state));
		const bytes = Buffer.from(`${digest(encoded)} ${encoded}\n`);
		if (bytes.length > MAX_RECORD_BYTES) throw new Error('ACTION_JOURNAL_RECORD_TOO_LARGE');
		if (!this.#directoryReady) { await measure('mkdirWaitMs', () => mkdir(this.#directory, { recursive: true })); this.#directoryReady = true; }
		if (log.records >= CHECKPOINT_RECORDS || log.bytes + bytes.length > CHECKPOINT_BYTES) {
			// Checkpoint the OLD committed state. Failure here cannot commit the new
			// action or cause a retry to mistake it for an already durable dispatch.
			await measure('checkpointWaitMs', () => this.checkpoint(agentId, previous));
			await measure('checkpointWaitMs', () => this.#truncate(agentId, 0));
			log.bytes = 0; log.records = 0;
		}
		const file = await measure('openWaitMs', () => this.#openForAppend(agentId));
		let released = false;
		try {
			await measure('writeWaitMs', () => file.writeFile(bytes));
			timing.writeAheadMs = performance.now() - startedAt;
			// Execution may now overlap fsync. The returned promise and subsequent mutations still
			// await sync, so terminal ACKs remain durable. A host power loss can lose this unsynced intent.
			if (onWritten !== null) { released = true; onWritten(); }
			await measure('syncWaitMs', () => file.sync());
		} catch (error) {
			// Roll back a partial write before another operation can reuse its revision; if rollback fails, fail closed until a reload.
			// Once a send was released, never erase its intent on sync failure. Recovery replays and re-syncs it before another mutation.
			if (released) log.poisoned = true;
			else {
				try { await this.#truncate(agentId, log.bytes); }
				catch { log.poisoned = true; }
			}
			throw error;
		} finally {
			try { await measure('closeWaitMs', () => file.close()); }
			catch (error) { log.poisoned = true; throw error; }
			finally {
				const elapsed = performance.eventLoopUtilization(loop);
				timing.eventLoopActiveMs = elapsed.active;
				timing.eventLoopIdleMs = elapsed.idle;
				timing.persistenceMs = performance.now() - startedAt;
			}
		}
		log.bytes += bytes.length; log.records++;
	}
	async #openForAppend(agentId) {
		try { return await open(this.#path(agentId), 'a', 0o600); }
		catch (error) {
			// The directory is created once; if it was removed since, recreate it rather than fail the dispatch.
			if (error.code !== 'ENOENT') throw error;
			await mkdir(this.#directory, { recursive: true });
			return open(this.#path(agentId), 'a', 0o600);
		}
	}
	async #truncate(agentId, size) {
		const file = await open(this.#path(agentId), 'r+');
		try { await file.truncate(size); await file.sync(); } finally { await file.close(); }
	}
	#path(agentId) {
		if (typeof agentId !== 'string' || agentId.length === 0 || agentId.length > 256) throw new TypeError('agentId must be bounded text');
		return join(this.#directory, `notebook-actions-${digest(agentId)}.jsonl`);
	}
}

export function emptyNotebook() {
	return { version: 1, revision: 0, notes: [], receipts: [], recovery: [], evictedReceipts: 0, evictedNotes: 0 };
}
function persistentSnapshot(state) {
	return { ...state, ...Object.fromEntries(COLLECTIONS.map(key => [key, state[key].filter(persistent)])) };
}
function delta(previous, state) {
	const event = { version: 1, revision: state.revision, evictedReceipts: state.evictedReceipts, evictedNotes: state.evictedNotes,
		...(state.evictedUnresolved > 0 ? { evictedUnresolved: state.evictedUnresolved } : {}) };
	for (const key of COLLECTIONS) {
		const before = new Set(previous[key].map(entry => entry.revision));
		const after = new Set(state[key].map(entry => entry.revision));
		event[key] = { remove: previous[key].filter(entry => !after.has(entry.revision) && persistent(entry)).map(entry => entry.revision),
			put: state[key].filter(entry => !before.has(entry.revision) && persistent(entry)) };
	}
	return event;
}
/** The event of one complete log line, or null when the line cannot be trusted. */
function decodeRecord(bytes, previousRevision) {
	if (bytes.length > MAX_RECORD_BYTES) return null;
	const line = bytes.toString('utf8'), encoded = line.slice(65);
	if (line[64] !== ' ' || digest(encoded) !== line.slice(0, 64)) return null;
	const event = JSON.parse(encoded);
	const usable = event?.version === 1 && Number.isSafeInteger(event.revision) && event.revision > previousRevision
		&& COLLECTIONS.every(key => Array.isArray(event[key]?.remove) && Array.isArray(event[key]?.put)
			&& event[key].put.every(entry => Number.isSafeInteger(entry?.revision) && typeof entry.worldId === 'string'));
	return usable ? event : null;
}
/** The state without the entries check refuses one by one, or the error that refused it when no entry is to blame. */
function usableEntries(state, check, error) {
	const next = { ...state };
	for (const key of COLLECTIONS) {
		if (state[key] !== undefined && !Array.isArray(state[key])) next[key] = [];
		next[key] = (next[key] ?? []).filter((entry) => {
			if (!Number.isSafeInteger(entry?.revision)) return false;
			try { check({ ...emptyNotebook(), revision: state.revision, [key]: [entry] }); return true; } catch { return false; }
		});
	}
	try { return check(next); } catch { throw error; }
}
/** A lost record may have removed an older version of an entry: only the newest version of each may stay. */
function newestOnly(state) {
	const newest = new Map(), key = entry => JSON.stringify([entry.kind, entry.worldId, entry.actionId ?? entry.key]);
	for (const entry of COLLECTIONS.flatMap(name => state[name] ?? [])) {
		if (!(newest.get(key(entry))?.revision >= entry.revision)) newest.set(key(entry), entry);
	}
	return { ...state, ...Object.fromEntries(COLLECTIONS.map(name => [name, (state[name] ?? []).filter(entry => newest.get(key(entry)) === entry)])) };
}
function applyDelta(state, event) {
	const next = { ...state, revision: event.revision, evictedReceipts: event.evictedReceipts, evictedNotes: event.evictedNotes };
	// Absent in events from before stale unknowns could be evicted; the count never decreases.
	if (Number.isSafeInteger(event.evictedUnresolved)) next.evictedUnresolved = event.evictedUnresolved;
	for (const key of COLLECTIONS) {
		const patch = event[key];
		const removed = new Set(patch.remove);
		next[key] = [...(state[key] ?? []).filter(entry => !removed.has(entry.revision)), ...patch.put];
	}
	return next;
}
