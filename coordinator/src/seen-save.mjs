import { createHash, randomUUID } from 'node:crypto';
import { mkdir, open, readFile } from 'node:fs/promises';
import { basename, join, resolve } from 'node:path';
import { fileTurn } from './file-turns.mjs';
import { AtomicAgentStore } from './observed-memory-store.mjs';

// The changes since the last whole file are folded into a new whole file at this size.
const CHANGES_BYTES = 1_048_576;
const SEARCH_LISTS = ['trail', 'seen', 'sightings', 'withdrawn'];
const digest = (bytes) => createHash('sha256').update(bytes).digest('hex');
const keyOf = (row) => Array.isArray(row) ? row[0] : row.key;
const scopeName = ({ worldId, dimension }) => JSON.stringify([worldId, dimension]);

/**
 * What a bot has seen, saved after every action. Most of it is the same as in the save before, so a save adds one synced
 * line with the changes to a second file, and only now and then the whole is written again. The whole file names its save
 * and every line names the whole it belongs to: lines from before a newer whole file, or beside one an older version
 * wrote, count for nothing. A crash at any point leaves the last finished save.
 */
export class SeenSave {
	#directory; #disk; #onDamaged; #changesBytes; #logs = new Map(); #queues = new Map();
	constructor({ directory = null, onDamaged = null, changesBytes = CHANGES_BYTES } = {}) {
		this.#directory = directory === null ? null : resolve(directory);
		this.#onDamaged = onDamaged;
		this.#changesBytes = changesBytes;
		this.#disk = new AtomicAgentStore({ directory, namespace: 'observed', onDamaged });
	}
	/** AtomicAgentStore.recover, with the changes since the whole file put in. */
	async recover(agentId, check) {
		if (this.#directory === null) return this.#disk.recover(agentId, check);
		await this.#queues.get(agentId);
		const file = this.#path(agentId);
		const bytes = await fileTurn(file, () => readFile(file)).catch((error) => { if (error.code === 'ENOENT') return Buffer.alloc(0); throw error; });
		const report = (reason) => this.#onDamaged?.({ store: 'observed-changes', file: basename(file), reason });
		// What is found may be less than what this process last saved (a damaged line), so the next save is a whole one.
		this.forget(agentId);
		return this.#disk.recover(agentId, (saved) => {
			const { value, lines, damaged } = withChanges(saved, bytes);
			if (damaged) report('INVALID_CHANGES');
			if (lines === 0) return check(saved);
			try { return check(value); }
			catch (error) { report(String(error?.message ?? error).slice(0, 200)); return check(saved); }
		});
	}
	/** Saves these scopes as they are at the call. tagTable: see ObservedMemoryStore.flush. */
	write(agentId, scopes, tagTable) {
		if (this.#directory === null) return Promise.resolve();
		let log = this.#logs.get(agentId), save;
		if (log === undefined || log.broken || log.bytes >= this.#changesBytes) {
			const tags = tagTable();
			log = { id: randomUUID(), lines: 0, bytes: 0, broken: false, tags, picture: pictureOf(packed(scopes, tags)) };
			this.#logs.set(agentId, log);
			save = this.#whole(agentId, log, log.id);
		} else {
			const known = log.tags.sets.length, before = log.picture, now = pictureOf(packed(scopes, log.tags));
			const changes = changesOf(before, now), first = log.lines === 0;
			let line = null;
			if (changes !== null) {
				const sets = log.tags.sets.slice(known);
				const encoded = `{"save":"${log.id}","line":${++log.lines}${sets.length > 0 ? `,"tagSets":${JSON.stringify(sets)}` : ''}${changes}}`;
				line = Buffer.from(`${digest(encoded)} ${encoded}\n`);
				log.picture = now; log.bytes += line.length;
			}
			// When a save before this one failed, this one goes whole, under a name no line knows.
			const whole = this.#whole(agentId, { ...log, picture: now }, randomUUID());
			save = () => log.broken ? whole() : line === null ? undefined : this.#append(agentId, line, first);
		}
		const pending = (this.#queues.get(agentId) ?? Promise.resolve()).catch(() => {}).then(save).catch((error) => { log.broken = true; throw error; });
		const settled = pending.catch(() => {});
		this.#queues.set(agentId, settled);
		void settled.then(() => { if (this.#queues.get(agentId) === settled) this.#queues.delete(agentId); });
		return pending;
	}
	/**
	 * A whole save to be made when its turn comes. By then the bot has moved on: its rows changed in place and the next
	 * save may have added tag lists, so it writes the picture and the lists of this moment, never the live ones.
	 */
	#whole(agentId, { picture, tags }, save) {
		const tagSets = [...tags.sets];
		return () => this.#disk.write(agentId, { version: 1, save, tagSets, scopes: valueOf(picture) });
	}
	/** The next save of this bot is a whole one. */
	forget(agentId) { this.#logs.delete(agentId); }
	#append(agentId, line, first) {
		const target = this.#path(agentId);
		return fileTurn(target, async () => {
			// The first line after a whole file replaces the lines that file already holds.
			const flags = first ? 'w' : 'a';
			const file = await open(target, flags, 0o600).catch(async (error) => {
				if (error.code !== 'ENOENT') throw error;
				await mkdir(this.#directory, { recursive: true });
				return open(target, flags, 0o600);
			});
			try { await file.writeFile(line); await file.sync(); } finally { await file.close(); }
		});
	}
	#path(agentId) { return join(this.#directory, `observed-changes-${digest(agentId)}.jsonl`); }
}

const packed = (scopes, tags) => scopes.map((scope) => ({ ...scope, blocks: scope.blocks.map(tags.pack) }));

/**
 * The scopes as text by part: { name -> { rest, fields: { search field -> text }, lists: { list -> Map(key -> text) } } }.
 * Rows are compared as text because cells and coverage are changed in place.
 */
function pictureOf(scopes) {
	const list = (rows) => new Map(rows.map((row) => [keyOf(row), JSON.stringify(row)]));
	return new Map(scopes.map((scope) => {
		const { cells, blocks, search, ...rest } = scope, lists = { cells: list(cells), blocks: list(blocks) }, fields = {};
		for (const [name, value] of Object.entries(search)) if (SEARCH_LISTS.includes(name)) lists[name] = list(value); else fields[name] = JSON.stringify(value);
		return [scopeName(scope), { rest: JSON.stringify(rest), fields, lists }];
	}));
}
function valueOf(picture) {
	return [...picture.values()].map(({ rest, fields, lists }) => {
		const rows = (name) => [...lists[name].values()].map((text) => JSON.parse(text));
		return { ...JSON.parse(rest), cells: rows('cells'), blocks: rows('blocks'),
			search: Object.fromEntries([...SEARCH_LISTS.filter((name) => lists[name] !== undefined).map((name) => [name, rows(name)]), ...Object.entries(fields).map(([name, text]) => [name, JSON.parse(text)])]) };
	});
}

/** The JSON text of what turns one picture into the next, ready to follow other fields, or null when they are the same. */
function changesOf(before, now) {
	const scopes = [];
	for (const [name, scope] of now) {
		const old = before.get(name), parts = [];
		if (scope.rest !== old?.rest) parts.push(`"rest":${scope.rest}`);
		const fields = Object.entries(scope.fields).filter(([field, text]) => text !== undefined && text !== old?.fields[field]);
		if (fields.length > 0) parts.push(`"fields":{${fields.map(([field, text]) => `${JSON.stringify(field)}:${text}`).join(',')}}`);
		const lists = Object.entries(scope.lists).map(([list, rows]) => [list, listChanges(old?.lists[list], rows)]).filter(([, text]) => text !== null);
		if (lists.length > 0) parts.push(`"lists":{${lists.map(([list, text]) => `"${list}":${text}`).join(',')}}`);
		if (parts.length > 0) scopes.push(`{"name":${JSON.stringify(name)},${parts.join(',')}}`);
	}
	const order = [...now.keys()], moved = order.length !== before.size || [...before.keys()].some((name, index) => name !== order[index]);
	if (scopes.length === 0 && !moved) return null;
	return `${moved ? `,"order":${JSON.stringify(order)}` : ''},"scopes":[${scopes.join(',')}]`;
}
/**
 * [keys gone, rows changed in place, rows now at the end], or null when nothing changed. The order of a list says what is
 * forgotten first, so it is kept exactly: the longest start of the new list that stands in the old order stays in place.
 */
function listChanges(before, rows) {
	const old = before ?? new Map();
	const olds = old.keys(), changed = [], last = [];
	let inPlace = true;
	for (const [key, text] of rows) {
		if (inPlace) {
			inPlace = old.has(key);
			while (inPlace) { const { value, done } = olds.next(); if (done) inPlace = false; else if (value === key) break; }
		}
		if (!inPlace) last.push(text); else if (old.get(key) !== text) changed.push(text);
	}
	const gone = [...old.keys()].filter((key) => !rows.has(key));
	return before !== undefined && gone.length + changed.length + last.length === 0 ? null : `[${JSON.stringify(gone)},[${changed.join(',')}],[${last.join(',')}]]`;
}

/** The whole file's value with every line that follows it. damaged: a line that was once finished cannot be read. */
function withChanges(saved, bytes) {
	const none = { value: saved, lines: 0, damaged: false };
	if (typeof saved?.save !== 'string' || !Array.isArray(saved.tagSets) || !Array.isArray(saved.scopes) || bytes.length === 0) return none;
	const tagSets = [...saved.tagSets];
	let scopes = null, lines = 0, offset = 0, damaged = false;
	while (offset < bytes.length) {
		const end = bytes.indexOf(10, offset);
		// A last line without its end is a save the crash cut short: nobody was told it was finished. Other bytes there, or a
		// whole line with one wrong byte behind it, are damage.
		const text = bytes.toString('utf8', offset, end === -1 ? bytes.length - 1 : end), encoded = text.slice(65);
		const good = text[64] === ' ' && digest(encoded) === text.slice(0, 64);
		if (end === -1) damaged = good || !/^[0-9a-f]{1,64}( [^\x00-\x1f]*)?$/.test(bytes.toString('latin1', offset));
		else damaged = !good;
		if (!good) break;
		offset = end === -1 ? bytes.length : end + 1;
		const change = JSON.parse(encoded);
		if (change.save !== saved.save) break;
		if (change.line !== lines + 1) { damaged = true; break; }
		scopes ??= new Map(saved.scopes.map((scope) => [scopeName(scope), opened(scope)]));
		tagSets.push(...change.tagSets ?? []);
		for (const { name, rest, fields, lists } of change.scopes) {
			let scope = scopes.get(name);
			if (scope === undefined) { scope = opened({ cells: [], blocks: [], search: {} }); scopes.set(name, scope); }
			if (rest !== undefined) scope.rest = rest;
			Object.assign(scope.fields, fields);
			for (const [list, [gone, changed, last]] of Object.entries(lists ?? {})) {
				const rows = scope.lists[list] ??= new Map();
				for (const key of gone) rows.delete(key);
				for (const row of changed) rows.set(keyOf(row), row);
				for (const row of last) { rows.delete(keyOf(row)); rows.set(keyOf(row), row); }
			}
		}
		if (change.order !== undefined) scopes = new Map(change.order.map((name) => [name, scopes.get(name)]));
		lines++;
	}
	if (lines === 0) return { ...none, damaged };
	return { value: { ...saved, tagSets, scopes: [...scopes.values()].map(closed) }, lines, damaged };
}
function opened({ cells, blocks, search, ...rest }) {
	const list = (rows) => new Map(rows.map((row) => [keyOf(row), row])), lists = { cells: list(cells), blocks: list(blocks) }, fields = {};
	for (const [name, value] of Object.entries(search ?? {})) if (SEARCH_LISTS.includes(name)) lists[name] = list(value); else fields[name] = value;
	return { rest, fields, lists };
}
function closed({ rest, fields, lists: { cells, blocks, ...search } }) {
	return { ...rest, cells: [...cells.values()], blocks: [...blocks.values()], search: { ...Object.fromEntries(Object.entries(search).map(([name, rows]) => [name, [...rows.values()]])), ...fields } };
}
