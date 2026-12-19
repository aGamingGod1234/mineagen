// A plan's early stop (checkpoint-batch.mjs "stopWhen"): ends a game once its question is answered or the bot is stuck,
// so the machine takes the next queued game instead of playing out the window.
//   { "advancement": "nether/obtain_blaze_rod" }        any of these advancements (a string or a list), namespace optional
//   { "items": { "minecraft:ender_pearl": 12 } }         every listed item held at once in at least that count, and
//                                                        more than the game started with (a save point's 12 pearls do not answer)
//   { "stallMinutes": 20 }                               no new advancement, item kind or dimension for that long
//   { "carried": { "dimension": "minecraft:overworld",    every listed item held at once while in that dimension
//                  "items": { "minecraft:blaze_rod": 7 } } } (rods brought home, not only won), entered after the start
//   { "startStall": { "minutes": 12, "actions": 15 } }   fewer than that many finished actions in the game's first minutes:
//                                                        the model barely played (a sign-in out of allowance, failing turns),
//                                                        so the game measured nothing; the batch plays it again (STALLED_START)
//   { "startStall": { "minutes": 12, "actions": 15,      also a stalled start: at least `timeouts` (default 1) of the model
//                     "timeoutShare": 0.2 } }            turns in those minutes timed out (PLANNING_TIMEOUT), and at least
//                                                        that share of them (default 0.2; false turns it off). A slow sign-in still finishes actions, since
//                                                        skills run on without the model, so only this rule sees it.
// Keys combine: the first that holds ends the game. Only play after the goal started counts, so a save point's own
// inventory and the advancements it gives back at setup never answer the question by themselves.
// The batch copies this file to each machine and runs it there each pass (it imports only node: modules, so it works with
// any arm): node stop-when.mjs GAME_DIR SPEC_BASE64. It reads the game's protocol journal from where it last stopped
// (state in GAME_DIR/stop-when-state.json), and when the stop holds it writes GAME_DIR/report/operator-stop.json, the
// reason run-long.mjs reports for an external stop, and prints STOP and the reason. Otherwise it prints PLAY.
import { closeSync, existsSync, openSync, readFileSync, readSync, renameSync, statSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { gunzipSync } from 'node:zlib';

const name = id => String(id).includes(':') ? String(id) : `minecraft:${id}`;

/** The checked spec, or a thrown error naming what is wrong. */
export function parseStopWhen(spec) {
	if (!spec || typeof spec !== 'object' || Array.isArray(spec)) throw new Error('stopWhen must be an object');
	const unknown = Object.keys(spec).filter(k => !['advancement', 'items', 'stallMinutes', 'carried', 'startStall'].includes(k));
	if (unknown.length) throw new Error(`stopWhen: unknown key ${unknown.join(', ')} (advancement, items, stallMinutes, carried, startStall)`);
	const out = {};
	if (spec.advancement !== undefined) {
		const list = Array.isArray(spec.advancement) ? spec.advancement : [spec.advancement];
		if (!list.length || list.some(a => typeof a !== 'string' || !/^([a-z0-9_.-]+:)?[a-z0-9_]+\/[a-z0-9_/]+$/.test(a))) throw new Error('stopWhen.advancement takes advancement ids such as nether/obtain_blaze_rod');
		out.advancement = list.map(name);
	}
	if (spec.items !== undefined) {
		const entries = spec.items && typeof spec.items === 'object' && !Array.isArray(spec.items) ? Object.entries(spec.items) : [];
		if (!entries.length || entries.some(([id, n]) => !/^([a-z0-9_.-]+:)?[a-z0-9_/]+$/.test(id) || !Number.isInteger(n) || n < 1)) throw new Error('stopWhen.items maps item ids to counts, such as { "minecraft:ender_pearl": 12 }');
		out.items = Object.fromEntries(entries.map(([id, n]) => [name(id), n]));
	}
	if (spec.stallMinutes !== undefined) {
		if (!(Number.isFinite(spec.stallMinutes) && spec.stallMinutes >= 1)) throw new Error('stopWhen.stallMinutes must be a number of minutes, at least 1');
		out.stallMinutes = spec.stallMinutes;
	}
	if (spec.carried !== undefined) {
		const c = spec.carried;
		const entries = c && typeof c === 'object' && c.items && typeof c.items === 'object' && !Array.isArray(c.items) ? Object.entries(c.items) : [];
		if (typeof c?.dimension !== 'string' || !/^([a-z0-9_.-]+:)?[a-z0-9_/]+$/.test(c.dimension) || !entries.length
			|| entries.some(([id, n]) => !/^([a-z0-9_.-]+:)?[a-z0-9_/]+$/.test(id) || !Number.isInteger(n) || n < 1))
			throw new Error('stopWhen.carried takes a dimension and items, such as { "dimension": "minecraft:overworld", "items": { "minecraft:blaze_rod": 7 } }');
		out.carried = { dimension: name(c.dimension), items: Object.fromEntries(entries.map(([id, n]) => [name(id), n])) };
	}
	if (spec.startStall !== undefined) {
		const { minutes, actions, timeoutShare, timeouts } = spec.startStall ?? {};
		if (!(Number.isFinite(minutes) && minutes >= 1 && Number.isInteger(actions) && actions >= 1)) throw new Error('startStall takes minutes (at least 1) and actions (a whole number, at least 1), such as { "minutes": 12, "actions": 15 }');
		if (timeoutShare !== undefined && timeoutShare !== false && !(Number.isFinite(timeoutShare) && timeoutShare > 0 && timeoutShare <= 1)) throw new Error('startStall.timeoutShare is a share of model turns above 0 and at most 1, such as 0.2, or false');
		if (timeouts !== undefined && !(timeoutShare !== false && Number.isInteger(timeouts) && timeouts >= 1)) throw new Error('startStall.timeouts (a whole number, at least 1) goes with timeoutShare');
		// On the 6 Dec batch 0.2 held for 9 of 12 games on a slow sign-in and none of 12 on a healthy one.
		out.startStall = { minutes, actions, ...(timeoutShare !== false ? { timeoutShare: timeoutShare ?? 0.2, timeouts: timeouts ?? 1 } : {}) };
	}
	if (!Object.keys(out).length) throw new Error('stopWhen needs advancement, items, stallMinutes, carried or startStall');
	return out;
}

export const freshState = () => ({ offset: 0, goalAt: null, agentId: null, advancements: [], kinds: [], dimensions: [], baseline: null, progressAt: null, answer: null, startActions: [], usageOffset: 0, startTurns: 0, startTimeouts: 0, earlyTurns: [] });
const TERMINAL = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED', 'TIMED_OUT']);

const at = row => { const e = row.envelope ?? row, p = e.payload ?? {}; return p.observedAtEpochMs ?? p.updatedAtEpochMs ?? row.observedAtMs ?? null; };

/** Folds protocol rows into the state: the goal start, then every advancement, held item kind and dimension after it. */
export function feed(state, rows, spec) {
	if (!rows.length) return state;
	const seenAdvancements = new Set(state.advancements);
	const seenKinds = new Set(state.kinds);
	const seenDimensions = new Set(state.dimensions);
	const seenStartActions = spec.startStall ? new Set(state.startActions ??= []) : null;
	for (const row of rows) {
		const e = row.envelope ?? row, p = e.payload ?? {};
		if (state.goalAt === null) {
			if (e.type === 'goal_control' && p.operation === 'start') { state.goalAt = at(row) ?? Date.now(); state.agentId = e.agentId ?? null; state.progressAt = state.goalAt; }
			continue;
		}
		if (state.agentId && e.agentId && e.agentId !== state.agentId) continue;
		const when = at(row) ?? Date.now();
		const progress = () => { state.progressAt = Math.max(state.progressAt ?? when, when); };
		// startStall: the distinct actions that finished in the first minutes (receipts, not copies in observations; a
		// command refused before it ran counts too, which only makes the rule more lenient).
		if (spec.startStall && e.type === 'action_result' && TERMINAL.has(p.state) && p.actionId && when - state.goalAt <= spec.startStall.minutes * 60_000) {
			if (!seenStartActions.has(p.actionId) && state.startActions.length < spec.startStall.actions) {
				seenStartActions.add(p.actionId);
				state.startActions.push(p.actionId);
			}
		}
		if (e.type === 'advancement_granted' && typeof p.advancementId === 'string') {
			const id = name(p.advancementId);
			if (!id.includes(':recipes/') && !seenAdvancements.has(id)) { seenAdvancements.add(id); state.advancements.push(id); progress(); }
			if (!state.answer && spec.advancement?.includes(id)) state.answer = `advancement ${id}`;
		}
		if (e.type === 'observation') {
			const dimension = p.dimension ?? p.world?.dimension;
			if (dimension && !seenDimensions.has(dimension)) {
				// The first observation is where the goal started, not progress.
				if (state.dimensions.length) progress();
				seenDimensions.add(dimension);
				state.dimensions.push(dimension);
			}
			const held = {};
			for (const item of p.inventory?.items ?? []) if (item?.count > 0 && typeof item.itemId === 'string') held[item.itemId] = (held[item.itemId] ?? 0) + item.count;
			// The first observation after the goal start is what the game started with (empty in a fresh world): its items
			// are no progress, and an item count it already holds does not answer the question.
			const first = state.baseline === null;
			if (first) state.baseline = held;
			for (const id of Object.keys(held)) if (!seenKinds.has(id)) { seenKinds.add(id); state.kinds.push(id); if (!first) progress(); }
			// carried: held in that dimension, entered after the start (a save point that starts there never answers).
			if (!state.answer && spec.carried && dimension === spec.carried.dimension && state.dimensions.indexOf(dimension) > 0
				&& Object.entries(spec.carried.items).every(([id, n]) => (held[id] ?? 0) >= n))
				state.answer = `carried ${Object.entries(spec.carried.items).map(([id, n]) => `${n} ${id}`).join(', ')} in ${dimension}`;
			if (!state.answer && spec.items && Object.entries(spec.items).every(([id, n]) => (held[id] ?? 0) >= Math.max(n, (state.baseline[id] ?? 0) + 1)))
				state.answer = `items ${Object.entries(spec.items).map(([id, n]) => `${n} ${id}`).join(', ')}`;
		}
	}
	return state;
}

/**
 * Folds model-turn rows (the run's quality-provider-usage.jsonl: one row per turn, with outcome, error.code and
 * observedAtMs) into the start-stall counts: turns and timed-out turns in the game's first minutes. Rows that come before
 * the goal start is known wait in earlyTurns, so the two journals can be read in any order.
 */
export function feedTurns(state, rows, spec) {
	if (!spec.startStall?.timeoutShare) return state;
	state.earlyTurns ??= []; state.startTurns ??= 0; state.startTimeouts ??= 0;
	const turns = [...state.earlyTurns.splice(0), ...rows.map(row => ({ at: row.observedAtMs ?? row.timestamp ?? null, timeout: row.error?.code === 'PLANNING_TIMEOUT' }))];
	for (const turn of turns) {
		if (!Number.isFinite(turn.at)) continue;
		if (state.goalAt === null) { state.earlyTurns.push(turn); continue; }
		if (turn.at < state.goalAt || turn.at - state.goalAt > spec.startStall.minutes * 60_000) continue;
		state.startTurns++; if (turn.timeout) state.startTimeouts++;
	}
	return state;
}

/** The stop reason once the game should end, else null. "QUESTION_ANSWERED" scores as the goal, "STALL" as a stall. */
export function verdict(state, spec, now = Date.now()) {
	if (state.answer) return `QUESTION_ANSWERED: ${state.answer}`;
	if (spec.startStall && state.goalAt !== null && now - state.goalAt >= spec.startStall.minutes * 60_000 && (state.startActions ?? []).length < spec.startStall.actions)
		return `STALLED_START: ${(state.startActions ?? []).length} actions finished in the first ${spec.startStall.minutes} min (fewer than ${spec.startStall.actions})`;
	const { timeoutShare, timeouts } = spec.startStall ?? {};
	if (timeoutShare && state.goalAt !== null && now - state.goalAt >= spec.startStall.minutes * 60_000 && (state.startTimeouts ?? 0) >= timeouts && state.startTimeouts / state.startTurns >= timeoutShare)
		return `STALLED_START: ${state.startTimeouts} of ${state.startTurns} model turns timed out in the first ${spec.startStall.minutes} min (at least ${Math.round(timeoutShare * 100)}%)`;
	if (spec.stallMinutes && state.goalAt !== null && now - state.progressAt >= spec.stallMinutes * 60_000)
		return `STALL: no new advancement, item kind or dimension for ${spec.stallMinutes} min`;
	return null;
}

/** Reads whole lines appended since `offset` (at most `limit` bytes), returning the parsed rows and the new offset. */
export function readFrom(file, offset, limit = 256 * 1024 * 1024) {
	if (!existsSync(file)) {
		const gz = file.endsWith('.gz') ? file : `${file}.gz`;
		if (!existsSync(gz)) return { rows: [], offset };
		const buf = gunzipSync(readFileSync(gz));
		if (buf.length < offset) offset = 0;
		const length = Math.min(buf.length - offset, limit);
		if (length <= 0) return { rows: [], offset };
		const slice = buf.subarray(offset, offset + length);
		const end = slice.lastIndexOf(10);
		if (end < 0) return { rows: [], offset };
		const rows = [];
		let pos = 0;
		while (pos < end) {
			const nl = slice.indexOf(10, pos);
			const lineEnd = nl < 0 || nl > end ? end : nl;
			if (lineEnd > pos) { try { rows.push(JSON.parse(slice.toString('utf8', pos, lineEnd))); } catch { /* a damaged line is skipped */ } }
			if (nl < 0 || nl >= end) break;
			pos = nl + 1;
		}
		return { rows, offset: offset + end + 1 };
	}
	const size = statSync(file).size;
	if (size < offset) offset = 0;
	const length = Math.min(size - offset, limit);
	if (length <= 0) return { rows: [], offset };
	const buffer = Buffer.allocUnsafe(length), fd = openSync(file, 'r');
	let bytesRead = 0;
	try { bytesRead = readSync(fd, buffer, 0, length, offset); } finally { closeSync(fd); }
	if (bytesRead <= 0) return { rows: [], offset };
	const slice = buffer.subarray(0, bytesRead);
	const end = slice.lastIndexOf(10);
	if (end < 0) return { rows: [], offset };
	const rows = [];
	let pos = 0;
	while (pos < end) {
		const nl = slice.indexOf(10, pos);
		const lineEnd = nl < 0 || nl > end ? end : nl;
		if (lineEnd > pos) { try { rows.push(JSON.parse(slice.toString('utf8', pos, lineEnd))); } catch { /* a damaged line is skipped */ } }
		if (nl < 0 || nl >= end) break;
		pos = nl + 1;
	}
	return { rows, offset: offset + end + 1 };
}

/** One pass for GAME_DIR: returns { stop, reason }. Writes the state, and operator-stop.json on a stop. */
export function check(gameDir, spec, now = Date.now()) {
	const stateFile = path.join(gameDir, 'stop-when-state.json');
	const hadState = existsSync(stateFile);
	const state = hadState ? JSON.parse(readFileSync(stateFile, 'utf8')) : freshState();
	let dirty = !hadState;
	let raw = state.raw && existsSync(state.raw) ? state.raw : null;
	if (!raw) {
		const log = existsSync(path.join(gameDir, 'run.log')) ? readFileSync(path.join(gameDir, 'run.log'), 'utf8') : '';
		raw = [...log.matchAll(/^Running [^:]*: (.+)$/gm)].at(-1)?.[1]?.trim() ?? null;
		if (raw && raw !== state.raw) { state.raw = raw; dirty = true; }
	}
	// The whole backlog is read before the verdict, so progress later in it cannot be missed by a stall check.
	if (raw) for (;;) {
		const read = readFrom(path.join(raw, 'quality-protocol.jsonl'), state.offset, 64 * 1024 * 1024);
		if (read.offset === state.offset) break;
		feed(state, read.rows, spec); state.offset = read.offset; dirty = true;
	}
	// A run without the usage journal (an older arm) gives no timeout verdict, never a stall.
	if (raw && spec.startStall?.timeoutShare) {
		for (;;) {
			state.usageOffset ??= 0;
			const read = readFrom(path.join(raw, 'quality-provider-usage.jsonl'), state.usageOffset, 64 * 1024 * 1024);
			if (read.offset === state.usageOffset) break;
			feedTurns(state, read.rows, spec); state.usageOffset = read.offset; dirty = true;
		}
		if (state.goalAt !== null && state.earlyTurns?.length) { feedTurns(state, [], spec); dirty = true; }
	}
	const reason = verdict(state, spec, now);
	if (dirty) { writeFileSync(`${stateFile}.tmp`, JSON.stringify(state)); renameSync(`${stateFile}.tmp`, stateFile); }
	if (!reason) return { stop: false };
	// The schema of operator-stop.mjs, written here since older arms may lack it; run-long keeps it on the SIGTERM.
	const report = path.join(gameDir, 'report'), file = path.join(report, 'operator-stop.json');
	if (existsSync(report) && !existsSync(file)) {
		const record = { schemaVersion: 1, kind: 'operator-stop', status: 'stopped', at: now, stoppedAt: new Date(now).toISOString(), reason, signal: 'SIGTERM', requestedBy: 'checkpoint-batch stopWhen',
			censoring: { remainder: 'unobserved', censored: true, preservesObservedFailures: true } };
		writeFileSync(`${file}.tmp`, JSON.stringify(record, null, 2) + '\n'); renameSync(`${file}.tmp`, file);
	}
	return { stop: true, reason };
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
	const [gameDir, encoded] = process.argv.slice(2);
	const result = check(gameDir, parseStopWhen(JSON.parse(Buffer.from(encoded, 'base64').toString('utf8'))));
	console.log(result.stop ? `STOP ${result.reason}` : 'PLAY');
}
