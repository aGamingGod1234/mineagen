#!/usr/bin/env node
// A/B verdicts from a test card: state the question, the bar and the most runs first, then stop as soon as the answer
// is clear (lib/sequential.mjs has the rule and its exact error rates).
//
//   node scripts/quality/verdict.mjs plan CARD.json
//       Prints the rule in words, its chance of a false pass, and the runs, machine hours and model calls it expects
//       when the change does nothing and when it meets the bar, beside what a one-time Fisher test of the same power needs.
//   node scripts/quality/verdict.mjs judge CARD.json SOURCE --new ARM --old ARM [--json OUT] [--room-rules FILE]
//       The verdict over the pairs so far, read in planned order (copy 1 of every room or save point, then copy 2, ...)
//       and only at the card's looks; a copy still playing ends the reading. Exit 0 PASS, 1 FAIL/WORSE/HOPELESS,
//       2 INCONCLUSIVE, 3 still running (no stop yet), 4 a bad card, no pairs, an arm with no run at all (a wrong name,
//       checked while a batch plays too), every pair unknown, or room rules missing or changed. An arm whose runs are
//       all unknown beside scored old runs is judged: those runs count as fails.
//   node scripts/quality/verdict.mjs backtest CARD.json SOURCE --new ARM --old ARM [--orders K] [--seed S] [--room-rules FILE]
//       Replays recorded pairs through the rule, in planned order and in K shuffled orders, and says where it would
//       have stopped and what that saves against playing every recorded run (unknown pairs played before the stop count).
//
// SOURCE is one of:
//   a room-batch output folder (OUT/rooms/...): pairs are the two arms of one room copy, row by row. An exit-code
//     room is judged by the pass rules the batch froze when it started (room-rules.json); a batch from before that has
//     none, and is read only with --room-rules FILE naming the rules it played under (a benchmark-rooms.json, or the
//     plan.json of the benchmark it belongs to);
//   a checkpoint-batch output folder (OUT/summary.json): pairs are the arms of one save point repeat, scored on the
//     milestone the card names (metric.target)
//     (minutes when reached, false when not, unknown otherwise);
//   a JSON rows file: [{ arm, key, copy?, outcome | value }] (or { rows: [...] }); rows of one key and copy pair up in
//     file order. Pass: true/false, 1/0 or PASS/FAIL; count: a number; time: minutes, or null for never reached.
//     Anything else is unknown, never a pass.
// The card (see `plan`) must name question, stage, pairing, metric, base, bar, maxPairs and perRun before it runs.
// A new-arm run that is unknown while the old arm's is scored counts as the new arm's worst result: a fail, never
// reached, or a loss on a count (countedOutcome in lib/sequential.mjs). A pair with only the old arm's run unknown, or
// both, is not counted.

import { readFile, stat, writeFile } from 'node:fs/promises';
import path from 'node:path';
import { realpathSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { collectRuns, fisher } from './lib/benchmark-score.mjs';
import { ROOM_RULES_FILE, copyNumber, copyOrder, exitCodeLine, frozenRoomRules, parseCommands, repeatGroup, roomRulesFrom, roomRulesHash } from './lib/room-batch-core.mjs';
import { NOT_A_GAIN, cardHash, cardProblems, correlatedPair, cost, countedOutcome, fixedSampleSize, goodBase, judgeSequence, makeRule, operating, withUnknownRuns } from './lib/sequential.mjs';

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
	// The good outcome's rate: for a count where lower is better, runs without the event, so the bar is a drop.
	const good = goodBase(card), lower = card.metric?.kind === 'count' && card.metric?.better === 'lower';
	// Unknown runs count as countedOutcome counts them, at the card's unknownShare (none when it gives none).
	const u = rule.unknownShare;
	// A new-arm unknown loses where the old arm's run was good, and on a count always (any count beats the worst one).
	const oldGood = card.metric?.kind === 'count' ? 1 : good;
	const none = operating(rule, withUnknownRuns(correlatedPair(good, good, rho), u, oldGood));
	const atBar = operating(rule, withUnknownRuns(correlatedPair(good, Math.min(1, good + card.bar), rho), u, oldGood));
	// fisher() is two-sided; at twice alpha it is the one-sided test of the same false-pass chance as the card's rule.
	const fixed = fixedSampleSize(good, Math.min(1, good + card.bar), { alpha: Math.min(0.5, 2 * rule.alpha), power: 1 - rule.beta, fisherTest: fisher, max: 400 });
	// Counted pairs to pairs played: a pair whose old-arm run is unknown is played but not counted.
	const c = pairs => { const x = cost(card, Math.ceil(pairs / (1 - u))); return `${x.runs} runs, ${x.machineHours} machine-hours, ${x.calls} model calls`; };
	const lines = [
		`Card ${cardHash(card)} (${rule.rule})`,
		`Question: ${card.question}`,
		`Starts at: ${card.stage}. Pairs share: ${card.pairing}. Metric: ${metricText(card.metric)}.`,
		lower ? `Bar: ${pct(card.base)} of runs with the counted event on the old arm down to at most ${pct(Math.max(0, card.base - card.bar))} on the new (-${pct(card.bar)}).`
			: `Bar: ${pct(card.base)} on the old arm to at least ${pct(Math.min(1, card.base + card.bar))} on the new (+${pct(card.bar)}).`,
		`Rule: look every ${rule.wave} pair(s) from pair ${rule.minPairs}, at most ${rule.maxPairs} pairs. PASS when the new arm wins enough of the pairs that differ (${pct(rule.theta1)} expected at the bar); FAIL when the evidence says it does not; HOPELESS when it cannot be winning ${pct(card.bar)} of pairs.`,
		`Unknown runs (INVALID, lost, unscored): a new-arm run that is unknown counts as its worst result (${card.metric?.kind === 'count' ? 'a loss on a count' : card.metric?.kind === 'time' ? 'never reached' : 'a fail'}); a pair whose old-arm run is unknown is played but not counted. ${u ? `The figures below assume ${pct(u)} of each arm's runs come back unknown, apart from their result.` : 'The figures below assume every run is scored (unknownShare on the card models unknown runs).'}`,
		`If the change does nothing: false PASS ${pct(none.PASS, 1)}, stops by pair ${none.p90Pairs} 9 times in 10, mean ${none.meanPairs} pairs (${c(Math.ceil(none.meanPairs))}); INCONCLUSIVE ${pct(none.INCONCLUSIVE, 1)}.`,
		`If it meets the bar: PASS ${pct(atBar.PASS, 1)}, mean ${atBar.meanPairs} pairs (${c(Math.ceil(atBar.meanPairs))}); INCONCLUSIVE ${pct(atBar.INCONCLUSIVE, 1)}.`,
		`Worst case: ${c(rule.maxPairs)}${u ? ` (${Math.ceil(rule.maxPairs / (1 - u))} pairs played for ${rule.maxPairs} counted)` : ''}${card.budget?.calls !== undefined ? `; call budget ${card.budget.calls}` : ''}.`,
		fixed ? `A one-time Fisher test (one-sided, same false-pass chance and power) plays ${fixed} runs an arm (${c(fixed)}).` : 'A one-time Fisher test (one-sided) needs more than 400 runs an arm for this bar.',
	];
	const worst = cost(card, Math.ceil(rule.maxPairs / (1 - u))).calls;
	if (card.perRun.calls > 0 && card.budget?.calls < worst) lines.push(`WARNING: the worst case spends ${worst} calls, over the budget of ${card.budget.calls}; lower maxPairs or raise the budget before it runs.`);
	return { text: lines.join('\n'), rule, none, atBar, fixed };
}

function metricText(metric) {
	if (metric.kind === 'pass') return `passes${metric.target ? ` (${metric.target})` : ''}`;
	if (metric.kind === 'time') return `time to ${metric.target ?? 'the target'}, earlier is better, never reached loses`;
	return `${metric.field ?? 'count'}, ${metric.better} is better`;
}

/**
 * Pairs from a source, in planned order: [{ key, outcome, newValue, oldValue }]. A pair whose copy or game is still
 * playing ends the list (pending: true on the result), so a verdict never reads past it. missingArms on the result names
 * an arm with no run or game at all in the source (a wrong name, never a batch still playing). roomRules is a file of
 * room rules for a room batch that froze none (see SOURCE above). live is a room batch's own reading while it plays
 * (lib/room-card.mjs): { names, settled, lost }, the copies it plans, the ones it settled (a copy not yet settled ends
 * the reading, whatever its folder holds) and the ones it settled as lost (one unknown pair each), so it reads the folder
 * exactly as `judge` does later.
 */
export async function readPairs(source, { newArm, oldArm, metric, roomRules = null, live = null }) {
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
			// The room definitions carry each exit-code room's own pass rule (survival, passWhen): the ones the batch froze when
			// it started, never the reader's checkout, so every reading judges a run the same way.
			// One pass over rooms/ gives every copy's runs and whether its machine could set it up, so the two always agree.
			const found = await roomPlan(source);
			const plan = live ? { names: live.names, ended: false, settled: new Set(live.settled ?? []), lost: new Set(live.lost ?? []), commands: found?.commands ?? null, code: found?.code ?? null } : found;
			const rules = await batchRoomRules(source, roomRules);
			const runs = exitCodeRuns(await collectRuns(source, null, rules ?? {}), plan);
			const blind = runs.find(run => run.byExitCode);
			if (!rules && blind) throw new Error(`${blind.folder ?? blind.room} is judged by its exit code under its room's pass rule, and ${source} has no ${ROOM_RULES_FILE} (it started before room-batch froze the rules). Name the rules it played under with --room-rules FILE: the plan.json of the benchmark it belongs to, or scripts/quality/benchmark-rooms.json as of its commit${plan?.code ? ` (git show ${plan.code.slice(0, 12)}:scripts/quality/benchmark-rooms.json)` : ''}`);
			pairs = Object.assign(roomPairs(runs, { newArm, oldArm, metric, plan }), { kind: 'rooms' });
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
 * The rules a room batch's exit-code rooms are judged by: its frozen room-rules.json, else the file the reader names
 * (--room-rules), else null. A batch with frozen rules refuses another file, so no reading judges it otherwise.
 */
async function batchRoomRules(source, file) {
	const frozen = await frozenRoomRules(source);
	if (frozen && file) throw new Error(`${source} froze the rules it played under (${ROOM_RULES_FILE}): drop --room-rules`);
	if (frozen) return frozen.rooms;
	if (!file) return null;
	const rules = roomRulesFrom(JSON.parse(await readFile(file, 'utf8')));
	if (!rules) throw new Error(`--room-rules ${file}: a benchmark-rooms.json ({ rooms: [...] }) or a benchmark plan.json ({ roomDefinitions: [...] })`);
	// A batch that froze its rules names their hash in batch.json: with its room-rules.json gone, only those same rules judge it.
	const named = (await readFile(path.join(source, 'batch.json'), 'utf8').then(JSON.parse, () => null))?.roomRules;
	if (named && roomRulesHash(rules) !== named) throw new Error(`${source} froze its rules (batch.json names ${String(named).slice(0, 12)}) and its ${ROOM_RULES_FILE} is gone: --room-rules ${file} holds other rules, so it cannot judge this batch`);
	console.error(`note: exit-code rooms judged by the rules in ${file}, named for a batch that froze none`);
	return rules;
}

/**
 * A room batch's plan: the rooms commands.txt names, the same list while it plays and after it ends, so a later reading
 * only extends an earlier one. ended is true once batch.json exists. Without commands.txt, batch.json's rooms. code is
 * the commit the batch played (code.txt, written when it starts; batch.json's code after it ends).
 */
async function roomPlan(source) {
	const batch = await readFile(path.join(source, 'batch.json'), 'utf8').then(JSON.parse, () => null);
	const ended = Array.isArray(batch?.rooms);
	const commands = await readFile(path.join(source, 'commands.txt'), 'utf8').catch(() => null);
	const code = (await readFile(path.join(source, 'code.txt'), 'utf8').catch(() => '')).trim() || batch?.code || null;
	// The copies the batch settled lost: the merge counts no rows from them, whatever a partial try left in the folder.
	// A copy a user's stop cut short (lost, 'batch stopped') is no unknown pair: it ends the reading, so the moment of the
	// stop cannot choose which copies the verdict reads.
	const outcomes = Array.isArray(batch?.outcomes) ? batch.outcomes : [];
	const lost = new Set(outcomes.filter(outcome => outcome?.lost && outcome.reason !== 'batch stopped').map(outcome => outcome.room));
	const stopped = new Set(outcomes.filter(outcome => outcome?.lost && outcome.reason === 'batch stopped').map(outcome => outcome.room));
	if (commands !== null) return { names: commandRooms(commands), ended, lost, stopped, commands, code };
	return ended ? { names: [...new Set(batch.rooms)], ended, lost, stopped, commands: null, code } : null;
}

/**
 * A run collectRuns judged by its exit code (its arm wrote no rows file) keeps that verdict only when the batch's merge
 * judges it the same way (exitCodeLine in lib/room-batch-core.mjs): its line plans one run and its fixture never calls
 * finishRun. A finishRun fixture that wrote no rows crashed before them (a port clash, a bad argument, an import error),
 * so its exit code says nothing about the game: the run is INVALID, never a pass or a fail.
 */
function exitCodeRuns(runs, plan) {
	if (!runs.some(run => run.exitOnly)) return runs;
	const rooms = commandLines(plan?.commands ?? null, runs);
	const byGroup = new Map();
	for (const room of rooms.values()) if (!byGroup.has(repeatGroup(room.room))) byGroup.set(repeatGroup(room.room), room);
	return runs.map(run => {
		if (!run.exitOnly) return run;
		// A top-up copy (A.c1 for A, R.c11 for R.c1) plays its group's line.
		const room = rooms.get(run.folder) ?? byGroup.get(repeatGroup(run.folder ?? run.room));
		if (room && exitCodeLine(room, run.arm, plan.code)) return { ...run, byExitCode: true };
		return { ...run, verdict: 'INVALID', reason: room ? 'a finishRun fixture wrote no rows (it stopped before them)' : 'no commands.txt line to tell an exit-code room from a crash' };
	});
}

/** The commands file's rooms by name, as room-batch parsed them, with every arm the file or the runs name. */
function commandLines(text, runs) {
	if (text === null) return new Map();
	const arms = new Set(runs.map(run => run.arm));
	for (const raw of text.split(/\r?\n/)) { const label = raw.trim().startsWith('@') ? raw.trim().slice(1).split(/\s+/, 1)[0] : ''; if (label.includes(':')) arms.add(label.split(':')[1]); }
	try { return new Map(parseCommands(text, [...arms]).map(room => [room.room, room])); } catch { return new Map(); }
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

/**
 * Planned order for repeats of several save points or keys: repeat 1 of every one, then repeat 2, and so on. They rank
 * in the order they are first named, or by name when byName is set. Room copies use copyOrder (lib/room-batch-core.mjs),
 * the order room-batch.mjs plays them in under --card and in a comparison that stops clear rooms early; any other batch
 * plays its file order, so a reading may wait longer for its next pair.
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
 * room-batch runs: the arms of one room copy, row by row. Invalid and lost rows leave their pair unknown. A copy is its
 * folder name (run.folder, as collectRuns reads it), never the room and copy number parsed from it: a replay of room A
 * is folder A.c1, which parses to the same room and copy as A. With the batch's plan, the copies it names are read first
 * in planned order (copyOrder), and one not yet home ends the list while the batch plays; so does one whose machine
 * could not set it up (run.setupError), which the batch tries again. Folders the plan does not name (top-ups and replays)
 * come after every planned copy, by room and copy number, read only once the batch ended. So each reading extends the
 * one before it.
 */
/** The run fields a room card can judge: the ones collectRuns keeps. */
export const ROOM_FIELDS = ['deaths', 'damage', 'seconds'];

export function roomPairs(runs, { newArm, oldArm, metric, plan = null }) {
	if (metric.kind === 'time' && !metric.field) throw new Error('a time card on rooms names the measured row field (metric.field, for example seconds)');
	// The room loader (collectRuns) keeps only these fields of a run; any other would read every pair unknown.
	const field = metric.kind === 'pass' ? null : metric.field ?? 'deaths';
	if (field && !ROOM_FIELDS.includes(field)) throw new Error(`a room card can judge only ${ROOM_FIELDS.join(', ')} (metric.field ${field}): room runs carry no other field yet (keeping a fixture's own fields is next work); judge it from a rows file instead`);
	const value = run => {
		if (!run || !['PASS', 'FAIL'].includes(run.verdict)) return undefined;
		if (metric.kind === 'pass') return run.verdict === 'PASS';
		// A time to a goal: a fail never reached it (null), whatever time the row took; a pass without a time is unknown.
		if (metric.kind === 'time') return run.verdict === 'FAIL' ? null : Number.isFinite(run[metric.field]) ? run[metric.field] : undefined;
		const v = run[metric.field ?? 'deaths'];
		return Number.isFinite(v) ? v : undefined;
	};
	const copies = new Map();
	const copyOf = (name, planned) => { if (!copies.has(name)) copies.set(name, { name, arms: {}, home: false, planned }); return copies.get(name); };
	for (const name of plan?.names ?? []) copyOf(name, true);
	for (const run of runs) {
		const copy = copyOf(run.folder ?? `${run.room}.c${run.copy}`, plan === null);
		// A copy that could not be set up goes back in the queue: not home while the batch plays.
		// While a batch plays under a card, a copy is home only once the batch settled it: files in its folder may be a try
		// a retry will replace.
		if (!(run.setupError && plan && !plan.ended) && !(plan?.settled && copy.planned && !plan.settled.has(copy.name))) copy.home = true;
		(copy.arms[run.arm] ??= []).push(run);
	}
	const all = [...copies.values()];
	const byRoomAndCopy = (x, y) => { const gx = repeatGroup(x.name), gy = repeatGroup(y.name); return gx < gy ? -1 : gx > gy ? 1 : copyNumber(x.name) - copyNumber(y.name) || (x.name < y.name ? -1 : x.name > y.name ? 1 : 0); };
	// Without a plan the folders come in directory order, so they are sorted first.
	const planned = all.filter(c => c.planned);
	const order = [...copyOrder(plan === null ? planned.sort(byRoomAndCopy) : planned, c => c.name), ...all.filter(c => !c.planned).sort(byRoomAndCopy)];
	const pairs = [];
	// Every home copy has a run for each of the batch's arms (done.json lists them): an arm with none is a wrong name.
	const armsSeen = new Set(runs.map(run => run.arm));
	if (runs.length && (!armsSeen.has(newArm) || !armsSeen.has(oldArm))) pairs.missingArms = [newArm, oldArm].filter(arm => !armsSeen.has(arm));
	for (const { name, arms, home, planned: inPlan } of order) {
		if (plan && !plan.ended && !inPlan) { pairs.pending = `${name} (not in the plan: read once the batch ends)`; break; }
		// A copy the batch was stopped under ends the list, whatever a partial try left in its folder.
		if (plan?.stopped?.has(name)) { pairs.pending = `${name} (cut short when the batch was stopped)`; pairs.cutShort = true; break; }
		// A copy the plan names that has not come home: still playing (the list ends here), or lost (once the batch ended):
		// one unknown pair. A copy the batch settled lost is one unknown pair even with files a partial try left behind,
		// as the merge (mergeArms) counts no rows from it.
		const lost = plan?.lost?.has(name) ?? false;
		if (!home || lost) { if (!lost && plan && !plan.ended) { pairs.pending = name; break; } pairs.push({ key: `${name}#1`, room: repeatGroup(name), newValue: null, oldValue: null, newKnown: false, oldKnown: false, outcome: null }); continue; }
		const a = arms[newArm] ?? [], b = arms[oldArm] ?? [];
		// A fixture that writes several rows (test-obtain-live's lanes) writes them as its cases finish, so pairing rows by
		// position would pair different cases and let finishing order pick the verdict. Such a room is refused until rows
		// are paired by case.
		if (a.length > 1 || b.length > 1) throw new Error(`${name} gave ${Math.max(a.length, b.length)} result rows on one arm: a room with more than one result row cannot be judged yet, since its rows come in the order its cases finished and would be paired by position (pairing by case is next work); play it without a card`);
		for (let i = 0; i < Math.max(a.length, b.length, 1); i++) {
			const n = value(a[i]), o = value(b[i]);
			pairs.push(pairOf(`${name}#${i + 1}`, metric, n, o, { room: repeatGroup(name) }));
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
		pairs.push(pairOf(`${savepoint}-r${repeat}`, metric, n, o));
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
	const armsSeen = new Set(rows.filter(row => row && typeof row === 'object').map(row => row.arm));
	if (groups.size && (!armsSeen.has(newArm) || !armsSeen.has(oldArm))) pairs.missingArms = [newArm, oldArm].filter(arm => !armsSeen.has(arm));
	for (const { key, copy, arms } of plannedOrder([...groups.values()], g => g.key, g => g.copy)) {
		const a = arms[newArm], b = arms[oldArm];
		for (let i = 0; i < Math.max(a.length, b.length); i++) {
			const n = value(a[i]), o = value(b[i]);
			pairs.push(pairOf(`${key}#${copy}#${i + 1}`, metric, n, o));
		}
	}
	return pairs;
}

const pct = (x, digits = 0) => `${(x * 100).toFixed(digits)}%`;

/** One pair from its arms' values (undefined: unknown), counted as countedOutcome counts it: a new-only unknown at its worst. */
function pairOf(key, metric, n, o, extra = {}) {
	return { key, ...extra, newValue: n ?? null, oldValue: o ?? null, newKnown: n !== undefined, oldKnown: o !== undefined, newOnlyUnknown: n === undefined && o !== undefined, outcome: countedOutcome(metric, n, o) };
}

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
		// Unknown pairs are shuffled in too: a replay plays whichever of them come before its stop.
		const result = judgeSequence(rule, outcomes(shuffled(pairs, seed + k)));
		runs.push(result.verdict === 'RUNNING' ? pairs.length : result.consumed); verdicts[result.verdict] = (verdicts[result.verdict] ?? 0) + 1;
	}
	runs.sort((a, b) => a - b);
	const quantile = q => runs[Math.min(runs.length - 1, Math.floor(q * runs.length))];
	const wins = counted.filter(pair => pair.outcome > 0).length, losses = counted.filter(pair => pair.outcome < 0).length;
	// Pairs whose new-arm run alone is unknown are counted, at the new arm's worst result (countedOutcome), as judge counts them.
	const newOnlyUnknown = pairs.filter(pair => pair.newOnlyUnknown).length;
	return {
		card: cardHash(card), rule: rule.rule, recordedPairs: pairs.length, countedPairs: counted.length, unknownPairs: pairs.length - counted.length,
		allPairs: { wins, losses, ties: counted.length - wins - losses, newUnknownAsWorst: newOnlyUnknown },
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
		else if (flag === '--room-rules') options.roomRules = take();
		else throw new Error(`unknown option ${flag}`);
	}
	return options;
}

async function main(argv) {
	const options = parseArgs(argv);
	if (!['plan', 'judge', 'backtest'].includes(options.command) || !options.cardFile) {
		console.log('usage: verdict.mjs plan CARD.json | judge CARD.json SOURCE --new ARM --old ARM [--room-rules FILE] | backtest CARD.json SOURCE --new ARM --old ARM [--orders K] [--room-rules FILE]');
		return 4;
	}
	const card = await loadCard(options.cardFile);
	if (options.command === 'plan') { console.log(planText(card).text); return 0; }
	if (!options.source || !options.newArm || !options.oldArm) throw new Error('judge and backtest want SOURCE --new ARM --old ARM');
	// A verdict once given stands whatever a later reading holds, even one with no scored pair (a rescored batch, an
	// edited card) or one that cannot be made (room rules a batch no longer has): the checks below only guard a new verdict.
	const lock = options.command === 'judge' ? await readLock(options, card) : null;
	let pairs;
	try { pairs = await readPairs(options.source, { newArm: options.newArm, oldArm: options.oldArm, metric: card.metric, roomRules: options.roomRules ?? null }); }
	catch (error) { if (!lock) throw error; console.error(`note: this reading could not be made (${error.message}); the locked verdict stands`); pairs = Object.assign([], { unread: true }); }
	// Checked while the batch plays too: a new-arm run that is unknown counts as its worst result, so a wrong --new
	// would otherwise read as a string of fails.
	if (!lock && pairs.missingArms?.length) { console.error(pairs.kind === 'games' ? `no game for ${pairs.missingArms.join(' or ')} in ${options.source}: check the arm names` : `no scored run for ${pairs.missingArms.map(arm => (arm === options.newArm ? `--new ${arm}` : `--old ${arm}`)).join(' or ')} in ${options.source}: check the arm names (no run of that arm at all)`); return 4; }
	if (!lock && !pairs.length && !pairs.pending) { console.error('no pairs found'); return 4; }
	// Known, not non-null: on a time card null is a real result (never reached).
	const seen = { new: pairs.some(pair => pair.newKnown), old: pairs.some(pair => pair.oldKnown) };
	if (!lock && pairs.length && !pairs.pending && (!seen.new || !seen.old) && pairs.every(pair => pair.outcome === null)) {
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
	const result = lock?.result ?? judgeSequence(rule, pairs.map(pair => pair.outcome));
	if (lock === null && STOPPED.has(result.verdict)) await writeLock(options, card, result, pairs);
	if (lock?.cardDiffers) console.error(`note: the verdict for ${options.newArm} v ${options.oldArm} on this folder was locked under card ${lock.card ?? '(unknown)'}${lock.question ? ` ("${lock.question}")` : ''}, not this card (${cardHash(card)}); the locked verdict stands`);
	const drift = lock && !pairs.unread ? lock.read.filter(([key, outcome], i) => pairs[i]?.key !== key || pairs[i]?.outcome !== outcome).length : 0;
	if (drift) console.error(`note: ${drift} of the ${lock.read.length} pairs read before the verdict locked now read differently; the locked verdict stands`);
	// Pairs whose new-arm run had no result, counted at its worst (countedOutcome): read up to the verdict, or as locked.
	const newUnknown = lock ? lock.newOnlyUnknown ?? null : pairs.slice(0, result.verdict === 'RUNNING' ? pairs.length : result.consumed).filter(pair => pair.newOnlyUnknown).length;
	// A locked verdict gives the unknown count of the reading it was locked on.
	// Otherwise the pairs read up to the verdict: copies a stop left unplayed read as lost once the batch ends, and are no
	// pairs of this test.
	const unknown = lock ? lock.unknown ?? lock.read.filter(([, outcome]) => outcome === null).length
		: pairs.slice(0, result.verdict === 'RUNNING' ? pairs.length : result.consumed).filter(pair => pair.outcome === null).length;
	// The cost is every pair played up to the verdict, unknown ones included.
	const spent = cost(card, result.verdict === 'RUNNING' ? pairs.length : result.consumed);
	const out = { card: lock?.card ?? cardHash(card), question: lock?.cardDiffers ? lock.question ?? null : card.question, verdict: result.verdict, why: result.why, pairs: result.pairs, wins: result.wins, losses: result.losses, ties: result.ties, unknownPairs: unknown, newUnknownAsWorst: newUnknown, signP: result.signP, spent };
	if (options.json) await writeFile(options.json, JSON.stringify({ ...out, trace: result.trace }, null, 2));
	const waiting = lock ? `; locked when first given${lock.cardDiffers ? ', under another card' : ''}${drift ? `, ${drift} pairs since changed` : ''}` : pairs.pending ? `; reading stops at ${pairs.pending}${pairs.cutShort ? '' : ', still playing'}` : '';
	console.log(`${out.verdict}: ${out.why ?? ''}\n${out.pairs} pairs at the last look (${out.wins} won, ${out.losses} lost, ${out.ties} tied; ${unknown} unknown, not counted${waiting}); sign test p ${out.signP}; card ${out.card}`);
	if (newUnknown) console.log(`${newUnknown} of the pairs read count the new arm's run as its worst result (${card.metric.kind === 'count' ? 'a loss' : card.metric.kind === 'time' ? 'never reached' : 'a fail'}): it came back unknown (INVALID, lost or unscored) where the old arm's was scored`);
	return EXIT[out.verdict] ?? (NOT_A_GAIN.has(out.verdict) ? 1 : 4);
}

// A verdict, once given on a batch folder, is written to verdict-lock.json and given again on every later reading, so
// pairs that come home later can never turn it into a different one. Keyed by the folder and the two arms only: a
// reading with an edited card gets the locked verdict too, and is told the card differs. The card's hash is kept with
// the verdict.
const STOPPED = new Set(['PASS', 'FAIL', 'WORSE', 'HOPELESS', 'INCONCLUSIVE']);
const lockFile = options => path.join(options.source, 'verdict-lock.json');
const lockKey = options => `${options.newArm} ${options.oldArm}`;
/** The verdict locked on this folder for these arms, or null. card is the locked card's hash; cardDiffers compares it with this card. */
export async function readLock(options, card) {
	if (!(await stat(options.source)).isDirectory()) return null;
	const locks = await readFile(lockFile(options), 'utf8').then(JSON.parse, () => ({}));
	let entry = locks[lockKey(options)] ?? null;
	// A lock written before locks were keyed by arms alone is keyed "CARDHASH NEW OLD": the earliest one for these arms stands.
	if (!entry) {
		const legacy = Object.entries(locks).filter(([key]) => key.split(' ').length === 3 && key.endsWith(` ${lockKey(options)}`))
			.map(([key, value]) => ({ ...value, card: value.card ?? key.split(' ')[0] })).sort((x, y) => String(x.at).localeCompare(String(y.at)));
		entry = legacy[0] ?? null;
	}
	if (!entry) return null;
	return { ...entry, card: entry.card ?? null, cardDiffers: entry.card !== cardHash(card) };
}
/** Locks a verdict, unless one is already locked for these arms: the first stands, and that one is returned. */
export async function writeLock(options, card, result, pairs) {
	if (!(await stat(options.source)).isDirectory()) return null;
	const held = await readLock(options, card);
	if (held) return held;
	const locks = await readFile(lockFile(options), 'utf8').then(JSON.parse, () => ({}));
	const read = pairs.slice(0, result.consumed).map(pair => [pair.key, pair.outcome]);
	const unknown = read.filter(([, outcome]) => outcome === null).length;
	const newOnlyUnknown = pairs.slice(0, result.consumed).filter(pair => pair.newOnlyUnknown).length;
	locks[lockKey(options)] = { card: cardHash(card), question: card.question ?? null, at: new Date().toISOString(), result: { ...result, trace: undefined }, read, unknown, newOnlyUnknown };
	await writeFile(lockFile(options), `${JSON.stringify(locks, null, 1)}\n`);
	return null;
}

// Compared as real paths: on Windows, through a symlink, or under a folder with a space, the URL and argv differ in form.
const realPath = file => { try { return realpathSync(file); } catch { return path.resolve(file); } };
if (process.argv[1] && realPath(process.argv[1]) === realPath(fileURLToPath(import.meta.url))) {
	main(process.argv.slice(2)).then(code => { process.exitCode = code; }, error => { console.error(error.message); process.exitCode = 4; });
}

