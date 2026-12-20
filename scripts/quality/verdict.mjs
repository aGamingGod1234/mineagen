#!/usr/bin/env node
// A/B verdicts from a test card: state the question, the bar and the most runs first, then stop as soon as the answer
// is clear (lib/sequential.mjs has the rule and its exact error rates).
//
//   node scripts/quality/verdict.mjs plan CARD.json
//       Prints the rule in words, its chance of a false pass, and the runs, machine hours and model calls it expects
//       when the change does nothing and when it meets the bar, beside what a one-time Fisher test of the same power needs.
//   node scripts/quality/verdict.mjs judge CARD.json SOURCE --new ARM --old ARM [--target ID] [--json OUT]
//       The verdict over the pairs finished so far, in the order they finished. Exit 0 PASS, 1 FAIL/WORSE/HOPELESS,
//       2 INCONCLUSIVE, 3 still running (no stop yet), 4 a bad card or no pairs.
//   node scripts/quality/verdict.mjs backtest CARD.json SOURCE --new ARM --old ARM [--target ID] [--orders K] [--seed S]
//       Replays recorded pairs through the rule, in recorded order and in K shuffled orders, and says where it would
//       have stopped and what that saves against playing every recorded run.
//
// SOURCE is one of:
//   a room-batch output folder (OUT/rooms/...): pairs are the two arms of one room copy, row by row;
//   a checkpoint-batch output folder (OUT/summary.json): pairs are the arms of one save point repeat, scored on --target
//     (minutes when reached, false when not, unknown otherwise);
//   a JSON rows file: [{ arm, key, copy?, t?, outcome | value }] (or { rows: [...] }); rows of one key and copy pair up
//     in file order, and pairs are ordered by their later row's t when every row has one.
// The card (see `plan`) must name question, stage, pairing, metric, base, bar, maxPairs and perRun before it runs.

import { readFile, stat, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { collectRuns, fisher } from './lib/benchmark-score.mjs';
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
	const fixed = fixedSampleSize(card.base, Math.min(1, card.base + card.bar), { alpha: rule.alpha, power: 1 - rule.beta, fisherTest: fisher, max: 400 });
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
		fixed ? `A one-time Fisher test with the same power plays ${fixed} runs an arm (${c(fixed)}).` : 'A one-time Fisher test needs more than 400 runs an arm for this bar.',
	];
	if (card.perRun.calls > 0 && card.budget?.calls < cost(card, rule.maxPairs).calls) lines.push(`WARNING: the worst case spends ${cost(card, rule.maxPairs).calls} calls, over the budget of ${card.budget.calls}; lower maxPairs or raise the budget before it runs.`);
	return { text: lines.join('\n'), rule, none, atBar, fixed };
}

function metricText(metric) {
	if (metric.kind === 'pass') return `passes${metric.target ? ` (${metric.target})` : ''}`;
	if (metric.kind === 'time') return `time to ${metric.target ?? 'the target'}, earlier is better, never reached loses`;
	return `${metric.field ?? 'count'}, ${metric.better} is better`;
}

/** Pairs from a source, in the order they finished: [{ key, outcome, t, newValue, oldValue }]. */
export async function readPairs(source, { newArm, oldArm, metric, target = null }) {
	const info = await stat(source);
	if (info.isDirectory()) {
		const summary = await readFile(path.join(source, 'summary.json'), 'utf8').then(JSON.parse, () => null);
		if (summary?.games) return gamePairs(summary.games, { newArm, oldArm, metric, target: target ?? metric.target });
		return roomPairs(await collectRuns(source), { newArm, oldArm, metric });
	}
	const raw = JSON.parse(await readFile(source, 'utf8'));
	return rowPairs(Array.isArray(raw) ? raw : raw.rows, { newArm, oldArm, metric });
}

/** room-batch runs: the arms of one room copy, row by row. Invalid and lost rows leave their pair unknown. */
export function roomPairs(runs, { newArm, oldArm, metric }) {
	const value = run => {
		if (!run || !['PASS', 'FAIL'].includes(run.verdict)) return null;
		if (metric.kind === 'pass') return run.verdict === 'PASS';
		const v = run[metric.field ?? 'deaths'];
		return Number.isFinite(v) ? v : null;
	};
	const copies = new Map();
	for (const run of runs) {
		const key = `${run.room}#${run.copy}`;
		if (!copies.has(key)) copies.set(key, { room: run.room, copy: run.copy, arms: {} });
		(copies.get(key).arms[run.arm] ??= []).push(run);
	}
	const pairs = [];
	for (const { room, copy, arms } of copies.values()) {
		const a = arms[newArm] ?? [], b = arms[oldArm] ?? [];
		for (let i = 0; i < Math.max(a.length, b.length); i++) {
			const n = value(a[i]), o = value(b[i]);
			const t = Math.max(a[i]?.wallSeconds ?? 0, b[i]?.wallSeconds ?? 0);
			pairs.push({ key: `${room}.c${copy}#${i + 1}`, room, newValue: n, oldValue: o, outcome: n === null || o === null ? null : pairOutcome(metric, n, o), t: null, wall: t });
		}
	}
	return pairs;
}

/** checkpoint-batch games: the arms of one save point repeat, on the target milestone. */
export function gamePairs(games, { newArm, oldArm, metric, target }) {
	if (!target) throw new Error('--target ID names the milestone a checkpoint batch is judged on (the card\'s metric.target)');
	const value = game => {
		const reached = game?.score?.known ? game.score.targets?.[target] : undefined;
		if (reached === undefined || reached === null) return undefined;
		if (metric.kind === 'time') return reached === false ? null : reached;
		if (metric.kind === 'pass') return reached !== false;
		const v = game.score[metric.field ?? 'deaths'];
		return Number.isFinite(v) ? v : undefined;
	};
	const byRepeat = new Map();
	for (const game of games) {
		const match = /^(.*)-r(\d+)-([a-z0-9-]+)$/.exec(game.id);
		if (!match) continue;
		const key = `${match[1]}-r${match[2]}`;
		(byRepeat.get(key) ?? byRepeat.set(key, {}).get(key))[match[3]] = game;
	}
	const pairs = [];
	for (const [key, arms] of byRepeat) {
		const n = value(arms[newArm]), o = value(arms[oldArm]);
		const t = Math.max(Date.parse(arms[newArm]?.done ?? '') || 0, Date.parse(arms[oldArm]?.done ?? '') || 0) || null;
		pairs.push({ key, newValue: n ?? null, oldValue: o ?? null, outcome: n === undefined || o === undefined ? null : pairOutcome(metric, n, o), t });
	}
	return orderByTime(pairs);
}

/** Generic rows: one key and copy pair up in file order; outcome is 1/0 (pass) or value is a number. */
export function rowPairs(rows, { newArm, oldArm, metric }) {
	const groups = new Map();
	rows.forEach((row, index) => {
		const key = `${row.key}#${row.copy ?? 1}`;
		if (!groups.has(key)) groups.set(key, { [newArm]: [], [oldArm]: [] });
		(groups.get(key)[row.arm] ??= []).push({ ...row, index });
	});
	const value = row => {
		if (!row) return undefined;
		const v = row.value ?? row.outcome;
		if (v === null || v === undefined) return undefined;
		return metric.kind === 'pass' ? Boolean(v) : v;
	};
	const pairs = [];
	for (const [key, arms] of groups) {
		const a = arms[newArm], b = arms[oldArm];
		for (let i = 0; i < Math.max(a.length, b.length); i++) {
			const n = value(a[i]), o = value(b[i]);
			const ts = [a[i]?.t, b[i]?.t];
			pairs.push({ key: `${key}#${i + 1}`, newValue: n ?? null, oldValue: o ?? null, outcome: n === undefined || o === undefined ? null : pairOutcome(metric, n, o),
				t: ts.every(x => x !== undefined && x !== null) ? Math.max(...ts.map(Number)) : null, index: Math.max(a[i]?.index ?? -1, b[i]?.index ?? -1) });
		}
	}
	return orderByTime(pairs);
}

const pct = (x, digits = 0) => `${(x * 100).toFixed(digits)}%`;
const orderByTime = pairs => pairs.every(pair => pair.t !== null) ? [...pairs].sort((x, y) => x.t - y.t) : [...pairs].sort((x, y) => (x.index ?? 0) - (y.index ?? 0));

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
	const runs = []; const verdicts = {};
	for (let k = 0; k < orders; k++) {
		const result = judgeSequence(rule, outcomes(shuffled(counted, seed + k)));
		runs.push(result.pairs); verdicts[result.verdict] = (verdicts[result.verdict] ?? 0) + 1;
	}
	runs.sort((a, b) => a - b);
	const quantile = q => runs[Math.min(runs.length - 1, Math.floor(q * runs.length))];
	const wins = counted.filter(pair => pair.outcome > 0).length, losses = counted.filter(pair => pair.outcome < 0).length;
	return {
		card: cardHash(card), rule: rule.rule, recordedPairs: pairs.length, countedPairs: counted.length, unknownPairs: pairs.length - counted.length,
		allPairs: { wins, losses, ties: counted.length - wins - losses },
		inRecordedOrder: { verdict: recorded.verdict, pairs: recorded.pairs, wins: recorded.wins, losses: recorded.losses, why: recorded.why },
		shuffled: orders ? { orders, verdicts, medianPairs: quantile(0.5), p90Pairs: quantile(0.9), maxPairs: runs[runs.length - 1] } : null,
		saved: { recordedRuns: 2 * pairs.length, usedRuns: 2 * recorded.pairs, share: pairs.length ? Math.round(100 * (1 - recorded.pairs / pairs.length)) : null },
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
	if (!pairs.length) { console.log('no pairs found'); return 4; }
	if (options.command === 'backtest') {
		const result = backtest(card, pairs, { orders: options.orders ?? 200, seed: options.seed ?? 1 });
		if (options.json) await writeFile(options.json, JSON.stringify(result, null, 2));
		console.log(JSON.stringify(result, null, 2));
		return 0;
	}
	const rule = makeRule(card);
	const result = judgeSequence(rule, pairs.map(pair => pair.outcome));
	const unknown = pairs.filter(pair => pair.outcome === null).length;
	const spent = cost(card, result.pairs);
	const out = { card: cardHash(card), question: card.question, verdict: result.verdict, why: result.why, pairs: result.pairs, wins: result.wins, losses: result.losses, ties: result.ties, unknownPairs: unknown, signP: result.signP, spent };
	if (options.json) await writeFile(options.json, JSON.stringify({ ...out, trace: result.trace }, null, 2));
	console.log(`${out.verdict}: ${out.why ?? ''}\n${out.pairs} pairs (${out.wins} won, ${out.losses} lost, ${out.ties} tied; ${unknown} unknown, not counted); sign test p ${out.signP}; card ${out.card}`);
	return EXIT[out.verdict] ?? (NOT_A_GAIN.has(out.verdict) ? 1 : 4);
}

if (import.meta.url === `file://${process.argv[1]}`) {
	main(process.argv.slice(2)).then(code => { process.exitCode = code; }, error => { console.error(error.message); process.exitCode = 4; });
}

