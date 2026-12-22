import test from 'node:test';
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { mkdtemp, mkdir, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import { armResult, runQueue } from '../../scripts/quality/lib/room-batch-core.mjs';
import { judgeCopies, settlesRooms, settleText, settleWatch } from '../../scripts/quality/lib/settle.mjs';
import { fisher } from '../../scripts/quality/lib/benchmark-score.mjs';

const repo = fileURLToPath(new URL('../..', import.meta.url));
const ARMS = ['new', 'old'];
const end = (pass, { deaths = 0, damage = 0 } = {}) => ({ pass, deaths, damage });
const copy = (a, b, damageA = 0, damageB = 0) => ({ new: end(a, { damage: damageA }), old: end(b, { damage: damageB }) });
const times = (n, value) => Array.from({ length: n }, () => value);
const rooms = names => names.map(room => ({ room, lines: ARMS.map(arm => ({ arm, env: {}, args: ['x.mjs'] })) }));

test('three valid copies the same on both arms settle a room, seven settle a clean split, a mixed room never settles', () => {
	assert.deepEqual(judgeCopies(times(2, copy(true, true)), ARMS), { settled: null, copies: 2 });
	assert.deepEqual(judgeCopies(times(3, copy(false, false)), ARMS), { settled: 'same', copies: 3 });
	assert.deepEqual(judgeCopies(times(6, copy(true, false)), ARMS), { settled: null, copies: 6 });
	assert.deepEqual(judgeCopies(times(9, copy(true, false)), ARMS), { settled: 'different', copies: 7 });
	assert.equal(judgeCopies([copy(true, true), copy(true, false), ...times(8, copy(true, true))], ARMS).settled, null);
});

test('a room never settles as the same or as better while one arm dies more', () => {
	const deaths = (passA, a, passB, b) => ({ new: end(passA, { deaths: a }), old: end(passB, { deaths: b }) });
	assert.equal(judgeCopies(times(3, deaths(true, 1, true, 0)), ARMS).settled, null, 'both pass, one dies');
	assert.equal(judgeCopies(times(3, deaths(false, 2, false, 1)), ARMS).settled, null, 'both fail, one dies more');
	assert.equal(judgeCopies(times(10, deaths(true, 1, false, 0)), ARMS).settled, null, 'passes more but dies more');
	assert.equal(judgeCopies(times(10, deaths(false, 0, true, 1)), ARMS).settled, null, 'the same the other way round');
	assert.equal(judgeCopies(times(7, deaths(true, 0, false, 1)), ARMS).settled, 'different', 'passes more and dies less');
	assert.equal(judgeCopies(times(7, deaths(true, 1, true, 0)), ARMS).settled, 'different', 'the deaths themselves are the difference');
	assert.equal(judgeCopies(times(10, deaths(true, null, false, 0)), ARMS).settled, null, 'deaths missing on one arm are unknown');
	assert.equal(judgeCopies(times(10, deaths(true, null, true, 0)), ARMS).settled, null);
	assert.equal(judgeCopies(times(3, deaths(true, null, true, null)), ARMS).settled, 'same', 'a room that never records deaths');
});

test('rooms that end the same way play on while one arm takes more damage in every copy', () => {
	assert.equal(judgeCopies([copy(true, true, 9, 0), copy(true, true, 8, 2), copy(true, true, 7, 1)], ARMS).settled, null);
	assert.equal(judgeCopies([copy(true, true, 9, 8), copy(true, true, 5, 4), copy(true, true, 2, 1)], ARMS).settled, null, 'read copy by copy');
	assert.deepEqual(judgeCopies([copy(true, true, 9, 0), copy(true, true, 8, 2), copy(true, true, 7, 1), copy(true, true, 0, 3)], ARMS), { settled: 'same', copies: 4 });
	assert.equal(judgeCopies(times(9, copy(true, true, null, 4)), ARMS).settled, null, 'damage lost on one arm is unknown, not equal');
	assert.equal(judgeCopies([copy(true, true, null, null), ...times(8, copy(true, true, 1, 1))], ARMS).settled, null, 'damage lost in one copy');
	assert.equal(judgeCopies(times(9, copy(true, false, null, 4)), ARMS).settled, null, 'nor does it leave a clean split');
	assert.equal(judgeCopies(times(3, copy(true, true, null, null)), ARMS).settled, 'same', 'a room that never records damage');
	assert.equal(judgeCopies(times(7, copy(true, false, null, null)), ARMS).settled, 'different');
});

test('a copy invalid on every arm counts as none, and one valid on a single arm holds the room open', () => {
	const none = { new: null, old: null }, oneSided = { new: end(true), old: null };
	assert.deepEqual(judgeCopies([copy(true, true), none, copy(true, true), copy(true, true)], ARMS), { settled: 'same', copies: 3 });
	assert.equal(judgeCopies([copy(true, true), oneSided, ...times(8, copy(true, true))], ARMS).settled, null);
	assert.equal(judgeCopies([...times(3, copy(true, true)), oneSided], ARMS).settled, 'same', 'already settled before it');
	const several = { new: { several: true }, old: { several: true } };
	assert.equal(judgeCopies(times(10, several), ARMS).settled, null, 'several cases a run cannot be matched');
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
				const state = settle && steady ? judgeCopies(times(n, copy(a > 0, b > 0)), ARMS).settled : null;
				if (state === 'different' || (!state && n === 10 && tables[a][b])) different += weight;
				if (!state) states.set(key, weight);
			}
		}
		return different;
	};
	const chances = Array.from({ length: 51 }, (_, i) => i / 50);
	const worst = settle => Math.max(...chances.map(p => called(p, p, settle)));
	assert.ok(worst(false) < 0.013 && worst(true) <= worst(false), `${worst(false)} -> ${worst(true)}`);
	for (const [p, q] of [[1, 0.5], [1, 0.3], [0.9, 0.4], [0.9, 0.2], [0.8, 0.2]]) assert.ok(called(p, q, false) - called(p, q, true) < 0.04, `${p} v ${q}`);
});

test('copies are read in planned order, an invalid copy counts as none, and a settled room leaves the queue', async () => {
	const all = rooms(['a.c1', 'a.c2', 'a.c3', 'a.c4', 'a.c5', 'b.c1']);
	const result = name => name.startsWith('a.c2') ? null : end(true);
	const watch = settleWatch({ rooms: all, arms: ARMS, out: 'x', read: async dir => result(path.basename(path.dirname(dir))) });
	for (const name of ['a.c4', 'a.c3', 'a.c2']) await watch.update(all.find(room => room.room === name), { arms: {} });
	assert.equal(watch.done(all[4]), false, 'copy 1 still plays');
	await watch.update(all[0], { arms: {} });
	assert.equal(watch.done(all[4]), true);
	assert.equal(watch.done(all[5]), false);
	const [a] = watch.report([{ room: 'a.c5', skipped: true }]), three = { pass: 3, valid: 3, deaths: 0 };
	assert.deepEqual(a, { group: 'a', settled: 'same', reopened: false, copies: 3, planned: 5, notPlayed: 1, lost: 0, counts: { new: three, old: three } });
});

/** Plays ends[room name](copy number, arm) for `copies` copies of each room, in order; outcomes come from `outcome`. */
async function watched(ends, copies, outcome = room => ({ room, arms: {} })) {
	const all = rooms(Object.keys(ends).flatMap(name => Array.from({ length: copies }, (_, i) => `${name}.c${i + 1}`))), outcomes = all.map(room => outcome(room.room));
	const watch = settleWatch({ rooms: all, arms: ARMS, out: 'x', read: async dir => { const [name, n] = path.basename(path.dirname(dir)).split('.c'); return ends[name](Number(n), path.basename(dir)); } });
	for (const [i, item] of outcomes.entries()) if (!item.skipped) await watch.update(all[i], item);
	return { watch, all, report: watch.report(outcomes) };
}

test('a copy already playing that ends otherwise opens a settled room again, whichever way it settled', async () => {
	const isNew = arm => arm === 'new';
	const { watch, all, report } = await watched({
		dies: (n, arm) => end(true, { deaths: n > 9 && isNew(arm) ? 1 : 0 }),
		fails: (n, arm) => end(n < 10 || !isNew(arm)),
		hangs: (n, arm) => n > 3 && isNew(arm) ? null : end(true),
		reversed: (n, arm) => end(isNew(arm) === n < 8),
		unread: (n, arm) => end(true, { damage: n > 9 && isNew(arm) ? null : 1 }),
		steady: () => end(true),
	}, 10);
	assert.deepEqual(report.map(group => [group.group, group.settled, group.reopened]), [['dies', null, true], ['fails', null, true], ['hangs', null, true], ['reversed', null, true], ['unread', null, true], ['steady', 'same', false]]);
	assert.equal(watch.done(all[0]), false, 'copies it still has are played');
	const text = settleText(report);
	assert.match(text, /1 the same on every arm after 3 .* 0 different after 7 .* Played on: 5\./);
	assert.match(text, /NOT SETTLED AFTER ALL: dies \(new 10\/10 passed, 1 deaths; old 10\/10 passed, 0 deaths\)/);
	assert.match(text, /NOT SETTLED AFTER ALL: hangs \(new 3\/3 passed, 0 deaths; old 10\/10 passed, 0 deaths\)/);
});

test('the summary names the rooms that differ, and counts lost copies and deaths nobody recorded', async () => {
	const { report } = await watched({ split: (n, arm) => end(arm === 'new', { deaths: arm === 'new' ? 0 : 1 }), gone: () => end(true), unread: () => end(true, { deaths: null }), cases: () => ({ several: true }) }, 8,
		room => room === 'split.c8' ? { room, skipped: true, attempts: 0 } : room === 'unread.c8' ? { room, skipped: true, attempts: 1 } : room.startsWith('gone.') && room !== 'gone.c1' ? { room, lost: true } : { room, arms: {} });
	assert.deepEqual(report.map(group => [group.group, group.settled, group.notPlayed, group.lost]), [['split', 'different', 1, 0], ['gone', null, 0, 7], ['unread', 'same', 0, 1], ['cases', null, 0, 0]]);
	assert.equal(report[2].counts.new.deaths, null, 'unknown, never 0');
	assert.equal(report[3].counts, null, 'its cases are counted in its rows');
	const text = settleText(report);
	assert.match(text, /1 the same on every arm after 3 .* \(1 of them record no deaths\), 1 different after 7 .* Played on: 2, 1 of them with copies lost\. 1 copies not played .*, 8 copies lost: gone 7, unread 1\n/);
	assert.match(text, /different: split \(new 7\/7 passed, 0 deaths; old 0\/7 passed, 7 deaths\)/);
});

/** Plays 10 copies of room a on 4 machines; copy 4 is still playing when copies 1 to 3 settle the room, then ends as fourth(try) says. */
async function queued(fourth) {
	const all = rooms(Array.from({ length: 10 }, (_, i) => `a.c${i + 1}`)), played = [], ends = new Map();
	const watch = settleWatch({ rooms: all, arms: ARMS, out: 'x', read: async dir => ends.get(path.basename(path.dirname(dir)))(path.basename(dir)) });
	const outcomes = await runQueue({ rooms: all, workers: [1, 2, 3, 4].map(id => ({ id })), replace: async () => ({ id: 5 }), skip: watch.done, maxTopUps: () => 0, more: async (room, outcome) => { await watch.update(room, outcome); return []; },
		attempt: async (worker, { room }, n) => {
			played.push(room);
			const last = room === 'a.c4';
			while (last && !watch.done(all[9]) && n === 1) await new Promise(done => setTimeout(done, 1));
			const result = last ? fourth(n) : () => end(true);
			if (!result) return { lost: true, reason: 'its machine died' };
			ends.set(room, result);
			return { lost: false, arms: {} };
		} });
	return { played, outcomes, report: watch.report(outcomes) };
}

test('a room that opens again gets the copies it was spared back', async () => {
	const { played, outcomes, report } = await queued(() => arm => end(true, { deaths: arm === 'new' ? 1 : 0 }));
	assert.equal(new Set(played).size, 10);
	assert.ok(outcomes.every(outcome => !outcome.skipped && !outcome.lost));
	assert.deepEqual([report[0].reopened, report[0].notPlayed, report[0].counts.new], [true, 0, { pass: 10, valid: 10, deaths: 1 }]);
	assert.match(settleText(report), /its first \d valid copies gave a clear answer, and a copy already playing went against it/);
});

test('a copy that lost its machine is played again after its room settled, and shows as lost when it dies twice', async () => {
	const once = await queued(n => n === 1 ? null : () => end(true));
	assert.equal(once.played.filter(room => room === 'a.c4').length, 2);
	assert.deepEqual([once.report[0].settled, once.report[0].lost], ['same', 0]);
	const twice = await queued(() => null);
	assert.equal(twice.outcomes[3].lost, true);
	assert.deepEqual([twice.report[0].settled, twice.report[0].lost], ['same', 1]);
	assert.match(settleText(twice.report), /, 1 copies lost: a 1$/);
});

test('a settled room that a copy with several cases opens again still gets its line', async () => {
	const { report } = await queued(() => () => ({ several: true, pass: true, deaths: 0, damage: 0 }));
	assert.doesNotThrow(() => settleText(report));
	const reopened = settleText([{ group: 'a', settled: null, reopened: true, copies: 3, planned: 4, notPlayed: 0, lost: 0, counts: null }]);
	assert.match(reopened, /NOT SETTLED AFTER ALL: a \(several cases a run, counted in their rows\)/);
});

test('a room with more than ten copies looks for a small effect and plays them all', async () => {
	assert.equal((await watched({ a: () => end(true) }, 10)).report[0].settled, 'same');
	assert.equal((await watched({ a: () => end(true) }, 11)).report[0].settled, null);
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
		assert.deepEqual(await arm('ok', [{ pass: true, deaths: 0, damageTaken: 3 }]), { pass: true, deaths: 0, damage: 3 });
		assert.deepEqual(await arm('unrecorded', [{ pass: false }]), { pass: false, deaths: null, damage: null });
		assert.deepEqual(await arm('several', [{ pass: true }, { pass: true }]), { several: true }, 'the rows of several cases come in the order they finished');
		assert.deepEqual(await arm('short', [{ pass: true }], 2), { several: true });
		assert.equal(await arm('unset', [{}]), null);
		assert.equal(await armResult(path.join(dir, 'ok'), { timedOut: true }), null);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('only a comparison that nothing else governs settles its rooms', () => {
	const same = rooms(['a']), other = rooms(['a']);
	other[0].lines[0].env = { MINEAGEN_X: '1' };
	const batch = { player: undefined, jars: ['j', 'k'], rooms: same };
	assert.equal(settlesRooms(batch), true, 'two jars');
	assert.equal(settlesRooms({ ...batch, jars: ['j', 'j'], rooms: other }), true, 'one jar, two switch settings');
	assert.equal(settlesRooms({ ...batch, jars: ['j', 'j'] }), false, 'equal arms are repeats');
	assert.equal(settlesRooms({ ...batch, jars: ['j'] }), false, 'one arm');
	for (const governed of [{ card: {} }, { valid: 10 }, { playAll: true }, { player: 'model' }]) assert.equal(settlesRooms({ ...batch, ...governed }), false, JSON.stringify(governed));
});

test('room-batch.mjs stops clear rooms early in a comparison by default, and the benchmark never does', async t => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'settle-dry-'));
	t.after(() => rm(dir, { recursive: true, force: true }));
	const file = async (name, text) => { await writeFile(path.join(dir, name), text); return path.join(dir, name); };
	const one = await file('one.jar', '1'), two = await file('two.jar', '2');
	const commands = await file('rooms.txt', ['a', 'b'].flatMap(name => [1, 2].map(n => `@${name}.c${n} BUILD_ONLY=${name} node scripts/quality/test-build-live.mjs scripts/quality/carve-hidden-fluid-spots.json $OUT $JAR --descriptive`)).join('\n'));
	const run = async (script, args) => (await promisify(execFile)(process.execPath, [path.join(repo, 'scripts/quality', script), ...args, '--dry-run'], { cwd: repo })).stdout;
	const batch = (jar, ...more) => run('room-batch.mjs', ['--commands', commands, '--arm', `new=${one}`, '--arm', `old=${jar}`, '--out', path.join(dir, 'out'), '--snapshot', 's', ...more]);
	const order = text => [...text.matchAll(/^ {2}(\S+) \[new\]/gm)].map(match => match[1]);
	const early = await batch(two);
	assert.match(early, /a room stops once its answer is clear/);
	assert.deepEqual(order(early), ['a.c1', 'b.c1', 'a.c2', 'b.c2']);
	for (const text of [await batch(two, '--play-all'), await batch(one)]) {
		assert.doesNotMatch(text, /stops once its answer is clear/);
		assert.deepEqual(order(text), ['a.c1', 'a.c2', 'b.c1', 'b.c2']);
	}
	assert.match(await readFile(path.join(repo, 'scripts/quality/benchmark.mjs'), 'utf8'), /'--play-all'/);
});
