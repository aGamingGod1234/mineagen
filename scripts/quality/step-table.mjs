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
//   late in the window had little time to be passed, so read a low conversion beside its median minute.
// - Model calls: each game's own usage records (stage-score game.modelUse.calls, one per model call), every game
//   counted, valid or not, since every call was spent.
import { existsSync, readFileSync, writeFileSync } from 'node:fs';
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

const readJson = file => JSON.parse(readFileSync(file, 'utf8'));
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
/** Every fresh-world game of one checkpoint-batch folder: { night, id, valid, why, minutes, calls, deaths, cut }. */
export function readBatch(dir) {
	const state = readJson(path.join(dir, 'state.json'));
	const points = state.plan?.savepoints ?? {};
	return (state.games ?? []).filter(game => points[game.savepoint]?.fresh).map(game => {
		const file = path.join(dir, 'games', game.id, 'report', 'stage-score.json');
		const stage = existsSync(file) ? readJson(file) : null;
		const score = game.score ?? null;
		// The batch's model-health rule reads a game whose every turn failed (no answer at all) as valid; it measured nothing.
		const silent = score?.known && score.health?.answers?.count === 0;
		// The batch's score reads only long-run.json, so a stage score that failed (run-long writes { error }) or whose
		// sidecars failed their checks (measurementStatus INVALID) still sits under a known game: it measured no steps.
		const broken = !stage ? 'no stage score' : stage.error ? `stage score failed: ${String(stage.error).slice(0, 120)}`
			: stage.measurementStatus !== 'OBSERVED' ? `stage score ${stage.measurementStatus ?? 'without a measurement status'}`
				: !stage.game?.milestones ? 'stage score without milestones' : null;
		const valid = Boolean(score?.known) && !broken && !silent;
		const calls = stage?.game?.modelUse?.calls ?? score?.calls ?? null;
		return { night: nightName(dir), id: game.id, commit: game.commit ?? null, valid,
			why: valid ? null : !score?.known ? score?.why ?? 'not scored' : silent ? 'the model never answered' : broken,
			minutes: valid ? stepMinutes(stage) : null, calls: Number.isFinite(calls) ? calls : null,
			deaths: valid && Number.isFinite(score.deaths) ? score.deaths : null,
			// run-long's own cap writes SPEND_CAP; a round runner's operator stop writes "spend cap reached: ...".
			cut: valid && stopKind(score.stopReason) === 'cap', playedMinutes: score?.playedMinutes ?? null };
	});
}

/** The table over valid games: per step, reached, got past (reached the next step too) and conversion. */
export function stepTable(games) {
	const valid = games.filter(game => game.valid);
	const rows = STEPS.map(({ id, label }, i) => {
		const next = STEPS[i + 1]?.id;
		const reachedBy = valid.filter(game => game.minutes[id] !== null);
		const passed = next ? reachedBy.filter(game => game.minutes[next] !== null).length : null;
		return { id, label, reached: reachedBy.length, passed, conversion: next && reachedBy.length ? passed / reachedBy.length : null,
			medianMinute: median(reachedBy.map(game => game.minutes[id])) };
	});
	const weak = rows.find(row => row.conversion !== null && row.reached > 0 && row.conversion < WEAK_BELOW) ?? null;
	const callsKnown = games.filter(game => game.calls !== null);
	return { games: games.length, valid: valid.length, nights: [...new Set(games.map(game => game.night))],
		commits: [...new Set(games.map(game => game.commit).filter(Boolean))],
		invalid: games.filter(game => !game.valid).map(({ night, id, why, calls }) => ({ night, id, why, calls })),
		cutByCap: valid.filter(game => game.cut).length, rows, firstWeakStep: weak?.label ?? null,
		calls: { total: callsKnown.reduce((sum, game) => sum + game.calls, 0), games: callsKnown.length, missing: games.length - callsKnown.length },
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
		`Got past = also reached the next step in its window. First step under ${pct(WEAK_BELOW)}: ${table.firstWeakStep ?? 'none'}${table.nights.length < 3 ? ' (fewer than 3 nights pooled: a single night is noise)' : ''}.`,
		`Deaths: ${table.deaths} in ${table.valid} valid games. Model calls: ${table.calls.total} in ${table.calls.games} games${table.calls.missing ? ` (${table.calls.missing} games without usage records)` : ''}.`,
	];
	if (table.cutByCap) lines.push(`Cut short by the spend cap: ${table.cutByCap} valid games.`);
	for (const game of table.invalid) lines.push(`Not counted: ${game.night}/${game.id}: ${game.why}`);
	return lines.join('\n') + '\n';
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
	const args = process.argv.slice(2);
	if (args.includes('--help') || !args.length) { console.log('Usage: step-table.mjs OUT_DIR [OUT_DIR...] [--json FILE] [--md FILE]'); process.exit(args.length ? 0 : 2); }
	const take = name => { const i = args.indexOf(`--${name}`); if (i < 0) return null; const [, value] = args.splice(i, 2); return value; };
	const json = take('json'), md = take('md');
	const table = stepTable(args.flatMap(dir => readBatch(dir)));
	const text = tableText(table);
	if (json) writeFileSync(json, JSON.stringify(table, null, 1) + '\n');
	if (md) writeFileSync(md, text);
	process.stdout.write(text);
}
