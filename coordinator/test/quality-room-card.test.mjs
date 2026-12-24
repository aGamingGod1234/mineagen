import assert from 'node:assert/strict';
import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { barrenWatch, freezeRoomRules, parseCommands, runQueue } from '../../scripts/quality/lib/room-batch-core.mjs';
import { runBatch } from '../../scripts/quality/lib/room-batch-run.mjs';
import { cardLine, cardWatch, interleaveCopies, roomCardProblems } from '../../scripts/quality/lib/room-card.mjs';
import { cardHash, judgeSequence, makeRule } from '../../scripts/quality/lib/sequential.mjs';
import { readPairs, writeLock } from '../../scripts/quality/verdict.mjs';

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
	// A count on a field the room loader does not keep is refused before play; deaths and damage are kept.
	assert.match(roomCardProblems({ ...CARD, metric: { kind: 'count', field: 'rodsHeld', better: 'higher' } }, { arms: ['new', 'old'], newArm: 'new', oldArm: 'old', rooms }).join(), /can count only deaths, damage, seconds \(metric.field rodsHeld\)/);
	for (const field of [undefined, 'damage']) assert.deepEqual(roomCardProblems({ ...CARD, metric: { kind: 'count', field, better: 'lower' } }, { arms: ['new', 'old'], newArm: 'new', oldArm: 'old', rooms }).filter(problem => /can count only/.test(problem)), []);
	assert.match(roomCardProblems(CARD, { arms: ['new', 'old'], newArm: 'new', oldArm: 'old', rooms: commands(['a'], 5) }).join(), /plans 5 pairs, fewer than the card's maxPairs 20/);
	// Planned pairs come from the two compared arms' own lines, not from the batch's first arm.
	const perArm = (base, compared) => parseCommands(Array.from({ length: 5 }, (_, i) => [`@a.c${i + 1}:base BUILD_ONLY=${base} ${LINE}`,
		...['new', 'old'].map(arm => `@a.c${i + 1}:${arm} BUILD_ONLY=${compared} ${LINE}`)]).flat().join('\n'), ['base', 'new', 'old']);
	const three = { arms: ['base', 'new', 'old'], newArm: 'new', oldArm: 'old' };
	assert.match(roomCardProblems(CARD, { ...three, rooms: perArm('w,x,y,z', 'w') }).join(), /plans 5 pairs, fewer than the card's maxPairs 20/);
	// A compared arm planning several rows a run is refused before anything plays: its rows cannot be paired yet.
	assert.match(roomCardProblems(CARD, { ...three, rooms: perArm('w', 'w,x,y,z') }).join(), /^a gives more than one result row a run on a compared arm: a card cannot judge such a room yet/);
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
		assert.deepEqual([lost.rooms, lost.pairsRead, lost.unknownPairs], [1, 1, 1]);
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
		assert.match(result.text, /no verdict: the batch ran out of copies before the card's next look \(invalid or lost copies use up pairs\); a new batch under the same card starts its count again, so list more spare copies beyond maxPairs/);
	} finally { await rm(short, { recursive: true, force: true }); }
});

// verdict.mjs judge on a batch folder, as room-batch.mjs leaves it (commands.txt at the start, batch.json at the end).
async function judgeFolder(out, { lock = true } = {}) {
	const { execFile } = await import('node:child_process');
	const cardFile = path.join(out, 'card.json');
	await writeFile(cardFile, JSON.stringify(CARD));
	if (!lock) await rm(path.join(out, 'verdict-lock.json'), { force: true });
	const cli = path.resolve(import.meta.dirname, '..', '..', 'scripts', 'quality', 'verdict.mjs');
	return new Promise(resolve => execFile(process.execPath, [cli, 'judge', cardFile, out, '--new', 'new', '--old', 'old'], (error, stdout, stderr) => resolve({ code: error?.code ?? 0, stdout, stderr })));
}
const lineText = names => names.map(name => `@${name} BUILD_ONLY=${name.replace(/(?:\.c|-r)\d+$/, '')} ${LINE}`).join('\n');

test('rooms named ROOM-rN: the live verdict and verdict.mjs judge read the same pairs in the same order', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-r-'));
	try {
		// The reviewer's case: 12 copies of x and of y; the new arm wins every x copy and loses every y copy.
		const names = ['x', 'y'].flatMap(room => Array.from({ length: 12 }, (_, i) => `${room}-r${i + 1}`));
		await writeFile(path.join(out, 'commands.txt'), lineText(names));
		const rooms = interleaveCopies(parseCommands(lineText(names), ['new', 'old']));
		assert.deepEqual(rooms.slice(0, 4).map(room => room.room), ['x-r1', 'y-r1', 'x-r2', 'y-r2']);
		const { pool } = scriptedPool(out, (name, arm) => (arm === 'new') === name.startsWith('x'));
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 1, out, pollMs: 1, log: () => {},
			card: { watch: cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out }), line: report => cardLine(report, CARD) } });
		await writeFile(path.join(out, 'batch.json'), JSON.stringify({ rooms: names }));
		const live = `${result.verdict.verdict}: ${result.verdict.pairs} pairs (${result.verdict.wins} won, ${result.verdict.losses} lost`;
		for (const lock of [true, false]) {
			const judged = await judgeFolder(out, { lock });
			assert.equal(`${judged.stdout.split(':')[0]}: ${/(\d+ pairs) at the last look \((\d+ won, \d+ lost)/.exec(judged.stdout).slice(1).join(' (')}`, live, `judge ${lock ? 'with' : 'without'} the lock`);
			assert.doesNotMatch(judged.stderr, /read differently/);
		}
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a copy lost on both tries is one unknown pair, live and in verdict.mjs judge alike', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-lost-'));
	try {
		const names = Array.from({ length: 25 }, (_, i) => `a.c${i + 1}`);
		await writeFile(path.join(out, 'commands.txt'), lineText(names));
		const rooms = parseCommands(lineText(names), ['new', 'old']);
		const watch = cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out });
		const settled = new Map();
		// a.c2 never comes home: lost on both tries. Every other copy is a win.
		for (const room of rooms) {
			if (room.room === 'a.c2') settled.set(room.room, { lost: true, reason: 'machine gone' });
			else { await writeRoom(out, room.room, (name, arm) => arm === 'new'); settled.set(room.room, { lost: false }); }
			await watch.update(rooms, settled);
			if (watch.reached()) break;
		}
		const report = watch.report({ skipped: 25 - settled.size });
		assert.deepEqual([report.verdict, report.unknownPairs], ['PASS', 1]);
		await writeFile(path.join(out, 'batch.json'), JSON.stringify({ rooms: names }));
		const judged = await judgeFolder(out);
		assert.match(judged.stdout, /^PASS/);
		assert.match(judged.stdout, /1 unknown, not counted; locked when first given\)/, 'no pair read differently since the lock');
		assert.doesNotMatch(judged.stderr, /read differently/);
		const unlocked = await judgeFolder(out, { lock: false });
		// Unknown pairs are counted up to the verdict: copies the stop left unplayed are not unknown pairs of this test.
		assert.match(unlocked.stdout, new RegExp(`^PASS: .*\\n${report.pairs} pairs at the last look \\(${report.wins} won, 0 lost, 0 tied; 1 unknown, not counted\\)`));
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('--valid with --card is refused as a bad argument', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'room-card-valid-'));
	try {
		const { spawnSync } = await import('node:child_process');
		for (const jar of ['new.jar', 'old.jar']) await writeFile(path.join(dir, jar), 'jar');
		await writeFile(path.join(dir, 'card.json'), JSON.stringify(CARD));
		const script = path.resolve(import.meta.dirname, '..', '..', 'scripts', 'quality', 'room-batch.mjs');
		const run = spawnSync(process.execPath, [script, '--commands', path.join(dir, 'rooms.txt'), '--out', path.join(dir, 'out'), '--arm', `new=${path.join(dir, 'new.jar')}`, '--arm', `old=${path.join(dir, 'old.jar')}`,
			'--card', path.join(dir, 'card.json'), '--new', 'new', '--old', 'old', '--valid', '2'], { encoding: 'utf8', timeout: 60_000 });
		assert.equal(run.status, 2);
		assert.match(run.stderr, /--valid and --card do not go together/);
		await assert.rejects(runBatch({ batch: { name: 't', code: 'abc' }, rooms: [], arms: [{ name: 'new' }, { name: 'old' }], pool: {}, vms: 1, out: path.join(dir, 'out'), valid: 2, card: { watch: {} } }), /--valid and --card/);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('a verdict reached at the last planned copy is not "stopped early"', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-last-'));
	try {
		// Exactly as many copies planned as CARD needs to pass when every pair is won.
		const rooms = commands(['a'], judgeSequence(makeRule(CARD), Array(20).fill(1)).pairs);
		const watch = cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out });
		const settled = new Map();
		for (const room of rooms) { await writeRoom(out, room.room, (name, arm) => arm === 'new'); settled.set(room.room, { lost: false }); await watch.update(rooms, settled); }
		const report = watch.report({ skipped: 0 });
		assert.deepEqual([report.verdict, report.stoppedEarly], ['PASS', false]);
		assert.match(cardLine(report, CARD), /; played to the end$/);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a copy settled lost is one unknown pair even with files a partial try left behind, live and in verdict.mjs judge alike', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-partial-'));
	try {
		const names = Array.from({ length: 25 }, (_, i) => `a.c${i + 1}`);
		await writeFile(path.join(out, 'commands.txt'), lineText(names));
		const rooms = parseCommands(lineText(names), ['new', 'old']);
		const watch = cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out });
		const settled = new Map();
		// a.c2's last try wrote a loss for the new arm before its machine went, and the batch settled it lost.
		for (const room of rooms) {
			await writeRoom(out, room.room, (name, arm) => room.room === 'a.c2' ? arm === 'old' : arm === 'new');
			settled.set(room.room, room.room === 'a.c2' ? { lost: true, reason: 'machine gone' } : { lost: false });
			await watch.update(rooms, settled);
			if (watch.reached()) break;
		}
		const report = watch.report({ skipped: 25 - settled.size });
		assert.deepEqual([report.verdict, report.losses, report.unknownPairs], ['PASS', 0, 1]);
		await writeFile(path.join(out, 'batch.json'), JSON.stringify({ rooms: names, outcomes: [...settled].map(([room, outcome]) => ({ room, ...outcome })) }));
		const unlocked = await judgeFolder(out, { lock: false });
		assert.match(unlocked.stdout, new RegExp(`^PASS: .*\\n${report.pairs} pairs at the last look \\(${report.wins} won, 0 lost, 0 tied; 1 unknown, not counted\\)`));
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('copies that finish after the verdict are counted on their own, and zero-padded copy names are read', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-after-'));
	try {
		const names = Array.from({ length: 30 }, (_, i) => `a.c${String(i + 1).padStart(2, '0')}`);
		await writeFile(path.join(out, 'commands.txt'), lineText(names));
		const rooms = parseCommands(lineText(names), ['new', 'old']);
		const watch = cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out });
		const settled = new Map();
		let played = 0;
		for (const room of rooms) {
			await writeRoom(out, room.room, (name, arm) => arm === 'new');
			settled.set(room.room, { lost: false });
			const read = await watch.update(rooms, settled);
			played += 1;
			// a.c01 is read as the first copy, not dropped for a name rebuilt as a.c1.
			if (played === 1) assert.deepEqual([read.rooms, read.pairsRead], [1, 1]);
			if (watch.reached()) break;
		}
		const at = watch.report().pairs;
		// Four copies already playing come home after the verdict: two wins and two losses.
		for (const [i, room] of rooms.slice(played, played + 4).entries()) {
			await writeRoom(out, room.room, (name, arm) => (i < 2) === (arm === 'new'));
			settled.set(room.room, { lost: false });
			await watch.update(rooms, settled);
		}
		const report = watch.report({ skipped: 30 - settled.size });
		assert.equal(report.pairs, at, 'the verdict stays frozen');
		assert.deepEqual(report.afterVerdict, { rooms: 4, pairs: 4, wins: 2, losses: 2 });
		assert.match(cardLine(report, CARD), /4 copies already playing finished after it \(4 pairs, not counted\)/);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a copy whose files are in place but that the batch has not settled ends the live reading', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-unsettled-'));
	try {
		const names = Array.from({ length: 9 }, (_, i) => `a.c${i + 1}`);
		await writeFile(path.join(out, 'commands.txt'), lineText(names));
		const rooms = parseCommands(lineText(names), ['new', 'old']);
		const watch = cardWatch({ card: { ...CARD, minPairs: 8, wave: 8 }, newArm: 'new', oldArm: 'old', out });
		// a.c2's try left a loss in its folder, but the batch has not settled it (a retry may replace it, or the copy is
		// still being taken in): the reading waits at it, whatever the folder holds.
		for (const room of rooms) await writeRoom(out, room.room, (name, arm) => room.room === 'a.c2' ? arm === 'old' : arm === 'new');
		const settled = new Map(rooms.filter(room => room.room !== 'a.c2').map(room => [room.room, { lost: false }]));
		const read = await watch.update(rooms, settled);
		assert.deepEqual([read.pairsRead, watch.reached()], [1, false]);
		settled.set('a.c2', { lost: false });
		const all = await watch.update(rooms, settled);
		assert.deepEqual([all.pairsRead, all.losses], [9, 1]);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('the live verdict judges an exit-code room by its own pass rule, as the batch merge does', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'room-card-bar-'));
	try {
		// The benchmark's room list beside the batch: a survival room (bar none) needs a death record to pass.
		await writeFile(path.join(dir, 'plan.json'), JSON.stringify({ roomDefinitions: [{ room: 'cover', bar: 'none' }] }));
		const out = path.join(dir, 'batch');
		const names = ['cover-r1', 'cover-r2'];
		const text = names.map(name => `@${name} node scripts/quality/test-enderman-live.mjs $OUT`).join('\n');
		await mkdir(out);
		// The batch froze those rules when it started, as room-batch does.
		await freezeRoomRules(out);
		await writeFile(path.join(out, 'commands.txt'), text);
		const rooms = parseCommands(text, ['new', 'old']);
		// Both arms exit 0 with no death record: no result, never a tie of two passes.
		for (const name of names) {
			await mkdir(path.join(out, 'rooms', name), { recursive: true });
			await writeFile(path.join(out, 'rooms', name, 'done.json'), JSON.stringify({ room: name, arms: { new: { exit: 0 }, old: { exit: 0 } } }));
		}
		const watch = cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out });
		const read = await watch.update(rooms, new Map(names.map(name => [name, { lost: false }])));
		assert.deepEqual([read.pairsRead, read.pairsDecided, read.unknownPairs], [2, 0, 2]);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('copies the queue leaves lost at the end, never settled, count in the final verdict as unknown pairs', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-end-lost-'));
	try {
		const rooms = commands(['a'], 10);
		const base = scriptedPool(out, (name, arm) => arm === 'new');
		let first = null, release;
		const otherGone = new Promise(resolve => { release = resolve; });
		// a.c1 plays until the other machine has played every other copy and left, then its copy fails; its machine goes
		// and no replacement comes, so the queue reports it lost without settling it.
		const pool = { ...base.pool,
			async start(vm, job) { if (job.room === 'a.c1') first = vm; return base.pool.start(vm, job); },
			async poll(vm, roomName) { if (roomName === 'a.c1') await otherGone; return 'done'; },
			async fetch(vm, roomName, roomsDir) { if (roomName === 'a.c1') throw new Error('archive cut'); return base.pool.fetch(vm, roomName, roomsDir); },
			async destroy(vm) { if (vm !== first) release(); } };
		const watch = cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out });
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 2, replacements: 0, out, pollMs: 1, retryMs: 1, log: () => {},
			card: { watch, line: report => cardLine(report, CARD) } });
		assert.deepEqual(result.outcomes.filter(outcome => outcome.room === 'a.c1').map(outcome => [outcome.lost, outcome.reason]), [[true, 'no other machine left']]);
		assert.notEqual(result.verdict.verdict, 'RUNNING', JSON.stringify(result.verdict));
		assert.deepEqual([result.verdict.unknownPairs, result.verdict.losses], [1, 0]);
		assert.ok(result.verdict.wins >= 8, JSON.stringify(result.verdict));
	} finally { await rm(out, { recursive: true, force: true }); }
});

// The pairs an all-win reading needs for CARD's PASS.
const passAt = () => judgeSequence(makeRule(CARD), Array(30).fill(1)).pairs;
const exists = file => readFile(file).then(() => true, () => false);

test('a user stop never locks a verdict chosen by the copies still playing, live and in verdict.mjs judge alike', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-stop-'));
	try {
		// The reviewer's case: 10 copies on 2 machines, the new arm wins every copy, a.c1 (first in plan order) still
		// playing when the user stops the batch after the other 9 are home.
		const names = Array.from({ length: 10 }, (_, i) => `a.c${i + 1}`);
		await writeFile(path.join(out, 'commands.txt'), lineText(names));
		const rooms = parseCommands(lineText(names), ['new', 'old']);
		const base = scriptedPool(out, (name, arm) => arm === 'new');
		const controller = new AbortController();
		const pool = { ...base.pool, async poll(vm, roomName) { return roomName === 'a.c1' ? 'running' : 'done'; } };
		const inner = cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out });
		const watch = { ...inner, update: async (planned, settled) => { const read = await inner.update(planned, settled); if (settled.size === 9) controller.abort(); return read; } };
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 2, out, pollMs: 1, retryMs: 1, log: () => {}, signal: controller.signal,
			card: { watch, line: report => cardLine(report, CARD) } });
		assert.deepEqual(result.outcomes.filter(outcome => outcome.room === 'a.c1').map(outcome => [outcome.lost, outcome.reason]), [[true, 'batch stopped']]);
		assert.deepEqual([result.verdict.verdict, result.verdict.pairs, result.verdict.userStopped], ['RUNNING', 0, true], JSON.stringify(result.verdict));
		assert.match(result.text, /no verdict: the batch was stopped before the card's next look, and a stop locks none/);
		assert.equal(await exists(path.join(out, 'verdict-lock.json')), false, 'the stop locked no verdict');
		// verdict.mjs judge on the folder, as room-batch.mjs leaves it after the stop, reads to a.c1 and stops there too.
		await writeFile(path.join(out, 'batch.json'), JSON.stringify({ rooms: names, outcomes: result.outcomes }));
		const judged = await judgeFolder(out);
		assert.match(judged.stdout, /^RUNNING/);
		assert.match(judged.stdout, /reading stops at a\.c1 \(cut short when the batch was stopped\)/);
		assert.doesNotMatch(judged.stdout, /still playing/);
		assert.equal(await exists(path.join(out, 'verdict-lock.json')), false, 'judge locked no verdict either');
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a stop after the verdict keeps it, and a copy lost on both tries before the stop stays one unknown pair in verdict.mjs judge', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-stop-after-'));
	try {
		const names = Array.from({ length: 20 }, (_, i) => `a.c${i + 1}`);
		await writeFile(path.join(out, 'commands.txt'), lineText(names));
		const rooms = parseCommands(lineText(names), ['new', 'old']);
		const base = scriptedPool(out, (name, arm) => arm === 'new');
		const controller = new AbortController();
		// a.c2's copy fails on both tries; every other copy is a win. The user stops the batch as the verdict lands.
		const pool = { ...base.pool, async fetch(vm, roomName, roomsDir) { if (roomName === 'a.c2') throw new Error('archive cut'); return base.pool.fetch(vm, roomName, roomsDir); } };
		const inner = cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out });
		const watch = { ...inner, update: async (planned, settled) => { const read = await inner.update(planned, settled); if (inner.reached()) controller.abort(); return read; } };
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 2, out, pollMs: 1, retryMs: 1, log: () => {}, signal: controller.signal,
			card: { watch, line: report => cardLine(report, CARD) } });
		assert.deepEqual([result.verdict.verdict, result.verdict.unknownPairs, result.verdict.userStopped], ['PASS', 1, false]);
		assert.deepEqual(result.outcomes.filter(outcome => outcome.room === 'a.c2').map(outcome => [outcome.lost, outcome.reason]), [[true, 'copy failed: archive cut']]);
		await writeFile(path.join(out, 'batch.json'), JSON.stringify({ rooms: names, outcomes: result.outcomes }));
		const unlocked = await judgeFolder(out, { lock: false });
		assert.match(unlocked.stdout, new RegExp(`^PASS: .*\\n${result.verdict.pairs} pairs at the last look \\(${result.verdict.wins} won, 0 lost, 0 tied; 1 unknown, not counted\\)`));
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a copy lost after the verdict brings up no replacement machine', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-no-replace-'));
	try {
		const rooms = commands(['a'], 30);
		const at = passAt();
		const late = `a.c${at + 1}`, last = `a.c${at}`;
		const base = scriptedPool(out, (name, arm) => arm === 'new');
		let created = 0, createdAfter = 0, failed = false;
		const inner = cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out });
		// The copy just past the verdict is playing when the verdict lands, then its fetch fails once.
		const pool = { ...base.pool,
			async create() { created++; if (inner.reached()) createdAfter++; return base.pool.create(); },
			async poll(vm, roomName) {
				if (roomName === last && !base.started.includes(late)) return 'running';
				if (roomName === late && !inner.reached()) return 'running';
				return 'done';
			},
			async fetch(vm, roomName, roomsDir) { if (roomName === late && !failed) { failed = true; throw new Error('archive cut'); } return base.pool.fetch(vm, roomName, roomsDir); } };
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 2, out, pollMs: 1, retryMs: 1, log: () => {},
			card: { watch: inner, line: report => cardLine(report, CARD) } });
		assert.deepEqual([result.verdict.verdict, result.verdict.pairs, failed], ['PASS', at, true]);
		assert.equal(created, 2);
		assert.equal(createdAfter, 0, 'no machine is created after the verdict');
		assert.deepEqual(result.outcomes.filter(outcome => outcome.room === late).map(outcome => [Boolean(outcome.skipped), outcome.attempts]), [[true, 1]]);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('the verdict\'s unknown count is the pairs it read, not lost copies past it in the same reading', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-unknown-'));
	try {
		const at = passAt();
		const names = Array.from({ length: 25 }, (_, i) => `a.c${i + 1}`);
		await writeFile(path.join(out, 'commands.txt'), lineText(names));
		const rooms = parseCommands(lineText(names), ['new', 'old']);
		// The bot's case: the winning copies and four lost copies after them settle before one reading.
		const settled = new Map();
		for (const room of rooms.slice(0, at)) { await writeRoom(out, room.room, (name, arm) => arm === 'new'); settled.set(room.room, { lost: false }); }
		for (const room of rooms.slice(at, at + 4)) settled.set(room.room, { lost: true, reason: 'machine gone' });
		const watch = cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out });
		await watch.update(rooms, settled);
		const report = watch.report({ skipped: 25 - settled.size });
		assert.deepEqual([report.verdict, report.pairs, report.unknownPairs], ['PASS', at, 0]);
		const lock = Object.values(JSON.parse(await readFile(path.join(out, 'verdict-lock.json'), 'utf8')))[0];
		assert.equal(lock.unknown, report.unknownPairs, 'the summary and the lock count the same unknown pairs');
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a verdict already locked on the folder stands: the batch reports it under its own card, as verdict.mjs judge does', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-held-'));
	try {
		const names = Array.from({ length: 25 }, (_, i) => `a.c${i + 1}`);
		await writeFile(path.join(out, 'commands.txt'), lineText(names));
		const rooms = parseCommands(lineText(names), ['new', 'old']);
		// A reader with another card locked INCONCLUSIVE on one pair while the batch played.
		const other = { ...CARD, question: 'One look only', maxPairs: 1, minPairs: 1, wave: 1 };
		await writeRoom(out, 'a.c1', (name, arm) => arm === 'new');
		const early = await readPairs(out, { newArm: 'new', oldArm: 'old', metric: CARD.metric, live: { names, settled: ['a.c1'], lost: [] } });
		const heldResult = { verdict: 'INCONCLUSIVE', why: 'one look only', pairs: 1, wins: 1, losses: 0, ties: 0, consumed: 1, signP: 1 };
		assert.equal(await writeLock({ source: out, newArm: 'new', oldArm: 'old' }, other, heldResult, early), null);
		const before = await readFile(path.join(out, 'verdict-lock.json'), 'utf8');
		const logs = [];
		const watch = cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out, log: line => logs.push(line) });
		const settled = new Map();
		for (const room of rooms) {
			await writeRoom(out, room.room, (name, arm) => arm === 'new');
			settled.set(room.room, { lost: false });
			await watch.update(rooms, settled);
			if (watch.reached()) break;
		}
		const report = watch.report({ skipped: 25 - settled.size });
		assert.deepEqual([report.verdict, report.pairs, report.wins, report.lockedEarlier, report.lockedCard, report.lockedCardDiffers], ['INCONCLUSIVE', 1, 1, true, cardHash(other), true]);
		assert.equal(settled.size, passAt(), 'the batch stops where its own card stopped');
		assert.match(cardLine(report, CARD), new RegExp(`INCONCLUSIVE on new v old after 1 pairs .*; this folder already held this verdict, locked under card ${cardHash(other)}, and it stands`));
		assert.ok(logs.some(line => /already holds a verdict/.test(line)), logs.join('\n'));
		assert.equal(await readFile(path.join(out, 'verdict-lock.json'), 'utf8'), before, 'the lock is never rewritten');
		const judged = await judgeFolder(out);
		assert.match(judged.stdout, /^INCONCLUSIVE/);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a card reading that throws is logged and the next update still reads', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'room-card-chain-'));
	try {
		const out = path.join(dir, 'batch');
		const rooms = commands(['a'], 2);
		const logs = [];
		const watch = cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out, log: line => logs.push(line) });
		// The folder is not there yet: this reading throws, and the update still resolves.
		const failed = await watch.update(rooms, new Map());
		assert.equal(failed, null);
		assert.match(logs.join('\n'), /card verdict failed/);
		await mkdir(out);
		await writeRoom(out, 'a.c1', (name, arm) => arm === 'new');
		const read = await watch.update(rooms, new Map([['a.c1', { lost: false }]]));
		assert.deepEqual([read?.pairsRead, read?.pairsDecided], [1, 1]);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('without a card, a user stop still reads every unfinished or lost copy as "batch stopped", as before', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-card-valid-stop-'));
	try {
		// --valid fills the same settled map a card does: a.c1 is lost on both tries and settled, then the user stops the
		// batch as a.c2 starts. Without a card the stop's relabel is unchanged.
		const rooms = commands(['a'], 4);
		const base = scriptedPool(out, (name, arm) => arm === 'new');
		const controller = new AbortController();
		const pool = { ...base.pool, async fetch(vm, roomName, roomsDir) { if (roomName === 'a.c1') throw new Error('archive cut'); return base.pool.fetch(vm, roomName, roomsDir); } };
		const log = line => { if (/^room a\.c2 -> /.test(line)) controller.abort(); };
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 1, replacements: 2, out, pollMs: 1, retryMs: 1, log, signal: controller.signal, valid: 1 });
		assert.deepEqual(result.outcomes.slice(0, 2).map(outcome => [outcome.room, outcome.lost, outcome.reason, outcome.attempts]), [['a.c1', true, 'batch stopped', 2], ['a.c2', true, 'batch stopped', 1]]);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a batch that gives an arm no valid run stops after 8 rooms of several kinds and says so', async () => {
	const invalid = (name, arm) => [{ ...row(`spot-${name}`, true), measurementStatus: 'INVALID', measurementReason: `${arm} never started its AI` }];
	const play = async (judge, options = {}, names = ['a', 'b', 'c', 'd'], copies = 5) => {
		const out = await mkdtemp(path.join(os.tmpdir(), 'room-barren-'));
		try {
			const { pool, started } = scriptedPool(out, () => true);
			pool.fetch = async (vm, roomName) => {
				for (const arm of ['new', 'old']) await writeArm(out, roomName, arm, judge(roomName, arm) ? [row(`spot-${roomName}`, true)] : invalid(roomName, arm));
				return { seconds: 5, arms: { new: { exit: 0, seconds: 5 }, old: { exit: 0, seconds: 5 } }, machine: {} };
			};
			const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms: commands(names, copies), arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 1, out, pollMs: 1, log: () => {}, ...options });
			return { result, started: started.length };
		} finally { await rm(out, { recursive: true, force: true }); }
	};
	const settle = rooms => rooms.sort((x, y) => Number(x.room.split('.c')[1]) - Number(y.room.split('.c')[1]));
	const spread = settle(commands(['a', 'b', 'c', 'd'], 5));
	const one = await play((name, arm) => arm === 'new', { rooms: spread });
	assert.equal(one.started, 8);
	assert.deepEqual(one.result.barren, { arms: ['old'], rooms: 8 });
	assert.equal(one.result.outcomes.filter(outcome => outcome.skipped).length, 12);
	assert.match(one.result.text, /STOPPED, NO ANSWER: the first 8 rooms gave no valid run on old\..*12 rooms not played/);
	// One valid run on each arm in time is enough to play on, and the watch can be switched off.
	const late = await play((name, arm) => arm === 'new' || name === 'd.c2', { rooms: spread });
	assert.deepEqual([late.started, late.result.barren], [20, null]);
	const off = await play(() => false, { rooms: spread, barrenAfter: null });
	assert.deepEqual([off.started, off.result.barren], [20, null]);
	// Ten copies of one broken room come first: the healthy rooms after them still play.
	const broken = await play(name => !name.startsWith('a.'), {}, ['a', 'b', 'c', 'd'], 10);
	assert.deepEqual([broken.started, broken.result.barren], [40, null]);
	// A batch of one room has no other kind to wait for.
	const single = await play(() => false, {}, ['a'], 20);
	assert.deepEqual([single.started, single.result.barren], [8, { arms: ['new', 'old'], rooms: 8 }]);
});

test('quick bad starts do not stop a batch while good plays are still under way', async () => {
	const rooms = commands(['a', 'b', 'c', 'd', 'e'], 4);
	const watch = good => {
		const w = barrenWatch({ rooms, arms: ['new'], out: '/none', countValid: async dir => ({ valid: good(path.basename(path.dirname(dir))) ? 1 : 0 }) });
		return w;
	};
	// The watch asks by folder, so the room's name is its second last part on Windows too.
	const slow = name => name.startsWith('e.');
	const healthy = watch(slow), dead = watch(() => false);
	for (const w of [healthy, dead]) {
		for (const room of rooms) w.started(room);
		for (const room of rooms.filter(room => !slow(room.room))) await w.update(room, { arms: {} });
		assert.equal(w.reached(), false);
		// A room that starts later is not waited for.
		w.started({ room: 'f.c1' });
		for (const room of rooms.filter(room => slow(room.room))) await w.update(room, { arms: {} });
	}
	assert.deepEqual([healthy.reached(), dead.report()], [false, { arms: ['new'], rooms: 20 }]);
});

test('a running batch waits for its slow good rooms, and a card batch is left to its card', async () => {
	const play = async (judge, options) => {
		const out = await mkdtemp(path.join(os.tmpdir(), 'room-barren-run-'));
		try {
			const { pool, started } = scriptedPool(out, () => true);
			const on = new Map();
			pool.start = async (vm, job) => { started.push(job.room); on.set(vm.id, { room: job.room, polls: 0 }); };
			// A good room needs 60 looks before it is done, a bad start none.
			pool.poll = async vm => (judge(on.get(vm.id).room) && ++on.get(vm.id).polls < 60 ? 'running' : 'done');
			pool.fetch = async (vm, roomName) => {
				for (const arm of ['new', 'old']) await writeArm(out, roomName, arm, [{ ...row(`spot-${roomName}`, true), ...(judge(roomName) ? {} : { measurementStatus: 'INVALID', measurementReason: 'no AI' }) }]);
				return { seconds: 5, arms: { new: { exit: 0, seconds: 5 }, old: { exit: 0, seconds: 5 } }, machine: {} };
			};
			const rooms = interleaveCopies(commands(['good', 'b', 'c', 'd', 'e'], 6));
			const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 4, out, pollMs: 1, log: () => {}, ...options(out) });
			return { barren: result.barren, started: started.length };
		} finally { await rm(out, { recursive: true, force: true }); }
	};
	assert.deepEqual(await play(name => name.startsWith('good'), () => ({})), { barren: null, started: 30 });
	const card = out => ({ card: { watch: cardWatch({ card: CARD, newArm: 'new', oldArm: 'old', out }), line: report => cardLine(report, CARD) } });
	assert.equal((await play(() => false, card)).barren, null);
	assert.notEqual((await play(() => false, () => ({}))).barren, null);
});
