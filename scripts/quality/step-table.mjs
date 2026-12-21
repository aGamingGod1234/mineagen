#!/usr/bin/env node
// The step table of fresh-world games: how many games reached each step of the route to the dragon, and how many of
// those got past it (reached the next step). It shows where the chain breaks, read over one night or several pooled.
//
//   node scripts/quality/step-table.mjs OUT_DIR [OUT_DIR...] [--json FILE] [--md FILE]
//
// OUT_DIR is a checkpoint-batch output folder (state.json, games/ID/report/stage-score.json). Only its fresh-world
// games count (save point { "fresh": true }): a game from a save point inherits its first steps.
// - Valid games only: a game the batch scored unknown (slow or failing model, ended early, no report) is listed apart
//   and never counts as a miss, and so is a game in which the model never answered or whose stage score failed or is
//   not OBSERVED (sidecars that failed their checks). A game stopped by the spend cap is valid but cut short; the table says how many.
// - Steps: the stage score's first-observed milestones. "Portal lit" is the earlier of the build skill's PORTAL_LIT
//   receipt and the first Overworld observation holding a lit portal block (stage-score game.portalLit), else the
//   Nether entry, since a Nether entry needs a lit portal. The scorer can still miss a portal lit by hand on a cast
//   frame when the bot never looked at it again; the Nether entry then bounds it.
// - Got past: of the games that reached a step, those that also reached the next one in their window. A step reached
//   late in the window had little time to be passed, so read a low conversion beside its median minute. Only the next
//   step is checked: a game that skips one (the Nether with no bucket, through obsidian mined with a diamond pickaxe)
//   reads as a miss at the step before it.
// - A game its goal stopped (a plan's stopWhen answered its question, QUESTION_ANSWERED, or the game was won, including
//   a GOAL_COMPLETED_CLAIM stop the server confirmed with no dragon death observed, which scoreGame counts as misses) never
//   played on to the steps it had not reached: as in scoreGame, those are unobserved, not misses. Such a game counts
//   toward "got past" at a step only when it reached the next step; otherwise it is left out of that step's conversion
//   (the table says how many per step). What it reached still counts as reached.
// - Stall stops count as misses, as in the batch; the table says how many games stopped for a stall. Spend-cap stops
//   are valid and their unreached steps misses, as in the batch; the table says how many the cap cut short.
// - Model calls: each game's own usage records (stage-score game.modelUse.calls, one per model call; read from a usage
//   journal, one per modelCallId and goal revision 1 or later, as the scorer and long-run.mjs count them), every game
//   counted, valid or not, since every call was spent, with the attempts a stalled start set aside (games/ID.stalled-N).
// - Every file the table reads (state.json, stage scores, usage journals) may be missing, cut off or not JSON: that is
//   unknown evidence, listed apart (the game not counted, its calls unknown, or the batch folder not read), never a
//   crash and never a zero.
import { existsSync, readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { gunzipSync } from 'node:zlib';
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { stopKind } from '../../coordinator/src/benchmark/long-run.mjs';

export const STEPS = [
	{ id: 'iron_pickaxe', label: 'Iron pickaxe' },
	{ id: 'bucket', label: 'Bucket' },
	{ id: 'flint_and_steel', label: 'Flint and steel' },
	{ id: 'portal_lit', label: 'Portal lit' },
	{ id: 'nether', label: 'In the Nether' },
	{ id: 'fortress', label: 'Fortress found' },
	{ id: 'blaze_rod', label: 'Blaze rods' },
	{ id: 'ender_pearl', label: 'Ender pearls' },
	{ id: 'ender_eye', label: 'Eyes of ender' },
	{ id: 'stronghold', label: 'Stronghold found' },
	{ id: 'end', label: 'End entered' },
	{ id: 'dragon', label: 'Dragon dead' },
];
// dev-process rule of thumb: build on the first step where fewer than about 8 in 10 of the games that reach it get past it.
export const WEAK_BELOW = 0.8;

/**
 * One JSON file the table reads: { value } when it holds a JSON object, else { problem: 'missing' | 'unreadable' }. A
 * missing, cut-off or unparseable file is unknown evidence: the caller lists it apart, never reads it as zero.
 */
function readJsonFile(file) {
	let text;
	try { text = readFileSync(file, 'utf8'); } catch (error) { return { problem: error?.code === 'ENOENT' ? 'missing' : 'unreadable' }; }
	try {
		const value = JSON.parse(text);
		return value && typeof value === 'object' && !Array.isArray(value) ? { value } : { problem: 'unreadable' };
	} catch { return { problem: 'unreadable' }; }
}
/** The usage journals of a raw folder, one file per generation (the plain one when both exist, as rotatedJsonlFiles picks). */
function journalFiles(raw) {
	const byGen = new Map();
	for (const name of readdirSync(raw)) {
		const match = /^quality-usage\.jsonl(?:\.(\d+))?(\.gz)?$/.exec(name);
		if (!match) continue;
		const gen = Number(match[1] ?? 0), gz = Boolean(match[2]), seen = byGen.get(gen);
		if (!seen || (seen.gz && !gz)) byGen.set(gen, { name, gz });
	}
	return [...byGen.values()].map(({ name, gz }) => ({ file: path.join(raw, name), gz }));
}
/**
 * Model calls of one game folder: its stage score's count, else its usage journals' native_model_call rows counted as
 * the scorer counts them: a provider writes a call's row again once its usage is reconciled (same modelCallId), so one
 * call per id, a row without an id one call; rows before the goal started (goalRevision 0) are not the game's.
 * null when unknown: no stage-score count and no journal, or a journal that is cut off or does not parse (a partial
 * count would read as complete).
 */
function folderCalls(dir) {
	const calls = readJsonFile(path.join(dir, 'report', 'stage-score.json')).value?.game?.modelUse?.calls;
	if (Number.isFinite(calls)) return calls;
	const raw = path.join(dir, 'raw');
	try {
		if (!existsSync(raw)) return null;
		const journals = journalFiles(raw);
		if (!journals.length) return null;
		const ids = new Set();
		let loose = 0;
		for (const { file, gz } of journals) {
			const bytes = readFileSync(file);
			for (const line of (gz ? gunzipSync(bytes) : bytes).toString('utf8').split('\n')) {
				if (!line.trim()) continue;
				const row = JSON.parse(line);
				if (row?.event !== 'native_model_call' || (row.goalRevision !== undefined && !(row.goalRevision >= 1))) continue;
				if (row.modelCallId != null) ids.add(row.modelCallId); else loose++;
			}
		}
		return ids.size + loose;
	} catch { return null; }
}
/** The attempts a stalled start set aside for one game: games/ID.stalled-N folders. */
function stalledAttempts(dir, id) {
	const games = path.join(dir, 'games');
	let names;
	try { names = existsSync(games) ? readdirSync(games) : []; } catch { return [null]; }
	return names.filter(name => name.startsWith(`${id}.stalled-`)).map(name => folderCalls(path.join(games, name)));
}
const minuteOf = entry => Number.isFinite(entry?.minute) ? entry.minute : null;
const median = values => {
	if (!values.length) return null;
	const sorted = [...values].sort((a, b) => a - b), mid = sorted.length >> 1;
	return Math.round((sorted.length % 2 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2) * 10) / 10;
};

/** Minutes to each step for one game's stage score (null: not reached in its window). */
export function stepMinutes(stage) {
	const game = stage?.game ?? {};
	const ms = game.milestones ?? {};
	const out = {};
	for (const { id } of STEPS) if (id !== 'portal_lit') out[id] = minuteOf(ms[id]);
	const lit = [minuteOf(game.portalLit?.receipt), minuteOf(game.portalLit?.world), minuteOf(ms.portal_lit)].filter(v => v !== null);
	out.portal_lit = lit.length ? Math.min(...lit) : out.nether;
	if (out.nether !== null && out.portal_lit !== null) out.portal_lit = Math.min(out.portal_lit, out.nether);
	return out;
}

// A batch folder named run or out is called by its parent folder (a dated night folder holding run/).
const nightName = dir => { const full = path.resolve(dir), base = path.basename(full); return ['run', 'out'].includes(base) ? path.basename(path.dirname(full)) : base; };
/**
 * Every fresh-world game of one checkpoint-batch folder: { night, id, valid, why, minutes, calls, deaths, cut }. A
 * state.json that is missing, cut off or without its plan and games gives one { batch: true } entry instead: its games
 * and their calls are unknown, and the table lists the folder apart.
 */
export function readBatch(dir) {
	const night = nightName(dir);
	const read = readJsonFile(path.join(dir, 'state.json'));
	const state = read.value;
	if (!state || !Array.isArray(state.games) || !state.plan?.savepoints || typeof state.plan.savepoints !== 'object') {
		return [{ night, id: null, batch: true, valid: false, why: `state.json ${read.problem ?? 'without its plan or games'}: its games and calls are unknown`, calls: null }];
	}
	const points = state.plan.savepoints;
	return state.games.filter(game => points[game?.savepoint]?.fresh).map(game => {
		try { return readGame(dir, night, game); }
		catch (error) { return { night, id: String(game.id), commit: null, valid: false, why: `unreadable: ${String(error?.message ?? error).slice(0, 120)}`, minutes: null, calls: null, callsMissing: true, deaths: null, cut: false, stall: false, answered: false, stalledAttempts: 0, stalledWithoutCalls: 0, lastAttemptCalls: null, playedMinutes: null }; }
	});
}
function readGame(dir, night, game) {
	const gameDir = path.join(dir, 'games', game.id);
	const read = readJsonFile(path.join(gameDir, 'report', 'stage-score.json'));
	const stage = read.value ?? null;
	const score = game.score ?? null;
	// The batch's model-health rule reads a game whose every turn failed (no answer at all) as valid; it measured nothing.
	const silent = score?.known && score.health?.answers?.count === 0;
	// The batch's score reads only long-run.json, so a stage score that failed (run-long writes { error }), is cut off, or
	// whose sidecars failed their checks (measurementStatus INVALID) still sits under a known game: it measured no steps.
	const broken = read.problem === 'missing' ? 'no stage score' : read.problem ? 'stage score unreadable'
		: stage.error ? `stage score failed: ${String(stage.error).slice(0, 120)}`
			: stage.measurementStatus !== 'OBSERVED' ? `stage score ${stage.measurementStatus ?? 'without a measurement status'}`
				: !stage.game?.milestones || typeof stage.game.milestones !== 'object' ? 'stage score without milestones' : null;
	const valid = Boolean(score?.known) && !broken && !silent;
	// The last attempt's calls: its stage score, else its usage journals (the batch unpacks them even when scoring
	// failed), else the batch's count. None of them: the game's calls are unknown, whatever its stalled attempts hold.
	const folder = folderCalls(gameDir);
	const lastCalls = Number.isFinite(folder) ? folder : Number.isFinite(score?.calls) ? score.calls : null;
	const stalled = stalledAttempts(dir, game.id);
	const stalledCalls = stalled.filter(Number.isFinite).reduce((sum, n) => sum + n, 0);
	const kind = stopKind(score?.stopReason);
	return { night, id: game.id, commit: game.commit ?? null, valid,
		why: valid ? null : !score?.known ? score?.why ?? 'not scored' : silent ? 'the model never answered' : broken,
		minutes: valid ? stepMinutes(stage) : null, calls: lastCalls === null ? null : lastCalls + stalledCalls, callsMissing: lastCalls === null,
		deaths: valid && Number.isFinite(score.deaths) ? score.deaths : null,
		// run-long's own cap writes SPEND_CAP; a round runner's operator stop writes "spend cap reached: ...".
		cut: valid && kind === 'cap', stall: valid && kind === 'stall', answered: valid && kind === 'goal',
		stalledAttempts: stalled.length, stalledWithoutCalls: stalled.filter(n => !Number.isFinite(n)).length, lastAttemptCalls: lastCalls,
		playedMinutes: score?.playedMinutes ?? null };
}

/** The table over valid games: per step, reached, got past (reached the next step too) and conversion. */
export function stepTable(entries) {
	const unreadBatches = entries.filter(entry => entry.batch).map(({ night, why }) => ({ night, why }));
	const games = entries.filter(entry => !entry.batch);
	const valid = games.filter(game => game.valid);
	const rows = STEPS.map(({ id, label }, i) => {
		const next = STEPS[i + 1]?.id;
		const reachedBy = valid.filter(game => game.minutes[id] !== null);
		// A game its goal stopped never played on to a step it had not reached: unobserved there, not a miss.
		const judged = reachedBy.filter(game => !game.answered || !next || game.minutes[next] !== null);
		const passed = next ? judged.filter(game => game.minutes[next] !== null).length : null;
		return { id, label, reached: reachedBy.length, passed, answeredHere: reachedBy.length - judged.length,
			conversion: next && judged.length ? passed / judged.length : null, medianMinute: median(reachedBy.map(game => game.minutes[id])) };
	});
	const weak = rows.find(row => row.conversion !== null && row.reached > 0 && row.conversion < WEAK_BELOW) ?? null;
	const callsKnown = games.filter(game => game.calls !== null);
	return { games: games.length, valid: valid.length, nights: [...new Set(entries.map(game => game.night))], unreadBatches,
		commits: [...new Set(games.map(game => game.commit).filter(Boolean))],
		invalid: games.filter(game => !game.valid).map(({ night, id, why, calls }) => ({ night, id, why, calls })),
		cutByCap: valid.filter(game => game.cut).length, stoppedForStall: valid.filter(game => game.stall).length,
		stoppedAnswered: valid.filter(game => game.answered).length, rows, firstWeakStep: weak?.label ?? null,
		calls: { total: callsKnown.reduce((sum, game) => sum + game.calls, 0), games: callsKnown.length, missing: games.length - callsKnown.length,
			missingGames: games.filter(game => game.calls === null).map(game => `${game.night}/${game.id}`),
			stalledAttempts: games.reduce((sum, game) => sum + (game.stalledAttempts ?? 0), 0),
			stalledWithoutCalls: games.reduce((sum, game) => sum + (game.stalledWithoutCalls ?? 0), 0) },
		deaths: valid.reduce((sum, game) => sum + (game.deaths ?? 0), 0) };
}

const pct = value => value === null ? '' : `${Math.round(value * 100)}%`;
export function tableText(table) {
	const lines = [
		`Fresh-world games: ${table.valid} valid of ${table.games} (${table.nights.length} night${table.nights.length === 1 ? '' : 's'}: ${table.nights.join(', ')})`,
		'',
		'| Step | Reached | Got past | Conversion | Median minute reached |',
		'|---|---:|---:|---:|---:|',
		...table.rows.map(row => `| ${row.label} | ${row.reached} | ${row.passed ?? ''} | ${pct(row.conversion)} | ${row.medianMinute ?? ''} |`),
		'',
		`Got past = also reached the next step in its window (only the next step is checked). First step under ${pct(WEAK_BELOW)}: ${table.firstWeakStep ?? 'none'}${table.nights.length < 3 ? ' (fewer than 3 nights pooled: a single night is noise)' : ''}.`,
		`Deaths: ${table.deaths} in ${table.valid} valid games. Model calls: ${table.calls.total} in ${table.calls.games} games${table.calls.missing || table.unreadBatches?.length ? ' (a lower bound: see below)' : ''}${table.calls.stalledAttempts ? `, with ${table.calls.stalledAttempts} stalled-start attempts${table.calls.stalledWithoutCalls ? ` (${table.calls.stalledWithoutCalls} without readable usage records, not counted: the total is a lower bound)` : ''}` : ''}.`,
	];
	if (table.calls.missing) lines.push(`Calls unknown (last attempt without readable usage records, left out of the total): ${table.calls.missingGames.join(', ')}.`);
	for (const batch of table.unreadBatches ?? []) lines.push(`Batch not read: ${batch.night}: ${batch.why}.`);
	if (table.cutByCap) lines.push(`Cut short by the spend cap: ${table.cutByCap} valid games.`);
	if (table.stoppedForStall) lines.push(`Stopped for a stall: ${table.stoppedForStall} valid games (counted as misses).`);
	if (table.stoppedAnswered) {
		const out = table.rows.filter(row => row.answeredHere).map(row => `${row.label} ${row.answeredHere}`).join(', ');
		lines.push(`Stopped by their goal (question answered or game won): ${table.stoppedAnswered} valid games; left out of "got past" where they had not reached the next step${out ? ` (${out})` : ''}.`);
	}
	for (const game of table.invalid) lines.push(`Not counted: ${game.night}/${game.id}: ${game.why}`);
	return lines.join('\n') + '\n';
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
	const args = process.argv.slice(2);
	if (args.includes('--help') || !args.length) { console.log('Usage: step-table.mjs OUT_DIR [OUT_DIR...] [--json FILE] [--md FILE]'); process.exit(args.length ? 0 : 2); }
	const take = name => { const i = args.indexOf(`--${name}`); if (i < 0) return null; const [, value] = args.splice(i, 2); return value; };
	const json = take('json'), md = take('md');
	const table = stepTable(args.flatMap(dir => {
		try { return readBatch(dir); }
		catch (error) { return [{ night: nightName(dir), id: null, batch: true, valid: false, why: `unreadable: ${error?.message ?? error}`, calls: null }]; }
	}));
	const text = tableText(table);
	if (json) writeFileSync(json, JSON.stringify(table, null, 1) + '\n');
	if (md) writeFileSync(md, text);
	process.stdout.write(text);
}
