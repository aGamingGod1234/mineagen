import { randomUUID } from 'node:crypto';
import { types as nodeTypes } from 'node:util';
import { ModelNotebook } from './model-notebook.mjs';
import { TaskMemoryStore } from './task-memory-store.mjs';
import { normalizeMinecraftToolCall } from './native-minecraft-tools.mjs';
import { validateAction } from './schema.mjs';
import { defaultServiceTier } from './constants.mjs';
import { LESSON_SRC_PREFIX } from './experience-lessons.mjs';

const TERMINAL_STATES = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT']);
const AUTHOR_FIELDS = ['provider', 'model', 'reasoningEffort', 'serviceTier'];
const AUTHOR_IDS = ['programId', 'sourceStepId', 'turnId', 'callId'];

export class RuntimeMemoryContext {
	#notebook; #sessionId; #contexts = new Map(); #dispatches = new Map(); #onReceipt;
	#tasks; #taskPending = new Map(); #taskContexts = new Map();
	#lookupScopes = new Map();
	#recoveryDeaths = new Map();
	// Lessons carried from earlier games and this game's own death and failure review (experience-runtime.mjs); null when off.
	#experience;
	// Per agent: the review lessons in the last model-turn summary, until the built input confirms which reached the model.
	#pendingShown = new Map();
	constructor({ notebook = new ModelNotebook(), taskMemory = new TaskMemoryStore(), sessionId = randomUUID(), onReceipt = null, experience = null } = {}) {
		for (const method of ['writeNote', 'query', 'recordDispatch', 'recordUnknown', 'recordReceipt', 'findReceipt']) {
			if (typeof notebook?.[method] !== 'function') throw new TypeError(`notebook.${method} is required`);
		}
		this.#notebook = notebook;
		if (onReceipt !== null && typeof onReceipt !== 'function') throw new TypeError('onReceipt must be a function');
		this.#onReceipt = onReceipt;
		for (const method of ['observe', 'summary', 'query', 'remember', 'flush']) if (typeof taskMemory?.[method] !== 'function') throw new TypeError(`taskMemory.${method} is required`);
		this.#tasks = taskMemory;
		this.#sessionId = boundedText(sessionId, 'sessionId', 128);
		for (const method of ['observe', 'noteDispatch', 'noteProgress', 'noteResult', 'lessonsFor', 'markShown', 'flush']) if (experience !== null && typeof experience?.[method] !== 'function') throw new TypeError(`experience.${method} is required`);
		this.#experience = experience;
	}
	/** Summary options with this agent's matching lessons; without experience, exactly today's options. */
	async #summaryOptions(agentId, recoveryDeath) {
		if (this.#experience === null) return { recoveryDeath };
		const { entries } = await this.#experience.lessonsFor(agentId);
		return { recoveryDeath, extraLessons: entries };
	}
	/** A body progress event: the dispatched action has started, so the death review may attribute a death to it. */
	noteProgress(agentId, { actionId } = {}) { this.#experience?.noteProgress(agentId, { actionId }); }
	/** An action sent outside recordDispatch (native tools journal straight to the notebook) still reaches the review. */
	noteDispatch(agentId, { actionId, actionType, arguments: args } = {}) { this.#experience?.noteDispatch(agentId, { actionId, actionType, arguments: args }); }
	/**
	 * Counts as shown the pending review lessons whose text is in this model input, once it is built and about to be
	 * delivered. A lesson trimmed from the summary, cut from an excerpt or left in a discarded steer is not counted.
	 */
	confirmShown(agentId, input) {
		const pending = this.#pendingShown.get(agentId);
		this.#pendingShown.delete(agentId);
		if (this.#experience === null || !pending || typeof input !== 'string') return;
		const ids = pending.filter(({ summary }) => input.includes(JSON.stringify(summary).slice(1, -1))).map(({ id }) => id);
		if (ids.length) this.#experience.markShown(agentId, ids);
	}
	/** A live terminal result, before its receipt is persisted; the later persisted copy counts once (deduplicated by action id). */
	noteLiveResult(agentId, { actionId, actionType, state, reasonCode, executionStarted, observedAtEpochMs } = {}) {
		if (this.#experience === null || !TERMINAL_STATES.has(state) || typeof actionId !== 'string') return;
		const context = this.#contexts.get(agentId);
		void this.#experience.noteResult(agentId, { actionId, actionType, state, reasonCode, executionStarted, dimension: context?.dimension, worldId: context?.worldId },
			Number.isFinite(observedAtEpochMs) ? observedAtEpochMs : undefined);
	}
	get notebook() { return this.#notebook; }
	get sessionId() { return this.#sessionId; }

	// `owned` promises the observation is an immutable snapshot nobody else will change, so it is not copied again.
	observe(record, observation, { owned = false, recoveryDeath = null } = {}) {
		const { agentId, goalRevision } = recordIdentity(record);
		const source = ownRecord(observation, 'observation');
		const world = source.world === undefined ? {} : ownRecord(source.world, 'observation.world');
		const previous = this.#contexts.get(agentId);
		const suppliedWorld = world.worldId ?? source.worldId;
		const worldId = suppliedWorld === undefined
			? previous?.worldId ?? `session:${this.#sessionId}`
			: boundedText(suppliedWorld, 'worldId', 256);
		const dimension = world.dimension ?? world.dimensionId ?? source.dimension ?? source.death?.dimensionId ?? (previous?.worldId === worldId ? previous.dimension : undefined);
		const context = { goalRevision, worldId,
			...(typeof dimension === 'string' ? { dimension: boundedText(dimension, 'dimension', 128) } : {}),
			...(Number.isSafeInteger(source.worldTick) && source.worldTick >= 0 ? { tick: source.worldTick } : {}),
		};
		if (previous?.goalRevision !== goalRevision || previous?.worldId !== worldId || previous?.dimension !== context.dimension) this.#lookupScopes.set(agentId, {});
		this.#contexts.set(agentId, context);
		this.#recoveryDeaths.set(agentId, recoveryDeath);
		// A death-only observation keeps the death's own time; one with no time at all leaves the review on its own clock,
		// so a replayed recording never jumps to today.
		const reviewed = this.#experience?.observe(agentId, worldId, source, Number.isFinite(source.observedAtEpochMs) ? source.observedAtEpochMs
			: Number.isFinite(source.death?.diedAtEpochMs) ? source.death.diedAtEpochMs : undefined);
		if (!worldId.startsWith('session:') && context.dimension !== undefined) {
			const scope = { agentId, ...context };
			const picked = pick(source, ['world', 'worldTick', 'observedAtEpochMs', 'position', 'player', 'ready', 'death', 'inventory', 'lastLiveInventory', 'blocks', 'landmarks', 'nearbyContainers', 'interaction', 'continuity']);
			const snapshot = owned ? picked : cloneSnapshot(picked);
			const pending = Promise.resolve(this.#taskPending.get(agentId)).catch(() => {}).then(async () => {
				await this.#tasks.observe(scope, snapshot);
				await reviewed;
				if (this.#taskPending.get(agentId) === pending) {
					this.#taskContexts.set(agentId, await this.#tasks.summary(scope, await this.#summaryOptions(agentId, recoveryDeath)));
				}
			});
			this.#taskPending.set(agentId, pending);
			pending.catch(() => {}); // taskContext/flush surface failures; observation delivery stays synchronous.
		}
		return { ...context };
	}
	peekTaskContext(record) {
		const context = this.#contexts.get(record.agentId), summary = this.#taskContexts.get(record.agentId);
		return summary?.worldId === context?.worldId && summary?.dimension === context?.dimension ? structuredClone(summary) : null;
	}
	/** The summary for a model turn; its surviving review lessons wait for confirmShown with the built input. */
	async taskContext(record) { return this.#refreshTaskContext(record, true); }
	async #refreshTaskContext(record, countShown) {
		await this.#taskPending.get(record.agentId);
		const context = this.#contexts.get(record.agentId);
		if (context?.goalRevision !== record.goalRevision || !context?.dimension || context.worldId.startsWith('session:')) return null;
		const ranked = this.#experience === null ? null : await this.#experience.lessonsFor(record.agentId);
		const summary = await this.#tasks.summary({ agentId: record.agentId, ...context }, ranked === null ? { recoveryDeath: this.#recoveryDeaths.get(record.agentId) }
			: { recoveryDeath: this.#recoveryDeaths.get(record.agentId), extraLessons: ranked.entries });
		// The trim drops lessons from the front and they are passed worst first, so the survivors are the best ones.
		if (ranked !== null && countShown) {
			const survivors = summary.lessons.filter((lesson) => typeof lesson?.src === 'string' && lesson.src.startsWith(LESSON_SRC_PREFIX));
			// survivors are worst first; ranked.ids best first.
			this.#pendingShown.set(record.agentId, survivors.map((lesson, index) => ({ id: ranked.ids[survivors.length - 1 - index], summary: lesson.summary })));
		}
		this.#taskContexts.set(record.agentId, summary);
		return summary;
	}
	async flush() { await Promise.all(this.#taskPending.values()); await this.#tasks.flush(); await this.#experience?.flush(); }
	worldId(record) {
		const { agentId, goalRevision } = recordIdentity(record);
		const context = this.#contexts.get(agentId);
		return context?.goalRevision === goalRevision ? context.worldId : null;
	}
	forget(agentId) { this.#contexts.delete(boundedText(agentId, 'agentId', 256)); this.#taskContexts.delete(agentId); this.#lookupScopes.delete(agentId); this.#recoveryDeaths.delete(agentId); }
	unresolved(record, page = {}) { return this.execute(record, { operation: 'query', arguments: { ...ownRecord(page, 'memory page'), kind: 'unresolved' } }); }

	async execute(record, request) {
		const { agentId, goalRevision } = recordIdentity(record);
		const worldId = this.worldId(record);
		if (worldId === null) throw codedError('WORLD_ID_REQUIRED', 'Observe the current agent world before accessing memory');
		const source = ownRecord(request, 'memory request');
		if (source.operation === 'task') {
			await this.#taskPending.get(agentId);
			const scope = { agentId, ...this.#contexts.get(agentId) };
			if (scope.goalRevision !== goalRevision || scope.worldId !== worldId) throw codedError('STALE_GOAL', 'Task memory request belongs to an obsolete goal or world');
			if (!scope.dimension || worldId.startsWith('session:')) throw codedError('WORLD_ID_REQUIRED', 'Task memory requires an observed persistent world and dimension');
			const tool = normalizeMinecraftToolCall('taskMemory', source.arguments);
			if (tool.operation === 'query') return { state: 'SUCCEEDED', reasonCode: 'TASK_MEMORY_QUERIED', ...await this.#tasks.query(scope, tool.query) };
			const entry = await this.#tasks.remember(scope, tool.entry);
			// A cache refresh: nothing reaches the model here, so no lesson counts as shown.
			await this.#refreshTaskContext(record, false);
			return { state: 'SUCCEEDED', reasonCode: 'TASK_MEMORY_WRITTEN', entry };
		}
		if (!['write', 'query', 'find_note'].includes(source.operation)) throw codedError('INVALID_MEMORY_OPERATION', 'Memory operation must be write, query, or find_note');
		const normalized = normalizeMinecraftToolCall(source.operation === 'write' ? 'notebook' : 'queryMemory', source.arguments);
		if (source.operation === 'find_note') {
			// Internal exact lookup uses query-shaped arguments for legacy adapters.
			// Identity comes only from the observed context, never request arguments.
			const key = boundedText(normalized.text, 'key', 128);
			if (normalized.memoryKind !== 'notes') throw codedError('INVALID_MEMORY_OPERATION', 'Exact lookup requires notes');
			const scope = this.#lookupScopes.get(agentId);
			const check = () => {
				if (record.goalRevision !== goalRevision || this.#lookupScopes.get(agentId) !== scope) throw codedError('STALE_GOAL', 'Note lookup belongs to an obsolete goal or world');
			};
			let note;
			if (typeof this.#notebook.findNote === 'function') {
				note = await this.#notebook.findNote(agentId, { worldId, key });
				check();
			} else {
				let offset = 0;
				for (;;) {
					const page = await this.#notebook.query(agentId, { worldId, kind: 'notes', text: key, offset, limit: 64 });
					check();
					note = page.entries?.find(entry => entry.key === key && (entry.worldId === undefined || entry.worldId === worldId));
					if (note || !Number.isSafeInteger(page.nextOffset) || page.nextOffset <= offset) break;
					offset = page.nextOffset;
				}
			}
			return { state: 'SUCCEEDED', reasonCode: 'NOTE_LOOKED_UP', note: note?.key === key && (note.worldId === undefined || note.worldId === worldId) ? note : null };
		}
		if (source.operation === 'write') {
			const provenance = noteAuthor(record, source.provenance);
			const note = await this.#notebook.writeNote(agentId, { worldId, goalRevision, key: normalized.key, text: normalized.text, provenance });
			return { state: 'SUCCEEDED', reasonCode: 'NOTE_WRITTEN', note };
		}
		const result = await this.#notebook.query(agentId, { worldId, kind: normalized.memoryKind, limit: normalized.limit,
			...(normalized.offset === undefined ? {} : { offset: normalized.offset }), ...(normalized.text === undefined ? {} : { text: normalized.text }) });
		return { state: 'SUCCEEDED', reasonCode: 'MEMORY_QUERIED', ...result };
	}

	async recordDispatch(record, payload) {
		const { agentId, goalRevision } = recordIdentity(record);
		const context = this.#contexts.get(agentId);
		if (context?.goalRevision !== goalRevision) throw codedError('WORLD_ID_REQUIRED', 'Observe the current agent world before dispatch');
		const source = ownRecord(payload, 'action dispatch');
		if (source.goalRevision !== goalRevision) throw codedError('STALE_GOAL', 'Dispatch does not match the current goal');
		const actionId = boundedText(source.actionId, 'actionId', 256);
		const args = ownRecord(source.arguments, 'action arguments');
		if (Object.hasOwn(args, 'type')) throw codedError('INVALID_ACTION', 'Action arguments cannot override action type');
		const { type: actionType, ...argumentsValue } = validateAction({ ...args, type: source.actionType });
		const entry = { ...context, actionId, actionType, arguments: argumentsValue };
		const dispatches = this.#dispatches.get(agentId) ?? new Map();
		const previous = dispatches.get(actionId);
		if (previous !== undefined) {
			if (JSON.stringify(previous.entry) !== JSON.stringify(entry)) throw codedError('RECEIPT_CONFLICT', 'Action identity is already dispatched in another context');
			return previous.pending;
		}
		if (dispatches.size >= 256) throw codedError('RECEIPT_LIMIT', 'Too many unreconciled actions');
		const pending = this.#notebook.recordDispatch(agentId, entry);
		this.#experience?.noteDispatch(agentId, { actionId, actionType, arguments: argumentsValue });
		dispatches.set(actionId, { entry, pending });
		this.#dispatches.set(agentId, dispatches);
		try { return await pending; }
		catch (error) { dispatches.delete(actionId); throw error; }
	}

	async recordResult(record, payload) {
		const { agentId } = recordIdentity(record);
		const source = ownRecord(payload, 'action result');
		if (!TERMINAL_STATES.has(source.state)) return false;
		const actionId = boundedText(source.actionId, 'actionId', 256);
		const active = this.#dispatches.get(agentId)?.get(actionId);
		if (active !== undefined) await active.pending;
		const previous = active?.entry ?? await this.#notebook.findReceipt(agentId, { actionId });
		if (previous === null || previous === undefined) return false;
		if (source.goalRevision !== undefined && source.goalRevision !== previous.goalRevision) return false;
		const observation = source.actionObservation === undefined ? {} : ownRecord(source.actionObservation, 'action observation');
		if (typeof source.reasonCode !== 'string' || source.reasonCode.length > 128) throw new TypeError('reasonCode must be text up to 128 characters');
		const terminal = { worldId: previous.worldId, actionId, state: source.state, reasonCode: source.reasonCode,
			...pick(previous, ['goalRevision', 'actionType', 'dimension', 'arguments']),
			...pick(source, ['executionStarted', 'physicalAttempted', 'observedAtEpochMs']),
			...(source.actionObservation === undefined ? {} : { actionObservation: observation }),
			...(Number.isSafeInteger(observation.worldTick) && observation.worldTick >= 0 ? { tick: observation.worldTick } : {}),
		};
		await this.#notebook.recordReceipt(agentId, terminal);
		if (this.#experience !== null) await this.#experience.noteResult(agentId, { actionId, actionType: previous.actionType, state: source.state, reasonCode: source.reasonCode, dimension: previous.dimension, worldId: previous.worldId, executionStarted: source.executionStarted },
			Number.isFinite(source.observedAtEpochMs) ? source.observedAtEpochMs : undefined);
		// The break tally of a held-attack control is not persisted with the receipt, but the task view counts it.
		const breakOutcome = Number.isSafeInteger(source.breakOutcome?.blocks) ? { breakOutcome: { blocks: source.breakOutcome.blocks } } : {};
		// The result text (a missed shot, a blocked line) is read by the task view's repeat count, not persisted.
		const message = typeof source.message === 'string' ? { message: source.message.slice(0, 600) } : {};
		if (this.#onReceipt !== null) await this.#onReceipt({ agentId, goalRevision: previous.goalRevision }, { ...terminal, ...breakOutcome, ...message });
		if (source.state === 'SUCCEEDED' && (previous.actionType === 'place_block' && source.reasonCode === 'BLOCK_PLACED' || previous.actionType === 'break_block' && source.reasonCode === 'BLOCK_BROKEN')
			&& previous.dimension && !previous.worldId.startsWith('session:') && typeof this.#tasks.recordReceipt === 'function') {
			const scope = { agentId, worldId: previous.worldId, dimension: previous.dimension, goalRevision: previous.goalRevision };
			const pending = Promise.resolve(this.#taskPending.get(agentId)).catch(() => {}).then(async () => {
				const changed = await this.#tasks.recordReceipt(scope, { ...terminal, observedAtEpochMs: source.observedAtEpochMs });
				const current = this.#contexts.get(agentId);
				// As on main, this refresh passes no recovery death; experience adds only its lessons.
				if (changed && current?.worldId === scope.worldId && current?.dimension === scope.dimension) this.#taskContexts.set(agentId, this.#experience === null
					? await this.#tasks.summary({ agentId, ...current }) : await this.#tasks.summary({ agentId, ...current }, await this.#summaryOptions(agentId, null)));
			});
			this.#taskPending.set(agentId, pending);
			await pending;
		}
		this.#dispatches.get(agentId)?.delete(actionId);
		return true;
	}

	async markUnknown(agentId = undefined, reason = 'RUNTIME_DISCONNECTED') {
		const reasonCode = boundedText(reason, 'reasonCode', 128);
		const agents = agentId === undefined ? [...this.#dispatches.keys()] : [boundedText(agentId, 'agentId', 256)];
		const results = [];
		for (const id of agents) {
			const dispatches = this.#dispatches.get(id);
			for (const active of [...dispatches?.values() ?? []]) {
				const { entry, pending } = active;
				await pending;
				results.push(await this.#notebook.recordUnknown(id, { ...entry, reasonCode }));
				if (dispatches.get(entry.actionId) === active) dispatches.delete(entry.actionId);
			}
		}
		return results;
	}
}

function noteAuthor(record, value) {
	const source = ownRecord(value, 'note provenance');
	const provenance = { goalRevision: record.goalRevision };
	for (const key of AUTHOR_FIELDS) {
		const expected = record[key] ?? (key === 'serviceTier' ? defaultServiceTier(record.provider) : undefined);
		if (source[key] !== expected) throw codedError('INVALID_MEMORY_PROVENANCE', 'Note author does not match the active model');
		provenance[key] = boundedText(source[key], key, 256);
	}
	if (source.goalRevision !== record.goalRevision) throw codedError('INVALID_MEMORY_PROVENANCE', 'Note author does not match the active goal');
	for (const key of AUTHOR_IDS) if (source[key] !== undefined) provenance[key] = boundedText(source[key], key, 256);
	if (source.programVersion !== undefined) provenance.programVersion = nonnegativeInteger(source.programVersion, 'programVersion');
	return provenance;
}
function recordIdentity(record) {
	const source = ownRecord(record, 'agent record');
	return { agentId: boundedText(source.agentId, 'agentId', 256), goalRevision: nonnegativeInteger(source.goalRevision, 'goalRevision') };
}
function ownRecord(value, label) {
	if (value === null || typeof value !== 'object' || Array.isArray(value) || nodeTypes.isProxy(value) || ![null, Object.prototype].includes(Object.getPrototypeOf(value))) throw new TypeError(`${label} must be a plain record`);
	const result = {};
	for (const key of Reflect.ownKeys(value)) {
		const descriptor = Object.getOwnPropertyDescriptor(value, key);
		if (typeof key !== 'string' || ['__proto__', 'constructor', 'prototype'].includes(key) || !descriptor?.enumerable || !Object.hasOwn(descriptor, 'value')) throw new TypeError(`${label} must contain only own data`);
		result[key] = descriptor.value;
	}
	return result;
}
function boundedText(value, field, maximum) {
	if (typeof value !== 'string' || value.trim().length === 0 || value.length > maximum) throw new TypeError(`${field} must be nonblank text up to ${maximum} characters`);
	return value;
}
function nonnegativeInteger(value, field) {
	if (!Number.isSafeInteger(value) || value < 0) throw new TypeError(`${field} must be a nonnegative integer`);
	return value;
}
function pick(source, keys) { return Object.fromEntries(keys.filter((key) => source[key] !== undefined).map((key) => [key, source[key]])); }
function cloneSnapshot(value, depth = 0) {
	if (value === null || typeof value !== 'object') return value;
	if (depth >= 8 || nodeTypes.isProxy(value)) return structuredClone(value);
	if (Array.isArray(value)) {
		const copy = new Array(value.length);
		for (let i = 0; i < value.length; i++) copy[i] = cloneSnapshot(value[i], depth + 1);
		return copy;
	}
	const proto = Object.getPrototypeOf(value);
	if (proto !== Object.prototype && proto !== null) return structuredClone(value);
	const copy = {};
	for (const key of Object.keys(value)) copy[key] = cloneSnapshot(value[key], depth + 1);
	return copy;
}
function codedError(code, message) { return Object.assign(new Error(message), { code }); }
