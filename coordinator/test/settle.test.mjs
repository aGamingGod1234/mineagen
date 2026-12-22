import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, mkdir, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { armResult, runQueue } from '../../scripts/quality/lib/room-batch-core.mjs';
import { armsDiffer, judgeCopies, settleText, settleWatch } from '../../scripts/quality/lib/settle.mjs';
import { fisher } from '../../scripts/quality/lib/benchmark-score.mjs';

const ARMS = ['new', 'old'];
const copy = (a, b, damageA = 0, damageB = 0) => ({ new: { result: a, damage: damageA }, old: { result: b, damage: damageB } });
const times = (n, value) => Array.from({ length: n }, () => value);
const rooms = names => names.map(room => ({ room, lines: ARMS.map(arm => ({ arm, env: {}, args: ['x.mjs'] })) }));

test('three valid copies the same on both arms settle a room, five settle a clean split, a mixed room never settles', () => {
	assert.deepEqual(judgeCopies(times(2, copy('pass', 'pass')), ARMS), { settled: null, copies: 2 });
	assert.deepEqual(judgeCopies(times(3, copy('fail', 'fail')), ARMS), { settled: 'same', copies: 3 });
	assert.deepEqual(judgeCopies(times(4, copy('pass', 'fail')), ARMS), { settled: null, copies: 4 });
	assert.deepEqual(judgeCopies(times(7, copy('pass', 'fail')), ARMS), { settled: 'different', copies: 5 });
	assert.equal(judgeCopies([copy('pass', 'pass'), copy('pass', 'fail'), ...times(8, copy('pass', 'pass'))], ARMS).settled, null);
	assert.equal(judgeCopies(times(9, copy('pass', 'pass, died')), ARMS).settled, 'different');
});

test('rooms that end the same way play on while one arm takes more damage in every copy', () => {
	assert.equal(judgeCopies([copy('pass', 'pass', 9, 0), copy('pass', 'pass', 8, 2), copy('pass', 'pass', 7, 1)], ARMS).settled, null);
	assert.deepEqual(judgeCopies([copy('pass', 'pass', 9, 0), copy('pass', 'pass', 8, 2), copy('pass', 'pass', 7, 1), copy('pass', 'pass', 0, 3)], ARMS), { settled: 'same', copies: 4 });
	assert.equal(judgeCopies(times(3, copy('pass', 'pass', null, 4)), ARMS).settled, 'same');
});

test('the rule keeps a 10-a-side Fisher comparison\'s chance of a wrong or missed difference', () => {
	const tables = Array.from({ length: 11 }, (_, a) => Array.from({ length: 11 }, (_, b) => fisher(a, 10 - a, b, 10 - b) < 0.05));
	// The exact chance that a comparison of arms passing with chance p and q ends in "different".
	const called = (p, q, settle) => {
		let states = new Map([['0,0', 1]]), different = 0;
		for (let n = 1; n <= 10; n++) {
			const next = new Map();
			for (const [key, weight] of states) for (const a of [0, 1]) for (const b of [0, 1]) {
				const [wonA, wonB] = key.split(',').map(Number), to = `${wonA + a},${wonB + b}`;
				next.set(to, (next.get(to) ?? 0) + weight * (a ? p : 1 - p) * (b ? q : 1 - q));
			}
			states = new Map();
			for (const [key, weight] of next) {
				const [a, b] = key.split(',').map(Number), steady = [a, b].every(won => won === 0 || won === n);
				// Whether a steady room settles at n is the rule's own answer.
				const state = settle && steady ? judgeCopies(times(n, copy(a ? 'pass' : 'fail', b ? 'pass' : 'fail')), ARMS).settled : null;
				if (state === 'different' || (!state && n === 10 && tables[a][b])) different += weight;
				if (!state) states.set(key, weight);
			}
		}
		return different;
	};
	const chances = Array.from({ length: 51 }, (_, i) => i / 50);
	const worst = settle => Math.max(...chances.map(p => called(p, p, settle)));
	assert.ok(worst(false) < 0.0129 && worst(true) < 0.014, `${worst(false)} -> ${worst(true)}`);
	for (const [p, q] of [[1, 0.5], [1, 0.3], [0.9, 0.4], [0.9, 0.2], [0.8, 0.2]]) assert.ok(called(p, q, false) - called(p, q, true) < 0.04, `${p} v ${q}`);
});

test('copies are read in planned order, an invalid copy counts as none, and a settled room leaves the queue', async () => {
	const all = rooms(['a.c1', 'a.c2', 'a.c3', 'a.c4', 'a.c5', 'b.c1']);
	const result = name => name.startsWith('a.c2') ? null : { result: 'pass', damage: 0 };
	const watch = settleWatch({ rooms: all, arms: ARMS, out: 'x', read: async dir => result(path.basename(path.dirname(dir))) });
	for (const name of ['a.c4', 'a.c3', 'a.c2']) await watch.update(all.find(room => room.room === name), { arms: {} });
	assert.equal(watch.done(all[4]), false, 'copy 1 still plays');
	await watch.update(all[0], { arms: {} });
	assert.equal(watch.done(all[4]), true);
	assert.equal(watch.done(all[5]), false);
	const [a] = watch.report();
	assert.deepEqual(a, { group: 'a', settled: 'same', copies: 3, planned: 5, ends: { new: 'pass', old: 'pass' } });
	assert.match(settleText(watch.report(), 1), /1 the same on every arm .* 0 different .* 1 played every copy listed\. 1 copies not played/);
});

test('the queue skips a settled room\'s other copies and still plays the rest', async () => {
	const all = rooms(['a.c1', 'b.c1', 'a.c2', 'b.c2', 'a.c3', 'b.c3', 'a.c4', 'b.c4']), played = [];
	const outcomes = await runQueue({ rooms: all, workers: [{ id: 'm' }], attempt: async (_, room) => { played.push(room.room); return { arms: {} }; }, skip: room => room.room.startsWith('a') && played.includes('a.c3') });
	assert.deepEqual(played, ['a.c1', 'b.c1', 'a.c2', 'b.c2', 'a.c3', 'b.c3', 'b.c4']);
	assert.deepEqual(outcomes.map(outcome => Boolean(outcome.skipped)), all.map(room => room.room === 'a.c4'));
	assert.equal(outcomes[6].reason, 'its answer is clear');
});

test('an arm\'s result is read from its rows, and an incomplete or unjudged arm gives none', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'settle-'));
	try {
		const arm = async (name, rows, planned = rows.length) => {
			await mkdir(path.join(dir, name));
			await writeFile(path.join(dir, name, 'result.json'), JSON.stringify(rows));
			await writeFile(path.join(dir, name, 'result-summary.json'), JSON.stringify({ planned }));
			return armResult(path.join(dir, name), { exit: 0 });
		};
		assert.deepEqual(await arm('ok', [{ pass: true, deaths: 0, damageTaken: 3 }]), { result: 'pass', damage: 3 });
		assert.deepEqual(await arm('two', [{ pass: true, damageTaken: 1 }, { pass: false, deaths: 1 }]), { result: 'pass | fail, died', damage: null });
		assert.equal(await arm('short', [{ pass: true }], 2), null);
		assert.equal(await arm('unset', [{}]), null);
		assert.equal(await armResult(path.join(dir, 'ok'), { timedOut: true }), null);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('arms that play the same jar and commands are repeats, not a comparison', () => {
	const same = rooms(['a']), other = rooms(['a']);
	other[0].lines[0].env = { MINEAGEN_X: '1' };
	assert.equal(armsDiffer({ jars: ['j', 'j'], rooms: same }), false);
	assert.equal(armsDiffer({ jars: ['j', 'k'], rooms: same }), true);
	assert.equal(armsDiffer({ jars: ['j', 'j'], rooms: other }), true);
});
