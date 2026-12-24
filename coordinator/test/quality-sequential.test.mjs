import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdir, mkdtemp, rm, stat, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { cardHash, cardProblems, clopperPearsonUpper, correlatedPair, countedOutcome, decide, fixedSampleSize, independentPair, isLook, judgeSequence, makeRule, operating, pairOutcome, signTestP, thetaForBar, withUnknownRuns } from '../../scripts/quality/lib/sequential.mjs';
import { freezeRoomRules, parseCommands, stageRoom, topUp } from '../../scripts/quality/lib/room-batch-core.mjs';
import { fisher } from '../../scripts/quality/lib/benchmark-score.mjs';
import { backtest, commandRooms, gamePairs, planText, readLock, readPairs, roomPairs, rowPairs, shuffled, writeLock } from '../../scripts/quality/verdict.mjs';

const card = (extra = {}) => ({ question: 'Does the bot keep its sword?', stage: 'iron kit', pairing: 'room copy side by side', metric: { kind: 'pass' },
	base: 0.2, bar: 0.5, maxPairs: 40, minPairs: 6, wave: 3, perRun: { minutes: 4, calls: 0 }, ...extra });

test('thetaForBar: the share of differing pairs the new arm wins at the bar, kept in [0.6, 0.95]', () => {
	assert.equal(thetaForBar(0.5, 0.2), 0.7 * 0.5 / (0.7 * 0.5 + 0.5 * 0.3));
	assert.equal(thetaForBar(0, 0.5), 0.95);
	assert.equal(thetaForBar(0.5, 0.01), 0.6);
});

test('decide: PASS, FAIL, WORSE, HOPELESS, CONTINUE and INCONCLUSIVE', () => {
	const rule = makeRule(card());
	assert.equal(decide(rule, { pairs: 6, wins: 6, losses: 0 }).verdict, 'PASS');
	assert.equal(decide(rule, { pairs: 5, wins: 5, losses: 0 }).verdict, 'CONTINUE', 'no stop before minPairs');
	assert.equal(decide(rule, { pairs: 6, wins: 0, losses: 5 }).verdict, 'WORSE');
	assert.equal(decide(rule, { pairs: 6, wins: 0, losses: 4 }).verdict, 'FAIL');
	assert.equal(decide(rule, { pairs: 6, wins: 1, losses: 2 }).verdict, 'FAIL');
	// Every pair tied: the new arm cannot be winning half the pairs.
	assert.equal(decide(rule, { pairs: 6, wins: 0, losses: 0 }).verdict, 'HOPELESS');
	assert.equal(decide({ ...rule, maxPairs: 8 }, { pairs: 8, wins: 3, losses: 1 }).verdict, 'INCONCLUSIVE');
});

test('looks: at minPairs, every wave after it, and at maxPairs', () => {
	const rule = makeRule(card({ minPairs: 5, wave: 4, maxPairs: 15 }));
	assert.deepEqual([...Array(16).keys()].filter(k => isLook(rule, k)), [5, 9, 13, 15]);
});

test('operating: a change that does nothing passes at most alpha; the probabilities add to 1', () => {
	for (const base of [0.1, 0.3, 0.5, 0.8]) {
		const rule = makeRule(card({ base, bar: 0.25, maxPairs: 60 }));
		const none = operating(rule, independentPair(base, base));
		assert.ok(none.PASS <= 0.05, `false pass ${none.PASS} at base ${base}`);
		const total = none.PASS + none.FAIL + none.WORSE + none.HOPELESS + none.INCONCLUSIVE;
		assert.ok(Math.abs(total - 1) < 1e-3, `total ${total}`);
	}
});

test('operating agrees with a simulation of judgeSequence', () => {
	const rule = makeRule(card({ base: 0.4, bar: 0.3, maxPairs: 30, minPairs: 4, wave: 2 }));
	const chances = independentPair(0.4, 0.7);
	const exact = operating(rule, chances);
	let seed = 7, passes = 0, pairs = 0;
	const random = () => { seed = (seed + 0x6D2B79F5) >>> 0; let t = seed; t = Math.imul(t ^ (t >>> 15), t | 1); t ^= t + Math.imul(t ^ (t >>> 7), t | 61); return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
	const trials = 10000;
	for (let i = 0; i < trials; i++) {
		const outcomes = Array.from({ length: 30 }, () => { const r = random(); return r < chances.pWin ? 1 : r < chances.pWin + chances.pLoss ? -1 : 0; });
		const result = judgeSequence(rule, outcomes);
		if (result.verdict === 'PASS') passes++;
		pairs += result.pairs;
	}
	assert.ok(Math.abs(passes / trials - exact.PASS) < 0.02, `simulated ${passes / trials} v exact ${exact.PASS}`);
	assert.ok(Math.abs(pairs / trials - exact.meanPairs) < 0.5, `simulated ${pairs / trials} v exact ${exact.meanPairs}`);
});

test('correlatedPair: a shared start makes fewer pairs differ, never more than the rates allow', () => {
	const free = correlatedPair(0.4, 0.6, 0), tied = correlatedPair(0.4, 0.6, 0.5);
	assert.deepEqual(free, independentPair(0.4, 0.6));
	assert.ok(tied.pWin + tied.pLoss < free.pWin + free.pLoss);
	assert.ok(Math.abs((tied.pWin - tied.pLoss) - 0.2) < 1e-12, 'the difference in pass rates stays');
	const extreme = correlatedPair(0.2, 0.9, 1);
	assert.ok(extreme.pLoss >= 0 && extreme.pWin <= 0.9);
});

test('fixedSampleSize: 0 of 10 against 5 of 10 territory needs about 10 a side', () => {
	const n = fixedSampleSize(0.05, 0.6, { fisherTest: fisher });
	assert.ok(n >= 8 && n <= 14, `n ${n}`);
});

test('clopperPearsonUpper and signTestP', () => {
	assert.ok(Math.abs(clopperPearsonUpper(0, 10, 0.05) - (1 - 0.05 ** 0.1)) < 1e-9);
	assert.equal(clopperPearsonUpper(10, 10), 1);
	assert.equal(signTestP(0, 0), 1);
	assert.ok(Math.abs(signTestP(0, 5) - 0.0625) < 1e-12);
});

test('pairOutcome: unknown never counts; time treats never reached as the worst', () => {
	assert.equal(pairOutcome({ kind: 'pass' }, true, false), 1);
	assert.equal(pairOutcome({ kind: 'pass' }, null, false), null);
	assert.equal(pairOutcome({ kind: 'count', better: 'lower' }, 1, 3), 1);
	assert.equal(pairOutcome({ kind: 'time' }, 40, null), 1);
	assert.equal(pairOutcome({ kind: 'time' }, null, null), 0);
	assert.equal(pairOutcome({ kind: 'time' }, undefined, 3), null);
});

test('judgeSequence skips unknown pairs and stops at the first look that decides', () => {
	const rule = makeRule(card());
	const result = judgeSequence(rule, [1, null, 1, 1, 1, 1, 1, 1, -1, -1]);
	assert.equal(result.verdict, 'PASS');
	assert.equal(result.pairs, 6);
	assert.equal(judgeSequence(rule, [1, 1]).verdict, 'RUNNING');
});

test('cardProblems names what a card must state; a model card needs a call budget', () => {
	assert.deepEqual(cardProblems(card()), []);
	const problems = cardProblems({ metric: { kind: 'pass' } });
	for (const field of ['question', 'pairing', 'stage', 'card.bar', 'perRun']) assert.ok(problems.some(p => p.includes(field)), field);
	assert.ok(cardProblems(card({ perRun: { minutes: 60, calls: 300 } })).some(p => p.includes('budget.calls')));
	assert.equal(cardHash(card()), cardHash(JSON.parse(JSON.stringify(card()))));
	assert.notEqual(cardHash(card()), cardHash(card({ bar: 0.4 })));
});

test('planText states the false-pass chance, the expected runs and the one-time Fisher count', () => {
	const { text, none, atBar } = planText(card());
	assert.match(text, /false PASS/);
	assert.match(text, /one-time Fisher test/);
	assert.ok(none.PASS < 0.05 && atBar.PASS > 0.8);
	assert.match(planText(card({ perRun: { minutes: 60, calls: 300 }, budget: { calls: 1000 } })).text, /WARNING/);
});

test('roomPairs: arms of one room copy pair row by row; an invalid new-arm row is a fail, a lost copy is unknown', () => {
	const runs = [
		{ room: 'a', copy: 1, arm: 'new', verdict: 'PASS' }, { room: 'a', copy: 1, arm: 'old', verdict: 'FAIL' },
		{ room: 'a', copy: 2, arm: 'new', verdict: 'INVALID' }, { room: 'a', copy: 2, arm: 'old', verdict: 'PASS' },
		{ room: 'b', copy: 1, arm: 'new', verdict: 'PASS', deaths: 0 }, { room: 'b', copy: 1, arm: 'old', verdict: 'PASS', deaths: 2 },
	];
	// Planned order: copy 1 of every room, then copy 2. a.c2's new arm is INVALID beside an old PASS: a fail, so a loss.
	assert.deepEqual(roomPairs(runs, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } }).map(p => [p.key, p.outcome]), [['a.c1#1', 1], ['b.c1#1', 0], ['a.c2#1', -1]]);
	assert.deepEqual(roomPairs(runs, { newArm: 'new', oldArm: 'old', metric: { kind: 'count', field: 'deaths', better: 'lower' } }).map(p => p.outcome), [null, 1, null]);
	// While the batch plays, a planned copy not yet home ends the reading; once it ended, that copy is a lost pair.
	const playing = roomPairs(runs, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' }, plan: { names: ['a.c1', 'b.c1', 'c.c1', 'a.c2'], ended: false } });
	assert.deepEqual([playing.map(p => p.key), playing.pending], [['a.c1#1', 'b.c1#1'], 'c.c1']);
	const ended = roomPairs(runs, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' }, plan: { names: ['a.c1', 'b.c1', 'c.c1', 'a.c2'], ended: true } });
	assert.deepEqual(ended.map(p => [p.key, p.outcome]), [['a.c1#1', 1], ['b.c1#1', 0], ['c.c1#1', null], ['a.c2#1', -1]]);
	// A room with more than one result row on an arm is refused: its rows come in the order its cases finished, so
	// pairing them by position could pair different cases (the same 6 passes and 6 fails in opposite orders read as 6 wins
	// then 6 losses).
	const lanes = arm => ['PASS', 'PASS', 'FAIL', 'FAIL'].map(verdict => ({ room: 'r', copy: 1, arm, verdict }));
	assert.throws(() => roomPairs([...lanes('new'), ...lanes('old').reverse()], { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } }), /r\.c1 gave 4 result rows on one arm: a room with more than one result row cannot be judged yet/);
	const short = [{ room: 'r', copy: 1, arm: 'new', verdict: 'PASS' }, { room: 'r', copy: 1, arm: 'old', verdict: 'FAIL' }, { room: 'r', copy: 1, arm: 'old', verdict: 'PASS' }];
	assert.throws(() => roomPairs(short, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } }), /gave 2 result rows on one arm/);
	// A time card on rooms must say which row field it measures; deaths are never read as a time.
	assert.throws(() => roomPairs(runs, { newArm: 'new', oldArm: 'old', metric: { kind: 'time' } }), /metric.field/);
});

test('gamePairs: the arms of one save point repeat, judged on the target; unknown games leave the pair out', () => {
	const game = (id, fortress, known = true, state = 'done') => ({ id, state, done: 'exit 0 2026-12-21T01:00:00+08:00', score: { known, targets: { fortress } } });
	// Finished in the other order (repeat 2 first): the pairs still read in planned order, repeat 1 of every save point
	// first, save points by name.
	const games = [game('nether-r2-new', false), game('nether-r2-old', null, false), game('end-r1-new', 3), game('end-r1-old', 4), game('nether-r1-new', 12.5), game('nether-r1-old', false)];
	const pairs = gamePairs(games, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' }, target: 'fortress' });
	assert.deepEqual(pairs.map(p => [p.key, p.outcome]), [['end-r1', 0], ['nether-r1', 1], ['nether-r2', null]]);
	// summary.json moves a requeued game to the front; pairs already read keep their order.
	const requeued = gamePairs([game('nether-r2-new', null, false, 'queued'), ...games.filter(g => g.id !== 'nether-r2-new')], { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' }, target: 'fortress' });
	assert.deepEqual([requeued.map(p => p.key), requeued.pending], [['end-r1', 'nether-r1'], 'nether-r2']);
	// A save point planned with one of the arms is not a pair, and never holds up later ones. An arm with no game is a
	// wrong name.
	const oneArm = gamePairs([game('a-r1-new', 5), game('b-r1-new', 5), game('b-r1-old', false)], { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' }, target: 'fortress' });
	assert.deepEqual([oneArm.map(p => [p.key, p.outcome]), oneArm.pending], [[['b-r1', 1]], undefined]);
	// With arms new and not-new, x-r1-not-new belongs to not-new.
	const suffix = gamePairs([game('x-r1-new', 5), game('x-r1-not-new', false)], { newArm: 'new', oldArm: 'not-new', metric: { kind: 'pass' }, target: 'fortress' });
	assert.deepEqual(suffix.map(p => [p.key, p.outcome]), [['x-r1', 1]]);
	// A death count stands when the milestone was inherited (null), and needs no --target.
	const deaths = (id, n) => ({ id, state: 'done', score: { known: true, deaths: n, targets: { nether: null } } });
	assert.deepEqual(gamePairs([deaths('s-r1-new', 0), deaths('s-r1-old', 1)], { newArm: 'new', oldArm: 'old', metric: { kind: 'count', better: 'lower' } }).map(p => p.outcome), [1]);
	assert.deepEqual(gamePairs(games, { newArm: 'neww', oldArm: 'old', metric: { kind: 'pass' }, target: 'fortress' }).missingArms, ['neww']);
	// An arm name holding -rN- is matched as a known suffix.
	const odd = gamePairs([game('nether-r1-new-r2-candidate', 5), game('nether-r1-old', false)], { newArm: 'new-r2-candidate', oldArm: 'old', metric: { kind: 'pass' }, target: 'fortress' });
	assert.deepEqual(odd.map(p => [p.key, p.outcome]), [['nether-r1', 1]]);
	// A game still running ends the reading.
	const running = gamePairs([game('a-r1-new', 5), game('a-r1-old', false), game('a-r2-new', 5, true, 'running'), game('a-r2-old', false), game('a-r3-new', 5), game('a-r3-old', false)], { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' }, target: 'fortress' });
	assert.deepEqual([running.map(p => p.key), running.pending], [['a-r1'], 'a-r2']);
	assert.throws(() => gamePairs(games, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } }), /--target/);
});

test('rowPairs: rows of one key pair in file order, copy 1 of every key first; only real values count', () => {
	const rows = [{ arm: 'old', key: 'x', copy: 2, outcome: 0 }, { arm: 'new', key: 'x', copy: 2, outcome: 1 }, { arm: 'new', key: 'y', outcome: 1 }, { arm: 'old', key: 'y', outcome: 1 }, { arm: 'new', key: 'x', outcome: 'PASS' }, { arm: 'old', key: 'x', outcome: 'FAIL' }];
	assert.deepEqual(rowPairs(rows, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } }).map(p => [p.key, p.outcome]), [['x#1#1', 1], ['y#1#1', 0], ['x#2#1', 1]]);
	const pass = (n, o) => rowPairs([{ arm: 'new', key: 'k', outcome: n }, { arm: 'old', key: 'k', outcome: o }], { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } })[0].outcome;
	// INVALID, a string "false", LOST or a typo is unknown, never a pass: on the new arm alone a fail (a tie beside an old
	// fail, a loss beside an old pass), on the old arm alone or on both no pair.
	assert.deepEqual([pass('INVALID', false), pass('false', 0), pass('LOST', 'PASS'), pass(true, 0), pass(0, 1)], [0, 0, -1, 1, -1]);
	assert.deepEqual([pass(true, 'INVALID'), pass(false, 'LOST'), pass('INVALID', 'LOST')], [null, null, null]);
	// On a count the unknown new run is worse than any count: a loss.
	const count = (n, o) => rowPairs([{ arm: 'new', key: 'k', value: n }, { arm: 'old', key: 'k', value: o }], { newArm: 'new', oldArm: 'old', metric: { kind: 'count', better: 'lower' } })[0].outcome;
	assert.deepEqual([count('INVALID', 2), count(1, 2), count(null, 2), count(0, 'INVALID')], [-1, 1, -1, null]);
	const kills = (n, o) => rowPairs([{ arm: 'new', key: 'k', value: n }, { arm: 'old', key: 'k', value: o }], { newArm: 'new', oldArm: 'old', metric: { kind: 'count', better: 'higher' } })[0].outcome;
	assert.deepEqual([kills('INVALID', 0), kills(1, 0)], [-1, 1]);
	// For a time, an explicit null is "never reached" (a real result); a missing value is unknown.
	const time = (n, o) => rowPairs([{ arm: 'new', key: 'k', value: n }, { arm: 'old', key: 'k', ...(o === undefined ? {} : { value: o }) }], { newArm: 'new', oldArm: 'old', metric: { kind: 'time' } })[0].outcome;
	assert.deepEqual([time(4, null), time(null, 4), time(null, null), time(4, undefined)], [1, -1, 0, null]);
	// An unknown new time is never reached: a loss beside an old time, a tie beside an old never reached.
	assert.deepEqual([time('LOST', 4), time('LOST', null)], [-1, 0]);
});

test('backtest: replays recorded pairs in order and shuffled, and counts the runs saved', async () => {
	const pairs = Array.from({ length: 40 }, (_, i) => ({ key: `k${i}`, outcome: i % 8 === 0 ? 0 : 1 }));
	const result = backtest(card(), pairs, { orders: 20 });
	assert.equal(result.inPlannedOrder.verdict, 'PASS');
	assert.ok(result.inPlannedOrder.pairs <= 9);
	assert.equal(result.saved.recordedRuns, 80);
	assert.ok(result.saved.share >= 75);
	assert.equal(result.shuffled.verdicts.PASS, 20);
	assert.deepEqual(shuffled([1, 2, 3, 4], 3), shuffled([1, 2, 3, 4], 3));
	const dir = await mkdtemp(path.join(os.tmpdir(), 'verdict-rows-'));
	try {
		const file = path.join(dir, 'rows.json');
		await writeFile(file, JSON.stringify({ rows: [{ arm: 'new', key: 'a', outcome: 1 }, { arm: 'old', key: 'a', outcome: 0 }] }));
		assert.deepEqual((await readPairs(file, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } })).map(p => p.outcome), [1]);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('judgeSequence judges only at the card\'s looks: rows that end between looks give RUNNING, and consumed counts unknown pairs', () => {
	const rule = makeRule({ ...card(), base: 0.5, bar: 0.1, maxPairs: 40, minPairs: 10, wave: 10 });
	const between = judgeSequence(rule, Array(16).fill(1));
	assert.equal(between.verdict, 'RUNNING');
	assert.match(between.why, /next look is at 20 pairs/);
	assert.equal(judgeSequence(rule, Array(20).fill(1)).verdict, 'PASS');
	const withUnknown = judgeSequence(makeRule(card()), [null, null, null, 1, 1, 1, 1, 1, 1]);
	assert.deepEqual([withUnknown.verdict, withUnknown.pairs, withUnknown.consumed], ['PASS', 6, 9]);
	assert.throws(() => judgeSequence(rule, [NaN]), /pair outcome/);
});

test('live use: judging after every finished pair passes a change that does nothing no more often than the plan says', () => {
	const rule = makeRule({ ...card(), base: 0.3, bar: 0.25, maxPairs: 40, minPairs: 10, wave: 10 });
	const planned = operating(rule, independentPair(0.3, 0.3));
	let s = 12345;
	const random = () => { s = (s + 0x6D2B79F5) >>> 0; let t = s; t = Math.imul(t ^ (t >>> 15), t | 1); t ^= t + Math.imul(t ^ (t >>> 7), t | 61); return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
	const trials = 20000, watched = 2000;
	let passes = 0;
	for (let trial = 0; trial < trials; trial++) {
		const seq = Array.from({ length: 40 }, () => { const n = random() < 0.3, o = random() < 0.3; return Number(n) - Number(o); });
		const whole = judgeSequence(rule, seq);
		if (whole.verdict === 'PASS') passes++;
		// A watcher judges after each pair; the first verdict that is not RUNNING ends the test. It must be the verdict the
		// whole batch gives, at the same pair, so the pass rate below is the watcher's too. Watching every trial costs 20
		// times as much and only repeats this comparison.
		if (trial >= watched) continue;
		let live;
		for (let k = 1; k <= 40; k++) {
			live = judgeSequence(rule, seq.slice(0, k));
			if (live.verdict !== 'RUNNING') break;
		}
		assert.deepEqual([live.verdict, live.consumed], [whole.verdict, whole.consumed], `trial ${trial}: judged pair by pair v whole`);
	}
	const rate = passes / trials, se = Math.sqrt(planned.PASS * (1 - planned.PASS) / trials);
	assert.ok(Math.abs(rate - planned.PASS) < 4 * se + 0.001, `live false pass ${rate} v planned ${planned.PASS}`);
	assert.ok(rate <= rule.alpha);
});

test('card numbers are range-checked: a percentage, overlapping error rates or a flipped theta are bad cards', () => {
	for (const extra of [{ alpha: 1.5 }, { alpha: 0 }, { alpha: 0.5, beta: 0.6 }, { beta: 1 }, { theta1: 0.4 }, { theta1: 1 }, { hopelessAlpha: 5 }, { minPairs: 2.5 }, { wave: 1.5 }, { wave: 0 }]) {
		assert.ok(cardProblems(card(extra)).length > 0, JSON.stringify(extra));
	}
	assert.deepEqual(cardProblems(card({ alpha: 0.1, beta: 0.1, theta1: 0.7 })), []);
	// A card whose rule would pass two identical arms more often than its alpha is refused (beta 0.8: 14% at alpha 5%).
	assert.ok(cardProblems(card({ base: 0.5, bar: 0.3, beta: 0.8, maxPairs: 40 })).some(p => /passes two identical arms 1\d\.\d% of the time at worst, above its alpha 5%/.test(p)));
});

test('backtest counts every pair played up to the stop, unknown ones too', () => {
	const pairs = [...Array(10).fill(null), ...Array(12).fill(1), ...Array(20).fill(0)].map((outcome, i) => ({ key: `k${i}`, outcome }));
	const result = backtest(card(), pairs, { orders: 0 });
	assert.equal(result.inPlannedOrder.verdict, 'PASS');
	assert.equal(result.saved.usedRuns, 2 * result.inPlannedOrder.played);
	assert.equal(result.inPlannedOrder.played, 10 + result.inPlannedOrder.pairs);
	// Shuffled replays play the unknown pairs that land before their stop too: wins first, then 20 unknown pairs, stop at
	// the wins in planned order, and shuffled they cost more than the wins alone, with the same verdicts.
	const late = [...Array(12).fill(1), ...Array(20).fill(null)].map((outcome, i) => ({ key: `k${i}`, outcome }));
	const replay = backtest(card(), late, { orders: 50 });
	assert.equal(replay.inPlannedOrder.played, replay.inPlannedOrder.pairs);
	assert.ok(replay.shuffled.medianPairs > replay.inPlannedOrder.pairs, JSON.stringify(replay.shuffled));
	assert.ok(replay.shuffled.maxPairs <= late.length);
	assert.equal(replay.shuffled.verdicts.PASS, 50);
});

test('the CLI runs through a symlink in a folder with a space, and a mistyped arm is an error, not "still running"', async () => {
	const { execFile } = await import('node:child_process');
	const { symlink } = await import('node:fs/promises');
	const { fileURLToPath } = await import('node:url');
	const cli = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..', 'scripts', 'quality', 'verdict.mjs');
	const dir = await mkdtemp(path.join(os.tmpdir(), 'verdict cli '));
	const run = args => new Promise(resolve => execFile(process.execPath, args, { timeout: 60_000 }, (error, stdout, stderr) => resolve({ code: error?.code ?? 0, stdout, stderr })));
	try {
		const cardFile = path.join(dir, 'card.json'), rows = path.join(dir, 'rows.json');
		await writeFile(cardFile, JSON.stringify(card()));
		const fortressCard = path.join(dir, 'fortress-card.json');
		await writeFile(fortressCard, JSON.stringify(card({ metric: { kind: 'pass', target: 'fortress' } })));
		await writeFile(rows, JSON.stringify([{ arm: 'new', key: 'a', outcome: 1 }, { arm: 'old', key: 'a', outcome: 0 }]));
		let entry = cli;
		if (process.platform !== 'win32') { entry = path.join(dir, 'verdict link.mjs'); await symlink(cli, entry); }
		const plan = await run([entry, 'plan', cardFile]);
		assert.equal(plan.code, 0);
		assert.match(plan.stdout, /^Card [0-9a-f]{16}/);
		// On a time card null is a result (never reached), not a missing run.
		const timeCard = path.join(dir, 'time-card.json'), timeRows = path.join(dir, 'time-rows.json');
		await writeFile(timeCard, JSON.stringify(card({ metric: { kind: 'time', target: 'nether' } })));
		await writeFile(timeRows, JSON.stringify(Array.from({ length: 6 }, (_, i) => [{ arm: 'new', key: `k${i}`, value: 4 }, { arm: 'old', key: `k${i}`, value: null }]).flat()));
		const timed = await run([cli, 'judge', timeCard, timeRows, '--new', 'new', '--old', 'old']);
		assert.match(timed.stdout, /^PASS/);
		const typo = await run([cli, 'judge', cardFile, rows, '--new', 'neww', '--old', 'old']);
		assert.equal(typo.code, 4);
		assert.match(typo.stderr, /no scored run for --new neww/);
		const shape = path.join(dir, 'shape.json');
		await writeFile(shape, '{}');
		const bad = await run([cli, 'judge', cardFile, shape, '--new', 'new', '--old', 'old']);
		assert.equal(bad.code, 4);
		assert.match(bad.stderr, /a rows file is a list/);
		// A checkpoint batch: a mistyped arm exits 4, and a verdict once given is locked against later readings.
		const batch = path.join(dir, 'checkpoint batch');
		await mkdir(batch);
		const game = (id, fortress, state = 'done') => ({ id, state, score: { known: true, targets: { fortress } } });
		const won = Array.from({ length: 8 }, (_, i) => [game(`sp-r${i + 1}-new`, 5), game(`sp-r${i + 1}-old`, false)]).flat();
		await writeFile(path.join(batch, 'summary.json'), JSON.stringify({ games: won }));
		const typoGame = await run([cli, 'judge', fortressCard, batch, '--new', 'neww', '--old', 'old']);
		assert.deepEqual([typoGame.code, /no game for neww/.test(typoGame.stderr)], [4, true]);
		// The card names the milestone: a card without one is refused, and no option can judge another one.
		const noTarget = await run([cli, 'judge', cardFile, batch, '--new', 'new', '--old', 'old']);
		assert.deepEqual([noTarget.code, /give the card a metric.target/.test(noTarget.stderr)], [4, true]);
		const given = await run([cli, 'judge', fortressCard, batch, '--new', 'new', '--old', 'old']);
		assert.match(given.stdout, /^PASS/);
		const other = await run([cli, 'judge', fortressCard, batch, '--new', 'new', '--old', 'old', '--target', 'nether']);
		assert.deepEqual([other.code, /--target is not an option/.test(other.stderr)], [4, true]);
		// A summary.json caught mid-write reads as still playing, not as an error.
		const half = path.join(dir, 'half batch');
		await mkdir(half);
		await writeFile(path.join(half, 'summary.json'), '{"games": [');
		assert.equal((await run([cli, 'judge', fortressCard, half, '--new', 'new', '--old', 'old'])).code, 3);
		// Later games come home as losses and a requeued game reorders summary.json: the verdict stays.
		const later = [game('sp-r9-new', false), game('sp-r9-old', 5), ...won.reverse()];
		await writeFile(path.join(batch, 'summary.json'), JSON.stringify({ games: later }));
		const again = await run([cli, 'judge', fortressCard, batch, '--new', 'new', '--old', 'old']);
		assert.deepEqual([again.code, again.stdout.split(':')[0], /locked when first given/.test(again.stdout)], [given.code, 'PASS', true]);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('roomPairs: each reading of a live batch extends the one before, whatever comes home later', () => {
	const plan = (ended) => ({ names: commandRooms(['@A.c1 node r.mjs $OUT', '@B.c1:new node r.mjs $OUT', '@B.c1:old node r.mjs $OUT', ...[2, 3, 4, 5, 6].map(c => `@B.c${c} node r.mjs $OUT`)].join('\n')), ended });
	const room = (name, newVerdict, oldVerdict) => { const [r, c] = name.split('.c'); return [{ room: r, copy: Number(c), arm: 'new', verdict: newVerdict }, { room: r, copy: Number(c), arm: 'old', verdict: oldVerdict }]; };
	const read = (runs, ended) => roomPairs(runs, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' }, plan: plan(ended) });
	// The reviewer's case: A.c1 INVALID, B.c1 to B.c5 won; then a top-up A.c2 (a loss) comes home, then B.c6, then the end.
	const first = [...room('A.c1', 'INVALID', 'INVALID'), ...[1, 2, 3, 4, 5].flatMap(c => room(`B.c${c}`, 'PASS', 'FAIL'))];
	const readings = [read(first, false), read([...first, ...room('A.c2', 'FAIL', 'PASS')], false),
		read([...first, ...room('A.c2', 'FAIL', 'PASS'), ...room('B.c6', 'PASS', 'PASS')], false), read([...first, ...room('A.c2', 'FAIL', 'PASS'), ...room('B.c6', 'PASS', 'PASS')], true)];
	const keys = readings.map(pairs => pairs.map(p => `${p.key}:${p.outcome}`));
	for (let i = 1; i < keys.length; i++) assert.deepEqual(keys[i].slice(0, keys[i - 1].length), keys[i - 1], `reading ${i + 1} reorders reading ${i}`);
	assert.deepEqual(keys.at(-1), ['A.c1#1:null', 'B.c1#1:1', 'B.c2#1:1', 'B.c3#1:1', 'B.c4#1:1', 'B.c5#1:1', 'B.c6#1:0', 'A.c2#1:-1']);
	assert.match(readings[2].pending, /A\.c2 \(not in the plan/);
	// Per-arm lines name one room; unlabelled lines are c01, c02, ... as room-batch names them.
	assert.deepEqual(commandRooms('# rooms\n@R.c1:new node a $OUT\n@R.c1:old node a $OUT\nnode b $OUT\n'), ['R.c1', 'c03']);
});

test('roomPairs: on a time card a fail never reached the goal, and a pass without a time is unknown', () => {
	const time = (n, o) => roomPairs([{ room: 'r', copy: 1, arm: 'new', ...n }, { room: 'r', copy: 1, arm: 'old', ...o }], { newArm: 'new', oldArm: 'old', metric: { kind: 'time', field: 'seconds' } })[0].outcome;
	assert.equal(time({ verdict: 'FAIL', seconds: 5 }, { verdict: 'PASS', seconds: 60 }), -1);
	assert.equal(time({ verdict: 'PASS', seconds: 30 }, { verdict: 'PASS', seconds: null }), null);
	assert.equal(time({ verdict: 'PASS', seconds: 30 }, { verdict: 'FAIL', seconds: 90 }), 1);
	assert.equal(time({ verdict: 'PASS', seconds: 30 }, { verdict: 'PASS', seconds: 60 }), 1);
});

test('a room batch: a copy that could not be set up is not home until its retry lands, the reading never skips it', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'verdict retry '));
	try {
		await writeFile(path.join(dir, 'commands.txt'), [1, 2, 3, 4, 5, 6].map(c => `@R.c${c} node scripts/quality/test-enderman-live.mjs $OUT`).join('\n'));
		await freezeRoomRules(dir);
		const home = async (copy, done) => { await mkdir(path.join(dir, 'rooms', `R.c${copy}`), { recursive: true }); await writeFile(path.join(dir, 'rooms', `R.c${copy}`, 'done.json'), JSON.stringify({ room: `R.c${copy}`, ...done })); };
		const won = { arms: { new: { exit: 0 }, old: { exit: 1 } } }, lost = { arms: { new: { exit: 1 }, old: { exit: 0 } } };
		// As lib/room-batch-remote.mjs writes it: the error on the room and on every arm, nothing played.
		const setup = { error: 'server template', arms: Object.fromEntries(['new', 'old'].map(arm => [arm, { arm, exit: null, signal: null, error: 'server template', timedOut: false, seconds: 0 }])) };
		// The reviewer's case: copy 1's machine could not build the server template; copies 2 to 6 are wins.
		await home(1, setup);
		for (const c of [2, 3, 4, 5, 6]) await home(c, won);
		const read = () => readPairs(dir, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } });
		const first = await read();
		assert.deepEqual([first.length, first.pending], [0, 'R.c1']);
		// The retry comes home as a loss: it is the first pair, and every reading still extends the one before.
		await home(1, lost);
		const second = await read();
		assert.deepEqual(second.map(pair => pair.outcome), [-1, 1, 1, 1, 1, 1]);
		// A copy whose retries all failed reads unknown once the batch ends, never a pass.
		await home(1, setup);
		await writeFile(path.join(dir, 'batch.json'), JSON.stringify({ rooms: [1, 2, 3, 4, 5, 6].map(c => `R.c${c}`) }));
		assert.deepEqual((await read()).map(pair => pair.outcome), [null, 1, 1, 1, 1, 1]);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

// An exit-code fixture (it never calls finishRun) and a finishRun one, as room-batch lines name them.
const EXIT_FIXTURE = 'scripts/quality/test-enderman-live.mjs', ROWS_FIXTURE = 'scripts/quality/test-build-live.mjs';
const roomHome = async (dir, name, arms, extra = {}) => {
	await mkdir(path.join(dir, 'rooms', name), { recursive: true });
	await writeFile(path.join(dir, 'rooms', name, 'done.json'), JSON.stringify({ room: name, ...extra, arms }));
};
const won = { new: { exit: 0 }, old: { exit: 1 } }, lostPair = { new: { exit: 1 }, old: { exit: 0 } };

test('a room batch: a replay of a room named without .cN is never read as a planned copy, nor ahead of pairs already judged', async () => {
	for (const labelled of [true, false]) {
		const dir = await mkdtemp(path.join(os.tmpdir(), 'verdict replay '));
		try {
			const lines = ['A', 'B', 'C', 'D'].map(room => `${labelled ? `@${room} ` : ''}node ${EXIT_FIXTURE} $OUT`);
			await writeFile(path.join(dir, 'commands.txt'), lines.join('\n'));
			await freezeRoomRules(dir);
			const rooms = parseCommands(lines.join('\n'), ['new', 'old']);
			const first = rooms[0].room;
			// The batch's own --valid naming: the first room's new arm came back invalid, so it is played again.
			const topUps = topUp({ rooms, arms: ['new', 'old'], valid: 1, out: dir, countValid: async armDir => ({ valid: armDir.endsWith(path.join(first, 'new')) ? 0 : 1, rows: 1 }) });
			await roomHome(dir, first, { new: { exit: null, signal: 'SIGKILL' }, old: { exit: 0 } });
			for (const room of rooms.slice(1)) await roomHome(dir, room.room, won);
			const replay = (await topUps.more(rooms[0], { arms: { new: { signal: 'SIGKILL' }, old: { exit: 0 } } }))[0].room;
			assert.equal(replay, `${first}.c1`, 'the batch names the replay as copy 1 of the room');
			const read = async () => (await readPairs(dir, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } })).map(pair => `${pair.key}:${pair.outcome}`);
			const before = await read();
			// The first room's new arm was killed beside an old pass: a fail, so a loss, never a dropped pair.
			assert.deepEqual(before, [`${first}#1:-1`, ...rooms.slice(1).map(room => `${room.room}#1:1`)]);
			// The replay comes home as a loss while the batch plays: the reading stops at it, it never goes in at the room's place.
			await roomHome(dir, replay, lostPair);
			const playing = await read();
			assert.deepEqual(playing, before);
			assert.match((await readPairs(dir, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } })).pending, /not in the plan/);
			// Once the batch ends, the replay is read after every planned copy.
			await writeFile(path.join(dir, 'batch.json'), JSON.stringify({ rooms: [...rooms.map(room => room.room), replay] }));
			assert.deepEqual(await read(), [...before, `${replay}#1:-1`]);
		} finally { await rm(dir, { recursive: true, force: true }); }
	}
});

test('roomPairs: a card on a run field the room loader does not keep is refused, never read as all unknown', () => {
	const runs = [{ room: 'R', copy: 1, arm: 'new', verdict: 'PASS', folder: 'R.c1', deaths: 0 }, { room: 'R', copy: 1, arm: 'old', verdict: 'PASS', folder: 'R.c1', deaths: 1 }];
	const read = metric => roomPairs(runs, { newArm: 'new', oldArm: 'old', metric });
	assert.throws(() => read({ kind: 'count', field: 'rodsHeld', better: 'higher' }), /can judge only deaths, damage, seconds \(metric.field rodsHeld\)/);
	assert.throws(() => read({ kind: 'time', field: 'ticks' }), /metric.field ticks/);
	assert.deepEqual(read({ kind: 'count', better: 'lower' }).map(pair => pair.outcome), [1]);
	assert.deepEqual(read({ kind: 'pass' }).map(pair => pair.outcome), [0]);
});

test('roomPairs: a copy whose machine could not set it up is not home while the batch plays, from the same read as its runs', () => {
	const runs = [
		{ room: 'R', copy: 1, arm: 'new', verdict: 'INVALID', folder: 'R.c1', setupError: 'server template' }, { room: 'R', copy: 1, arm: 'old', verdict: 'INVALID', folder: 'R.c1', setupError: 'server template' },
		{ room: 'R', copy: 2, arm: 'new', verdict: 'PASS', folder: 'R.c2' }, { room: 'R', copy: 2, arm: 'old', verdict: 'FAIL', folder: 'R.c2' },
	];
	const read = ended => roomPairs(runs, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' }, plan: { names: ['R.c1', 'R.c2'], ended } });
	const playing = read(false);
	assert.deepEqual([playing.length, playing.pending], [0, 'R.c1']);
	// Once the batch ended, a copy whose every try failed to set up reads unknown, never a pass.
	assert.deepEqual(read(true).map(pair => [pair.key, pair.outcome]), [['R.c1#1', null], ['R.c2#1', 1]]);
});

test('a room batch: a copy tried again after its machine could not set it up still gives one row an arm, so the several-rows refusal never meets it', async () => {
	const { execFileSync } = await import('node:child_process');
	const { copyFile } = await import('node:fs/promises');
	const dir = await mkdtemp(path.join(os.tmpdir(), 'verdict retry '));
	try {
		await writeFile(path.join(dir, 'commands.txt'), `@build BUILD_ONLY=carve node ${ROWS_FIXTURE} $OUT`);
		await freezeRoomRules(dir);
		// One attempt's archive, as a pool's fetch downloads it: build/done.json and each arm's finishRun rows.
		const attempt = async (n, done, passes) => {
			const src = path.join(dir, `attempt-${n}`);
			for (const [arm, pass] of Object.entries(passes)) {
				await mkdir(path.join(src, 'build', arm), { recursive: true });
				await writeFile(path.join(src, 'build', arm, 'result.json'), JSON.stringify([{ name: 'carve', pass }]));
				await writeFile(path.join(src, 'build', arm, 'result-summary.json'), JSON.stringify({ planned: 1, status: pass ? 'PASS' : 'FAIL' }));
			}
			await writeFile(path.join(src, 'build', 'done.json'), JSON.stringify({ room: 'build', ...done }));
			const archive = path.join(dir, `attempt-${n}.tgz`);
			execFileSync('tar', ['-czf', archive, '-C', src, 'build']);
			await stageRoom({ roomsDir: path.join(dir, 'rooms'), room: 'build', download: local => copyFile(archive, local) });
		};
		// The first try could not set up its machine, yet left a row on each arm; the batch tries the copy again.
		await attempt(1, { error: 'server template', arms: { new: { exit: 1 }, old: { exit: 1 } } }, { new: false, old: true });
		const read = () => readPairs(dir, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } });
		const playing = await read();
		assert.deepEqual([playing.length, playing.pending], [0, 'build']);
		// The retry replaces the copy's folder whole: one row an arm, one pair, judged on the retry alone, while the batch
		// plays and once it ended (batch.json written).
		await attempt(2, { arms: { new: { exit: 0 }, old: { exit: 0 } } }, { new: true, old: false });
		assert.deepEqual((await read()).map(pair => [pair.key, pair.outcome]), [['build#1', 1]]);
		await writeFile(path.join(dir, 'batch.json'), JSON.stringify({ rooms: ['build'] }));
		assert.deepEqual((await read()).map(pair => [pair.key, pair.outcome]), [['build#1', 1]]);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('a room batch: a finishRun fixture that crashed before writing rows is unknown, while an exit-code room keeps its exit code', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'verdict crash '));
	try {
		await writeFile(path.join(dir, 'commands.txt'), [`@build BUILD_ONLY=carve node ${ROWS_FIXTURE} $OUT`, `@ender node ${EXIT_FIXTURE} $OUT`].join('\n'));
		await freezeRoomRules(dir);
		await writeFile(path.join(dir, 'batch.json'), JSON.stringify({ rooms: ['build', 'ender'] }));
		// build: the new arm passed with finishRun rows; the old arm crashed (exit 1) before writing any.
		await roomHome(dir, 'build', { new: { exit: 0 }, old: { exit: 1 } });
		await mkdir(path.join(dir, 'rooms', 'build', 'new'), { recursive: true });
		await writeFile(path.join(dir, 'rooms', 'build', 'new', 'result.json'), JSON.stringify([{ name: 'carve', pass: true }]));
		await writeFile(path.join(dir, 'rooms', 'build', 'new', 'result-summary.json'), JSON.stringify({ planned: 1, status: 'PASS' }));
		await roomHome(dir, 'ender', won);
		for (const metric of [{ kind: 'pass' }, { kind: 'time', field: 'seconds' }]) {
			const pairs = await readPairs(dir, { newArm: 'new', oldArm: 'old', metric });
			assert.deepEqual(pairs.map(pair => [pair.key, pair.oldKnown]), [['build#1', false], ['ender#1', true]], metric.kind);
			assert.equal(pairs[0].outcome, null, `${metric.kind}: the crash is no result`);
		}
		assert.equal((await readPairs(dir, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } }))[1].outcome, 1);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('the verdict locks per folder and arms: an edited card gets the locked verdict and is told the card differs', async () => {
	const { execFile } = await import('node:child_process');
	const { fileURLToPath } = await import('node:url');
	const { readFile } = await import('node:fs/promises');
	const cli = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..', 'scripts', 'quality', 'verdict.mjs');
	const run = args => new Promise(resolve => execFile(process.execPath, [cli, ...args], { timeout: 60_000 }, (error, stdout, stderr) => resolve({ code: error?.code ?? 0, stdout, stderr })));
	const dir = await mkdtemp(path.join(os.tmpdir(), 'verdict lock '));
	try {
		const batch = path.join(dir, 'batch');
		await mkdir(batch);
		const game = (id, fortress) => ({ id, state: 'done', score: { known: true, targets: { fortress } } });
		await writeFile(path.join(batch, 'summary.json'), JSON.stringify({ games: Array.from({ length: 8 }, (_, i) => [game(`sp-r${i + 1}-new`, 5), game(`sp-r${i + 1}-old`, false)]).flat() }));
		const first = path.join(dir, 'card.json'), edited = path.join(dir, 'edited.json');
		await writeFile(first, JSON.stringify(card({ metric: { kind: 'pass', target: 'fortress' } })));
		await writeFile(edited, JSON.stringify(card({ metric: { kind: 'pass', target: 'fortress' }, question: 'Edited after the lock?', minPairs: 12, wave: 12, maxPairs: 36 })));
		const given = await run(['judge', first, batch, '--new', 'new', '--old', 'old']);
		assert.deepEqual([given.code, given.stdout.split(':')[0]], [0, 'PASS']);
		// The edited card would not stop at 8 pairs (its first look is at 12): it still gets the locked PASS.
		const again = await run(['judge', edited, batch, '--new', 'new', '--old', 'old']);
		assert.deepEqual([again.code, again.stdout.split(':')[0]], [0, 'PASS']);
		assert.match(again.stderr, /locked under card [0-9a-f]{16} \("Does the bot keep its sword\?"\), not this card/);
		assert.match(again.stdout, /under another card/);
		const locks = JSON.parse(await readFile(path.join(batch, 'verdict-lock.json'), 'utf8'));
		assert.deepEqual(Object.keys(locks), ['new old']);
		assert.equal(locks['new old'].card, cardHash(card({ metric: { kind: 'pass', target: 'fortress' } })));
		// writeLock never replaces a lock, and readLock finds it whatever card asks.
		await writeLock({ source: batch, newArm: 'new', oldArm: 'old' }, card({ question: 'other' }), { verdict: 'FAIL', consumed: 0 }, []);
		const held = await readLock({ source: batch, newArm: 'new', oldArm: 'old' }, card({ question: 'other' }));
		assert.deepEqual([held.result.verdict, held.cardDiffers], ['PASS', true]);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('a room batch: a ROOM-rN copy is judged under its room\'s own bar, as a ROOM.cN copy is', async () => {
	for (const style of ['-r', '.c']) {
		const dir = await mkdtemp(path.join(os.tmpdir(), 'verdict repeat bar '));
		try {
			// The benchmark's room list beside the batch: survival rooms (bar none) need a death record to pass.
			await writeFile(path.join(dir, 'plan.json'), JSON.stringify({ roomDefinitions: [{ room: 'cover', bar: 'none' }] }));
			const batch = path.join(dir, 'batch');
			await mkdir(batch);
			const names = [1, 2].map(n => `cover${style}${n}`);
			await writeFile(path.join(batch, 'commands.txt'), names.map(name => `@${name} node ${EXIT_FIXTURE} $OUT`).join('\n'));
			// Frozen when the batch starts, from the plan.json beside it, as room-batch.mjs does.
			await freezeRoomRules(batch);
			await writeFile(path.join(batch, 'batch.json'), JSON.stringify({ rooms: names }));
			// Both arms exit 0 with no death record: no result, never a tie of two passes.
			for (const name of names) await roomHome(batch, name, { new: { exit: 0 }, old: { exit: 0 } });
			const pairs = await readPairs(batch, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } });
			assert.deepEqual(pairs.map(pair => [pair.key, pair.newKnown, pair.outcome]), names.map(name => [`${name}#1`, false, null]), style);
		} finally { await rm(dir, { recursive: true, force: true }); }
	}
});

test('judge: a locked verdict stands when a later reading has no scored pair', async () => {
	const { execFile } = await import('node:child_process');
	const { fileURLToPath } = await import('node:url');
	const cli = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..', 'scripts', 'quality', 'verdict.mjs');
	const run = args => new Promise(resolve => execFile(process.execPath, [cli, ...args], { timeout: 60_000 }, (error, stdout, stderr) => resolve({ code: error?.code ?? 0, stdout, stderr })));
	const dir = await mkdtemp(path.join(os.tmpdir(), 'verdict lock unscored '));
	try {
		const batch = path.join(dir, 'batch');
		await mkdir(batch);
		const game = (id, fortress, known = true) => ({ id, state: 'done', score: { known, targets: { fortress } } });
		const games = known => Array.from({ length: 8 }, (_, i) => [game(`sp-r${i + 1}-new`, 5, known), game(`sp-r${i + 1}-old`, false, known)]).flat();
		await writeFile(path.join(batch, 'summary.json'), JSON.stringify({ games: games(true) }));
		const first = path.join(dir, 'card.json'), edited = path.join(dir, 'edited.json');
		await writeFile(first, JSON.stringify(card({ metric: { kind: 'pass', target: 'fortress' } })));
		assert.deepEqual((await run(['judge', first, batch, '--new', 'new', '--old', 'old'])).code, 0);
		// The batch rescored so that every game is unknown: the locked PASS stands, not exit 4.
		await writeFile(path.join(batch, 'summary.json'), JSON.stringify({ games: games(false) }));
		const rescored = await run(['judge', first, batch, '--new', 'new', '--old', 'old']);
		assert.deepEqual([rescored.code, rescored.stdout.split(':')[0]], [0, 'PASS'], rescored.stderr);
		// A card edited to a milestone no game scored: the same locked PASS, with the changed-card note.
		await writeFile(path.join(batch, 'summary.json'), JSON.stringify({ games: games(true) }));
		await writeFile(edited, JSON.stringify(card({ metric: { kind: 'pass', target: 'nether' } })));
		const moved = await run(['judge', edited, batch, '--new', 'new', '--old', 'old']);
		assert.deepEqual([moved.code, moved.stdout.split(':')[0]], [0, 'PASS'], moved.stderr);
		assert.match(moved.stderr, /not this card/);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('a count where lower is better: the rule and the plan model a drop from base to base - bar', () => {
	const deaths = card({ metric: { kind: 'count', field: 'deaths', better: 'lower' }, base: 0.9, bar: 0.25, maxPairs: 40 });
	const rule = makeRule(deaths);
	// The share of runs without a death goes from 10% to 35%: the same rule as a pass card from 10% to 35%.
	assert.equal(rule.theta1, makeRule(card({ base: 0.1, bar: 0.25, maxPairs: 40 })).theta1);
	const plan = planText(deaths);
	assert.equal(plan.atBar.PASS, operating(rule, correlatedPair(0.1, 0.35, 0)).PASS);
	assert.match(plan.text, /90% of runs with the counted event on the old arm down to at most 65% on the new/);
	// Higher-is-better counts and pass cards are unchanged.
	assert.equal(makeRule(card({ metric: { kind: 'count', field: 'kills', better: 'higher' }, base: 0.9, bar: 0.05 })).theta1, makeRule(card({ base: 0.9, bar: 0.05 })).theta1);
});

const verdictCli = async () => {
	const { execFile } = await import('node:child_process');
	const cli = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..', 'scripts', 'quality', 'verdict.mjs');
	return args => new Promise(resolve => execFile(process.execPath, [cli, ...args], { timeout: 60_000 }, (error, stdout, stderr) => resolve({ code: error?.code ?? 0, stdout, stderr })));
};
// The reviewer's rest-wool batch: in every copy the new arm exits 0 alive with the bed never setting the spawn, and the
// old arm exits 0 dead. Under the rule with passWhen bedSpawnSet both fail (ties); under the rule before it, survival
// alone, the new arm wins every pair.
const REST_FIXTURE = 'scripts/quality/test-rest-live.mjs';
const restCopies = Array.from({ length: 8 }, (_, i) => `rest-wool-1.c${i + 1}`);
async function restBatch(batch, { ended = true, home = restCopies } = {}) {
	await mkdir(batch, { recursive: true });
	await writeFile(path.join(batch, 'commands.txt'), restCopies.map(name => `@${name} SEEDS=1 CASES=wool node ${REST_FIXTURE} $OUT`).join('\n'));
	const sha = await freezeRoomRules(batch);
	if (ended) await writeFile(path.join(batch, 'batch.json'), JSON.stringify({ rooms: restCopies, roomRules: sha }));
	for (const name of home) {
		await roomHome(batch, name, { new: { exit: 0 }, old: { exit: 0 } });
		for (const [arm, alive] of [['new', true], ['old', false]]) {
			await mkdir(path.join(batch, 'rooms', name, arm), { recursive: true });
			await writeFile(path.join(batch, 'rooms', name, arm, 'summary.json'), JSON.stringify({ alive, bedSpawnSet: 0 }));
		}
	}
	return sha;
}
const restCard = extra => card({ base: 0.2, bar: 0.4, minPairs: 4, wave: 1, maxPairs: 20, ...extra });

test('a room batch: an exit-code room is judged by the pass rules the batch froze when it started, never the reading checkout\'s', async () => {
	const { readFile, unlink } = await import('node:fs/promises');
	const { roomMeta } = await import('../../scripts/quality/lib/room-batch-run.mjs');
	const run = await verdictCli();
	const dir = await mkdtemp(path.join(os.tmpdir(), 'verdict frozen rules '));
	try {
		const current = JSON.parse(await readFile(fileURLToPath(new URL('../../scripts/quality/benchmark-rooms.json', import.meta.url)), 'utf8')).rooms.find(room => room.room === 'rest-wool-1');
		assert.deepEqual(current.passWhen, { field: 'bedSpawnSet', min: 1 }, 'the room this test is built on still needs the bed to set the spawn');
		const cardFile = path.join(dir, 'card.json');
		await writeFile(cardFile, JSON.stringify(restCard()));
		// A batch started under this checkout's rules: both arms fail every copy, so the new arm cannot be ahead.
		const batch = path.join(dir, 'batch');
		await restBatch(batch);
		// What the merge reads (roomMeta) is what the batch froze.
		const { frozenRoomRules } = await import('../../scripts/quality/lib/room-batch-core.mjs');
		assert.deepEqual((await frozenRoomRules(batch)).rooms, await roomMeta(batch));
		const outcomes = async () => (await readPairs(batch, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } })).map(pair => pair.outcome);
		assert.deepEqual(await outcomes(), Array(8).fill(0));
		// A later checkout with the rule as it was before passWhen (survival alone), where the merge's reader looks first:
		// the reading does not move.
		await writeFile(path.join(dir, 'plan.json'), JSON.stringify({ roomDefinitions: [{ ...current, passWhen: undefined }] }));
		assert.deepEqual(await outcomes(), Array(8).fill(0));
		const hopeless = await run(['judge', cardFile, batch, '--new', 'new', '--old', 'old']);
		assert.deepEqual([hopeless.code, hopeless.stdout.split(':')[0]], [1, 'HOPELESS'], hopeless.stderr);
		// A batch started under the older rule reads PASS, and keeps reading PASS once that rule is gone from the checkout.
		const older = path.join(dir, 'older');
		await restBatch(older);
		await unlink(path.join(dir, 'plan.json'));
		const pass = await run(['judge', cardFile, older, '--new', 'new', '--old', 'old']);
		assert.deepEqual([pass.code, pass.stdout.split(':')[0]], [0, 'PASS'], pass.stderr);
		await rm(path.join(older, 'verdict-lock.json'));
		assert.deepEqual((await readPairs(older, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } })).map(pair => pair.outcome), Array(8).fill(1));
		// Frozen rules changed after the start are refused: against their own hash, and against the hash batch.json names.
		const frozenFile = path.join(older, 'room-rules.json');
		const frozen = JSON.parse(await readFile(frozenFile, 'utf8'));
		await writeFile(frozenFile, JSON.stringify({ ...frozen, rooms: { ...frozen.rooms, 'rest-wool-1': current } }));
		const edited = await run(['judge', cardFile, older, '--new', 'new', '--old', 'old']);
		assert.deepEqual([edited.code, /does not match its own sha256/.test(edited.stderr)], [4, true], edited.stderr);
		const { roomRulesHash } = await import('../../scripts/quality/lib/room-batch-core.mjs');
		const swapped = { ...frozen.rooms, 'rest-wool-1': current };
		await writeFile(frozenFile, JSON.stringify({ ...frozen, rooms: swapped, sha256: roomRulesHash(swapped) }));
		const resealed = await run(['judge', cardFile, older, '--new', 'new', '--old', 'old']);
		assert.deepEqual([resealed.code, /not the one batch.json names/.test(resealed.stderr)], [4, true], resealed.stderr);
		// A batch with frozen rules takes no others.
		await writeFile(frozenFile, JSON.stringify(frozen));
		await writeFile(path.join(dir, 'rules.json'), JSON.stringify({ rooms: [current] }));
		const other = await run(['judge', cardFile, older, '--new', 'new', '--old', 'old', '--room-rules', path.join(dir, 'rules.json')]);
		assert.deepEqual([other.code, /drop --room-rules/.test(other.stderr)], [4, true], other.stderr);
		// With its room-rules.json gone, the batch whose rules make it HOPELESS takes no other rules (here survival alone,
		// which would read PASS); only a file holding the very rules batch.json names judges it.
		const lost = path.join(batch, 'room-rules.json');
		const own = JSON.parse(await readFile(lost, 'utf8'));
		await unlink(lost);
		await rm(path.join(batch, 'verdict-lock.json'));
		await writeFile(path.join(dir, 'survival.json'), JSON.stringify({ rooms: [{ ...current, passWhen: undefined }] }));
		const survival = await run(['judge', cardFile, batch, '--new', 'new', '--old', 'old', '--room-rules', path.join(dir, 'survival.json')]);
		assert.deepEqual([survival.code, /holds other rules/.test(survival.stderr)], [4, true], survival.stderr);
		await assert.rejects(stat(path.join(batch, 'verdict-lock.json')), 'a refused reading locks nothing');
		await writeFile(path.join(dir, 'own.json'), JSON.stringify({ rooms: Object.values(own.rooms) }));
		const same = await run(['judge', cardFile, batch, '--new', 'new', '--old', 'old', '--room-rules', path.join(dir, 'own.json')]);
		assert.deepEqual([same.code, same.stdout.split(':')[0]], [1, 'HOPELESS'], same.stderr);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('a room batch from before frozen rules: exit-code rooms are refused unless --room-rules names the rules; rows-only folders read as before', async () => {
	const { unlink, readFile } = await import('node:fs/promises');
	const run = await verdictCli();
	const dir = await mkdtemp(path.join(os.tmpdir(), 'verdict unfrozen '));
	try {
		const cardFile = path.join(dir, 'card.json');
		await writeFile(cardFile, JSON.stringify(restCard()));
		const batch = path.join(dir, 'batch');
		await restBatch(batch);
		await unlink(path.join(batch, 'room-rules.json'));
		await writeFile(path.join(batch, 'batch.json'), JSON.stringify({ rooms: restCopies }));
		const refused = await run(['judge', cardFile, batch, '--new', 'new', '--old', 'old']);
		assert.deepEqual([refused.code, /has no room-rules.json/.test(refused.stderr), /--room-rules FILE/.test(refused.stderr)], [4, true, true], refused.stderr);
		await assert.rejects(stat(path.join(batch, 'verdict-lock.json')), 'a refused reading locks nothing');
		const backtested = await run(['backtest', cardFile, batch, '--new', 'new', '--old', 'old', '--orders', '5']);
		assert.equal(backtested.code, 4);
		// Named by the reader: judged by those rules, with a note.
		const current = JSON.parse(await readFile(fileURLToPath(new URL('../../scripts/quality/benchmark-rooms.json', import.meta.url)), 'utf8')).rooms.find(room => room.room === 'rest-wool-1');
		await writeFile(path.join(dir, 'plan.json'), JSON.stringify({ roomDefinitions: [current] }));
		const named = await run(['judge', cardFile, batch, '--new', 'new', '--old', 'old', '--room-rules', path.join(dir, 'plan.json')]);
		assert.deepEqual([named.code, named.stdout.split(':')[0], /judged by the rules in/.test(named.stderr)], [1, 'HOPELESS', true], named.stderr);
		// The locked verdict stands when a later reading cannot be made.
		const later = await run(['judge', cardFile, batch, '--new', 'new', '--old', 'old']);
		assert.deepEqual([later.code, later.stdout.split(':')[0], /could not be made/.test(later.stderr)], [1, 'HOPELESS', true], later.stderr);
		// No exit-code run: a folder of finishRun rooms needs no rules (a crashed one is INVALID whatever its rule).
		const rows = path.join(dir, 'rows');
		await mkdir(rows);
		await writeFile(path.join(rows, 'commands.txt'), `@build BUILD_ONLY=carve node ${ROWS_FIXTURE} $OUT`);
		await writeFile(path.join(rows, 'batch.json'), JSON.stringify({ rooms: ['build'] }));
		await roomHome(rows, 'build', { new: { exit: 0 }, old: { exit: 1 } });
		await mkdir(path.join(rows, 'rooms', 'build', 'new'), { recursive: true });
		await writeFile(path.join(rows, 'rooms', 'build', 'new', 'result.json'), JSON.stringify([{ name: 'carve', pass: true }]));
		await writeFile(path.join(rows, 'rooms', 'build', 'new', 'result-summary.json'), JSON.stringify({ planned: 1, status: 'PASS' }));
		assert.deepEqual((await readPairs(rows, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } })).map(pair => [pair.key, pair.newKnown, pair.oldKnown, pair.outcome]), [['build#1', true, false, null]]);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('a build that makes most of its own runs unknown cannot PASS: a new-arm run alone unknown counts as a fail', async () => {
	const run = await verdictCli();
	const dir = await mkdtemp(path.join(os.tmpdir(), 'verdict one-sided '));
	try {
		// The reviewer's repro: 46 keys; the old arm FAILs every one; the new arm is INVALID in 40 and PASSes 6.
		const cardFile = path.join(dir, 'card.json'), rows = path.join(dir, 'rows.json');
		await writeFile(cardFile, JSON.stringify(restCard({ maxPairs: 46 })));
		const keys = Array.from({ length: 46 }, (_, i) => `k${String(i + 1).padStart(2, '0')}`);
		const passing = new Set(keys.filter((_, i) => i % 8 === 7 || i === 45));
		assert.equal(passing.size, 6);
		await writeFile(rows, JSON.stringify(keys.flatMap(key => [{ arm: 'new', key, outcome: passing.has(key) ? 'PASS' : 'INVALID' }, { arm: 'old', key, outcome: 'FAIL' }])));
		const judged = await run(['judge', cardFile, rows, '--new', 'new', '--old', 'old']);
		assert.notEqual(judged.code, 0, judged.stdout);
		assert.match(judged.stdout, /^(FAIL|WORSE|HOPELESS):/);
		assert.match(judged.stdout, /^6 of the pairs read count the new arm's run as its worst result \(a fail\)/m);
		// backtest reads the same pairs the same way, in planned order and shuffled: 40 fails beside old fails are ties.
		const pairs = await readPairs(rows, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } });
		const replay = backtest(restCard({ maxPairs: 46 }), pairs, { orders: 50, seed: 3 });
		assert.deepEqual([replay.allPairs.newUnknownAsWorst, replay.allPairs.ties, replay.allPairs.wins, replay.countedPairs], [40, 40, 6, 46]);
		assert.equal(replay.inPlannedOrder.verdict, judged.stdout.split(':')[0]);
		assert.notEqual(replay.inPlannedOrder.verdict, 'PASS');
		assert.ok((replay.shuffled.verdicts.PASS ?? 0) <= 2, `shuffled PASS ${replay.shuffled.verdicts.PASS}`);
		// In a planned order that puts the 6 wins first, the rule stops at PASS after 6 pairs before it reads any unknown
		// run, as it would if those 40 runs had been scored fails: a sequential rule judges what it has read, and its
		// false-pass rate is over the planned order, which no result chooses.
		const winsFirst = [...keys.filter(key => passing.has(key)), ...keys.filter(key => !passing.has(key))];
		const ordered = rowPairs(winsFirst.flatMap(key => [{ arm: 'new', key, outcome: passing.has(key) ? 'PASS' : 'INVALID' }, { arm: 'old', key, outcome: 'FAIL' }]), { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } });
		assert.deepEqual([judgeSequence(makeRule(restCard({ maxPairs: 46 })), ordered.map(pair => pair.outcome)).verdict, judgeSequence(makeRule(restCard({ maxPairs: 46 })), winsFirst.map(key => (passing.has(key) ? 1 : 0))).verdict], ['PASS', 'PASS']);
		// The old arm alone unknown is no pair, never a win: 40 old-arm INVALIDs and 6 new-arm wins read as before.
		await writeFile(rows, JSON.stringify(keys.flatMap(key => [{ arm: 'new', key, outcome: passing.has(key) ? 'PASS' : 'FAIL' }, { arm: 'old', key, outcome: passing.has(key) ? 'FAIL' : 'INVALID' }])));
		const oldUnknown = await readPairs(rows, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } });
		assert.deepEqual([oldUnknown.filter(pair => pair.outcome === null).length, oldUnknown.filter(pair => pair.outcome === 1).length], [40, 6]);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('a mistyped --new arm is refused while a batch still plays, never read as a string of losses', async () => {
	const run = await verdictCli();
	const dir = await mkdtemp(path.join(os.tmpdir(), 'verdict typo playing '));
	try {
		const cardFile = path.join(dir, 'card.json');
		await writeFile(cardFile, JSON.stringify(restCard()));
		const batch = path.join(dir, 'batch');
		await restBatch(batch, { ended: false, home: restCopies.slice(0, 6) });
		const right = await readPairs(batch, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } });
		assert.deepEqual([right.length, right.pending, right.missingArms], [6, 'rest-wool-1.c7', undefined]);
		const typo = await run(['judge', cardFile, batch, '--new', 'neww', '--old', 'old']);
		assert.deepEqual([typo.code, /no scored run for --new neww/.test(typo.stderr)], [4, true], typo.stdout + typo.stderr);
		await assert.rejects(stat(path.join(batch, 'verdict-lock.json')), 'nothing locked');
		const rows = path.join(dir, 'rows.json');
		await writeFile(rows, JSON.stringify([{ arm: 'new', key: 'a', outcome: 1 }, { arm: 'old', key: 'a', outcome: 0 }]));
		assert.deepEqual(rowPairs(JSON.parse(await (await import('node:fs/promises')).readFile(rows, 'utf8')), { newArm: 'neww', oldArm: 'old', metric: { kind: 'pass' } }).missingArms, ['neww']);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('unknown runs in the plan: counting a new-arm unknown at its worst never raises the false-pass chance', () => {
	for (const base of [0.1, 0.5, 0.8]) for (const rho of [0, 0.4]) {
		const rule = makeRule(card({ base, bar: 0.25, maxPairs: 30, minPairs: 4, wave: 1 }));
		const clean = operating(rule, correlatedPair(base, base, rho)).PASS;
		for (const u of [0.05, 0.3]) for (const oldGood of [base, 1]) {
			const flaky = operating(rule, withUnknownRuns(correlatedPair(base, base, rho), u, oldGood)).PASS;
			assert.ok(flaky <= clean + 1e-9 && flaky <= 0.05, `base ${base} rho ${rho} u ${u}: ${flaky} v ${clean}`);
			// At the bar too, unknown runs only take passes away.
			assert.ok(operating(rule, withUnknownRuns(correlatedPair(base, Math.min(1, base + 0.25), rho), u, oldGood)).PASS <= operating(rule, correlatedPair(base, Math.min(1, base + 0.25), rho)).PASS + 1e-9);
		}
	}
	// The model matches what the rule reads: an unknown new run beside an old pass loses, beside an old fail ties.
	const model = withUnknownRuns({ pWin: 0.4, pLoss: 0.1 }, 0.1, 0.2);
	assert.ok(Math.abs(model.pWin - 0.36) < 1e-12 && Math.abs(model.pLoss - 0.11) < 1e-12, JSON.stringify(model));
	const plain = planText(card()), flaky = planText(card({ unknownShare: 0.2 }));
	assert.match(plain.text, /a new-arm run that is unknown counts as its worst result \(a fail\)/);
	assert.match(plain.text, /assume every run is scored/);
	assert.match(flaky.text, /assume 20% of each arm's runs come back unknown/);
	assert.ok(flaky.atBar.PASS < plain.atBar.PASS && flaky.none.PASS <= plain.none.PASS);
	assert.match(flaky.text, /\(50 pairs played for 40 counted\)/);
	for (const unknownShare of [1, -0.1, '0.1']) assert.ok(cardProblems(card({ unknownShare })).some(problem => /unknownShare/.test(problem)), String(unknownShare));
	assert.deepEqual(cardProblems(card({ unknownShare: 0 })), []);
});

test('blanking any of the new arm\'s results never turns a reading into a PASS it would not give with them scored', () => {
	let seed = 11;
	const random = () => { seed = (seed + 0x6D2B79F5) >>> 0; let t = seed; t = Math.imul(t ^ (t >>> 15), t | 1); t ^= t + Math.imul(t ^ (t >>> 7), t | 61); return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
	const metric = { kind: 'pass' };
	let blankedPasses = 0;
	for (let trial = 0; trial < 3000; trial++) {
		const rule = makeRule(card({ base: 0.2, bar: 0.3, maxPairs: 30, minPairs: 1 + Math.floor(random() * 6), wave: 1 + Math.floor(random() * 3) }));
		const pNew = random(), pOld = random(), share = random();
		const runs = Array.from({ length: 30 }, () => ({ n: random() < pNew, o: random() < pOld, blank: random() < share }));
		const scored = runs.map(run => countedOutcome(metric, run.n, run.o));
		const blanked = runs.map(run => countedOutcome(metric, run.blank ? undefined : run.n, run.o));
		blanked.forEach((outcome, i) => assert.ok(outcome <= scored[i]));
		const verdict = judgeSequence(rule, blanked).verdict;
		if (verdict === 'PASS') { blankedPasses++; assert.equal(judgeSequence(rule, scored).verdict, 'PASS', JSON.stringify({ runs })); }
	}
	assert.ok(blankedPasses > 50, `the check saw ${blankedPasses} passes`);
});
