import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { cardHash, cardProblems, clopperPearsonUpper, correlatedPair, decide, fixedSampleSize, independentPair, isLook, judgeSequence, makeRule, operating, pairOutcome, signTestP, thetaForBar } from '../../scripts/quality/lib/sequential.mjs';
import { fisher } from '../../scripts/quality/lib/benchmark-score.mjs';
import { backtest, gamePairs, planText, readPairs, roomPairs, rowPairs, shuffled } from '../../scripts/quality/verdict.mjs';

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
	assert.deepEqual(roomPairs(runs, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } }).map(p => p.outcome), [1, null, 0]);
	assert.deepEqual(roomPairs(runs, { newArm: 'new', oldArm: 'old', metric: { kind: 'count', field: 'deaths', better: 'lower' } }).map(p => p.outcome), [null, null, 1]);
});

test('gamePairs: the arms of one save point repeat, judged on the target; unknown games leave the pair out', () => {
	const game = (id, fortress, known = true, done = '2026-12-21T01:00:00Z') => ({ id, done, score: { known, targets: { fortress } } });
	const games = [game('nether-r1-new', 12.5), game('nether-r1-old', false), game('nether-r2-new', false, true, '2026-12-21T00:30:00Z'), game('nether-r2-old', null, false, '2026-12-21T00:30:00Z')];
	const pairs = gamePairs(games, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' }, target: 'fortress' });
	assert.deepEqual(pairs.map(p => [p.key, p.outcome]), [['nether-r2', null], ['nether-r1', 1]]);
	assert.throws(() => gamePairs(games, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } }), /--target/);
});

test('rowPairs: rows of one key pair in file order, ordered by t when every row has one', () => {
	const rows = [{ arm: 'old', key: 'x', outcome: 0, t: 5 }, { arm: 'new', key: 'x', outcome: 1, t: 6 }, { arm: 'new', key: 'y', outcome: 1, t: 1 }, { arm: 'old', key: 'y', outcome: 1, t: 2 }];
	assert.deepEqual(rowPairs(rows, { newArm: 'new', oldArm: 'old', metric: { kind: 'pass' } }).map(p => p.outcome), [0, 1]);
});

test('backtest: replays recorded pairs in order and shuffled, and counts the runs saved', async () => {
	const pairs = Array.from({ length: 40 }, (_, i) => ({ key: `k${i}`, outcome: i % 8 === 0 ? 0 : 1 }));
	const result = backtest(card(), pairs, { orders: 20 });
	assert.equal(result.inRecordedOrder.verdict, 'PASS');
	assert.ok(result.inRecordedOrder.pairs <= 9);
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
