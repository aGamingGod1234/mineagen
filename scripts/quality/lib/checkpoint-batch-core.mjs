// Pure parts of checkpoint-batch.mjs: plan checks, the game list, the start gate and scoring. No I/O here.
import { randomInt } from 'node:crypto';
import { stopKind } from '../../../coordinator/src/benchmark/long-run.mjs';
import { parseStopWhen } from './stop-when.mjs';

const NAME = /^[a-z0-9][a-z0-9-]{0,40}$/;
const PROVIDERS = ['codex', 'claude'];

/** The Codex homes of a plan: `codexHomes` (a list) or the single `codexHome`. */
export const codexHomes = plan => Array.isArray(plan.codexHomes) ? plan.codexHomes : typeof plan.codexHome === 'string' ? [plan.codexHome] : [];

/**
 * Checks a plan and expands it into games. Every repeat of a save point draws one loot salt shared by all arms, so the
 * arms of a repeat play the same world with the same loot rolls and differ only in their build. Games are ordered
 * repeat by repeat, with the arm listed first alternating, so both arms of a repeat start in the same wave. A save point
 * with `arms` plays only those arms.
 */
export function expandPlan(plan, { salt = () => randomInt(-2147483648, 2147483647) } = {}) {
	const errors = [];
	const need = (ok, message) => { if (!ok) errors.push(message); };
	// The headless launcher refuses a scenario over 6 hours, and a long run adds 5 minutes of setup to its window.
	need(Number.isInteger(plan.minutes) && plan.minutes >= 1 && plan.minutes <= 355, 'minutes must be an integer 1..355 (the headless launcher stops a scenario at 6 hours, setup included)');
	need(!Number.isNaN(Date.parse(plan.deadline ?? '')), 'deadline must be an ISO time with its offset');
	const homes = codexHomes(plan);
	need(homes.length >= 1 && homes.every(h => typeof h === 'string' && h.length > 0), 'codexHome (or codexHomes, a list) names the folder holding each Codex sign-in (auth.json)');
	need(plan.provider === undefined || PROVIDERS.includes(plan.provider), `provider must be ${PROVIDERS.join(' or ')}`);
	const arms = Object.entries(plan.arms ?? {});
	need(arms.length >= 1, 'arms needs at least one arm');
	for (const [name, arm] of arms) {
		need(NAME.test(name), `arm name ${name} must be lower-case letters, digits and dashes`);
		need(typeof arm.root === 'string' && typeof arm.ref === 'string' && typeof arm.jar === 'string', `arm ${name} needs root, ref and jar`);
		for (const key of Object.keys(arm.env ?? {})) need(/^[A-Z][A-Z0-9_]*$/.test(key), `arm ${name}: env name ${key} is not a plain variable name`);
		// An arm's own model and reasoning effort replace the plan's, so one batch can cross efforts on shared salts.
		// An arm's provider (codex, the default, or claude) lets one batch play two model families on the same worlds.
		need(arm.provider === undefined || PROVIDERS.includes(arm.provider), `arm ${name}: provider must be ${PROVIDERS.join(' or ')}`);
		for (const key of ['model', 'effort']) need(arm[key] === undefined || (typeof arm[key] === 'string' && /^[A-Za-z0-9._-]{1,64}$/.test(arm[key])), `arm ${name}: ${key} must be a plain name such as low or gpt-6.2-sol`);
	}
	if (plan.startStall !== undefined) try { parseStopWhen({ startStall: plan.startStall }); } catch (error) { errors.push(error.message); }
	need(plan.startStallRetries === undefined || (Number.isInteger(plan.startStallRetries) && plan.startStallRetries >= 0), 'startStallRetries must be a whole number');
	const points = Object.entries(plan.savepoints ?? {});
	need(points.length >= 1, 'savepoints needs at least one save point');
	for (const [name, point] of points) {
		need(NAME.test(name), `save point name ${name} must be lower-case letters, digits and dashes`);
		// `fresh: true` plays a new random world with an empty inventory (run-long.mjs without --checkpoint) instead of a file.
		need(point.fresh === true ? point.file === undefined : typeof point.file === 'string', `save point ${name} needs file, or fresh: true for a new world (not both)`);
		need(Number.isInteger(point.repeats) && point.repeats >= 1, `save point ${name} needs repeats >= 1`);
		need(Array.isArray(point.targets) && point.targets.length >= 1, `save point ${name} needs targets (long-run milestone ids it should reach)`);
		need(point.arms === undefined || (Array.isArray(point.arms) && point.arms.length >= 1 && point.arms.every(a => a in (plan.arms ?? {}))), `save point ${name}: arms must list arms of the plan`);
		if (point.stopWhen !== undefined) try { parseStopWhen(point.stopWhen); } catch (error) { errors.push(`save point ${name}: ${error.message}`); }
	}
	if (plan.stopWhen !== undefined) try { parseStopWhen(plan.stopWhen); } catch (error) { errors.push(error.message); }
	if (errors.length) throw new Error(`bad plan:\n  ${errors.join('\n  ')}`);
	const armNames = arms.map(([name]) => name);
	const games = [];
	const maxRepeats = Math.max(...points.map(([, p]) => p.repeats));
	// Every arm of repeat r of save point p plays on sign-in (r - 1 + p) mod N: the arms of a repeat share the world (the
	// salt) and the sign-in, so a slow or failing account hurts both games of the pair alike instead of one arm, and the
	// repeats still rotate over the sign-ins. Before 9 Dec each arm took the next sign-in: with one slow account of two,
	// every pair of the 7 Dec round compared a slow game with a healthy one.
	const accounts = homes.length;
	for (let repeat = 1; repeat <= maxRepeats; repeat++) {
		for (const [name, point] of points) {
			if (repeat > point.repeats) continue;
			const shared = point.salt ?? salt();
			const mine = point.arms ? armNames.filter(a => point.arms.includes(a)) : armNames;
			// The arm that starts first alternates per save point from one repeat to the next, so a cut that splits a pair
			// (the deadline, STOP, the meter, MAX_RUNNING) never always drops the same arm of one save point.
			const order = (repeat - 1 + points.findIndex(([n]) => n === name)) % 2 ? [...mine].reverse() : mine;
			// A save point's own stopWhen replaces the plan's; neither leaves the game to play its whole window, as before.
			// The plan's startStall joins either: a game whose model barely acts in its first minutes is stopped and played again.
			const stopWhen = (point.stopWhen ?? plan.stopWhen) || plan.startStall ? { ...(point.stopWhen ?? plan.stopWhen), ...(plan.startStall ? { startStall: plan.startStall } : {}) } : null;
			for (const arm of order) games.push({ id: `${name}-r${repeat}-${arm}`, savepoint: name, repeat, arm, salt: shared, provider: plan.arms[arm].provider ?? plan.provider ?? 'codex', model: plan.arms[arm].model ?? plan.model ?? 'gpt-6.2-sol', effort: plan.arms[arm].effort ?? plan.effort ?? 'low', account: (repeat - 1 + points.findIndex(([n]) => n === name)) % accounts, attempts: 0, state: 'queued', ...(stopWhen ? { stopWhen: parseStopWhen(stopWhen) } : {}) });
		}
	}
	return games;
}

/** A game may start only when its whole window, plus setup and copy-back, ends before the deadline. */
export function canStart(nowMs, plan, setupMinutes = 10) {
	return nowMs + (plan.minutes + setupMinutes) * 60_000 <= Date.parse(plan.deadline);
}

/** The next queued game, preferring one whose repeat already has an arm running so pairs stay together. */
export function nextGame(games) {
	const queued = games.filter(g => g.state === 'queued');
	if (!queued.length) return null;
	const started = new Set(games.filter(g => g.state !== 'queued').map(g => `${g.savepoint}#${g.repeat}`));
	return queued.find(g => started.has(`${g.savepoint}#${g.repeat}`)) ?? queued[0];
}

/**
 * The sign-in a game starts on, given each sign-in's probe reading (lib/signin-health.mjs: healthy, slow, unknown, or
 * none yet). A game keeps its own sign-in unless that one is slow; then it moves to another sign-in that is not slow and
 * runs fewer than `maxPerSignIn` games, healthy before unknown, then the least busy. Returns the sign-in's index, or null
 * when every usable sign-in is full: the game waits. The cap applies once any sign-in reads slow, to the games planned on
 * a healthy sign-in too (they would fill it past the cap beside the moved ones); a batch whose sign-ins all read healthy
 * splits its games as expandPlan planned.
 */
export function routeGame(game, games, health, { maxPerSignIn = 13 } = {}) {
	const running = i => games.filter(g => g.state === 'running' && g.account === i).length;
	if (!health.includes('slow')) return game.account;
	if (health[game.account] !== 'slow' && running(game.account) < maxPerSignIn) return game.account;
	const rank = i => [health[i] === 'healthy' ? 0 : 1, running(i)];
	const options = health.map((_, i) => i).filter(i => health[i] !== 'slow' && running(i) < maxPerSignIn)
		.sort((a, b) => rank(a)[0] - rank(b)[0] || rank(a)[1] - rank(b)[1] || a - b);
	return options[0] ?? null;
}

/** The other arms' games of a game's repeat: same save point, same repeat. */
export const partnersOf = (games, game) => games.filter(g => g !== game && g.savepoint === game.savepoint && g.repeat === game.repeat);

/**
 * Puts a game on a sign-in and takes its partners that have not started yet along, so a pair moved off a slow sign-in
 * (routeGame) or a stalled start played again (restartStalled) stays on one sign-in. A partner already running or done
 * stays where it played; pairSplits then reports the pair. Returns the ids of the partners moved.
 */
export function moveWithPartners(games, game, account) {
	game.account = account;
	const moved = partnersOf(games, game).filter(g => g.state === 'queued' && g.account !== account);
	for (const g of moved) { g.movedFrom = [...(g.movedFrom ?? []), g.account + 1]; g.account = account; }
	return moved.map(g => g.id);
}

/**
 * Pairs (one save point and repeat) where some arms' games were judged invalid for model health and others were not: the
 * valid arms' results have no partner on equal terms. One row per pair, with each arm's verdict.
 */
export function healthSplits(games) {
	const pairs = new Map();
	for (const g of games) if (g.score) { const key = `${g.savepoint}#${g.repeat}`; (pairs.get(key) ?? pairs.set(key, []).get(key)).push(g); }
	return [...pairs.values()].map(list => ({ savepoint: list[0].savepoint, repeat: list[0].repeat, verdicts: Object.fromEntries(list.map(g => [g.arm, g.score.invalidModel ? 'invalid' : g.score.health ? g.score.health.verdict : g.score.known ? 'not judged' : 'unknown'])) }))
		.filter(p => new Set(Object.values(p.verdicts)).size > 1 && Object.values(p.verdicts).includes('invalid'));
}

/**
 * Pairs whose arms played on different sign-ins (after a move, a replay, or a plan from before pairing): one entry per
 * save point and repeat, with the sign-in (1-based) each started arm played on. Games that never started are left out.
 */
export function pairSplits(games) {
	const pairs = new Map();
	for (const g of games) {
		if (g.state === 'queued' || !Number.isInteger(g.account)) continue;
		const key = `${g.savepoint}#${g.repeat}`;
		if (!pairs.has(key)) pairs.set(key, { savepoint: g.savepoint, repeat: g.repeat, signIns: {} });
		pairs.get(key).signIns[g.arm] = g.account + 1;
	}
	return [...pairs.values()].filter(p => new Set(Object.values(p.signIns)).size > 1);
}

/** A game lost with its machine goes back to the front of the queue once; a second loss marks it lost. */
export function loseGame(games, id, reason) {
	const game = games.find(g => g.id === id);
	game.lostReasons = [...(game.lostReasons ?? []), reason];
	if (game.attempts < 2) { game.state = 'queued'; games.splice(games.indexOf(game), 1); games.unshift(game); }
	else game.state = 'lost';
	return game;
}

/**
 * A game stopped because its model barely acted in its first minutes (stopWhen startStall: a sign-in out of allowance,
 * failing turns) measured nothing. It goes back to the front of the queue on the next sign-in, with its partners that
 * have not started yet, up to `retries` times, and is then left unknown. Returns true when it was queued again.
 */
export function restartStalled(games, id, { retries = 2, accounts = 1 } = {}) {
	const game = games.find(g => g.id === id);
	game.stalledStarts = (game.stalledStarts ?? 0) + 1;
	if (game.stalledStarts > retries) return false;
	moveWithPartners(games, game, (game.account + 1) % Math.max(1, accounts));
	for (const key of ['stoppedEarly', 'score', 'done', 'machine', 'startedAt', 'endedAt']) delete game[key];
	game.state = 'queued'; games.splice(games.indexOf(game), 1); games.unshift(game);
	return true;
}

// observerErrors that mean the game's journals were lost or damaged (long-run-artifacts.mjs): deaths come only from the
// protocol journal, and first-seen times from a fallback can be late enough to pass an inherited item as earned.
const LOST_EVIDENCE = /malformed records|Live observer capture unavailable|^[\w.-]+\.jsonl?(?:\.gz)?: /;

/**
 * Scores one game from its long-run.json. A target counts only when it was first seen more than `inheritedMs` after
 * the goal started: anything held at the first sample came with the save point. A missing report is unknown, never 0.
 */
export function scoreGame(report, targets, { inheritedMs = 30_000, track = null, health } = {}) {
	const timeline = report?.timeline ?? report;
	const unknown = why => ({ known: false, why, targets: Object.fromEntries(targets.map(t => [t, null])), deaths: null, stopReason: timeline?.stopReason ?? null });
	// A game that failed before any gameplay was observed still writes a report, with a fallback timeline of unreached
	// milestones and no deaths: it is unknown, never an unplayed 0.
	const unplayed = report?.measurementStatus === 'UNAVAILABLE' || (timeline && !Number.isFinite(timeline.startedAt));
	if (!timeline || !Array.isArray(timeline.milestones) || unplayed) return unknown(timeline ? 'no gameplay observed' : 'no report');
	// A game that ended before its window for a reason other than a stall, the spend cap or the goal (a crash, a kill)
	// did not get its chance: its misses and its few deaths would read as a played game, so it is unknown, as in
	// gate-report.mjs, and counted apart. A reason an operator recorded (operator-stop.mjs, a stall stop) wins over the
	// timeline's, which then only says the game was killed, in the order run-long.mjs stopOf and gate-report.mjs use.
	// report.stop holds the operator's reason when there is one, else the timeline's.
	const reason = report?.stop?.reason ?? report?.operatorStop?.reason ?? timeline.stopReason ?? report?.stopRequest?.reason ?? null;
	// A game stopped for a stalled start (its model barely acted) measured nothing: unknown, and the batch plays it again.
	if (typeof reason === 'string' && reason.startsWith('STALLED_START')) return { ...unknown('stalled start'), stalledStart: true, stopReason: reason };
	const early = Boolean(report?.operatorStop?.reason) || (typeof timeline.stopReason === 'string' && timeline.stopReason.startsWith('ENDED_EARLY:'));
	if (early && [null, 'other'].includes(stopKind(reason))) return { ...unknown('ended early'), endedEarly: true, stopReason: reason };
	if ((report?.observerErrors ?? []).some(e => LOST_EVIDENCE.test(String(e)))) return unknown('journals lost or damaged');
	// Model health (lib/model-health.mjs), when the caller judged it: a game played on a slow or failing model measured
	// the sign-in, not the bot, and a game with no model journals cannot show it did not. Either is unknown, counted apart.
	if (health === null) return { ...unknown('model health unknown'), health: null };
	if (health && health.verdict !== 'valid') return { ...unknown(`model ${health.verdict}: ${health.reasons.join('; ')}`), invalidModel: health.verdict === 'invalid', health };
	const byId = new Map(timeline.milestones.map(m => [m.id, m]));
	const answered = typeof reason === 'string' && reason.startsWith('QUESTION_ANSWERED');
	const result = {};
	const inherited = [];
	for (const id of targets) {
		const m = byId.get(id);
		if (!m) { result[id] = null; continue; }
		if (m.reached && Number.isFinite(m.elapsedMs) && m.elapsedMs <= inheritedMs) {
			// A save point that holds a dimension's advancement (enter_the_nether) but starts outside it: the timeline's first
			// sighting is the advancement given back at setup, so the entry is read from the sampled dimension track instead.
			const entry = reentry(id, track, timeline.startedAt);
			if (entry !== undefined) { result[id] = entry; continue; }
			inherited.push(id); result[id] = null; continue;
		}
		// A game stopped because its question was answered (stopWhen) never played on to the targets it had not reached:
		// they are unobserved, not misses.
		result[id] = m.reached ? Math.round(m.elapsedMs / 600) / 100 : answered ? null : false;
	}
	const deaths = Array.isArray(timeline.deaths) ? timeline.deaths.length + (timeline.unexplainedDeaths ?? 0) : null;
	const tokens = timeline.totals?.tokens;
	const decisionMs = report?.stageScore?.timing?.decisionP50Ms;
	return { known: true, targets: result, inherited, deaths, deathCauses: (timeline.deaths ?? []).map(d => d.cause), playedMinutes: Number.isFinite(timeline.playedMs) ? Math.round(timeline.playedMs / 600) / 100 : null,
		stopReason: reason, furthest: timeline.furthestMilestone ?? null, calls: timeline.totals?.calls ?? null,
		// What the model's thinking cost: tokens for the game and the median time from a wake to the model's decision.
		tokens: tokens ? { input: (tokens.input ?? 0) + (tokens.cacheRead ?? 0), output: tokens.output ?? 0 } : null, decisionP50Ms: Number.isFinite(decisionMs) ? Math.round(decisionMs) : null,
		...(health ? { health } : {}) };
}

const DIMENSION_OF = { nether: 'minecraft:the_nether', end: 'minecraft:the_end' };
/**
 * Minutes from the goal start to the first sample in a target's dimension, when the game started outside it (a re-entry);
 * false when it never got there; undefined when the target has no dimension, there is no track, or the game started in it.
 * track: samples { atMs, dim } (the progress journal), in time order.
 */
export function reentry(id, track, startedAt) {
	const dim = DIMENSION_OF[id];
	if (!dim || !Array.isArray(track) || !Number.isFinite(startedAt)) return undefined;
	const after = track.filter(s => Number.isFinite(s.atMs) && s.atMs >= startedAt);
	if (!after.length || after[0].dim === dim) return undefined;
	const first = after.find(s => s.dim === dim);
	return first ? Math.round((first.atMs - startedAt) / 600) / 100 : false;
}

/** Per save point and arm: games, games with a known report, and for each target how many reached it and their minutes. */
export function summarize(games, plan) {
	const rows = [];
	for (const [name, point] of Object.entries(plan.savepoints)) {
		for (const arm of point.arms ?? Object.keys(plan.arms)) {
			const mine = games.filter(g => g.savepoint === name && g.arm === arm);
			const known = mine.filter(g => g.score?.known);
			const row = { savepoint: name, arm, provider: plan.arms[arm]?.provider ?? plan.provider ?? 'codex', games: mine.length, known: known.length, lost: mine.filter(g => g.state === 'lost').length, endedEarly: mine.filter(g => g.score?.endedEarly).length,
				stalledStarts: mine.reduce((n, g) => n + (g.stalledStarts ?? 0), 0), invalidModel: mine.filter(g => g.score?.invalidModel).length,
				healthUnknown: mine.filter(g => g.score && !g.score.known && /^model (health )?unknown/.test(g.score.why ?? '')).length, targets: {} };
			for (const target of point.targets) {
				const minutes = known.map(g => g.score.targets[target]).filter(v => typeof v === 'number').sort((a, b) => a - b);
				row.targets[target] = { reached: minutes.length, of: known.filter(g => g.score.targets[target] !== null).length, minutes };
			}
			const deaths = known.map(g => g.score.deaths).filter(Number.isFinite);
			row.deaths = deaths.length ? deaths.reduce((a, b) => a + b, 0) : null;
			row.deathsPerGame = deaths.length ? Math.round(row.deaths / deaths.length * 100) / 100 : null;
			const median = values => { const v = values.filter(Number.isFinite).sort((a, b) => a - b); return v.length ? (v.length % 2 ? v[(v.length - 1) / 2] : (v[v.length / 2 - 1] + v[v.length / 2]) / 2) : null; };
			row.outputTokensPerGame = median(known.map(g => g.score.tokens?.output));
			row.decisionP50Ms = median(known.map(g => g.score.decisionP50Ms));
			rows.push(row);
		}
	}
	return rows;
}

export function summaryText(rows) {
	const lines = [];
	for (const r of rows) {
		const targets = Object.entries(r.targets).map(([t, v]) => `${t} ${v.reached}/${v.of}${v.minutes.length ? ` (min ${v.minutes.join(', ')})` : ''}`).join('; ');
		const cost = [r.outputTokensPerGame == null ? null : `${Math.round(r.outputTokensPerGame)} output tokens a game`, r.decisionP50Ms == null ? null : `decision ${(r.decisionP50Ms / 1000).toFixed(1)} s (median of game medians)`].filter(Boolean);
		lines.push(`${r.savepoint} / ${r.arm}: ${r.known}/${r.games} games scored${r.lost ? `, ${r.lost} lost` : ''}${r.endedEarly ? `, ${r.endedEarly} ended early` : ''}${r.stalledStarts ? `, ${r.stalledStarts} stalled starts played again` : ''}${r.invalidModel ? `, ${r.invalidModel} invalid (slow or failing model)` : ''}${r.healthUnknown ? `, ${r.healthUnknown} with model health unknown` : ''}; ${targets}; deaths ${r.deaths ?? 'unknown'}${r.deathsPerGame === null ? '' : ` (${r.deathsPerGame} per game)`}${cost.length ? `; ${cost.join(', ')}` : ''}`);
	}
	return lines.join('\n');
}
