import assert from 'node:assert/strict';
import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { parseCommands, runQueue } from '../../scripts/quality/lib/room-batch-core.mjs';
import { runBatch } from '../../scripts/quality/lib/room-batch-run.mjs';
import { cardLine, cardWatch, interleaveCopies, roomCardProblems } from '../../scripts/quality/lib/room-card.mjs';
import { judgeSequence, makeRule } from '../../scripts/quality/lib/sequential.mjs';

const LINE = 'node scripts/quality/test-build-live.mjs scripts/quality/carve-hidden-fluid-spots.json $OUT $JAR --descriptive';
const CARD = { question: 'Does the new arm pass the room more often?', stage: 'test room', pairing: 'room copy', metric: { kind: 'pass' },
	base: 0.3, bar: 0.3, maxPairs: 20, minPairs: 4, wave: 2, perRun: { minutes: 3, calls: 0 } };
const commands = (names, copies) => parseCommands(names.flatMap(name => Array.from({ length: copies }, (_, i) => `@${name}.c${i + 1} BUILD_ONLY=${name} ${LINE}`)).join('\n'), ['new', 'old']);
const row = (name, pass) => ({ name, startedAt: 1, finishedAt: 2, pass, deaths: 0, damageTaken: 0 });

async function writeArm(out, roomName, arm, rows) {
	const dir = path.join(out, 'rooms', roomName, arm);
	await mkdir(dir, { recursive: true });
	await writeFile(path.join(dir, 'result.json'), JSON.stringify(rows));
	await writeFile(path.join(dir, 'result-summary.json'), JSON.stringify({ planned: rows.length }));
}
async function writeRoom(out, roomName, play) {
	for (const arm of ['new', 'old']) await writeArm(out, roomName, arm, [row(`spot-${roomName}`, play(roomName, arm))]);
	await writeFile(path.join(out, 'rooms', roomName, 'done.json'), JSON.stringify({ seconds: 5, arms: { new: { exit: 0, seconds: 5 }, old: { exit: 0, seconds: 5 } } }));
}

// A fake pool: play(roomName, arm) says whether that arm passes; every machine stays up.
function scriptedPool(out, play) {
	let made = 0;
	const started = [];
	return { started, pool: {
		async create() { return { id: `vm${++made}` }; },
		async prepare() { return { code: '/c', out: '/o', jars: { new: '/j/new.jar', old: '/j/old.jar' }, inputs: {}, javaHome: '/jdk', template: '/t' }; },
		async start(vm, job) { started.push(job.room); },
		async poll() { return 'done'; },
		async alive() { return true; },
		async fetch(vm, roomName) { await writeRoom(out, roomName, play); return { seconds: 5, arms: { new: { exit: 0, seconds: 5 }, old: { exit: 0, seconds: 5 } }, machine: {} }; },
		async keepAlive() {}, async usage() { return {}; }, async destroy() {},
	} };
}

test('copies play interleaved across rooms, keeping each room\'s own order', () => {
	const rooms = commands(['a', 'b'], 3).concat(commands(['c'], 1));
	assert.deepEqual(interleaveCopies(rooms).map(room => room.room), ['a.c1', 'b.c1', 'c.c1', 'a.c2', 'b.c2', 'a.c3', 'b.c3']);
});

test('a room card names two batch arms, judges pass or a count, and plans at least its most pairs', () => {
	const rooms = commands(['a'], 25);
	assert.deepEqual(roomCardProblems(CARD, { arms: ['new', 'old'], newArm: 'new', oldArm: 'old', rooms }), []);
	assert.match(roomCardProblems(CARD, { arms: ['new', 'old'], newArm: 'new', oldArm: 'x', rooms }).join(), /arm x is not one of the batch arms/);
	assert.match(roomCardProblems(CARD, { arms: ['new', 'old'], newArm: 'new', oldArm: 'new', rooms }).join(), /same arm/);
	assert.match(roomCardProblems(CARD, { arms: ['new', 'old'], rooms }).join(), /--new ARM and --old ARM/);
	assert.match(roomCardProblems({ ...CARD, metric: { kind: 'time' } }, { arms: ['new', 'old'], newArm: 'new', oldArm: 'old', rooms }).join(), /time to a milestone/);
	assert.match(roomCardProblems(CARD, { arms: ['new', 'old'], newArm: 'new', oldArm: 'old', rooms: commands(['a'], 5) }).join(), /plans 5 pairs, fewer than the card's maxPairs 20/);
});

test('once stop() turns true the queue starts no room: the rest are reported skipped and the room playing finishes', async () => {
	let done = 0;
	const rooms = ['r1', 'r2', 'r3', 'r4'].map(room => ({ room }));
	const results = await runQueue({ rooms, workers: [{ id: 'w1' }], attempt: async () => ({ lost: false }), more: async () => { done++; return []; },
		maxTopUps: () => 0, stop: Object.assign(() => done >= 2, { reason: () => 'verdict reached' }) });
	assert.deepEqual(results.map(result => [result.room, Boolean(result.skipped)]), [['r1', false], ['r2', false], ['r3', true], ['r4', true]]);
	assert.equal(results[2].reason, 'verdict reached');
});

test('the verdict reads copies in planned order and never skips one still playing', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-'));
	try {
		const rooms = commands(['a'], 8);
		// Every copy the new arm wins, but copy 1 is still playing.
		for (const room of rooms.slice(1)) await writeRoom(out, room.room, (name, arm) => arm === 'new');
		const watch = cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out });
		const settled = new Map(rooms.slice(1).map(room => [room.room, { lost: false }]));
		const early = await watch.update(rooms, settled);
		assert.equal(early.rooms, 0);
		assert.equal(watch.reached(), false);
		await writeRoom(out, 'a.c1', (name, arm) => arm === 'new');
		settled.set('a.c1', { lost: false });
		const later = await watch.update(rooms, settled);
		assert.equal(later.verdict, 'PASS');
		assert.equal(watch.reached(), true);
		// The verdict is locked in the folder, so verdict.mjs judge gives the same one on later readings.
		const locks = JSON.parse(await readFile(path.join(out, 'verdict-lock.json'), 'utf8'));
		assert.deepEqual(Object.values(locks).map(lock => [lock.result.verdict, lock.read.length]), [['PASS', later.consumed]]);
		// A lost copy settles with no pairs and does not hold the verdict back.
		const lostWatch = cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out: await mkdtemp(path.join(os.tmpdir(), 'room-card-lost-')) });
		const lost = await lostWatch.update(rooms.slice(0, 1), new Map([['a.c1', { lost: true }]]));
		assert.deepEqual([lost.rooms, lost.pairsRead], [1, 0]);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a batch under a card stops at its verdict, gives the machines back, and leaves unplayed copies out of the merge', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-batch-'));
	try {
		const { pool, started } = scriptedPool(out, (name, arm) => arm === 'new');
		const rooms = interleaveCopies(commands(['a', 'b'], 15));
		const watch = cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out });
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 1, out, pollMs: 1, log: () => {},
			card: { watch, line: report => cardLine(report, CARD) } });
		const expected = judgeSequence(makeRule(CARD), Array(30).fill(1));
		assert.equal(result.verdict.verdict, 'PASS');
		assert.equal(result.verdict.pairs, expected.pairs);
		assert.equal(started.length, expected.pairs, 'one machine: no room starts after the verdict');
		assert.equal(result.verdict.roomsSkipped, 30 - expected.pairs);
		assert.equal(result.outcomes.filter(outcome => outcome.skipped).length, 30 - expected.pairs);
		assert.equal(result.merged.new.rows.length, expected.pairs, 'skipped copies are no runs');
		assert.match(result.text, new RegExp(`PASS on new v old after ${expected.pairs} pairs \\(${expected.pairs} won, 0 lost, 0 tied\\); stopped early, ${30 - expected.pairs} planned copies not played`));
		// verdict.mjs judge on the batch folder gives the batch's verdict.
		const { execFile } = await import('node:child_process');
		const cardFile = path.join(out, 'card.json');
		await writeFile(cardFile, JSON.stringify(CARD));
		const cli = path.resolve(import.meta.dirname, '..', '..', 'scripts', 'quality', 'verdict.mjs');
		const judged = await new Promise(resolve => execFile(process.execPath, [cli, 'judge', cardFile, out, '--new', 'new', '--old', 'old'], (error, stdout) => resolve({ code: error?.code ?? 0, stdout })));
		assert.deepEqual([judged.code, judged.stdout.split(':')[0], /locked when first given/.test(judged.stdout)], [0, 'PASS', true]);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a change that ties every pair stops without a PASS, and a batch too short for a verdict says so', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-tie-'));
	try {
		const { pool } = scriptedPool(out, () => true);
		const rooms = interleaveCopies(commands(['a', 'b'], 10));
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 2, out, pollMs: 1, log: () => {},
			card: { watch: cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out }), line: report => cardLine(report, CARD) } });
		assert.ok(['HOPELESS', 'FAIL'].includes(result.verdict.verdict), result.verdict.verdict);
		assert.ok(result.verdict.stoppedEarly);
	} finally { await rm(out, { recursive: true, force: true }); }
	const short = await mkdtemp(path.join(os.tmpdir(), 'room-card-short-'));
	try {
		const { pool } = scriptedPool(short, (name, arm) => (arm === 'new') === name.endsWith('1'));
		const rooms = commands(['a'], 2);
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 1, out: short, pollMs: 1, log: () => {},
			card: { watch: cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out: short }), line: report => cardLine(report, CARD) } });
		assert.equal(result.verdict.verdict, 'RUNNING');
		assert.match(result.text, /ran out of copies before a verdict/);
	} finally { await rm(short, { recursive: true, force: true }); }
});
