#!/usr/bin/env node
// Counts breakdowns in a recorded full game (the rule is in lib/breakdowns.mjs). Prints JSON.
//   node scripts/quality/breakdown-count.mjs --decisions LOG[,LOG...] [--score stage-score.json] [--commands FILE] [--name NAME] [--rows FILE]
//   node scripts/quality/breakdown-count.mjs --summary COUNT.json [COUNT.json ...]
// --decisions: the game's decision log(s), plain or gzipped, in order.
// --score: the game's stage score, for deaths, lost kit and minutes played. Without it those are null, never 0.
// --commands: action_command rows from the game's protocol log, for the arguments of moves an order sent.
// --rows: also write one line per job, for checking by hand.
import { createReadStream } from 'node:fs';
import { readFile, writeFile } from 'node:fs/promises';
import { createInterface } from 'node:readline';
import { createGunzip } from 'node:zlib';
import { pathToFileURL } from 'node:url';
import { jsonPrefix } from './lib/game-counters.mjs';
import { MOVE_CODES, MOVE_TYPES, ORDER_CODES, SHORT_WALKS, classifyMove, classifyOrder, finishedBy, jobVerdict, movePlaces, orderLaterFinished, stuckStretches } from './lib/breakdowns.mjs';

const round = (value, digits = 1) => Number.isFinite(value) ? Number(value.toFixed(digits)) : null;
const share = (part, whole) => whole > 0 ? round(part / whole, 3) : null;
const tally = (rows, key) => rows.reduce((out, row) => { const k = key(row); out[k] = (out[k] ?? 0) + 1; return out; }, {});
const sorted = counts => Object.fromEntries(Object.entries(counts).sort((a, b) => b[1] - a[1]));

async function* lines(file) {
	const raw = createReadStream(file);
	const input = file.endsWith('.gz') ? raw.pipe(createGunzip()) : raw;
	if (input !== raw) raw.on('error', error => input.destroy(error));
	for await (const line of createInterface({ input, crlfDelay: Infinity })) if (line.trim()) yield line;
}

/** The arguments the AI gave for a move of this type in this call, or null when the call was not such a move. */
export function ownArguments(call, actionType) {
	const args = call?.arguments;
	if (!args || typeof args !== 'object') return null;
	if (args.verb === actionType) return args.target && typeof args.target === 'object' ? args.target : null;
	if (args.actionType === actionType) return args.arguments ?? null;
	return null;
}

/** An order's own fields from a tool result (the text can carry later news after its JSON), or null when it is no order. */
export function orderOf(result) {
	const top = jsonPrefix(result);
	const data = top?.format === 'minecraft-facts-v1' ? top.data : top;
	return data && typeof data === 'object' && 'held' in data && 'asked' in data && 'item' in data
		? { item: data.item, state: data.state, reasonCode: data.reasonCode, held: data.held, asked: data.asked, seconds: data.seconds ?? null,
			// After the item, an order may go on for the rest of the kit; this is how long that ran.
			kitSeconds: Number(/; kit \((\d+) s more\)/.exec(String(data.message ?? ''))?.[1] ?? 0), message: String(data.message ?? '').slice(0, 400) } : null;
}

/** Counts one game from its decision-log rows. commands maps an action id to its arguments. score is its stage score. */
export function countGame(rows, { name = null, commands = new Map(), score = null } = {}) {
	const calls = new Map(), results = new Map(), moves = [], walks = [], orders = [], seen = new Set();
	let first = null, last = null, duplicates = 0;
	for (const row of rows) {
		if (Number.isFinite(row.time)) { first ??= row.time; last = Math.max(last ?? row.time, row.time); }
		if (row.type === 'decision' || row.type === 'decision_update') for (const call of row.toolCalls ?? []) calls.set(call.callId, call);
		else if (row.type === 'tool_result') {
			const order = orderOf(row.result);
			if (!order) continue;
			order.at = row.time;
			results.set(row.callId, order);
			orders.push({ kind: 'order', callId: row.callId, ...order });
		} else if (row.type === 'action_result' && [...MOVE_TYPES, ...SHORT_WALKS].includes(row.result?.actionType)) {
			if (seen.has(row.actionId)) { duplicates++; continue; }
			seen.add(row.actionId);
			const { actionType, state, reasonCode, message, elapsedMs } = row.result;
			(MOVE_TYPES.includes(actionType) ? moves : walks).push({ kind: 'move', at: row.time, callId: row.callId, actionId: row.actionId, actionType, state, reasonCode, message: message ?? '', ms: elapsedMs ?? 0 });
		}
	}
	for (const row of moves) {
		const call = calls.get(row.callId), verb = call?.arguments?.verb ?? null, own = ownArguments(call, row.actionType);
		// An order's legs run under the order's call; a call that asked for the move itself is the AI's own.
		row.order = results.get(row.callId) ?? null;
		row.by = row.order || verb !== null && !MOVE_TYPES.includes(verb) ? 'order' : 'ai';
		row.args = commands.get(row.actionId) ?? (row.by === 'ai' ? own : null);
		row.argsFrom = commands.has(row.actionId) ? 'command' : row.args ? 'call' : null;
		// An order that digs a 32-block tunnel is moving to new ground: heading and length, no place (obtain-runner.mjs).
		const guess = row.args === null && row.by === 'order' && row.reasonCode === 'DIG_LIMIT_REACHED' && /limit of 32 .*, tunnel heading/s.test(row.message);
		row.cls = classifyMove(guess ? { ...row, args: { pattern: 'tunnel' } } : row);
		// An order climbs a fixed number of blocks only to get out into the open, so open sky is that climb's end.
		if (row.by === 'order' && row.reasonCode === 'OPEN_SKY_REACHED' && row.cls === 'sensible-stop') row.cls = 'done';
	}
	const settle = (row, finishedLater, how) => { row.finishedLater = finishedLater; row.how = finishedLater ? how : null; row.verdict = jobVerdict(row.cls, finishedLater); };
	const ends = [...moves, ...walks].sort((a, b) => a.at - b.at);
	moves.forEach((row) => {
		if (row.cls !== 'sensible-stop') return settle(row, false, null);
		const later = finishedBy(row, ends);
		row.placeKnown = later !== null;
		if (later) row.finishedAt = later.at;
		if (later) return settle(row, true, 'a later move got there');
		// A leg serves its order: with the item in hand, nobody needs the leg any more. A leg of the kit trip after it served the kit.
		const order = row.order, afterItem = order?.kitSeconds > 0 && row.at >= order.at - (order.kitSeconds + 1) * 1000;
		settle(row, order !== null && order.held >= order.asked && !afterItem, 'its order got the item');
	});
	orders.forEach((row, i) => { row.cls = classifyOrder(row); settle(row, row.cls === 'sensible-stop' && orderLaterFinished(row, orders.slice(i + 1)), 'a later order got the item'); });

	const window = score?.window ?? null;
	const from = window?.startedAt ?? first, to = window?.observedThrough ?? last;
	const minutes = Number.isFinite(from) && Number.isFinite(to) ? (to - from) / 60_000 : null;
	const own = moves.filter(row => row.by === 'ai');
	const jobs = [...own, ...orders].sort((a, b) => a.at - b.at);
	const deathRows = score?.game?.deaths ?? null;
	const deaths = deathRows ? Math.max(deathRows.length, score.observedDeaths ?? 0) : null;
	const recovery = score?.game?.counters?.card?.deathRecovery ?? null;
	// A kit that may or may not have been fetched leaves the count unknown.
	const kitLost = recovery && !recovery.unknown ? recovery.kitDeaths - recovery.fetched : null;
	// A short walk that finished an open job is no job of its own, but it did get something done.
	const got = own.filter(row => row.finishedAt !== undefined).map(row => ({ at: row.finishedAt, cls: 'done' }));
	const stuck = stuckStretches([...jobs, ...got].sort((a, b) => a.at - b.at), { from, to });
	const other = deaths === null || kitLost === null ? null : deaths + kitLost + stuck.length;
	const events = list => other === null ? null : list.filter(row => row.verdict === 'breakdown').length + other;
	return { name, minutes: round(minutes), duplicates,
		moves: jobSummary(moves, MOVE_CODES), aiMoves: jobSummary(own, MOVE_CODES), orders: jobSummary(orders, ORDER_CODES),
		deaths, kitLost, stuck: { count: stuck.length, minutes: round(stuck.reduce((n, s) => n + s.to - s.from, 0) / 60_000), stretches: stuck.map(s => ({ fromMinute: round((s.from - from) / 60_000), toMinute: round((s.to - from) / 60_000), failed: s.failed })) },
		// The game's count: what the AI asked for (its own moves and its orders), not the legs inside an order.
		breakdowns: events(jobs), minutesPerBreakdown: other === null ? null : round(minutes / Math.max(1, events(jobs)), 2),
		// The count the random places can be held against: every walk and dig, whoever sent it.
		minutesPerMoveBreakdown: round(minutes / Math.max(1, moves.filter(row => row.verdict === 'breakdown').length), 2),
		rows: [...moves, ...orders].sort((a, b) => a.at - b.at).map(row => ({ game: name, minute: round((row.at - from) / 60_000, 2), kind: row.kind, by: row.by ?? 'ai', type: row.actionType ?? 'obtain', item: row.item ?? null,
			state: row.state, reasonCode: row.reasonCode, held: row.held ?? null, asked: row.asked ?? null, class: row.cls, verdict: row.verdict, how: row.how, placeKnown: row.placeKnown ?? null, ms: row.ms ?? null,
			callId: row.callId, actionId: row.actionId ?? null, args: row.args ?? null, argsFrom: row.argsFrom ?? null, target: row.kind === 'move' ? movePlaces(row).target : null, message: row.message })) };
}

/** Rows the game's own log says it lost (dropped, not written, or deleted with an old file). A count over the rest would be too low. */
export function lostRows(rows) {
	const bySession = Map.groupBy(rows.filter(row => ['gap', 'coverage', 'rotated'].includes(row.type)), row => `${row.agentId} ${row.session}`);
	const lost = row => (row.droppedRows ?? 0) + (row.failedWrites ?? 0);
	return [...bySession.values()].reduce((sum, list) => sum + Math.max(0, ...list.filter(row => row.type === 'coverage').map(row => lost(row) + (row.rotatedAwayRows ?? 0)),
		list.filter(row => row.type !== 'coverage').reduce((n, row) => n + lost(row), 0)), 0);
}

/** Counts over a list of jobs. Superseded and unknown jobs are outside the finished share, and shown. */
export function jobSummary(rows, codes) {
	const verdicts = tally(rows, row => row.verdict), n = key => verdicts[key] ?? 0;
	const finished = n('finished') + n('finished-later'), judged = finished + n('breakdown');
	const stops = rows.filter(row => row.cls === 'sensible-stop');
	return { ended: rows.length, judged, finished, finishedShare: share(finished, judged), breakdowns: n('breakdown'), superseded: n('superseded'), unknown: n('unknown'),
		finishedAtOnce: n('finished'), sensibleStops: stops.length, stopsFinishedLater: n('finished-later'), stopsPlaceUnknown: stops.filter(row => row.placeKnown === false && row.verdict === 'breakdown').length,
		byCode: Object.fromEntries(Object.entries(sorted(tally(rows, row => row.reasonCode))).map(([code, count]) => [code, { count, share: share(count, rows.length), class: codes[code]?.class ?? 'unknown', breakdowns: rows.filter(row => row.reasonCode === code && row.verdict === 'breakdown').length }])) };
}

const SUMS = ['ended', 'judged', 'finished', 'breakdowns', 'superseded', 'unknown', 'finishedAtOnce', 'sensibleStops', 'stopsFinishedLater', 'stopsPlaceUnknown'];
const spread = (values) => {
	const list = values.filter(Number.isFinite).sort((a, b) => a - b);
	if (!list.length) return null;
	const mean = list.reduce((a, b) => a + b, 0) / list.length, mid = list.length >> 1;
	return { games: list.length, min: list[0], median: list.length % 2 ? list[mid] : round((list[mid - 1] + list[mid]) / 2, 3), max: list.at(-1), mean: round(mean, 3),
		sd: list.length > 1 ? round(Math.sqrt(list.reduce((n, v) => n + (v - mean) ** 2, 0) / (list.length - 1)), 3) : null };
};

/** Many games together: summed counts, and the spread between games. A game with an unknown count leaves that total null. */
export function summarize(games) {
	const total = pick => games.every(game => Number.isFinite(pick(game))) ? games.reduce((n, game) => n + pick(game), 0) : null;
	const merge = (key) => {
		const out = Object.fromEntries(SUMS.map(field => [field, games.reduce((n, game) => n + game[key][field], 0)]));
		const codes = {};
		for (const game of games) for (const [code, row] of Object.entries(game[key].byCode)) {
			const into = codes[code] ??= { count: 0, class: row.class, breakdowns: 0 };
			into.count += row.count;
			into.breakdowns += row.breakdowns;
		}
		return { ...out, finishedShare: share(out.finished, out.judged), betweenGames: spread(games.map(game => game[key].finishedShare)),
			byCode: Object.fromEntries(Object.entries(codes).sort((a, b) => b[1].count - a[1].count).map(([code, row]) => [code, { ...row, share: share(row.count, out.ended) }])) };
	};
	const minutes = total(game => game.minutes), breakdowns = total(game => game.breakdowns), moves = merge('moves');
	return { games: games.length, minutes: round(minutes), moves, aiMoves: merge('aiMoves'), orders: merge('orders'), deaths: total(game => game.deaths), kitLost: total(game => game.kitLost),
		stuck: { count: games.reduce((n, game) => n + game.stuck.count, 0), minutes: round(games.reduce((n, game) => n + game.stuck.minutes, 0)) },
		breakdowns, minutesPerBreakdown: breakdowns ? round(minutes / breakdowns, 2) : null, minutesPerBreakdownBetweenGames: spread(games.map(game => game.minutesPerBreakdown)),
		minutesPerMoveBreakdown: moves.breakdowns ? round(minutes / moves.breakdowns, 2) : null, minutesPerMoveBreakdownBetweenGames: spread(games.map(game => game.minutesPerMoveBreakdown)) };
}

async function main(argv) {
	const value = flag => { const i = argv.indexOf(flag); return i < 0 ? null : argv[i + 1] ?? null; };
	const at = argv.indexOf('--summary');
	if (at >= 0) {
		const games = await Promise.all(argv.slice(at + 1).map(async file => JSON.parse(await readFile(file, 'utf8'))));
		if (!games.length) throw new Error('--summary needs at least one count file');
		return summarize(games);
	}
	if (!value('--decisions')) throw new Error('usage: breakdown-count.mjs --decisions LOG[,LOG...] [--score FILE] [--commands FILE] [--name NAME] [--rows FILE] | --summary FILE...');
	const rows = [], commands = new Map(), capture = [];
	for (const file of value('--decisions').split(',')) for await (const line of lines(file)) {
		const row = JSON.parse(line);
		// The model's input texts are most of the log and nothing here reads them.
		if (row.type === 'decision' || row.type === 'decision_update') rows.push({ type: row.type, time: row.time, toolCalls: row.toolCalls });
		else if (row.type === 'action_result' || row.type === 'tool_result') rows.push(row);
		else capture.push(row);
	}
	const lost = lostRows(capture);
	if (lost) throw new Error(`the log lost ${lost} rows: this game cannot be counted`);
	if (value('--commands')) for await (const line of lines(value('--commands'))) {
		const envelope = JSON.parse(line).envelope;
		if (envelope?.type === 'action_command') commands.set(envelope.payload.actionId, envelope.payload.arguments ?? {});
	}
	const score = value('--score') ? JSON.parse(await readFile(value('--score'), 'utf8')) : null;
	const { rows: jobs, ...count } = countGame(rows, { name: value('--name'), commands, score });
	if (value('--rows')) await writeFile(value('--rows'), jobs.map(row => `${JSON.stringify(row)}\n`).join(''));
	return count;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
	try { console.log(JSON.stringify(await main(process.argv.slice(2)), null, '\t')); }
	catch (error) { console.error(error.message); process.exitCode = 1; }
}
