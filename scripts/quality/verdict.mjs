#!/usr/bin/env node
// A/B verdicts from a test card: state the question, the bar and the most runs first, then stop as soon as the answer
// is clear (lib/sequential.mjs has the rule and its exact error rates).
//
//   node scripts/quality/verdict.mjs plan CARD.json
//       Prints the rule in words, its chance of a false pass, and the runs, machine hours and model calls it expects
//       when the change does nothing and when it meets the bar, beside what a one-time Fisher test of the same power needs.
//   node scripts/quality/verdict.mjs judge CARD.json SOURCE --new ARM --old ARM [--target ID] [--json OUT]
//       The verdict over the pairs so far, read in planned order (copy 1 of every room or save point, then copy 2, ...)
//       and only at the card's looks; a copy still playing ends the reading. Exit 0 PASS, 1 FAIL/WORSE/HOPELESS,
//       2 INCONCLUSIVE, 3 still running (no stop yet), 4 a bad card, no pairs, or an arm with no scored run.
//   node scripts/quality/verdict.mjs backtest CARD.json SOURCE --new ARM --old ARM [--target ID] [--orders K] [--seed S]
//       Replays recorded pairs through the rule, in planned order and in K shuffled orders, and says where it would
//       have stopped and what that saves against playing every recorded run (unknown pairs played before the stop count).
//
// SOURCE is one of:
//   a room-batch output folder (OUT/rooms/...): pairs are the two arms of one room copy, row by row;
//   a checkpoint-batch output folder (OUT/summary.json): pairs are the arms of one save point repeat, scored on --target
//     (minutes when reached, false when not, unknown otherwise);
//   a JSON rows file: [{ arm, key, copy?, outcome | value }] (or { rows: [...] }); rows of one key and copy pair up in
//     file order. Pass: true/false, 1/0 or PASS/FAIL; count: a number; time: minutes, or null for never reached.
//     Anything else is unknown, never a pass.
// The card (see `plan`) must name question, stage, pairing, metric, base, bar, maxPairs and perRun before it runs.

import { readFile, stat, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { realpathSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { collectRuns, fisher } from './lib/benchmark-score.mjs';
import { roomMeta } from './lib/room-batch-run.mjs';
import { NOT_A_GAIN, cardHash, cardProblems, correlatedPair, cost, fixedSampleSize, judgeSequence, makeRule, operating, pairOutcome } from './lib/sequential.mjs';

const EXIT = { PASS: 0, FAIL: 1, WORSE: 1, HOPELESS: 1, INCONCLUSIVE: 2, RUNNING: 3 };

export async function loadCard(file) {
	const card = JSON.parse(await readFile(file, 'utf8'));
	const problems = cardProblems(card);
	if (problems.length) throw new Error(`the card is not complete:\n  ${problems.join('\n  ')}`);
	return card;
}

/** The plan in words: rule, error rates and expected cost, for "no change" and "meets the bar". */
export function planText(card) {
	const rule = makeRule(card);
	const rho = card.pairCorrelation ?? 0;
	const none = operating(rule, correlatedPair(card.base, card.base, rho));
	const atBar = operating(rule, correlatedPair(card.base, Math.min(1, card.base + card.bar), rho));
	// fisher() is two-sided; at twice alpha it is the one-sided test of the same false-pass chance as the card's rule.
	const fixed = fixedSampleSize(card.base, Math.min(1, card.base + card.bar), { alpha: Math.min(0.5, 2 * rule.alpha), power: 1 - rule.beta, fisherTest: fisher, max: 400 });
	const c = pairs => { const x = cost(card, pairs); return `${x.runs} runs, ${x.machineHours} machine-hours, ${x.calls} model calls`; };
	const lines = [
		`Card ${cardHash(card)} (${rule.rule})`,
		`Question: ${card.question}`,
		`Starts at: ${card.stage}. Pairs share: ${card.pairing}. Metric: ${metricText(card.metric)}.`,
		`Bar: ${pct(card.base)} on the old arm to at least ${pct(Math.min(1, card.base + card.bar))} on the new (+${pct(card.bar)}).`,
		`Rule: look every ${rule.wave} pair(s) from pair ${rule.minPairs}, at most ${rule.maxPairs} pairs. PASS when the new arm wins enough of the pairs that differ (${pct(rule.theta1)} expected at the bar); FAIL when the evidence says it does not; HOPELESS when it cannot be winning ${pct(card.bar)} of pairs.`,
		`If the change does nothing: false PASS ${pct(none.PASS, 1)}, stops by pair ${none.p90Pairs} 9 times in 10, mean ${none.meanPairs} pairs (${c(Math.ceil(none.meanPairs))}); INCONCLUSIVE ${pct(none.INCONCLUSIVE, 1)}.`,
		`If it meets the bar: PASS ${pct(atBar.PASS, 1)}, mean ${atBar.meanPairs} pairs (${c(Math.ceil(atBar.meanPairs))}); INCONCLUSIVE ${pct(atBar.INCONCLUSIVE, 1)}.`,
		`Worst case: ${c(rule.maxPairs)}${card.budget?.calls !== undefined ? `; call budget ${card.budget.calls}` : ''}.`,
		fixed ? `A one-time Fisher test (one-sided, same false-pass chance and power) plays ${fixed} runs an arm (${c(fixed)}).` : 'A one-time Fisher test (one-sided) needs more than 400 runs an arm for this bar.',
	];
	if (card.perRun.calls > 0 && card.budget?.calls < cost(card, rule.maxPairs).calls) lines.push(`WARNING: the worst case spends ${cost(card, rule.maxPairs).calls} calls, over the budget of ${card.budget.calls}; lower maxPairs or raise the budget before it runs.`);
	return { text: lines.join('\n'), rule, none, atBar, fixed };
}

function metricText(metric) {
	if (metric.kind === 'pass') return `passes${metric.target ? ` (${metric.target})` : ''}`;
	if (metric.kind === 'time') return `time to ${metric.target ?? 'the target'}, earlier is better, never reached loses`;
	return `${metric.field ?? 'count'}, ${metric.better} is better`;
}

/**
 * Pairs from a source, in planned order: [{ key, outcome, newValue, oldValue }]. A pair whose copy or game is still
 * playing ends the list (pending: true on the result), so a verdict never reads past it.
 */
export async function readPairs(source, { newArm, oldArm, metric, target = null }) {
	const info = await stat(source);
	let pairs;
	if (info.isDirectory()) {
		const summary = await readFile(path.join(source, 'summary.json'), 'utf8').then(JSON.parse, () => null);
		if (summary?.games) pairs = gamePairs(summary.games, { newArm, oldArm, metric, target: target ?? metric.target });
		else {
			// The room definitions carry each exit-code room's own pass rule (survival, passWhen), as the batch scorer reads them.
			const plan = await roomPlan(source);
			pairs = roomPairs(await collectRuns(source, null, await roomMeta(source)), { newArm, oldArm, metric, plan });
		}
	} else {
		const raw = JSON.parse(await readFile(source, 'utf8'));
		const rows = Array.isArray(raw) ? raw : raw?.rows;
		if (!Array.isArray(rows)) throw new Error(`${source}: a rows file is a list of { arm, key, copy?, outcome | value } rows, or { rows: [...] }`);
		pairs = rowPairs(rows, { newArm, oldArm, metric });
	}
	return pairs;
}

/** A room batch's planned copies: batch.json's list when the batch ended, else commands.txt's @ROOM lines (still playing). */
async function roomPlan(source) {
	const batch = await readFile(path.join(source, 'batch.json'), 'utf8').then(JSON.parse, () => null);
	// An ended batch: its rooms, then the top-up copies its outcomes name.
	if (Array.isArray(batch?.rooms)) return { names: [...new Set([...batch.rooms, ...(batch.outcomes ?? []).filter(Boolean).map(outcome => outcome.room)])], ended: true };
	const commands = await readFile(path.join(source, 'commands.txt'), 'utf8').catch(() => null);
	if (commands === null) return null;
	const names = [...new Set(commands.split('\n').map(line => /^@(\S+)/.exec(line.trim())?.[1]).filter(Boolean))];
	return { names, ended: false };
}

const COPY_NAME = /^(.+)\.c(\d+)$/;
const instanceOf = name => { const match = COPY_NAME.exec(name); return match ? { room: match[1], copy: Number(match[2]) } : { room: name, copy: 1 }; };

/**
 * Planned order for copies of several rooms: copy 1 of every room, then copy 2, and so on (rooms in the order they are
 * first named), the order a batch under a card plays them (lib/room-card.mjs interleaveCopies).
 */
function plannedOrder(items, roomOf, copyOf) {
	const first = new Map();
	items.forEach(item => { if (!first.has(roomOf(item))) first.set(roomOf(item), first.size); });
	return [...items].sort((x, y) => copyOf(x) - copyOf(y) || first.get(roomOf(x)) - first.get(roomOf(y)));
}

/** A pass value: true/false, 1/0, or the verdicts PASS/FAIL. Anything else (INVALID, LOST, a typo) is unknown. */
function passValue(v) {
	if (v === true || v === 1 || v === 'PASS') return true;
	if (v === false || v === 0 || v === 'FAIL') return false;
	return undefined;
}

/**
 * room-batch runs: the arms of one room copy, row by row. Invalid and lost rows leave their pair unknown. With the
 * batch's plan, copies are read in planned order and a copy not yet home ends the list while the batch plays.
 */
export function roomPairs(runs, { newArm, oldArm, metric, plan = null }) {
	if (metric.kind === 'time' && !metric.field) throw new Error('a time card on rooms names the measured row field (metric.field, for example seconds)');
	const value = run => {
		if (!run || !['PASS', 'FAIL'].includes(run.verdict)) return undefined;
		if (metric.kind === 'pass') return run.verdict === 'PASS';
		const v = run[metric.field ?? 'deaths'];
		if (metric.kind === 'time' && v === null) return null;
		return Number.isFinite(v) ? v : undefined;
	};
	const copies = new Map();
	for (const name of plan?.names ?? []) { const { room, copy } = instanceOf(name); copies.set(`${room}#${copy}`, { room, copy, arms: {}, home: false }); }
	for (const run of runs) {
		const key = `${run.room}#${run.copy}`;
		if (!copies.has(key)) copies.set(key, { room: run.room, copy: run.copy, arms: {}, home: false });
		copies.get(key).home = true;
		(copies.get(key).arms[run.arm] ??= []).push(run);
	}
	const pairs = [];
	for (const { room, copy, arms, home } of plannedOrder([...copies.values()], c => c.room, c => c.copy)) {
		// A copy the plan names that has not come home: still playing (the list ends here), or lost once the batch ended.
		if (!home) { if (plan && !plan.ended) { pairs.pending = `${room}.c${copy}`; break; } pairs.push({ key: `${room}.c${copy}#1`, room, newValue: null, oldValue: null, outcome: null }); continue; }
		const a = arms[newArm] ?? [], b = arms[oldArm] ?? [];
		for (let i = 0; i < Math.max(a.length, b.length, 1); i++) {
			const n = value(a[i]), o = value(b[i]);
			pairs.push({ key: `${room}.c${copy}#${i + 1}`, room, newValue: n ?? null, oldValue: o ?? null, outcome: n === undefined || o === undefined ? null : pairOutcome(metric, n, o) });
		}
	}
	return pairs;
}

/** checkpoint-batch games: the arms of one save point repeat, on the target milestone, repeat 1 of every save point first. */
export function gamePairs(games, { newArm, oldArm, metric, target }) {
	if (!target) throw new Error('--target ID names the milestone a checkpoint batch is judged on (the card\'s metric.target)');
	const value = game => {
		const reached = game?.score?.known ? game.score.targets?.[target] : undefined;
		if (reached === undefined || reached === null) return undefined;
		if (metric.kind === 'time') return reached === false ? null : Number.isFinite(reached) ? reached : undefined;
		if (metric.kind === 'pass') return reached !== false;
		const v = game.score[metric.field ?? 'deaths'];
		return Number.isFinite(v) ? v : undefined;
	};
	// Game ids are SAVEPOINT-rN-ARM, and an arm name may itself hold -rN-, so the arm is matched as a known suffix.
	const byRepeat = new Map();
	for (const game of games) {
		const arm = [newArm, oldArm].find(name => String(game.id).endsWith(`-${name}`));
		const match = arm ? /^(.*)-r(\d+)$/.exec(game.id.slice(0, -arm.length - 1)) : null;
		if (!match) continue;
		const key = `${match[1]}-r${match[2]}`;
		if (!byRepeat.has(key)) byRepeat.set(key, { savepoint: match[1], repeat: Number(match[2]), arms: {} });
		byRepeat.get(key).arms[arm] = game;
	}
	const pairs = [];
	for (const { savepoint, repeat, arms } of plannedOrder([...byRepeat.values()], r => r.savepoint, r => r.repeat)) {
		const playing = [arms[newArm], arms[oldArm]].some(game => !game || ['queued', 'running'].includes(game.state));
		if (playing) { pairs.pending = `${savepoint}-r${repeat}`; break; }
		const n = value(arms[newArm]), o = value(arms[oldArm]);
		pairs.push({ key: `${savepoint}-r${repeat}`, newValue: n ?? null, oldValue: o ?? null, outcome: n === undefined || o === undefined ? null : pairOutcome(metric, n, o) });
	}
	return pairs;
}

/**
 * Generic rows: one key and copy pair up in file order. A pass row's outcome or value is true/false, 1/0 or PASS/FAIL;
 * a count is a number; a time is minutes, or null for never reached. Anything else is unknown. Pairs go in planned
 * order: copy 1 of every key (in the order keys first appear), then copy 2, and so on.
 */
export function rowPairs(rows, { newArm, oldArm, metric }) {
	const groups = new Map();
	for (const row of rows) {
		if (!row || typeof row !== 'object') continue;
		const key = `${row.key}#${row.copy ?? 1}`;
		if (!groups.has(key)) groups.set(key, { key: String(row.key), copy: Number(row.copy ?? 1), arms: { [newArm]: [], [oldArm]: [] } });
		(groups.get(key).arms[row.arm] ??= []).push(row);
	}
	const value = row => {
		if (!row) return undefined;
		const v = 'value' in row ? row.value : row.outcome;
		if (metric.kind === 'pass') return passValue(v);
		if (metric.kind === 'time' && v === null) return null;
		return Number.isFinite(v) ? v : undefined;
	};
	const pairs = [];
	for (const { key, copy, arms } of plannedOrder([...groups.values()], g => g.key, g => g.copy)) {
		const a = arms[newArm], b = arms[oldArm];
		for (let i = 0; i < Math.max(a.length, b.length); i++) {
			const n = value(a[i]), o = value(b[i]);
			pairs.push({ key: `${key}#${copy}#${i + 1}`, newValue: n ?? null, oldValue: o ?? null, outcome: n === undefined || o === undefined ? null : pairOutcome(metric, n, o) });
		}
	}
	return pairs;
}

const pct = (x, digits = 0) => `${(x * 100).toFixed(digits)}%`;

/** A seeded shuffle (mulberry32), so a backtest prints the same numbers every time. */
export function shuffled(list, seed) {
	let s = seed >>> 0;
	const random = () => { s = (s + 0x6D2B79F5) >>> 0; let t = s; t = Math.imul(t ^ (t >>> 15), t | 1); t ^= t + Math.imul(t ^ (t >>> 7), t | 61); return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
	const out = [...list];
	for (let i = out.length - 1; i > 0; i--) { const j = Math.floor(random() * (i + 1)); [out[i], out[j]] = [out[j], out[i]]; }
	return out;
}

/** The rule over recorded pairs, in recorded order and in `orders` shuffles: where it stops and what it saves. */
export function backtest(card, pairs, { orders = 200, seed = 1 } = {}) {
	const rule = makeRule(card);
	const counted = pairs.filter(pair => pair.outcome !== null);
	const outcomes = list => list.map(pair => pair.outcome);
	const recorded = judgeSequence(rule, outcomes(pairs));
	// Every pair read up to the stop was played, unknown ones too; a test that never stopped played them all.
	const usedPairs = recorded.verdict === 'RUNNING' ? pairs.length : recorded.consumed;
	const runs = []; const verdicts = {};
	for (let k = 0; k < orders; k++) {
		const result = judgeSequence(rule, outcomes(shuffled(counted, seed + k)));
		runs.push(result.verdict === 'RUNNING' ? counted.length : result.consumed); verdicts[result.verdict] = (verdicts[result.verdict] ?? 0) + 1;
	}
	runs.sort((a, b) => a - b);
	const quantile = q => runs[Math.min(runs.length - 1, Math.floor(q * runs.length))];
	const wins = counted.filter(pair => pair.outcome > 0).length, losses = counted.filter(pair => pair.outcome < 0).length;
	return {
		card: cardHash(card), rule: rule.rule, recordedPairs: pairs.length, countedPairs: counted.length, unknownPairs: pairs.length - counted.length,
		allPairs: { wins, losses, ties: counted.length - wins - losses },
		inPlannedOrder: { verdict: recorded.verdict, pairs: recorded.pairs, played: usedPairs, wins: recorded.wins, losses: recorded.losses, why: recorded.why },
		shuffled: orders ? { orders, verdicts, medianPairs: quantile(0.5), p90Pairs: quantile(0.9), maxPairs: runs[runs.length - 1] } : null,
		saved: { recordedRuns: 2 * pairs.length, usedRuns: 2 * usedPairs, share: pairs.length ? Math.round(100 * (1 - usedPairs / pairs.length)) : null },
	};
}

function parseArgs(argv) {
	const [command, cardFile, source, ...rest] = argv;
	const options = { command, cardFile, source };
	for (let i = 0; i < rest.length; i++) {
		const flag = rest[i];
		const take = () => { const v = rest[++i]; if (v === undefined) throw new Error(`${flag} wants a value`); return v; };
		if (flag === '--new') options.newArm = take();
		else if (flag === '--old') options.oldArm = take();
		else if (flag === '--target') options.target = take();
		else if (flag === '--json') options.json = take();
		else if (flag === '--orders') options.orders = Number(take());
		else if (flag === '--seed') options.seed = Number(take());
		else throw new Error(`unknown option ${flag}`);
	}
	return options;
}

async function main(argv) {
	const options = parseArgs(argv);
	if (!['plan', 'judge', 'backtest'].includes(options.command) || !options.cardFile) {
		console.log('usage: verdict.mjs plan CARD.json | judge CARD.json SOURCE --new ARM --old ARM | backtest CARD.json SOURCE --new ARM --old ARM [--orders K]');
		return 4;
	}
	const card = await loadCard(options.cardFile);
	if (options.command === 'plan') { console.log(planText(card).text); return 0; }
	if (!options.source || !options.newArm || !options.oldArm) throw new Error('judge and backtest want SOURCE --new ARM --old ARM');
	const pairs = await readPairs(options.source, { newArm: options.newArm, oldArm: options.oldArm, metric: card.metric, target: options.target });
	if (!pairs.length && !pairs.pending) { console.error('no pairs found'); return 4; }
	// A mistyped arm would otherwise read as a batch still playing (exit 3) for ever.
	const seen = { new: pairs.some(pair => pair.newValue !== null), old: pairs.some(pair => pair.oldValue !== null) };
	if (pairs.length && !pairs.pending && (!seen.new || !seen.old)) {
		console.error(`no scored run for ${[!seen.new && `--new ${options.newArm}`, !seen.old && `--old ${options.oldArm}`].filter(Boolean).join(' or ')} in ${options.source}: check the arm names (every pair is unknown)`);
		return 4;
	}
	if (options.command === 'backtest') {
		const result = backtest(card, pairs, { orders: options.orders ?? 200, seed: options.seed ?? 1 });
		if (options.json) await writeFile(options.json, JSON.stringify(result, null, 2));
		console.log(JSON.stringify(result, null, 2));
		return 0;
	}
	const rule = makeRule(card);
	const result = judgeSequence(rule, pairs.map(pair => pair.outcome));
	const unknown = pairs.filter(pair => pair.outcome === null).length;
	// The cost is every pair played up to the verdict, unknown ones included.
	const spent = cost(card, result.verdict === 'RUNNING' ? pairs.length : result.consumed);
	const out = { card: cardHash(card), question: card.question, verdict: result.verdict, why: result.why, pairs: result.pairs, wins: result.wins, losses: result.losses, ties: result.ties, unknownPairs: unknown, signP: result.signP, spent };
	if (options.json) await writeFile(options.json, JSON.stringify({ ...out, trace: result.trace }, null, 2));
	const waiting = pairs.pending ? `; reading stops at ${pairs.pending}, still playing` : '';
	console.log(`${out.verdict}: ${out.why ?? ''}\n${out.pairs} pairs at the last look (${out.wins} won, ${out.losses} lost, ${out.ties} tied; ${unknown} unknown, not counted${waiting}); sign test p ${out.signP}; card ${out.card}`);
	return EXIT[out.verdict] ?? (NOT_A_GAIN.has(out.verdict) ? 1 : 4);
}

// Compared as real paths: on Windows, through a symlink, or under a folder with a space, the URL and argv differ in form.
const realPath = file => { try { return realpathSync(file); } catch { return path.resolve(file); } };
if (process.argv[1] && realPath(process.argv[1]) === realPath(fileURLToPath(import.meta.url))) {
	main(process.argv.slice(2)).then(code => { process.exitCode = code; }, error => { console.error(error.message); process.exitCode = 4; });
}

