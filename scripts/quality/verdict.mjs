#!/usr/bin/env node
// A/B verdicts from a test card: state the question, the bar and the most runs first, then stop as soon as the answer
// is clear (lib/sequential.mjs has the rule and its exact error rates).
//
//   node scripts/quality/verdict.mjs plan CARD.json
//       Prints the rule in words, its chance of a false pass, and the runs, machine hours and model calls it expects
//       when the change does nothing and when it meets the bar, beside what a one-time Fisher test of the same power needs.
//   node scripts/quality/verdict.mjs judge CARD.json SOURCE --new ARM --old ARM [--json OUT]
//       The verdict over the pairs so far, read in planned order (copy 1 of every room or save point, then copy 2, ...)
//       and only at the card's looks; a copy still playing ends the reading. Exit 0 PASS, 1 FAIL/WORSE/HOPELESS,
//       2 INCONCLUSIVE, 3 still running (no stop yet), 4 a bad card, no pairs, or an arm with no scored run.
//   node scripts/quality/verdict.mjs backtest CARD.json SOURCE --new ARM --old ARM [--orders K] [--seed S]
//       Replays recorded pairs through the rule, in planned order and in K shuffled orders, and says where it would
//       have stopped and what that saves against playing every recorded run (unknown pairs played before the stop count).
//
// SOURCE is one of:
//   a room-batch output folder (OUT/rooms/...): pairs are the two arms of one room copy, row by row;
//   a checkpoint-batch output folder (OUT/summary.json): pairs are the arms of one save point repeat, scored on the
//     milestone the card names (metric.target)
//     (minutes when reached, false when not, unknown otherwise);
//   a JSON rows file: [{ arm, key, copy?, outcome | value }] (or { rows: [...] }); rows of one key and copy pair up in
//     file order. Pass: true/false, 1/0 or PASS/FAIL; count: a number; time: minutes, or null for never reached.
//     Anything else is unknown, never a pass.
// The card (see `plan`) must name question, stage, pairing, metric, base, bar, maxPairs and perRun before it runs.

import { readFile, readdir, stat, writeFile } from 'node:fs/promises';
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
export async function readPairs(source, { newArm, oldArm, metric }) {
	const info = await stat(source);
	let pairs;
	if (info.isDirectory()) {
		const text = await readFile(path.join(source, 'summary.json'), 'utf8').catch(() => null);
		let summary = null;
		// checkpoint-batch rewrites summary.json in place on every pass, so a reading can land mid-write: still playing.
		if (text !== null) try { summary = JSON.parse(text); } catch { return Object.assign([], { kind: 'games', pending: 'summary.json (being rewritten)' }); }
		if (summary?.games) {
			// The card names the milestone (its hash covers it), so a reading can never judge one the card did not name.
			if (metric.kind !== 'count' && !metric.target) throw new Error('a checkpoint batch is judged on the milestone the card names: give the card a metric.target');
			pairs = Object.assign(gamePairs(summary.games, { newArm, oldArm, metric, target: metric.target ?? null }), { kind: 'games' });
		} else {
			// The room definitions carry each exit-code room's own pass rule (survival, passWhen), as the batch scorer reads them.
			const plan = await roomPlan(source);
			pairs = Object.assign(roomPairs(await collectRuns(source, null, await roomMeta(source)), { newArm, oldArm, metric, plan }), { kind: 'rooms' });
		}
	} else {
		const raw = JSON.parse(await readFile(source, 'utf8'));
		const rows = Array.isArray(raw) ? raw : raw?.rows;
		if (!Array.isArray(rows)) throw new Error(`${source}: a rows file is a list of { arm, key, copy?, outcome | value } rows, or { rows: [...] }`);
		pairs = rowPairs(rows, { newArm, oldArm, metric });
	}
	return pairs;
}

/**
 * A room batch's plan: the rooms commands.txt names, the same list while it plays and after it ends, so a later reading
 * only extends an earlier one. ended is true once batch.json exists. Without commands.txt, batch.json's rooms.
 */
async function roomPlan(source) {
	const batch = await readFile(path.join(source, 'batch.json'), 'utf8').then(JSON.parse, () => null);
	const ended = Array.isArray(batch?.rooms);
	const commands = await readFile(path.join(source, 'commands.txt'), 'utf8').catch(() => null);
	const retrying = ended ? new Set() : await setupErrors(source);
	if (commands !== null) return { names: commandRooms(commands), ended, retrying };
	return ended ? { names: [...new Set(batch.rooms)], ended, retrying } : null;
}

/**
 * Copies whose done.json reports that the machine could not set the room up (lib/room-batch-run.mjs): nothing played,
 * and the batch tries the copy again on another machine, so while it plays the copy has not come home yet.
 */
async function setupErrors(source) {
	const roomsDir = path.join(source, 'rooms');
	const names = (await readdir(roomsDir).catch(() => [])).filter(name => !name.startsWith('.'));
	const failed = new Set();
	for (const name of names) {
		const done = await readFile(path.join(roomsDir, name, 'done.json'), 'utf8').then(JSON.parse).catch(() => null);
		if (done?.error) { const { room, copy } = instanceOf(name); failed.add(`${room}#${copy}`); }
	}
	return failed;
}

/** The room names of a commands file, as room-batch names them (parseCommands): @NAME[:ARM] lines, else c01, c02, ... */
export function commandRooms(text) {
	const names = [];
	let index = 0;
	for (const raw of text.split(/\r?\n/)) {
		const line = raw.trim();
		if (!line || line.startsWith('#')) continue;
		index++;
		const label = line.startsWith('@') ? line.slice(1).split(/\s+/, 1)[0] : `c${String(index).padStart(2, '0')}`;
		names.push(label.split(':')[0]);
	}
	return [...new Set(names)];
}

const COPY_NAME = /^(.+)\.c(\d+)$/;
const instanceOf = name => { const match = COPY_NAME.exec(name); return match ? { room: match[1], copy: Number(match[2]) } : { room: name, copy: 1 }; };

/**
 * Planned order for copies of several rooms: copy 1 of every room, then copy 2, and so on. Rooms rank in the order they
 * are first named, or by name when byName is set. room-batch.mjs --card plays copies in this order (interleaveCopies in
 * lib/room-card.mjs); a batch without a card plays its file order, so a reading may wait longer for its next pair.
 */
function plannedOrder(items, roomOf, copyOf, { byName = false } = {}) {
	const first = new Map();
	items.forEach(item => { if (!first.has(roomOf(item))) first.set(roomOf(item), first.size); });
	const rank = byName ? (x, y) => (roomOf(x) < roomOf(y) ? -1 : roomOf(x) > roomOf(y) ? 1 : 0) : (x, y) => first.get(roomOf(x)) - first.get(roomOf(y));
	return [...items].sort((x, y) => copyOf(x) - copyOf(y) || rank(x, y));
}

/** A pass value: true/false, 1/0, or the verdicts PASS/FAIL. Anything else (INVALID, LOST, a typo) is unknown. */
function passValue(v) {
	if (v === true || v === 1 || v === 'PASS') return true;
	if (v === false || v === 0 || v === 'FAIL') return false;
	return undefined;
}

/**
 * room-batch runs: the arms of one room copy, row by row. Invalid and lost rows leave their pair unknown. With the
 * batch's plan, the copies it names are read first in planned order, and one not yet home ends the list while the batch
 * plays. Copies it does not name (top-ups) come after them by name, read only once the batch ended. So each reading
 * extends the one before it.
 */
export function roomPairs(runs, { newArm, oldArm, metric, plan = null }) {
	if (metric.kind === 'time' && !metric.field) throw new Error('a time card on rooms names the measured row field (metric.field, for example seconds)');
	const value = run => {
		if (!run || !['PASS', 'FAIL'].includes(run.verdict)) return undefined;
		if (metric.kind === 'pass') return run.verdict === 'PASS';
		// A time to a goal: a fail never reached it (null), whatever time the row took; a pass without a time is unknown.
		if (metric.kind === 'time') return run.verdict === 'FAIL' ? null : Number.isFinite(run[metric.field]) ? run[metric.field] : undefined;
		const v = run[metric.field ?? 'deaths'];
		return Number.isFinite(v) ? v : undefined;
	};
	const copies = new Map();
	for (const name of plan?.names ?? []) { const { room, copy } = instanceOf(name); copies.set(`${room}#${copy}`, { room, copy, arms: {}, home: false, planned: true }); }
	for (const run of runs) {
		const key = `${run.room}#${run.copy}`;
		if (!copies.has(key)) copies.set(key, { room: run.room, copy: run.copy, arms: {}, home: false, planned: plan === null });
		// A copy that could not be set up goes back in the queue: not home while the batch plays.
		if (!plan?.retrying?.has(key)) copies.get(key).home = true;
		(copies.get(key).arms[run.arm] ??= []).push(run);
	}
	const all = [...copies.values()];
	const order = [...plannedOrder(all.filter(c => c.planned), c => c.room, c => c.copy),
		...all.filter(c => !c.planned).sort((x, y) => (x.room < y.room ? -1 : x.room > y.room ? 1 : x.copy - y.copy))];
	const pairs = [];
	for (const { room, copy, arms, home, planned } of order) {
		if (plan && !plan.ended && !planned) { pairs.pending = `${room}.c${copy} (not in the plan: read once the batch ends)`; break; }
		// A copy the plan names that has not come home: still playing (the list ends here), or lost once the batch ended.
		if (!home) { if (plan && !plan.ended) { pairs.pending = `${room}.c${copy}`; break; } pairs.push({ key: `${room}.c${copy}#1`, room, newValue: null, oldValue: null, newKnown: false, oldKnown: false, outcome: null }); continue; }
		const a = arms[newArm] ?? [], b = arms[oldArm] ?? [];
		for (let i = 0; i < Math.max(a.length, b.length, 1); i++) {
			const n = value(a[i]), o = value(b[i]);
			pairs.push({ key: `${room}.c${copy}#${i + 1}`, room, newValue: n ?? null, oldValue: o ?? null, newKnown: n !== undefined, oldKnown: o !== undefined, outcome: n === undefined || o === undefined ? null : pairOutcome(metric, n, o) });
		}
	}
	return pairs;
}

/** checkpoint-batch games: the arms of one save point repeat, on the target milestone, repeat 1 of every save point first. */
export function gamePairs(games, { newArm, oldArm, metric, target }) {
	if (!target && metric.kind !== 'count') throw new Error('--target ID names the milestone a checkpoint batch is judged on (the card\'s metric.target)');
	const value = game => {
		if (!game?.score?.known) return undefined;
		// A count (deaths) stands on its own; an inherited or unknown milestone does not hide it.
		if (metric.kind === 'count') { const v = game.score[metric.field ?? 'deaths']; return Number.isFinite(v) ? v : undefined; }
		const reached = game.score.targets?.[target];
		if (reached === undefined || reached === null) return undefined;
		if (metric.kind === 'time') return reached === false ? null : Number.isFinite(reached) ? reached : undefined;
		return reached !== false;
	};
	// Game ids are SAVEPOINT-rN-ARM, and an arm name may itself hold -rN-, so the arm is matched as a known suffix.
	const byRepeat = new Map();
	const armGames = { [newArm]: 0, [oldArm]: 0 };
	for (const game of games) {
		// Longest name first, and only where the rest parses: with arms new and not-new, x-r1-not-new is not-new's.
		let arm = null, match = null;
		for (const name of [newArm, oldArm].sort((x, y) => y.length - x.length)) {
			if (!String(game.id).endsWith(`-${name}`)) continue;
			match = /^(.*)-r(\d+)$/.exec(game.id.slice(0, -name.length - 1));
			if (match) { arm = name; break; }
		}
		if (!match) continue;
		armGames[arm] += 1;
		const key = `${match[1]}-r${match[2]}`;
		if (!byRepeat.has(key)) byRepeat.set(key, { savepoint: match[1], repeat: Number(match[2]), arms: {} });
		byRepeat.get(key).arms[arm] = game;
	}
	const pairs = [];
	// An arm with no game at all is a wrong name, never a batch still playing.
	const missing = [newArm, oldArm].filter(arm => armGames[arm] === 0);
	if (missing.length) { pairs.missingArms = missing; return pairs; }
	// Save points by name: summary.json moves a requeued game to the front, so its order is not stable.
	for (const { savepoint, repeat, arms } of plannedOrder([...byRepeat.values()], r => r.savepoint, r => r.repeat, { byName: true })) {
		// A save point whose plan gave it only one of the arms is not a pair. Queued or running: the list ends here.
		if (!arms[newArm] || !arms[oldArm]) continue;
		if ([arms[newArm], arms[oldArm]].some(game => ['queued', 'running'].includes(game.state))) { pairs.pending = `${savepoint}-r${repeat}`; break; }
		const n = value(arms[newArm]), o = value(arms[oldArm]);
		pairs.push({ key: `${savepoint}-r${repeat}`, newValue: n ?? null, oldValue: o ?? null, newKnown: n !== undefined, oldKnown: o !== undefined, outcome: n === undefined || o === undefined ? null : pairOutcome(metric, n, o) });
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
			pairs.push({ key: `${key}#${copy}#${i + 1}`, newValue: n ?? null, oldValue: o ?? null, newKnown: n !== undefined, oldKnown: o !== undefined, outcome: n === undefined || o === undefined ? null : pairOutcome(metric, n, o) });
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
		else if (flag === '--target') throw new Error('--target is not an option: the card names the milestone it is judged on (metric.target)');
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
	const pairs = await readPairs(options.source, { newArm: options.newArm, oldArm: options.oldArm, metric: card.metric });
	if (pairs.missingArms?.length) { console.error(`no game for ${pairs.missingArms.join(' or ')} in ${options.source}: check the arm names`); return 4; }
	if (!pairs.length && !pairs.pending) { console.error('no pairs found'); return 4; }
	// A mistyped arm would otherwise read as a batch still playing (exit 3) for ever.
	// Known, not non-null: on a time card null is a real result (never reached).
	const seen = { new: pairs.some(pair => pair.newKnown), old: pairs.some(pair => pair.oldKnown) };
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
	const lock = await readLock(options, card);
	const result = lock?.result ?? judgeSequence(rule, pairs.map(pair => pair.outcome));
	if (lock === null && STOPPED.has(result.verdict)) await writeLock(options, card, result, pairs);
	const drift = lock ? lock.read.filter(([key, outcome], i) => pairs[i]?.key !== key || pairs[i]?.outcome !== outcome).length : 0;
	if (drift) console.error(`note: ${drift} of the ${lock.read.length} pairs read before the verdict locked now read differently; the locked verdict stands`);
	// A locked verdict gives the unknown count of the reading it was locked on.
	const unknown = lock ? lock.unknown ?? lock.read.filter(([, outcome]) => outcome === null).length : pairs.filter(pair => pair.outcome === null).length;
	// The cost is every pair played up to the verdict, unknown ones included.
	const spent = cost(card, result.verdict === 'RUNNING' ? pairs.length : result.consumed);
	const out = { card: cardHash(card), question: card.question, verdict: result.verdict, why: result.why, pairs: result.pairs, wins: result.wins, losses: result.losses, ties: result.ties, unknownPairs: unknown, signP: result.signP, spent };
	if (options.json) await writeFile(options.json, JSON.stringify({ ...out, trace: result.trace }, null, 2));
	const waiting = lock ? `; locked when first given${drift ? `, ${drift} pairs since changed` : ''}` : pairs.pending ? `; reading stops at ${pairs.pending}, still playing` : '';
	console.log(`${out.verdict}: ${out.why ?? ''}\n${out.pairs} pairs at the last look (${out.wins} won, ${out.losses} lost, ${out.ties} tied; ${unknown} unknown, not counted${waiting}); sign test p ${out.signP}; card ${out.card}`);
	return EXIT[out.verdict] ?? (NOT_A_GAIN.has(out.verdict) ? 1 : 4);
}

// A verdict, once given on a batch folder, is written to verdict-lock.json and given again on every later reading, so
// pairs that come home later can never turn it into a different one. Keyed by card and arms.
const STOPPED = new Set(['PASS', 'FAIL', 'WORSE', 'HOPELESS', 'INCONCLUSIVE']);
const lockFile = options => path.join(options.source, 'verdict-lock.json');
// The card's hash covers the milestone it names (metric.target), so the key needs no --target.
const lockKey = (options, card) => `${cardHash(card)} ${options.newArm} ${options.oldArm}`;
export async function readLock(options, card) {
	if (!(await stat(options.source)).isDirectory()) return null;
	const locks = await readFile(lockFile(options), 'utf8').then(JSON.parse, () => ({}));
	return locks[lockKey(options, card)] ?? null;
}
export async function writeLock(options, card, result, pairs) {
	if (!(await stat(options.source)).isDirectory()) return;
	const locks = await readFile(lockFile(options), 'utf8').then(JSON.parse, () => ({}));
	const read = pairs.slice(0, result.consumed).map(pair => [pair.key, pair.outcome]);
	const unknown = read.filter(([, outcome]) => outcome === null).length;
	locks[lockKey(options, card)] = { at: new Date().toISOString(), result: { ...result, trace: undefined }, read, unknown };
	await writeFile(lockFile(options), `${JSON.stringify(locks, null, 1)}\n`);
}

// Compared as real paths: on Windows, through a symlink, or under a folder with a space, the URL and argv differ in form.
const realPath = file => { try { return realpathSync(file); } catch { return path.resolve(file); } };
if (process.argv[1] && realPath(process.argv[1]) === realPath(fileURLToPath(import.meta.url))) {
	main(process.argv.slice(2)).then(code => { process.exitCode = code; }, error => { console.error(error.message); process.exitCode = 4; });
}

