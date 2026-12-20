import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { cardHash, cardProblems, clopperPearsonUpper, correlatedPair, decide, fixedSampleSize, independentPair, isLook, judgeSequence, makeRule, operating, pairOutcome, signTestP, thetaForBar } from '../../scripts/quality/lib/sequential.mjs';
import { parseCommands, topUp } from '../../scripts/quality/lib/room-batch-core.mjs';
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

test('roomPairs: arms of one room copy pair row by row; an invalid row leaves its pair unknown', () => {
	const runs = [
		{ room: 'a', copy: 1, arm: 'new', verdict: 'PASS' }, { room: 'a', copy: 1, arm: 'old', verdict: 'FAIL' },
		{ room: 'a', copy: 2, arm: 'new', verdict: 'INVALID' }, { room: 'a', copy: 2, arm: 'old', verdict: 'PASS' },
		{ room: 'b', copy: 1, arm: 'new', verdict: 'PASS', deaths: 0 }, { room: 'b', copy: 1, arm: 'old', verdict: 'PASS', deaths: 2 },
	];
	// Planned order: copy 1 of every room, then copy 2.
	assert.deepEqual(roomPairs(runs, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } }).map(p => [p.key, p.outcome]), [['a.c1#1', 1], ['b.c1#1', 0], ['a.c2#1', null]]);
	assert.deepEqual(roomPairs(runs, { newArm: 'new', oldArm: 'old', metric: { kind: 'count', field: 'deaths', better: 'lower' } }).map(p => p.outcome), [null, 1, null]);
	// While the batch plays, a planned copy not yet home ends the reading; once it ended, that copy is a lost pair.
	const playing = roomPairs(runs, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' }, plan: { names: ['a.c1', 'b.c1', 'c.c1', 'a.c2'], ended: false } });
	assert.deepEqual([playing.map(p => p.key), playing.pending], [['a.c1#1', 'b.c1#1'], 'c.c1']);
	const ended = roomPairs(runs, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' }, plan: { names: ['a.c1', 'b.c1', 'c.c1', 'a.c2'], ended: true } });
	assert.deepEqual(ended.map(p => [p.key, p.outcome]), [['a.c1#1', 1], ['b.c1#1', 0], ['c.c1#1', null], ['a.c2#1', null]]);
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
	// INVALID, a string "false", LOST or a typo is unknown, never a pass.
	assert.deepEqual([pass('INVALID', false), pass('false', 0), pass('LOST', 'PASS'), pass(true, 0), pass(0, 1)], [null, null, null, 1, -1]);
	const count = (n, o) => rowPairs([{ arm: 'new', key: 'k', value: n }, { arm: 'old', key: 'k', value: o }], { newArm: 'new', oldArm: 'old', metric: { kind: 'count', better: 'lower' } })[0].outcome;
	assert.deepEqual([count('INVALID', 2), count(1, 2), count(null, 2)], [null, 1, null]);
	// For a time, an explicit null is "never reached" (a real result); a missing value is unknown.
	const time = (n, o) => rowPairs([{ arm: 'new', key: 'k', value: n }, { arm: 'old', key: 'k', ...(o === undefined ? {} : { value: o }) }], { newArm: 'new', oldArm: 'old', metric: { kind: 'time' } })[0].outcome;
	assert.deepEqual([time(4, null), time(null, 4), time(null, null), time(4, undefined)], [1, -1, 0, null]);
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
	const trials = 20000;
	let passes = 0;
	for (let trial = 0; trial < trials; trial++) {
		const seq = Array.from({ length: 40 }, () => { const n = random() < 0.3, o = random() < 0.3; return Number(n) - Number(o); });
		// A watcher judges after each pair; the first verdict that is not RUNNING ends the test.
		for (let k = 1; k <= 40; k++) {
			const result = judgeSequence(rule, seq.slice(0, k));
			if (result.verdict === 'RUNNING') continue;
			if (result.verdict === 'PASS') passes++;
			break;
		}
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
			assert.deepEqual(before, [`${first}#1:null`, ...rooms.slice(1).map(room => `${room.room}#1:1`)]);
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

test('a room batch: a finishRun fixture that crashed before writing rows is unknown, while an exit-code room keeps its exit code', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'verdict crash '));
	try {
		await writeFile(path.join(dir, 'commands.txt'), [`@build BUILD_ONLY=carve node ${ROWS_FIXTURE} $OUT`, `@ender node ${EXIT_FIXTURE} $OUT`].join('\n'));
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
