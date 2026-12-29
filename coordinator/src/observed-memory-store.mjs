import { MAX_REMEMBERED_ITEMS, RECENT_BYTES, RECENT_ROWS, mergedItemSightings, observedBlocks, observedItems, resourceFilter, seenAge } from './seen-resource-facts.mjs';
import { FactLifecycle, ageText, deadSample, directBlockEvidence, evidenceClock, freshEvidence, newerEvidence, invalidated } from './fact-provenance.mjs';
import { occupiedOreCell, SOLID_ORE } from './seen-resources.mjs';
export { observedBlocks } from './seen-resource-facts.mjs';
import { createHash, randomUUID } from 'node:crypto';
import { copyFile, mkdir, open, readFile, readdir, rename, stat, unlink } from 'node:fs/promises';
import { basename, resolve, join } from 'node:path';
import { fileTurn } from './file-turns.mjs';
import { SeenSave } from './seen-save.mjs';
import { advanceTravel, contradictSightings, contradictSurface, createSearch, recordPlacement, finishTravel, footings, observeSearch, recordLook, recordSightings, restoreSearch, seenWith, serializeSearch, startTravel } from './search-coverage.mjs';

export const CELL_SIZE = 8;
const SESSION_WORLD = `session:${randomUUID()}`;
const MAX_FILE_BYTES = 4_194_304;
const MAX_RAY_DISPROOFS = 256;

export function observationWorldId(observation) {
	const value = observation?.world?.worldId ?? observation?.worldId;
	return typeof value === 'string' && value.length > 0 && value.length <= 256 ? value : SESSION_WORLD;
}

// A sample without a dimension stays unknown: it never joins, or persists into, a real dimension's facts.
export const UNKNOWN_DIMENSION = 'unknown';

export function observationDimension(observation) {
	const value = observation?.world?.dimension ?? observation?.world?.dimensionId;
	return typeof value === 'string' && value.length > 0 ? (value.includes(':') ? value : `minecraft:${value}`) : UNKNOWN_DIMENSION;
}

export function observationPosition(observation) {
	const value = observation?.position ?? observation?.player?.position ?? observation?.player;
	return value && [value.x, value.y, value.z].every(Number.isFinite) ? { x: value.x, y: value.y, z: value.z } : null;
}

export function spatialCellKey(x, y, z) {
	return [x, y, z].map((value) => Math.floor(value / CELL_SIZE)).join(',');
}

/** The disk refused (full, locked, unplugged): the file may be fine, so nothing about it may be given up. */
export const isDiskFault = (error) => typeof error?.syscall === 'string';

const fingerprintOf = (bytes) => createHash('sha256').update(bytes).digest('hex');

/**
 * Renames a file whose content is unusable to `<name>.damaged` (then `.damaged-2`, ...), so its owner can start again and
 * nothing is deleted. keep: the owner goes on with part of the content, so the file stays until its next write replaces
 * it; one that cannot be replaced is copied once, not at every start.
 */
export async function setFileAside(file, { keep = false } = {}) {
	let aside = `${file}.damaged`, latest = null;
	for (let n = 2; await stat(aside).then(() => true, (error) => { if (error.code !== 'ENOENT') throw error; return false; }); n++) { latest = aside; aside = `${file}.damaged-${n}`; }
	if (keep && latest !== null && (await readFile(latest)).equals(await readFile(file))) return;
	await (keep ? copyFile : rename)(file, aside).catch((error) => { if (error.code !== 'ENOENT') throw error; });
}

/** One coordinator instance owns each agent file; writes replace complete bounded records. */
export class AtomicAgentStore {
	#directory; #namespace; #writes = new Map(); #partition; #persistedParts = new Map(); #skippedManifests = new Map(); #sync; #onDamaged;
	// sync: false skips file.sync for a store whose folder is deleted on close, where no restart can read it back.
	// onDamaged({ store, file, reason }) hears of every record that was set aside.
	constructor({ directory = null, namespace, partition = null, sync = true, onDamaged = null }) {
		this.#directory = directory === null ? null : resolve(directory);
		this.#onDamaged = onDamaged;
		this.#namespace = namespace;
		this.#partition = partition;
		this.#sync = sync;
	}
	async read(agentId) {
		if (this.#directory === null) return null;
		await this.#writes.get(agentId);
		const saved = await this.#readRecord(agentId);
		const keys = saved === null ? null : this.#partition?.keys(saved, agentId);
		if (keys == null) return saved;
		const parts = new Map();
		for (const key of keys) {
			const partKey = this.#partitionKey(agentId, key);
			let entry;
			try {
				entry = await this.#readRecordWithHash(partKey);
				if (entry.value !== null) this.#partition.checkPart(saved, key, entry.value);
			} catch (error) {
				// One owner's damaged part costs that owner's records, never the others'.
				if (isDiskFault(error)) throw error;
				await this.setAside(partKey, error);
				continue;
			}
			if (entry.fingerprint !== null) this.#persistedParts.set(partKey, entry.fingerprint);
			if (entry.value !== null) parts.set(key, entry.value);
			else this.#onDamaged?.({ store: this.#namespace, file: basename(this.#path(partKey)), reason: 'missing' });
		}
		return this.#partition.join(saved, parts);
	}
	/**
	 * read() for an owner that must go on without an unusable record. check(value) returns the value to use or throws.
	 * A damaged record is set aside and reads as { value: null, damaged: true }; a disk fault still throws.
	 */
	async recover(agentId, check = (value) => value) {
		try {
			const saved = await this.read(agentId);
			return { value: saved === null ? null : check(saved), damaged: false };
		} catch (error) {
			if (isDiskFault(error)) throw error;
			await this.setAside(agentId, error);
			return { value: null, damaged: true };
		}
	}
	/** keep: see setFileAside. */
	async setAside(agentId, error, options) {
		await this.#aside(this.#path(agentId), error, options);
		this.#persistedParts.delete(agentId);
	}
	/**
	 * setAside for a record of readAll(), which may belong to an owner at work: a file written since stays, and one the disk
	 * will not move is only reported, so it stops nobody else.
	 */
	async setRecordAside({ name, fingerprint }, error) {
		const file = join(this.#directory, name);
		try {
			await this.#aside(file, error, { unless: async () => fingerprintOf(await readFile(file)) !== fingerprint });
		} catch (refused) {
			if (!isDiskFault(refused)) throw refused;
			if (refused.code !== 'ENOENT') this.#report(file, `${error.message}, not moved: ${refused.code}`);
		}
	}
	async #aside(file, error, { unless = null, ...options } = {}) {
		if (await fileTurn(file, async () => await unless?.() === true || void await setFileAside(file, options))) return;
		this.#report(file, String(error?.message ?? error));
	}
	#report(file, reason) { this.#onDamaged?.({ store: this.#namespace, file: basename(file), reason: reason.slice(0, 200) }); }
	/** The part of one owner under this key, or null. Damage is set aside; a disk fault throws. */
	async readPart(agentId, key, check) {
		if (this.#directory === null) return null;
		return (await this.recover(this.#partitionKey(agentId, key), (part) => { check(part); return part; })).value;
	}
	/**
	 * Every record of this store, for an owner whose index is gone: [{ name, value, fingerprint }], value null if
	 * unreadable. refused(name, error) hears of a file the disk will not read and may throw; without it such a file throws.
	 */
	async readAll({ refused = (_name, error) => { throw error; } } = {}) {
		if (this.#directory === null) return [];
		const names = await readdir(this.#directory).catch((error) => { if (error.code === 'ENOENT') return []; throw error; });
		const records = [];
		for (const name of names) {
			if (!name.startsWith(`${this.#namespace}-`) || !name.endsWith('.json')) continue;
			let value = null, bytes;
			const file = join(this.#directory, name);
			try { bytes = await fileTurn(file, () => readFile(file)); }
			catch (error) { if (error.code !== 'ENOENT') refused(name, error); continue; }
			try { value = JSON.parse(bytes.toString('utf8')); } catch { /* unreadable: value stays null */ }
			records.push({ name, value, fingerprint: fingerprintOf(bytes) });
		}
		return records;
	}
	async #readRecord(agentId) {
		return (await this.#readRecordWithHash(agentId)).value;
	}
	async #readRecordWithHash(agentId) {
		try {
			const file = this.#path(agentId), bytes = await fileTurn(file, () => readFile(file));
			if (bytes.length > MAX_FILE_BYTES) throw new Error('MEMORY_FILE_TOO_LARGE');
			const value = JSON.parse(bytes.toString('utf8'));
			// No owner saves null: read as "nothing saved" it would hide a loss.
			if (value === null) throw new Error('EMPTY_RECORD');
			return { value, fingerprint: fingerprintOf(bytes) };
		} catch (error) { if (error.code === 'ENOENT') return { value: null, fingerprint: null }; throw error; }
	}
	/** sync false: a record its owner can do without is not forced out; after a power cut it may be missing or damaged. */
	write(agentId, value, { dirtyParts = null, sync = this.#sync } = {}) {
		if (this.#directory === null) return Promise.resolve();
		// Capture every owner record before yielding, preserving snapshot/ACK fences. When the caller names the mutated
		// partition keys and no prior write is in flight, skip re-serializing unchanged partitions already on disk.
		const skipClean = dirtyParts !== null && !this.#writes.has(agentId);
		const split = this.#partition?.split(value);
		const encoded = JSON.stringify(split?.manifest ?? value);
		// Taken from the same state as the bytes: worked out later, it could name a change those bytes do not hold.
		const mark = split ? fingerprintOf(JSON.stringify(split.settled)) : null;
		const parts = [];
		if (split) {
			for (const [key, part] of split.parts) {
				const partKey = this.#partitionKey(agentId, key);
				if (skipClean && !dirtyParts.has(key) && this.#persistedParts.has(partKey)) continue;
				parts.push([partKey, JSON.stringify(part)]);
			}
		}
		if ([encoded, ...parts.map(([, bytes]) => bytes)].some(bytes => Buffer.byteLength(bytes) > MAX_FILE_BYTES)) return Promise.reject(new Error('MEMORY_FILE_TOO_LARGE'));
		const previous = this.#writes.get(agentId) ?? Promise.resolve();
		const pending = previous.catch(() => {}).then(async () => {
			await mkdir(this.#directory, { recursive: true });
			for (const [key, bytes] of parts) {
				const fingerprint = fingerprintOf(bytes);
				if (this.#persistedParts.get(key) === fingerprint) continue;
				await this.#writeRecord(key, bytes, sync);
				this.#persistedParts.set(key, fingerprint);
			}
			// Publish new owners only after their files: a failure leaves the previous manifest intact, and existing owners are
			// independently atomic records.
			if (mark !== null && this.#persistedParts.get(agentId) === mark) { this.#skippedManifests.set(agentId, encoded); return; }
			this.#persistedParts.delete(agentId);
			this.#skippedManifests.delete(agentId);
			await this.#writeRecord(agentId, encoded, sync);
			if (mark !== null) this.#persistedParts.set(agentId, mark);
		});
		this.#writes.set(agentId, pending);
		return pending.finally(() => { if (this.#writes.get(agentId) === pending) this.#writes.delete(agentId); });
	}
	/** For an orderly stop: writes each manifest whose last save was skipped, so one lost or replaced during play is whole again. */
	async writeSkipped() {
		await Promise.all([...this.#skippedManifests].map(async ([agentId, encoded]) => {
			// A folder deleted since the last save stays deleted.
			await this.#writeRecord(agentId, encoded, this.#sync).catch((error) => { if (error.code !== 'ENOENT') throw error; });
			if (this.#skippedManifests.get(agentId) === encoded) this.#skippedManifests.delete(agentId);
		}));
	}
	#partitionKey(agentId, key) { return `part:${createHash('sha256').update(JSON.stringify([agentId, key])).digest('hex')}`; }
	#writeRecord(agentId, encoded, sync) {
		const target = this.#path(agentId);
		return fileTurn(target, async () => {
			const temporary = `${target}.${randomUUID()}.tmp`;
			try {
				const file = await open(temporary, 'wx', 0o600);
				try { await file.writeFile(encoded, 'utf8'); if (sync) await file.sync(); } finally { await file.close(); }
				await rename(temporary, target);
			} finally { await unlink(temporary).catch((error) => { if (error.code !== 'ENOENT') throw error; }); }
		});
	}
	#path(agentId) {
		if (typeof agentId !== 'string' || agentId.length === 0 || agentId.length > 256) throw new TypeError('agentId must be bounded text');
		return join(this.#directory, `${this.#namespace}-${createHash('sha256').update(agentId).digest('hex')}.json`);
	}
}

const FLUIDS = new Set(['minecraft:lava', 'minecraft:water']);
// The server's own bucket receipt for use_item (BucketUse): the cell the empty bucket's source-only ray met and the hand change.
const BUCKET_USE = /bucket ray met (minecraft:(?:lava|water)) source at (-?\d+),(-?\d+),(-?\d+) face [a-z]+ \([0-9.]+ m\); hand minecraft:bucket -> (minecraft:(?:lava|water))_bucket(?:;|$)/;

/**
 * The fluid source cell a successful empty-bucket use took, or null. interact_block counts only where memory already
 * holds that cell as a fluid; use_item names the cell and the hand change in its receipt, and both must agree.
 */
function bucketFill({ actionType, args, state, reasonCode, message }, scope) {
	if (state !== 'SUCCEEDED') return null;
	if (actionType === 'use_item' && reasonCode === 'USE_INPUT_CONFIRMED' && typeof message === 'string') {
		const met = BUCKET_USE.exec(message);
		return met && met[1] === met[5] ? { x: Number(met[2]), y: Number(met[3]), z: Number(met[4]) } : null;
	}
	if (actionType !== 'interact_block' || args?.expectedItemId !== 'minecraft:bucket' || ![args.x, args.y, args.z].every(Number.isSafeInteger)) return null;
	const key = `${args.x},${args.y},${args.z}`;
	const remembered = FLUIDS.has(scope.blocks.get(key)?.blockId)
		|| [...scope.search.sightings.values()].some((row) => row.kind === 'lava' && row.x === args.x && row.y === args.y && row.z === args.z);
	return remembered ? { x: args.x, y: args.y, z: args.z } : null;
}

/** Retains only observations and action failures, partitioned by world, dimension and height. */
export class ObservedMemoryStore {
	#agents = new Map(); #loads = new Map(); #loaded = new Set(); #epochs = new Map(); #lifecycles = new Map(); #disk; #maximumCells; #maximumBlocks; #maximumScopes; #staleAfterTicks; #blockedForTicks;
	constructor({ directory = null, onDamaged = null, maximumCells = 256, maximumBlocks = 1024, maximumScopes = 16, staleAfterTicks = 1200, blockedForTicks = 200, changesBytes = undefined } = {}) {
		for (const value of [maximumCells, maximumBlocks, maximumScopes, staleAfterTicks, blockedForTicks]) {
			if (!Number.isSafeInteger(value) || value < 1) throw new TypeError('memory bounds must be positive integers');
		}
		if (maximumCells > 2048 || maximumBlocks > 2048 || maximumScopes > 32) throw new TypeError('memory capacity exceeds the durable record budget');
		this.#disk = new SeenSave({ directory, onDamaged, changesBytes });
		this.#maximumCells = maximumCells; this.#maximumBlocks = maximumBlocks; this.#maximumScopes = maximumScopes;
		this.#staleAfterTicks = staleAfterTicks; this.#blockedForTicks = blockedForTicks;
	}
	load(agentId) {
		if (this.#loaded.has(agentId)) return Promise.resolve();
		if (this.#loads.has(agentId)) return this.#loads.get(agentId);
		const pending = this.#load(agentId, this.#epochs.get(agentId) ?? 0);
		this.#loads.set(agentId, pending);
		return pending.finally(() => { if (this.#loads.get(agentId) === pending) this.#loads.delete(agentId); });
	}
	async #load(agentId, epoch) {
		const { value: scopes } = await this.#disk.recover(agentId, (saved) => this.#restoreScopes(saved));
		if ((this.#epochs.get(agentId) ?? 0) !== epoch) return;
		if (scopes === null) { this.#loaded.add(agentId); return; }
		const live = this.#agents.get(agentId);
		if (live) for (const [key, scope] of live.scopes) {
			const previous = scopes.get(key);
			const merged = previous && scope.tick >= previous.tick ? {
				...scope, cells: new Map([...previous.cells, ...scope.cells]), blocks: new Map([...previous.blocks, ...scope.blocks]),
			} : scope;
			scopes.delete(key); scopes.set(key, merged);
		}
		trim(scopes, this.#maximumScopes);
		const agent = { scopes, current: live?.current ?? null };
		this.#bound(agent);
		this.#agents.set(agentId, agent);
		this.#loaded.add(agentId);
	}
	#restoreScopes(saved) {
		if (saved.version !== 1 || !Array.isArray(saved.scopes)) throw new Error('INVALID_OBSERVED_MEMORY');
		const scopes = new Map();
		for (const scope of saved.scopes.slice(-this.#maximumScopes)) {
			if (typeof scope.worldId !== 'string' || typeof scope.dimension !== 'string' || !Array.isArray(scope.cells) || !Array.isArray(scope.blocks) || !Number.isSafeInteger(scope.tick)) throw new Error('INVALID_OBSERVED_MEMORY');
			if (scope.worldId.startsWith('session:') || scope.dimension === UNKNOWN_DIMENSION) continue;
			const cells = new Map(scope.cells.filter(validCell).slice(-this.#maximumCells).map((cell) => [cell.key, projectCell(cell)]));
			const blocks = new Map(scope.blocks.filter(validBlock).slice(-this.#maximumBlocks).map((block) => [block.key, projectBlock(unpackTags(block, saved.tagSets))]));
			const search = restoreSearch(scope.search);
			// A saved surface that saved blocks disprove is dropped now, before those block records can be evicted.
			for (const block of blocks.values()) if (search.surfaceCells.size > 0) contradictSurface(search, block.key, block.blockId);
			scopes.set(scopeKey(scope.worldId, scope.dimension), { worldId: scope.worldId, dimension: scope.dimension, tick: scope.tick, position: observationPosition({ position: scope.position }), cells, blocks, items: new Map(), search });
		}
		return scopes;
	}
	async flush(agentId) {
		const epoch = this.#epochs.get(agentId) ?? 0;
		await this.load(agentId);
		if ((this.#epochs.get(agentId) ?? 0) !== epoch) return;
		const agent = this.#agents.get(agentId);
		// Drops may move or despawn while offline, so only durable block sightings are restored.
		const scopes = agent ? [...agent.scopes.values()].filter((scope) => !scope.worldId.startsWith('session:') && scope.dimension !== UNKNOWN_DIMENSION).map(({ items: _transientDrops, rayDisproofs: _sessionDisproofs, sampleWallMs: _sessionWall, ...scope }) => ({ ...scope, cells: [...scope.cells.values()], blocks: [...scope.blocks.values()], search: serializeSearch(scope.search) })) : [];
		return this.#disk.write(agentId, scopes, tagTable);
	}
	ingest(agentId, observation, { snapshot = true, admitted = false } = {}) {
		const worldId = observationWorldId(observation), dimension = observationDimension(observation);
		const agent = this.#agent(agentId);
		const key = scopeKey(worldId, dimension);
		let scope = agent.scopes.get(key);
		const tick = Number.isSafeInteger(observation?.world?.gameTime) && observation.world.gameTime >= 0 ? observation.world.gameTime : (scope?.tick ?? 0) + 1;
		const wall = Number.isFinite(observation?.observedAtEpochMs) ? observation.observedAtEpochMs : null;
		// `admitted`: the caller already ordered this sample by the producer's authoritative event sequence, so a lower tick can
		// only be a real rollback. Without that ordering, a lower tick with an older (or equal) wall time is a delayed sample.
		if (!admitted && scope && tick < scope.tick && wall !== null && Number.isFinite(scope.sampleWallMs) && wall <= scope.sampleWallMs) {
			return snapshot ? this.query(agentId, { worldId, dimension }) : undefined;
		}
		if (!scope || tick < scope.tick) scope = { worldId, dimension, tick, position: null, cells: new Map(), blocks: new Map(), items: new Map(), search: createSearch() };
		if (wall !== null && !(scope.sampleWallMs >= wall)) scope.sampleWallMs = wall;
		const previousTick = agent.current === key ? scope.tick : null;
		scope.tick = tick;
		if (!this.#lifecycles.has(agentId)) this.#lifecycles.set(agentId, new FactLifecycle());
		const change = this.#lifecycles.get(agentId).observe(observation);
		// Entering a scope (portal, world change, restart, or a sample without a dimension) continues no earlier motion in it,
		// nor does a body that died or respawned; coverage stays.
		if (agent.current !== key || invalidated('body', change)) scope.search.motion = null;
		agent.current = key;
		agent.scopes.delete(key); agent.scopes.set(key, scope);
		trim(agent.scopes, this.#maximumScopes);
		const position = observationPosition(observation);
		if (position !== null) {
			scope.position = position;
			this.#cell(scope, position, { visited: true });
		}
		const evidence = directBlockEvidence(observation);
		for (const block of evidence.values()) {
			if (block.via !== 'row') continue;
			const key = `${block.x},${block.y},${block.z}`;
			const previous = scope.blocks.get(key);
			// A row reporting an older observation than the stored one cannot replace it; a newer row stores its own time.
			const clock = evidenceClock(block, observation);
			if (previous && !freshEvidence({ lastSeenTick: previous.lastSeenTick, observedAtEpochMs: previous.seenAtEpochMs }, clock)) continue;
			// A crosshair disproof removed the block but keeps its clock: an older row cannot bring it back.
			const disproved = scope.rayDisproofs?.get(key);
			if (!previous && disproved && !freshEvidence(disproved, clock)) continue;
			scope.rayDisproofs?.delete(key);
			const rowTick = Number.isSafeInteger(block.lastSeenTick) && block.lastSeenTick <= tick ? block.lastSeenTick : tick;
			const rowEpoch = Number.isFinite(block.observedAtEpochMs) ? block.observedAtEpochMs : observation.observedAtEpochMs;
			const sameBlock = previous?.blockId === block.blockId;
			// Landmark/container summaries can omit properties; absence is not a state change.
			const blockState = block.blockState ?? (sameBlock ? previous.blockState : undefined);
			const blockStateObservedTick = block.blockState !== undefined ? rowTick : previous?.blockStateObservedTick ?? previous?.lastSeenTick;
			const changed = previous !== undefined && (!sameBlock || previous.blockState !== undefined && block.blockState !== undefined && previous.blockState !== block.blockState);
			this.#cell(scope, block, { seen: true, changed });
			// Checked when a block's identity is new or changed: its record can be evicted long before the sector's surface.
			if (!sameBlock && scope.search.surfaceCells.size > 0) contradictSurface(scope.search, key, block.blockId);
			scope.blocks.delete(key);
			scope.blocks.set(key, { key, x: block.x, y: block.y, z: block.z, blockId: block.blockId, ...(block.tags ? { tags: block.tags } : sameBlock && previous.tags ? { tags: previous.tags } : {}),
				...(block.fullCube !== undefined ? { fullCube: block.fullCube } : sameBlock && !changed && previous.fullCube !== undefined ? { fullCube: previous.fullCube } : {}),
				...(Number.isFinite(rowEpoch) ? { seenAtEpochMs: rowEpoch } : {}), ...(blockState ? { blockState, blockStateObservedTick } : {}), firstSeenTick: Math.min(previous?.firstSeenTick ?? rowTick, rowTick), lastSeenTick: rowTick });
		}
		// A tunnel can break the ore the player then stands inside. Withdraw it without inventing an air row.
		const feet = occupiedOreCell(observation, evidence);
		const ore = feet === null ? null : scope.blocks.get(feet);
		if (ore && SOLID_ORE.test(ore.blockId)
			&& newerEvidence({ lastSeenTick: ore.lastSeenTick, observedAtEpochMs: ore.seenAtEpochMs }, evidenceClock(null, observation))) {
			evidence.set(feet, { via: 'feet', blockId: 'unknown' });
		}
		// The rows were stored above. A crosshair hit or an occupied ore cell can only disprove.
		for (const [key, hit] of evidence) {
			const block = hit.via === 'ray' ? scope.blocks.get(key) : undefined;
			const contradicted = block && block.lastSeenTick !== tick && block.blockId !== hit.blockId
				&& freshEvidence({ lastSeenTick: block.lastSeenTick, observedAtEpochMs: block.seenAtEpochMs }, evidenceClock(hit, observation));
			if (hit.via === 'feet' || contradicted) {
				scope.blocks.delete(key);
				// Session-only and bounded: enough to order delayed rows against this disproof.
				scope.rayDisproofs ??= new Map();
				scope.rayDisproofs.delete(key);
				scope.rayDisproofs.set(key, evidenceClock(hit, observation));
				trim(scope.rayDisproofs, MAX_RAY_DISPROOFS);
				if (hit.via !== 'feet' || !scope.search.surfaceCells.get(key)?.above) contradictSurface(scope.search, key, 'unknown');
			}
		}
		trim(scope.blocks, this.#maximumBlocks);
		const currentItems = observedItems(observation);
		for (const id of mergedItemSightings(scope.items, currentItems, observation, previousTick)) scope.items.delete(id);
		for (const item of currentItems) {
			scope.items.delete(item.stableId);
			scope.items.set(item.stableId, { ...item, lastSeenTick: tick,
				...(Number.isFinite(observation.observedAtEpochMs) ? { seenAtEpochMs: observation.observedAtEpochMs } : {}) });
		}
		trim(scope.items, MAX_REMEMBERED_ITEMS);
		// This sample's direct evidence (rows and the crosshair's hit, at their own ticks) unless the remembered row is
		// newer: a stale row in this sample must not outrank the later observation that withdrew a sighting.
		const sightingAt = (x, y, z) => {
			const block = evidence.get(`${x},${y},${z}`), stored = scope.blocks.get(`${x},${y},${z}`);
			if (block === undefined) return stored;
			if (stored !== undefined && !freshEvidence({ lastSeenTick: stored.lastSeenTick, observedAtEpochMs: stored.seenAtEpochMs }, evidenceClock(block, observation))) return stored;
			return { blockId: block.blockId, lastSeenTick: Number.isSafeInteger(block.lastSeenTick) && block.lastSeenTick <= tick ? block.lastSeenTick : tick };
		};
		if (position !== null) {
			// After this sample's blocks, so a block it shows above a seen top already counts.
			const sample = observeSearch(scope.search, observation, position, tick, blockLookup(scope), sightingAt);
			if (agent.travel?.scope === key) advanceTravel(agent.travel.measure, sample);
		} else recordSightings(scope.search, observation?.sighted && typeof observation.sighted === 'object' ? observation.sighted : {}, tick, sightingAt, seenWith(observation));
		// A vein can have a sighting without a local block row. Retire the exact sighting too.
		if (feet !== null && !ore) for (const row of scope.search.sightings.values()) {
			if (row.kind === 'vein' && SOLID_ORE.test(row.what) && `${row.x},${row.y},${row.z}` === feet) {
				evidence.set(feet, { via: 'feet', blockId: 'unknown' });
				break;
			}
		}
		// After this sample's sightings are recorded: a vein, lava pool or point of interest whose own block a row now
		// shows as something else is gone, even if a cached row in the same sample still names it.
		if (scope.search.sightings.size > 0 && evidence.size > 0) contradictSightings(scope.search, (x, y, z) => {
			const block = evidence.get(`${x},${y},${z}`);
			if (block === undefined) return undefined;
			return { blockId: block.blockId, tick: Number.isSafeInteger(block.lastSeenTick) && block.lastSeenTick <= tick ? block.lastSeenTick : tick };
		});
		this.#bound(agent);
		// Observation-only callers can skip copying every retained cell and block.
		if (snapshot) return this.query(agentId, { worldId, dimension });
	}
	/** Compact past sightings for the current goal, distinct from current perception. */
	recentlySeen(agentId, observation, record = {}, vocabulary = null) {
		if (observation?.ready === false || observation?.death || deadSample(observation)) return null;
		const scope = this.#agents.get(agentId)?.scopes.get(scopeKey(observationWorldId(observation), observationDimension(observation)));
		if (!scope) return null;
		const tick = observation?.world?.gameTime ?? scope.tick;
		const relevant = resourceFilter(record, vocabulary);
		const currentBlocks = observedBlocks(observation);
		const visibleBlocks = new Set(currentBlocks.map(row => `${row.x},${row.y},${row.z}`));
		const visibleItems = new Set(observedItems(observation).map(row => row.stableId));
		const candidates = [];
		for (const [kind, values] of [['blocks', scope.blocks], ['items', scope.items]]) {
			for (const row of values.values()) {
				const item = kind === 'items';
				// The age check is the cheap one and drops most rows, so it comes first.
				const ageS = seenAge(row, observation, tick);
				if (ageS === null || (item ? visibleItems : visibleBlocks).has(item ? row.stableId : row.key) || !relevant(row, item)) continue;
				candidates.push({ kind, tick: row.lastSeenTick, row: {
					...(item ? { stableId: row.stableId, itemId: row.itemId, count: row.count } : { blockId: row.blockId }),
					x: item ? Math.round(row.x * 10) / 10 : row.x, y: item ? Math.round(row.y * 10) / 10 : row.y, z: item ? Math.round(row.z * 10) / 10 : row.z, src: `seen ${ageText(ageS)}`,
				} });
			}
		}
		candidates.sort((a, b) => b.tick - a.tick || a.kind.localeCompare(b.kind));
		// Each row's src says it is a sighting and how old; it may have changed since.
		const result = {};
		let count = 0;
		const blockIds = new Set();
		for (const { kind, row } of candidates) {
			if (kind === 'blocks' && blockIds.has(row.blockId)) continue;
			const rows = result[kind] ?? [];
			if (Buffer.byteLength(JSON.stringify({ ...result, [kind]: [...rows, row] })) > RECENT_BYTES) continue;
			result[kind] = [...rows, row];
			if (kind === 'blocks') blockIds.add(row.blockId);
			if (++count >= RECENT_ROWS) break;
		}
		return count === 0 ? null : result;
	}
	/** An action the player attempted can disprove the target without revealing any new world state. */
	recordResourceResult(agentId, observation, { actionType, arguments: args, state, reasonCode, message = null, observedAtEpochMs = null }) {
		const scope = this.#agents.get(agentId)?.scopes.get(scopeKey(observationWorldId(observation), observationDimension(observation)));
		if (!scope) return;
		const filled = bucketFill({ actionType, args, state, reasonCode, message }, scope);
		if (filled !== null) {
			// The bucket took this source: a remembered fluid block or lava sighting there is gone, and a delayed row older
			// than this receipt cannot bring it back.
			const key = `${filled.x},${filled.y},${filled.z}`;
			if (FLUIDS.has(scope.blocks.get(key)?.blockId)) scope.blocks.delete(key);
			scope.rayDisproofs ??= new Map();
			scope.rayDisproofs.delete(key);
			scope.rayDisproofs.set(key, evidenceClock(Number.isFinite(observedAtEpochMs) ? { observedAtEpochMs } : {}, observation));
			trim(scope.rayDisproofs, MAX_RAY_DISPROOFS);
			contradictSightings(scope.search, (x, y, z) => x === filled.x && y === filled.y && z === filled.z ? { blockId: 'minecraft:air', tick: scope.tick } : undefined);
		}
		if (actionType === 'pick_up_item' && (state === 'SUCCEEDED' && ['ITEM_PICKED_UP', 'ITEM_ALREADY_PICKED_UP'].includes(reasonCode) || ['ITEM_NOT_FOUND', 'ITEM_UNAVAILABLE'].includes(reasonCode))) {
			scope.items.delete(args?.targetSelector);
		}
		// Its own placements are not discoveries: built clusters of them are never sightings.
		if (actionType === 'place_block' && state === 'SUCCEEDED' && reasonCode === 'BLOCK_PLACED' && args) recordPlacement(scope.search, { x: args.x, y: args.y, z: args.z, blockId: args.itemId });
		if (actionType === 'break_block' && state === 'SUCCEEDED' && reasonCode === 'BLOCK_BROKEN' && args) {
			recordPlacement(scope.search, args, false);
			const key = `${args.x},${args.y},${args.z}`;
			scope.blocks.delete(key);
			contradictSurface(scope.search, key, 'minecraft:air');
			contradictSightings(scope.search, (x, y, z) => x === args.x && y === args.y && z === args.z ? { blockId: 'minecraft:air', tick: scope.tick } : undefined);
		}
		// A mined vein is gone: its start cell, and when the receipt says no seen block of it is left, the same ore beside
		// it. Air is never a sampled row, so nothing else withdraws it.
		if (actionType === 'mine_vein' && state === 'SUCCEEDED' && reasonCode === 'VEIN_MINED' && args && [args.x, args.y, args.z].every(Number.isSafeInteger)) {
			const named = /mined: \d+ (minecraft:[a-z0-9_]+)/.exec(String(message ?? ''))?.[1];
			const ore = named ?? scope.blocks.get(`${args.x},${args.y},${args.z}`)?.blockId;
			const reach = /no seen block of it is left/.test(String(message ?? '')) ? 2 : 0;
			const gone = (x, y, z) => Math.max(Math.abs(x - args.x), Math.abs(y - args.y), Math.abs(z - args.z)) <= reach;
			const same = (what) => typeof what === 'string' && typeof ore === 'string' && what.replace(':deepslate_', ':') === ore.replace(':deepslate_', ':');
			for (const [key, block] of [...scope.blocks]) {
				if ((key === `${args.x},${args.y},${args.z}` || same(block.blockId)) && gone(block.x, block.y, block.z)) { scope.blocks.delete(key); contradictSurface(scope.search, key, 'minecraft:air'); }
			}
			const cells = new Set([`${args.x},${args.y},${args.z}`]);
			for (const row of scope.search.sightings.values()) if (row.kind === 'vein' && same(row.what) && gone(row.x, row.y, row.z)) cells.add(`${row.x},${row.y},${row.z}`);
			contradictSightings(scope.search, (x, y, z) => cells.has(`${x},${y},${z}`) ? { blockId: 'minecraft:air', tick: scope.tick } : undefined);
		}
	}
	markBlocked(agentId, { worldId, dimension, x, y, z, tick, reasonCode = 'PATH_BLOCKED' }) {
		const agent = this.#agents.get(agentId);
		const scope = agent?.scopes.get(scopeKey(worldId, dimension));
		if (!scope || ![x, y, z].every(Number.isFinite)) return;
		const cell = this.#cell(scope, { x, y, z }, {});
		cell.blockedAtTick = Number.isSafeInteger(tick) ? tick : scope.tick;
		cell.blockedUntilTick = cell.blockedAtTick + this.#blockedForTicks;
		cell.reasonCode = String(reasonCode).slice(0, 128);
		this.#bound(agent);
	}
	query(agentId, { worldId, dimension, nowTick, blockId = null, limit = 1024 } = {}) {
		if (nowTick !== undefined && (!Number.isSafeInteger(nowTick) || nowTick < 0)) throw new TypeError('nowTick must be a nonnegative integer');
		if (!Number.isSafeInteger(limit) || limit < 0) throw new TypeError('limit must be a nonnegative integer');
		const agent = this.#agents.get(agentId);
		const current = agent?.scopes.get(agent.current);
		worldId ??= current?.worldId ?? SESSION_WORLD;
		dimension ??= current?.dimension ?? UNKNOWN_DIMENSION;
		const scope = agent?.scopes.get(scopeKey(worldId, dimension));
		const tick = nowTick ?? scope?.tick ?? 0;
		const cells = scope ? [...scope.cells.values()].map((cell) => ({ ...cell, blocked: (cell.blockedUntilTick ?? -1) > tick, stale: tick - cell.lastObservedTick > this.#staleAfterTicks })) : [];
		const blocks = scope && limit > 0 ? [...scope.blocks.values()].filter((block) => blockId === null || block.blockId === blockId).slice(-Math.min(limit, this.#maximumBlocks)).map((block) => {
			const value = { ...block, stale: tick - block.lastSeenTick > this.#staleAfterTicks };
			// Identity-only sightings cannot make old door/container properties current again.
			if (tick - (block.blockStateObservedTick ?? block.lastSeenTick) > this.#staleAfterTicks) delete value.blockState;
			return value;
		}) : [];
		return { worldId, dimension, tick, position: scope?.position ? { ...scope.position } : null, cells, blocks, knownCells: cells.length, seenCells: cells.filter((cell) => cell.seen).length, visitedCells: cells.filter((cell) => cell.visited).length, blockedCells: cells.filter((cell) => cell.blocked).length };
	}
	/** The coverage record of one scope, or null; callers must not mutate it. */
	search(agentId, { worldId, dimension } = {}) {
		const agent = this.#agents.get(agentId);
		const current = agent?.scopes.get(agent.current);
		return agent?.scopes.get(scopeKey(worldId ?? current?.worldId, dimension ?? current?.dimension))?.search ?? null;
	}
	/**
	 * Remembered sources in the observation's world and dimension: every kept sighting, remembered blocks whose id
	 * matches blockPattern, and where the player recently stood (trail). Rows are copies; they may have changed since.
	 */
	knownSources(agentId, observation, blockPattern = null) {
		const scope = this.#agents.get(agentId)?.scopes.get(scopeKey(observationWorldId(observation), observationDimension(observation)));
		if (!scope) return null;
		const blocks = [];
		if (blockPattern instanceof RegExp) for (const block of scope.blocks.values()) if (blockPattern.test(block.blockId)) blocks.push({ blockId: block.blockId, x: block.x, y: block.y, z: block.z, ...(block.blockState ? { blockState: block.blockState } : {}), tick: block.lastSeenTick });
		return { sightings: [...scope.search.sightings.values()].map((row) => ({ ...row })), blocks, placed: [...scope.search.placed.values()],
			trail: [...scope.search.trail.values()].map(({ x, z }) => ({ x, z })), tick: scope.tick };
	}
	ownPlacements(agentId, observation) {
		const scope = this.#agents.get(agentId)?.scopes.get(scopeKey(observationWorldId(observation), observationDimension(observation)));
		return scope ? [...scope.search.placed.values()] : [];
	}
	/** Observed footing of one scope, with surfaces later seen changed or covered left out. */
	footings(agentId, { worldId, dimension } = {}) {
		const agent = this.#agents.get(agentId);
		const current = agent?.scopes.get(agent.current);
		const scope = agent?.scopes.get(scopeKey(worldId ?? current?.worldId, dimension ?? current?.dimension));
		return scope ? footings(scope.search, blockLookup(scope)) : [];
	}
	recordSurvey(agentId, observation, { attempt = null, survey = null } = {}) {
		const agent = this.#agents.get(agentId);
		const scope = agent?.scopes.get(scopeKey(observationWorldId(observation), observationDimension(observation)));
		if (!scope) return;
		if (attempt !== null) recordLook(scope.search, { ...attempt, tick: Number.isSafeInteger(attempt.tick) ? attempt.tick : scope.tick });
		if (survey && typeof survey === 'object') recordSightings(scope.search, survey, scope.tick, blockLookup(scope), { dimension: observationDimension(observation) });
	}
	beginTravel(agentId) {
		const agent = this.#agents.get(agentId);
		if (!agent) return;
		const scope = agent.scopes.get(agent.current);
		const measure = scope ? startTravel(scope.search) : null;
		agent.travel = measure === null ? null : { scope: agent.current, measure };
	}
	/**
	 * Feet displacement and sampled ground changes since beginTravel, folding in the terminal sample once; null after a
	 * death, teleport or scope change.
	 */
	endTravel(agentId, terminal = null) {
		const agent = this.#agents.get(agentId);
		const travel = agent?.travel;
		if (agent) agent.travel = null;
		if (!travel || agent.current !== travel.scope) return null;
		const scope = agent.scopes.get(travel.scope);
		if (!scope) return null;
		// Action results carry only position and worldTick; a full sample also names its world and dimension.
		if (terminal?.world !== undefined && (observationWorldId(terminal) !== scope.worldId || observationDimension(terminal) !== scope.dimension)) return null;
		const position = terminal === null ? null : observationPosition(terminal);
		const gameTime = terminal?.worldTick ?? terminal?.world?.gameTime;
		return finishTravel(travel.measure, scope.search, position === null ? null : { observation: terminal, position, tick: Number.isSafeInteger(gameTime) ? gameTime : null });
	}
	clear(agentId) {
		for (const id of agentId === undefined ? new Set([...this.#agents.keys(), ...this.#loads.keys(), ...this.#loaded]) : [agentId]) {
			this.#agents.delete(id); this.#loaded.delete(id); this.#loads.delete(id); this.#lifecycles.delete(id); this.#disk.forget(id);
			this.#epochs.set(id, (this.#epochs.get(id) ?? 0) + 1);
		}
	}
	#bound(agent) {
		for (const [field, maximum] of [['cells', this.#maximumCells], ['blocks', this.#maximumBlocks], ['items', MAX_REMEMBERED_ITEMS]]) {
			let excess = [...agent.scopes.values()].reduce((sum, scope) => sum + scope[field].size, 0) - maximum;
			for (const scope of agent.scopes.values()) {
				while (excess > 0 && scope[field].size > 0) { scope[field].delete(scope[field].keys().next().value); excess--; }
				if (excess <= 0) break;
			}
		}
	}
	#agent(agentId) {
		let agent = this.#agents.get(agentId);
		if (!agent) { agent = { scopes: new Map(), current: null }; this.#agents.set(agentId, agent); }
		return agent;
	}
	#cell(scope, position, { seen = false, visited = false, changed = false }) {
		const key = spatialCellKey(position.x, position.y, position.z);
		const cell = scope.cells.get(key) ?? { key, seen: false, visited: false, firstObservedTick: scope.tick };
		cell.seen ||= seen; cell.visited ||= visited;
		cell.lastObservedTick = scope.tick;
		if (seen) cell.lastSeenTick = scope.tick;
		if (visited) cell.lastVisitedTick = scope.tick;
		if (visited || changed) { delete cell.blockedAtTick; delete cell.blockedUntilTick; delete cell.reasonCode; }
		scope.cells.delete(key); scope.cells.set(key, cell); trim(scope.cells, this.#maximumCells);
		return cell;
	}
}

function blockLookup(scope) {
	return (x, y, z) => scope.blocks.get(`${x},${y},${z}`);
}

function scopeKey(worldId, dimension) { return JSON.stringify([worldId, dimension]); }
function trim(map, maximum) { while (map.size > maximum) map.delete(map.keys().next().value); }
function validCell(cell) { return cell && typeof cell.key === 'string' && /^-?\d+,-?\d+,-?\d+$/.test(cell.key) && Number.isSafeInteger(cell.lastObservedTick) && typeof cell.seen === 'boolean' && typeof cell.visited === 'boolean'; }
function validBlock(block) { return block && typeof block.key === 'string' && [block.x, block.y, block.z].every(Number.isFinite) && typeof block.blockId === 'string' && block.blockId.length <= 256 && Number.isSafeInteger(block.lastSeenTick); }
function projectCell(cell) {
	return Object.fromEntries(['key', 'seen', 'visited', 'firstObservedTick', 'lastObservedTick', 'lastSeenTick', 'lastVisitedTick', 'blockedAtTick', 'blockedUntilTick', 'reasonCode'].filter((field) => cell[field] !== undefined).map((field) => [field, cell[field]]));
}
/**
 * Blocks of one kind share one tag list, and the lists were three quarters of a file that is written after every action.
 * On disk each list is saved once in tagSets and a block names its place there; files from before hold the lists themselves.
 */
function tagTable() {
	const sets = [], byBlock = new Map();
	const pack = (block) => {
		if (!Array.isArray(block.tags)) return block;
		let known = byBlock.get(block.blockId);
		if (known === undefined) { known = []; byBlock.set(block.blockId, known); }
		let at = known.find((index) => sets[index] === block.tags || sets[index].length === block.tags.length && sets[index].every((tag, i) => tag === block.tags[i]));
		if (at === undefined) { at = sets.push(block.tags) - 1; known.push(at); }
		return { ...block, tags: at };
	};
	return { sets, pack };
}
const unpackTags = (block, sets) => Number.isSafeInteger(block.tags) ? { ...block, tags: sets?.[block.tags] } : block;
function projectBlock(block) {
	return { key: block.key, x: block.x, y: block.y, z: block.z, blockId: block.blockId, ...(typeof block.fullCube === 'boolean' ? { fullCube: block.fullCube } : {}), ...(Array.isArray(block.tags) ? { tags: block.tags.filter(tag => typeof tag === 'string').slice(0, 32) } : {}), ...(Number.isFinite(block.seenAtEpochMs) ? { seenAtEpochMs: block.seenAtEpochMs } : {}), ...(typeof block.blockState === 'string' ? { blockState: block.blockState.slice(0, 1024), blockStateObservedTick: Number.isSafeInteger(block.blockStateObservedTick) && block.blockStateObservedTick >= 0 && block.blockStateObservedTick <= block.lastSeenTick ? block.blockStateObservedTick : block.lastSeenTick } : {}), firstSeenTick: block.firstSeenTick, lastSeenTick: block.lastSeenTick };
}
