import test, { after, before, describe } from 'node:test';
import assert from 'node:assert/strict';
import { getEventListeners, once } from 'node:events';
import { chmod, mkdir, mkdtemp, readdir, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { armTotals, diskFull, formatSummary, mergeArms, parseCommands, plannedOf, repeatGroup, runQueue, splitWords, stageRoom, tarError, topUp } from '../../scripts/quality/lib/room-batch-core.mjs';
import { interleaveCopies } from '../../scripts/quality/lib/room-card.mjs';
import { runBatch, serverModsLine } from '../../scripts/quality/lib/room-batch-run.mjs';
import { regionFiles, slimRoom } from '../../scripts/quality/lib/room-worlds.mjs';
import { cutoffTime, nextClockTime, nextSlot, parseWindowsHosts, pastCutoff, portClashes, slotPortBase, windowsBatchDir, windowsPath, windowsPool } from '../../scripts/quality/lib/windows-pool.mjs';
import { BUNDLE_PATHS, PACK_EXCLUDES, boat as defaultBoat, buildBundle, currentBoatRunner, enterBoatRunner, hasZstd, launchScript, prepareScript, readWait, setBoatRunner, waitAndPackScript, withBoatRunner } from '../../scripts/quality/lib/boat-pool.mjs';
import { runBoatPoolCli } from '../../scripts/quality/boat-pool.mjs';
import { appendFileSync, existsSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { randomBytes } from 'node:crypto';
import { bulkTempRoot } from './fixtures/bulk-temp-root.mjs';
import { execFileSync, spawn, spawnSync } from 'node:child_process';

const repoRoot = fileURLToPath(new URL('../..', import.meta.url));
const LINE = 'node scripts/quality/test-build-live.mjs scripts/quality/carve-hidden-fluid-spots.json $OUT $JAR --descriptive';
const room = name => ({ room: name, lines: [{ arm: 'new', env: {}, args: [] }, { arm: 'old', env: {}, args: [] }], planned: 1 });
async function writeRoom(out, roomName, arm, rows, planned = rows.length) {
	const dir = path.join(out, 'rooms', roomName, arm);
	await mkdir(dir, { recursive: true });
	await writeFile(path.join(dir, 'result.json'), JSON.stringify(rows));
	await writeFile(path.join(dir, 'result-summary.json'), JSON.stringify({ planned }));
}
const row = (name, extra = {}) => ({ name, startedAt: 1, finishedAt: 2, pass: true, deaths: 0, damageTaken: 0, ...extra });
const fakeWindows = ({ claim = async () => JSON.stringify({ node: 'C:\\node.exe', excluded: '' }), uploads = [], scripts = [], jars = { new: '/tmp/n.jar' } } = {}) => windowsPool({
	hosts: [{ host: 'pc-a', slots: 1, slotBase: 0 }],
	batchName: 'win-case',
	bundle: { codeTar: '/tmp/c.tgz', helper: '/tmp/h.mjs', jars, inputs: [] },
	log: () => {},
	runUpload: async (host, local) => { uploads.push(local); },
	runDownload: async () => {},
	runPs: async (host, script) => {
		const kind = script.includes('ConvertTo-Json') ? 'claim' : script.includes('refusing to delete outside batches root') ? 'clean' : 'other';
		scripts.push(kind);
		return kind === 'claim' ? claim(script) : '';
	},
});

describe('room-batch unit', { concurrency: 8 }, () => {

async function runRoomCli(t, commands, options = ['--dry-run']) {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'practice-cli-'));
	t.after(() => rm(dir, { recursive: true, force: true }));
	const file = path.join(dir, 'commands.txt'), out = path.join(dir, 'out');
	await writeFile(file, commands);
	const result = spawnSync(process.execPath, [path.join(repoRoot, 'scripts/quality/room-batch.mjs'),
		'--commands', file, '--out', out, '--arm', `new=${file}`, '--arm', `old=${file}`, ...options],
		{ encoding: 'utf8', env: { ...process.env, TMPDIR: dir, TMP: dir, TEMP: dir, ROOM_BATCH_MACHINES: '' } });
	return { ...result, dir, out, file };
}

for (const key of ['MINEAGEN_NETHER_TABLE_RECOVERY', 'MINEAGEN_REFLEX_AIR_UNDER_LEDGE']) {
	test(`room launch rejects ${key} comparisons but historical commands still parse`, async t => {
		const commands = `@escape ${key}=on ${LINE}\n@escape:old ${key}=off ${LINE}`;
		assert.deepEqual(parseCommands(commands, ['new', 'old'])[0].lines.map(line => line.env[key]), ['on', 'off']);
		const result = await runRoomCli(t, commands);
		assert.equal(result.status, 2, result.stderr);
		assert.match(result.stderr, new RegExp(`escape.*new.*${key}.*does nothing`));
		assert.equal(existsSync(result.out), false);
	});
}

test('room launch keeps a real air comparison and ignores a superseded shared line', { skip: !existsSync(path.join(repoRoot, '.git')) }, async t => {
	const result = await runRoomCli(t, `@escape MINEAGEN_REFLEX_AIR_UNDER_LEDGE=on ${LINE}
@escape:new MINEAGEN_REFLEX_AIR_CEILING=on ${LINE}
@escape:old MINEAGEN_REFLEX_AIR_CEILING=off ${LINE}`);
	assert.equal(result.status, 0, result.stderr);
	assert.match(result.stdout, /MINEAGEN_REFLEX_AIR_CEILING=on/);
	assert.match(result.stdout, /MINEAGEN_REFLEX_AIR_CEILING=off/);
});

test('failed room bundle releases its own scratch and leaves commands and output intact', { skip: !existsSync(path.join(repoRoot, '.git')) }, async t => {
	// A blob resolves as a revision but cannot supply a tree for the bundle.
	const result = await runRoomCli(t, LINE, ['--no-lithium', '--snapshot', 'unused', '--code', 'HEAD:AGENTS.md']);
	assert.equal(result.status, 1);
	assert.match(result.stderr, /buildBundle/);
	assert.equal(await readFile(result.file, 'utf8'), LINE);
	assert.equal(await readFile(path.join(result.out, 'commands.txt'), 'utf8'), LINE);
	assert.deepEqual((await readdir(result.dir)).filter(name => name.startsWith('room-batch-')), []);
});

test('a room line runs once per arm, an arm line overrides it, and bad lines are refused', () => {
	const rooms = parseCommands(`# comment\n\n@lava BUILD_ONLY=a,b ${LINE}\n@water BUILD_ONLY=w ${LINE}\n@water:old BUILD_ONLY=w EXTRA="x y" ${LINE}\n`, ['new', 'old']);
	assert.deepEqual(rooms.map(entry => entry.room), ['lava', 'water']);
	assert.deepEqual(rooms[0].lines.map(line => line.arm), ['new', 'old']);
	assert.equal(rooms[0].planned, 2);
	assert.deepEqual(rooms[0].lines[1].args, LINE.split(' ').slice(1));
	assert.deepEqual(rooms[1].lines[0].env, { BUILD_ONLY: 'w' });
	assert.deepEqual(rooms[1].lines[1].env, { BUILD_ONLY: 'w', EXTRA: 'x y' });
	assert.throws(() => parseCommands(`@a ${LINE}\n@a ${LINE}`, ['new']), /appears twice/);
	assert.throws(() => parseCommands(`@a:other ${LINE}`, ['new']), /unknown arm/);
	assert.throws(() => parseCommands('@a node x.mjs', ['new']), /\$OUT/);
	assert.throws(() => parseCommands(`@a bash ${LINE}`, ['new']), /only "node SCRIPT/);
	assert.throws(() => parseCommands(`@a/b ${LINE}`, ['new']), /room name/);
	assert.throws(() => parseCommands(`@a:old ${LINE}`, ['new', 'old']), /no command for arm new/);
	assert.deepEqual(splitWords(`a 'b c' "d \\"e\\"" f\\ g`), ['a', 'b c', 'd "e"', 'f g']);
	assert.equal(plannedOf({ FIND_ONLY: 'x,y,z' }), 3);
	assert.equal(plannedOf({ OTHER: '1' }), 1);
	assert.equal(plannedOf({ BUILD_ONLY: '' }), 1, 'an empty selector still plans one row');
});

test('a lost room with an empty selector keeps the arm from reading as PASS', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-empty-selector-'));
	try {
		const rooms = parseCommands(`@a ${LINE}\n@b BUILD_ONLY= ${LINE}`, ['new']);
		assert.equal(rooms[1].planned, 1);
		await writeRoom(out, 'a', 'new', [row('spot-a')]);
		const outcomes = [
			{ room: 'a', lost: false, worker: 'vm1', attempts: 1, arms: { new: { exit: 0, seconds: 5 } } },
			{ room: 'b', lost: true, reason: 'worker died', worker: 'vm2', attempts: 2, arms: {} },
		];
		// A stale plannedByArm of 0 (an older parse) is clamped too.
		const merged = await mergeArms({ out, rooms: [rooms[0], { ...rooms[1], planned: 0, plannedByArm: { new: 0 } }], arms: ['new'], outcomes });
		const totals = armTotals(merged.new);
		assert.notEqual(totals.status, 'PASS', 'a lost room must never read as PASS');
		assert.equal(totals.notStarted, 1);
		assert.deepEqual(totals.lostRooms, ['b']);
		assert.equal(totals.damage, null, 'damage is unknown, not 0, with a room missing');
	} finally { await rm(out, { recursive: true, force: true }); }
});

const worker = id => ({ id });
const settle = () => new Promise(done => setImmediate(done));

test('every worker pulls from one queue and each room plays once', async () => {
	const played = [];
	const outcomes = await runQueue({ rooms: ['a', 'b', 'c', 'd', 'e'].map(room), workers: [worker('w1'), worker('w2')],
		attempt: async (w, entry) => { played.push([w.id, entry.room]); await settle(); return { lost: false, arms: {} }; } });
	assert.deepEqual(outcomes.map(outcome => outcome.room), ['a', 'b', 'c', 'd', 'e']);
	assert.ok(outcomes.every(outcome => !outcome.lost && outcome.attempts === 1));
	assert.deepEqual(played.map(([, name]) => name).sort(), ['a', 'b', 'c', 'd', 'e']);
	assert.deepEqual(new Set(played.map(([id]) => id)), new Set(['w1', 'w2']));
});

test('a room lost with its machine is re-queued once, on another machine, and the lost machine takes no more', async () => {
	const played = [];
	const outcomes = await runQueue({ rooms: ['a', 'b', 'c'].map(room), workers: [worker('w1'), worker('w2')],
		attempt: async (w, entry) => {
			played.push(`${w.id}:${entry.room}`);
			await settle();
			if (w.id === 'w1') return { lost: true, reason: 'machine gone' };
			return { lost: false, arms: {} };
		} });
	assert.equal(played.filter(item => item.startsWith('w1')).length, 1);
	const lostRoom = played.find(item => item.startsWith('w1')).split(':')[1];
	const retry = outcomes.find(outcome => outcome.room === lostRoom);
	assert.equal(retry.lost, false);
	assert.equal(retry.worker, 'w2');
	assert.equal(retry.attempts, 2);
	assert.ok(outcomes.every(outcome => !outcome.lost));
});

test('a room lost twice is reported lost; rooms left with no machine are reported, never dropped', async () => {
	const lose = async () => { await settle(); return { lost: true, reason: 'machine gone' }; };
	const [twice] = await runQueue({ rooms: [room('a')], workers: [worker('w1'), worker('w2')], attempt: lose });
	assert.deepEqual([twice.lost, twice.attempts, twice.reason], [true, 2, 'machine gone']);
	const left = await runQueue({ rooms: ['a', 'b'].map(room), workers: [worker('w1')], attempt: lose });
	assert.deepEqual(left.map(outcome => [outcome.room, outcome.lost, outcome.reason]), [['a', true, 'no other machine left'], ['b', true, 'no machine left']]);
});

test('a replacement machine takes the re-queued room when the only machine dies', async () => {
	const log = [];
	const outcomes = await runQueue({ rooms: ['a', 'b'].map(room), workers: [worker('w1')],
		attempt: async (w, entry) => { await settle(); log.push(`${w.id}:${entry.room}`); return w.id === 'w1' ? { lost: true, reason: 'gone' } : { lost: false }; },
		replace: async lost => worker(`${lost.id}-again`) });
	assert.deepEqual(log, ['w1:a', 'w1-again:a', 'w1-again:b']);
	assert.ok(outcomes.every(outcome => !outcome.lost));
});

test('the merge keeps room folders, counts a lost room as notStarted and calls the arm INVALID', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-merge-'));
	try {
		const rooms = ['a', 'b', 'c'].map(room);
		await writeRoom(out, 'a', 'new', [row('spot-a', { damageTaken: 4 })]);
		await writeRoom(out, 'a', 'old', [row('spot-a', { pass: false, deaths: 1 })]);
		await writeRoom(out, 'b', 'new', [row('spot-b', { damageTaken: null })]);
		await writeRoom(out, 'b', 'old', [row('spot-b')]);
		const outcomes = [
			{ room: 'a', lost: false, worker: 'vm1', attempts: 1, arms: { new: { exit: 0, seconds: 60, cantKeepUp: 2 }, old: { exit: 0, seconds: 70, cantKeepUp: 0 } } },
			{ room: 'b', lost: false, worker: 'vm2', attempts: 2, arms: { new: { exit: 0, seconds: 30 }, old: { exit: 0, seconds: 30 } } },
			{ room: 'c', lost: true, reason: 'machine gone', attempts: 2 },
		];
		const merged = await mergeArms({ out, rooms, arms: ['new', 'old'], outcomes });
		assert.equal(merged.new.summary.planned, 3);
		assert.equal(merged.new.summary.notStarted, 1);
		assert.equal(merged.new.summary.status, 'INVALID');
		const written = JSON.parse(await readFile(path.join(out, 'new', 'result.json'), 'utf8'));
		assert.deepEqual(written.map(item => [item.room, item.host, item.attempts]), [['a', 'vm1', 1], ['b', 'vm2', 2], ['c', null, 2]], 'the lost room is one INVALID row of its own');
		assert.equal(written[2].error, 'room lost: machine gone');
		assert.equal(JSON.parse(await readFile(path.join(out, 'old', 'result-summary.json'), 'utf8')).failed, 1);
		const newTotals = armTotals(merged.new), oldTotals = armTotals(merged.old);
		assert.equal(newTotals.damage, null, 'a row without a damage number makes the total unknown');
		assert.equal(newTotals.unknownDamageRows, 1);
		assert.deepEqual(newTotals.lostRooms, ['c']);
		assert.equal(newTotals.cantKeepUp, 2);
		assert.equal(oldTotals.deaths, null, 'a lost room makes the totals unknown, never a subtotal');
		assert.equal(oldTotals.damage, null);
		assert.equal(oldTotals.fail, 1);
		const whole = await mergeArms({ out, rooms: rooms.slice(0, 2), arms: ['old'], outcomes: outcomes.slice(0, 2) });
		assert.equal(armTotals(whole.old).deaths, 1);
		assert.equal(armTotals(whole.old).damage, 0);
		const text = formatSummary({ batch: { name: 'b1', code: 'f875b5a674' }, merged, arms: ['new', 'old'], wallSeconds: 125, vms: 2, rooms });
		assert.match(text, /3 rooms x 2 arms on 2 machines, code f875b5a6, wall 2m05s/);
		assert.match(text, /c: LOST \(machine gone\) \| LOST \(machine gone\)/);
		assert.match(text, /dmg=\?/);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a batch over a fake pool re-queues the room of a machine that dies, deletes every machine and merges', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-run-'));
	try {
		const events = [];
		let made = 0;
		const machines = new Map();
		const pool = {
			async create() { const vm = { id: `vm${++made}` }; machines.set(vm.id, { alive: true, jobs: new Map() }); return vm; },
			async prepare(vm) { return { wrapper: ['eatmydata'], code: '/c', out: '/o', jars: { new: '/j/new.jar', old: '/j/old.jar' }, inputs: {}, javaHome: '/jdk', template: '/t', ...(vm.id === 'vm2' ? { portBase: 28400, env: { TMP: '/tmp2' } } : {}) }; },
			async start(vm, job) { events.push(`start ${vm.id} ${job.room}`); machines.get(vm.id).jobs.set(job.room, job); if (vm.id === 'vm1') machines.get(vm.id).alive = false; },
			async poll(vm, roomName) { if (!machines.get(vm.id).alive) throw new Error('no answer'); return 'done'; },
			async alive(vm) { return machines.get(vm.id).alive; },
			async fetch(vm, roomName, roomsDir) {
				for (const arm of ['new', 'old']) await writeRoom(out, roomName, arm, [row(`spot-${roomName}`)]);
				return { seconds: 5, arms: { new: { exit: 0, seconds: 5 }, old: { exit: 0, seconds: 5 } }, machine: {} };
			},
			async keepAlive() {},
			// boat bills a machine from its start: these two ran for other batches for an hour before this one leased them.
			async usage() { return { seconds: 3600, dollars: 0.036, since: hourAgo, until: new Date().toISOString() }; },
			async destroy(vm) { events.push(`delete ${vm.id}`); machines.get(vm.id).alive = false; },
		};
		const hourAgo = new Date(Date.now() - 3_600_000).toISOString();
		const rooms = parseCommands(`@a BUILD_ONLY=a ${LINE}\n@b BUILD_ONLY=b ${LINE}\n@c BUILD_ONLY=c ${LINE}`, ['new', 'old']);
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 2, out, pollMs: 1, replacements: 0, log: () => {} });
		assert.ok(result.outcomes.every(outcome => !outcome.lost));
		const lostRoom = events.find(event => event.startsWith('start vm1')).split(' ')[2];
		assert.equal(result.outcomes.find(outcome => outcome.room === lostRoom).worker, 'vm2');
		assert.deepEqual(events.filter(event => event.startsWith('delete')).sort(), ['delete vm1', 'delete vm2']);
		assert.ok(result.machines.every(vm => vm.destroyed && vm.usage.seconds === 3600));
		assert.ok(result.machines.every(vm => vm.billed.seconds < 120), 'a batch is billed its own lease, not the hour before it');
		assert.equal(result.cost.seconds, result.machines[0].billed.seconds + result.machines[1].billed.seconds);
		assert.deepEqual([result.cost.playedCopies, result.cost.playSeconds, result.cost.validCopies], [3, 15, 3]);
		assert.match(result.text, /^cost: billed [\d.]+ min \(\$[\d.]+\); 0\.3 min of play over 3 copies, 3 of them valid on every arm$/m);
		assert.equal(result.merged.new.summary.status, 'PASS');
		assert.equal(result.merged.old.summary.planned, 3);
		const job = [...machines.get('vm2').jobs.values()][0];
		assert.deepEqual(job.lines.map(line => line.jar), ['/j/new.jar', '/j/old.jar']);
		assert.ok(job.lines[0].args.includes('$OUT'), 'the machine fills in $OUT itself');
		assert.deepEqual(job.wrapper, ['eatmydata'], 'the machine layout picks the command rooms run under');
		assert.equal(job.portBase, 28400, 'the machine layout picks the room port base');
		assert.deepEqual(job.env, { TMP: '/tmp2' });
		assert.equal([...machines.get('vm1').jobs.values()][0].portBase, 28000, 'boat machines keep 28000');
	} finally { await rm(out, { recursive: true, force: true }); }
});

// A fake pool whose fixture writes, per room start, the rows play(roomName, arm, start) returns; every machine stays up.
function scriptedPool(out, play) {
	let made = 0, starts = 0;
	const jobs = [];
	return { jobs, pool: {
		async create() { return { id: `vm${++made}` }; },
		async prepare() { return { code: '/c', out: '/o', jars: { new: '/j/new.jar', old: '/j/old.jar' }, inputs: {}, javaHome: '/jdk', template: '/t' }; },
		async start(vm, job) { jobs.push({ room: job.room, arms: job.lines.map(line => line.arm), start: ++starts }); },
		async poll() { return 'done'; },
		async alive() { return true; },
		async fetch(vm, roomName) {
			const start = jobs.find(job => job.room === roomName).start;
			for (const arm of ['new', 'old']) await writeRoom(out, roomName, arm, play(roomName, arm, start));
			return { seconds: 5, arms: { new: { exit: 0, seconds: 5 }, old: { exit: 0, seconds: 5 } }, machine: {} };
		},
		async keepAlive() {}, async usage() { return {}; }, async destroy() {},
	} };
}

test('a comparison stops playing a room once its answer is clear, and a mixed room plays every copy', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-settle-'));
	try {
		// steady passes on both arms, split passes on new only, mixed fails its second copy.
		const passes = { steady: () => true, split: (_, arm) => arm === 'new', mixed: name => !name.endsWith('.c2') };
		const { pool, jobs } = scriptedPool(out, (name, arm) => [{ ...row(name), pass: passes[name.split('.')[0]](name, arm) }]);
		const rooms = interleaveCopies(parseCommands(['steady', 'split', 'mixed'].flatMap(name => [1, 2, 3, 4, 5, 6, 7, 8, 9].map(copy => `@${name}.c${copy} BUILD_ONLY=a ${LINE}`)).join('\n'), ['new', 'old']));
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 1, out, pollMs: 1, log: () => {}, settle: true });
		const played = name => jobs.filter(job => job.room.startsWith(`${name}.`)).length;
		assert.deepEqual([played('steady'), played('split'), played('mixed')], [3, 7, 9]);
		assert.deepEqual(result.settled.map(group => [group.group, group.settled, group.copies, group.planned]), [['steady', 'same', 3, 9], ['split', 'different', 7, 9], ['mixed', null, 9, 9]]);
		assert.equal(result.merged.new.summary.planned, 19, 'copies not played are no runs at all');
		assert.match(result.text, /rooms that stopped early: 1 the same .* 1 different .* Played on: 1\. 8 copies not played/);
		assert.match(result.text, /different: split \(new 7\/7 passed, 0 deaths; old 0\/7 passed, 0 deaths\)/);
		await assert.rejects(runBatch({ batch: {}, rooms, arms: [], pool, vms: 1, out, valid: 3, settle: true }), /does not settle/);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a copy that comes home while the batch is being stopped still opens its settled room again', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-settle-stop-'));
	try {
		const stop = new AbortController(), { pool } = scriptedPool(out, (name, arm) => [{ ...row(name), deaths: name === 'a.c4' && arm === 'new' ? 1 : 0 }]);
		const lines = [];
		const late = { ...pool, async fetch(vm, name) {
			if (name === 'a.c4') { while (!lines.some(line => line.startsWith('room a: same'))) await new Promise(done => setTimeout(done, 1)); stop.abort(); }
			return pool.fetch(vm, name);
		} };
		const rooms = parseCommands(Array.from({ length: 10 }, (_, i) => `@a.c${i + 1} BUILD_ONLY=a ${LINE}`).join('\n'), ['new', 'old']);
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool: late, vms: 4, out, pollMs: 1, log: line => lines.push(line), signal: stop.signal, settle: true });
		assert.deepEqual([result.settled[0].settled, result.settled[0].reopened, result.settled[0].counts.new.deaths], [null, true, 1]);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('--valid N replays INVALID copies with both arms until each arm has N valid runs, and stops at 2N', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-valid-'));
	try {
		// Room a: copies 1 and 2 start badly on the new arm only (an INVALID row); room b never starts well; room c is fine.
		const bad = row('x', { notExercised: 'mob never in range' });
		const play = (roomName, arm) => roomName.startsWith('b.') ? [bad] : ['a.c1', 'a.c2'].includes(roomName) && arm === 'new' ? [bad] : [row(`spot-${roomName}`)];
		const { pool, jobs } = scriptedPool(out, play);
		const lines = ['a', 'b', 'c'].flatMap(name => [1, 2, 3].map(copy => `@${name}.c${copy} BUILD_ONLY=${name} ${LINE}`)).join('\n');
		const rooms = parseCommands(lines, ['new', 'old']);
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 1, out, pollMs: 1, log: () => {}, valid: 3 });
		const played = jobs.map(job => job.room);
		// a: 1 valid new run of 3 after its copies, so 2 more, both arms each time (paired); old reaches 5.
		assert.deepEqual(played.filter(name => name.startsWith('a.')), ['a.c1', 'a.c2', 'a.c3', 'a.c4', 'a.c5']);
		assert.ok(jobs.every(job => job.arms.join() === 'new,old'), 'a top-up plays every arm');
		// b: never valid, stops at 2N = 6 copies. c: valid from the start, no top-up.
		assert.deepEqual(played.filter(name => name.startsWith('b.')), ['b.c1', 'b.c2', 'b.c3', 'b.c4', 'b.c5', 'b.c6']);
		assert.deepEqual(played.filter(name => name.startsWith('c.')), ['c.c1', 'c.c2', 'c.c3']);
		const groups = Object.fromEntries(result.topUps.map(group => [group.group, group]));
		assert.deepEqual(groups.a.valid, { new: 3, old: 5 });
		assert.deepEqual(groups.b.short, ['new', 'old']);
		assert.equal(groups.c.planned, 3);
		assert.match(result.text, /--valid 3: 5 top-up copies; short at the 6-run cap: b \(new 0, old 0\)/);
		assert.equal(result.merged.new.rows.filter(item => item.room.startsWith('a.')).length, 5);
		assert.equal(armTotals(result.merged.new).pass, 6, 'a: 3 valid, c: 3');
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('top-up groups: repeat labels fold, a lost copy counts no valid run, and copies still playing count toward N', async () => {
	assert.equal(repeatGroup('skel.c10'), 'skel');
	assert.equal(repeatGroup('tr-wastes-987-w300-r2'), 'tr-wastes-987-w300');
	assert.equal(repeatGroup('lava-gate-1'), 'lava-gate-1');
	const rooms = parseCommands([1, 2].map(copy => `@r.c${copy} ${LINE}`).join('\n'), ['new']);
	const counts = { 'r.c1': 1, 'r.c2': 0 };
	const plan = topUp({ rooms, arms: ['new'], valid: 2, out: '/nowhere', countValid: async dir => ({ valid: counts[path.basename(path.dirname(dir))] ?? 0, rows: 1 }) });
	// r.c2 still playing: r.c1's one valid run plus one pending reaches N, so nothing is added yet.
	assert.deepEqual(await plan.more(rooms[0], { lost: false, arms: {} }), []);
	// r.c2 lost: short by one, one copy.
	const extra = await plan.more(rooms[1], { lost: true, reason: 'machine gone' });
	assert.deepEqual(extra.map(copy => copy.room), ['r.c3']);
	assert.deepEqual(extra[0].lines, rooms[1].lines);
	assert.notEqual(extra[0].lines[0].args, rooms[1].lines[0].args, 'a copy owns its lines');
	assert.throws(() => topUp({ rooms, arms: ['new'], valid: 0, out: '/x' }), /whole number/);
});

test('top-ups: copies finishing together keep each other\'s counts, multi-row copies size by their summary, -rN groups keep their style', async () => {
	// Three copies of g, N = 3: c1 and c2 valid, c3 not; their counts resolve together.
	const rooms = parseCommands([1, 2, 3].map(copy => `@g.c${copy} ${LINE}`).join('\n'), ['new']);
	let release;
	const gate = new Promise(done => { release = done; });
	const plan = topUp({ rooms, arms: ['new'], valid: 3, out: '/x', countValid: async dir => { await gate; return { valid: path.basename(path.dirname(dir)) === 'g.c3' ? 0 : 1, rows: 1 }; } });
	const settled = Promise.all(rooms.map(room => plan.more(room, { lost: false, arms: {} })));
	release();
	const extra = (await settled).flat();
	assert.deepEqual(extra.map(copy => copy.room), ['g.c4'], 'one copy for one missing run, not one per caller');
	assert.deepEqual(plan.report()[0].valid, { new: 2 });
	// A line with no selector whose copies write 5 rows each: 2 copies of 5 already reach N = 10, so nothing is added.
	const multi = parseCommands([1, 2, 3].map(copy => `@dig.c${copy} ${LINE}`).join('\n'), ['new']);
	const big = topUp({ rooms: multi, arms: ['new'], valid: 10, out: '/x', countValid: async () => ({ valid: 5, rows: 5 }) });
	assert.deepEqual(await big.more(multi[0], { lost: false, arms: {} }), []);
	assert.equal(big.report()[0].planned, 15);
	// Its cap is 2N runs: 4 copies of 5.
	const none = topUp({ rooms: multi, arms: ['new'], valid: 10, out: '/x', countValid: async () => ({ valid: 0, rows: 5 }) });
	let made = [];
	for (const room of multi) made.push(...await none.more(room, { lost: false, arms: {} }));
	assert.deepEqual(made.map(copy => copy.room), ['dig.c4'], 'the cap counts runs, not copies');
	// Arm old's own line selects 3 cases where new's selects 1: the cap counts the larger, 2N = 6 runs is 2 copies.
	const arms = parseCommands(`@s.c1:new BUILD_ONLY=a ${LINE}\n@s.c1:old BUILD_ONLY=a,b,c ${LINE}`, ['new', 'old']);
	const perArm = topUp({ rooms: arms, arms: ['new', 'old'], valid: 3, out: '/x', countValid: async () => ({ valid: 0, rows: null }) });
	assert.deepEqual((await perArm.more(arms[0], { lost: false, arms: {} })).map(copy => copy.room), ['s.c2']);
	assert.equal(perArm.report()[0].planned, 6);
	const r = parseCommands(`@tr-wastes-r1 ${LINE}`, ['new']);
	assert.deepEqual((await topUp({ rooms: r, arms: ['new'], valid: 1, out: '/x', countValid: async () => ({ valid: 0, rows: 1 }) }).more(r[0], { lost: false, arms: {} })).map(copy => copy.room), ['tr-wastes-r2']);
});

test('a killed arm counts no valid run but its summary still sizes the copies', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-valid-killed-'));
	try {
		await writeRoom(out, 'k.c1', 'new', [1, 2, 3, 4, 5].map(n => row(`s${n}`)), 5);
		const { armValidRuns } = await import('../../scripts/quality/lib/room-batch-core.mjs');
		assert.deepEqual(await armValidRuns(path.join(out, 'rooms', 'k.c1', 'new'), { timedOut: true }), { valid: 0, rows: 5 });
		assert.deepEqual(await armValidRuns(path.join(out, 'rooms', 'k.c1', 'new'), {}), { valid: 5, rows: 5 });
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a copy whose summary reads INVALID beside a passing row counts that row, as the merge now keeps it', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-valid-mixed-'));
	try {
		const rooms = parseCommands(`@m.c1 CASES=a,b ${LINE}`, ['new']);
		const dir = path.join(out, 'rooms', 'm.c1', 'new');
		await mkdir(dir, { recursive: true });
		const { finishRun } = await import('../../scripts/quality/lib/fixture-run.mjs');
		await finishRun([row('a'), row('b', { error: 'bad start' })], { file: path.join(dir, 'result.json'), planned: 2, setExitCode: false });
		const { armValidRuns } = await import('../../scripts/quality/lib/room-batch-core.mjs');
		assert.deepEqual(await armValidRuns(dir, {}), { valid: 1, rows: 2 });
		const merged = await mergeArms({ out, rooms, arms: ['new'], outcomes: [{ room: 'm.c1', lost: false, worker: 'vm1', attempts: 1, arms: { new: { exit: 2, seconds: 5 } } }] });
		assert.equal(armTotals(merged.new).pass, 1, 'the merge counts the same one valid run');
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a stopped batch makes no top-ups and says its groups were short with copies left, not at the cap', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-valid-stop-'));
	try {
		const controller = new AbortController();
		const bad = row('x', { notExercised: 'mob never in range' });
		const { pool, jobs } = scriptedPool(out, () => [bad]);
		const fetch = pool.fetch;
		pool.fetch = async (...args) => { const done = await fetch(...args); controller.abort(); return done; };
		const rooms = parseCommands([1, 2].map(copy => `@a.c${copy} ${LINE}`).join('\n'), ['new', 'old']);
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 1, out, pollMs: 1, log: () => {}, valid: 2, signal: controller.signal });
		assert.equal(jobs.length, 1, 'stopped after the first copy');
		assert.deepEqual(result.topUps[0].copies, 2, 'no copy made after the stop');
		assert.match(result.text, /0 top-up copies; short with copies left \(batch stopped or out of machines\): a \(new 0, old 0\)/);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('with top-ups on, an idle machine stays until no busy machine can add rooms, so top-ups spread over the machines', async () => {
	const order = [];
	let added = false;
	const workers = [{ id: 'w1' }, { id: 'w2' }];
	const released = [];
	const outcomes = await runQueue({ rooms: [{ room: 'slow' }, { room: 'fast' }], workers, maxAttempts: 1,
		attempt: async (worker, item) => { order.push(`${worker.id}:${item.room}`); await new Promise(done => setTimeout(done, item.room === 'slow' ? 40 : 1)); return { lost: false }; },
		more: async item => { if (item.room !== 'slow' || added) return []; added = true; return [{ room: 'extra1' }, { room: 'extra2' }]; },
		release: worker => { released.push(worker.id); } });
	assert.deepEqual(outcomes.map(outcome => outcome.room), ['slow', 'fast', 'extra1', 'extra2']);
	assert.ok(order.includes('w2:extra1') || order.includes('w2:extra2'), `the idle machine took a top-up: ${order.join(' ')}`);
	assert.deepEqual(released.sort(), ['w1', 'w2']);
});

test('the machine helper plays every arm side by side under the wrapper, each in its own folder and port range from the job port base', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'room-batch-remote-'));
	try {
		const fixture = path.join(dir, 'fixture.mjs');
		await writeFile(fixture, `import { mkdirSync, writeFileSync } from 'node:fs';
import path from 'node:path';
const [out, jar] = process.argv.slice(2);
mkdirSync(out, { recursive: true });
writeFileSync(out + '/result.json', JSON.stringify([{ jar, wrapped: process.env.ROOM_WRAPPED, port: process.env.SLOT_PORT_BASE, slot: process.env.SLOT, extra: process.env.ROOM_EXTRA, javaFirst: process.env.PATH.startsWith(path.join('/jdk', 'bin') + path.delimiter), only: process.env.BUILD_ONLY }]));
process.exit(jar.endsWith('old.jar') ? 3 : 0);\n`);
		const wrapperScript = path.join(dir, 'wrap.mjs');
		await writeFile(wrapperScript, `import { spawnSync } from 'node:child_process';
const res = spawnSync(process.argv[2], process.argv.slice(3), { env: { ...process.env, ROOM_WRAPPED: 'yes' }, stdio: 'inherit' });
process.exit(res.status ?? 1);\n`);
		const wrapper = [process.execPath, wrapperScript];
		const job = { room: 'r', code: dir, outDir: path.join(dir, 'out', 'r'), javaHome: '/jdk', template: '/t', timeoutMs: 60_000, wrapper, portBase: 28400, env: { ROOM_EXTRA: 'x' },
			lines: ['new', 'old'].map(arm => ({ arm, jar: `/j/${arm}.jar`, env: { BUILD_ONLY: 'r' }, args: [fixture, '$OUT', '$JAR'] })) };
		await writeFile(path.join(dir, 'job.json'), JSON.stringify(job));
		const helper = fileURLToPath(new URL('../../scripts/quality/lib/room-batch-remote.mjs', import.meta.url));
		const { spawnSync } = await import('node:child_process');
		const run = spawnSync(process.execPath, [helper, path.join(dir, 'job.json')], { encoding: 'utf8' });
		assert.equal(run.status, 0, run.stderr);
		const done = JSON.parse(await readFile(path.join(job.outDir, 'done.json'), 'utf8'));
		assert.deepEqual(done.wrapper, wrapper);
		assert.equal(done.arms.new.exit, 0);
		assert.equal(done.arms.old.exit, 3);
		const rows = await Promise.all(['new', 'old'].map(async arm => JSON.parse(await readFile(path.join(job.outDir, arm, 'result.json'), 'utf8'))[0]));
		assert.equal(done.portBase, 28400);
		assert.deepEqual(rows, [{ jar: '/j/new.jar', wrapped: 'yes', port: '28400', slot: '4', extra: 'x', javaFirst: true, only: 'r' }, { jar: '/j/old.jar', wrapped: 'yes', port: '28500', slot: '5', extra: 'x', javaFirst: true, only: 'r' }]);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('the machine helper adds the batch server mods to a copy of the template, never the template itself, and counts the logs listing them', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'room-batch-mods-'));
	try {
		const template = path.join(dir, 'template-26.3');
		await mkdir(path.join(template, 'mods'), { recursive: true });
		await writeFile(path.join(template, 'mods', 'fabric-api.jar'), 'api');
		const lithium = path.join(dir, 'inputs', 'lithium-fabric-0.2+mc26.3.jar');
		await mkdir(path.dirname(lithium), { recursive: true });
		await writeFile(lithium, 'lithium 0.2');
		// The fixture records which template it was given and writes a server log as Fabric does, listing lithium only for arm new.
		const fixture = path.join(dir, 'fixture.mjs');
		await writeFile(fixture, `import { mkdirSync, readdirSync, writeFileSync } from 'node:fs';
const [out, arm] = process.argv.slice(2);
mkdirSync(out + '/server/logs', { recursive: true });
const template = process.env.ARENA_HEADLESS_SERVER_TEMPLATE;
writeFileSync(out + '/seen.json', JSON.stringify({ template, mods: readdirSync(template + '/mods').sort() }));
writeFileSync(out + '/server/logs/latest.log', 'Loading 3 mods:\\n\\t- fabric-api 0.1\\n' + (arm === 'new' ? '\\t- lithium 0.2+mc26.3\\n' : ''));\n`);
		const helper = fileURLToPath(new URL('../../scripts/quality/lib/room-batch-remote.mjs', import.meta.url));
		const { spawnSync } = await import('node:child_process');
		let rooms = 0;
		const play = async (serverMods = [lithium]) => {
			const job = { room: `r${++rooms}`, code: dir, outDir: path.join(dir, 'out', `r${rooms}`), javaHome: '/jdk', template, serverMods, timeoutMs: 60_000, portBase: 28000, env: {},
				lines: ['new', 'old'].map(arm => ({ arm, jar: `/j/${arm}.jar`, env: {}, args: [fixture, '$OUT', arm] })) };
			await writeFile(path.join(dir, `job${rooms}.json`), JSON.stringify(job));
			const run = spawnSync(process.execPath, [helper, path.join(dir, `job${rooms}.json`)], { encoding: 'utf8' });
			const done = JSON.parse(await readFile(path.join(job.outDir, 'done.json'), 'utf8'));
			const seen = done.error ? null : JSON.parse(await readFile(path.join(job.outDir, 'new', 'seen.json'), 'utf8'));
			return { run, done, seen };
		};
		const copies = async () => (await readdir(dir)).filter(name => name.startsWith('template-26.3+')).sort();

		// An older Lithium already in the template: the copy holds only the batch's version (two would stop Fabric).
		await writeFile(path.join(template, 'mods', 'lithium-fabric-0.1+mc26.3.jar'), 'lithium 0.1');
		const first = await play();
		assert.equal(first.run.status, 0, first.run.stderr);
		const [copy] = await copies();
		assert.match(copy, /^template-26\.3\+lithium-[0-9a-f]{12}$/);
		assert.deepEqual(first.seen, { template: path.join(dir, copy), mods: ['fabric-api.jar', 'lithium-fabric-0.2+mc26.3.jar'] });
		assert.deepEqual((await readdir(path.join(template, 'mods'))).sort(), ['fabric-api.jar', 'lithium-fabric-0.1+mc26.3.jar'], 'the machine template stays as it was');
		assert.equal(first.done.template, copy);
		assert.deepEqual(first.done.arms.new.serverMods, { logs: 1, listed: { lithium: 1 } });
		assert.deepEqual(first.done.arms.old.serverMods, { logs: 1, listed: { lithium: 0 } });

		assert.equal((await play()).seen.template, path.join(dir, copy));
		assert.deepEqual(await copies(), [copy]);

		// A template refreshed in place (a new Fabric API) gets a new copy rather than playing on the stale one.
		await rm(path.join(template, 'mods', 'fabric-api.jar'));
		await writeFile(path.join(template, 'mods', 'fabric-api-2.jar'), 'api 2');
		const refreshed = await play();
		assert.notEqual(refreshed.seen.template, path.join(dir, copy));
		assert.deepEqual(refreshed.seen.mods, ['fabric-api-2.jar', 'lithium-fabric-0.2+mc26.3.jar']);

		// A template that already holds the exact JAR is used as it is, so the image's prepared server stays warm.
		await rm(path.join(template, 'mods', 'lithium-fabric-0.1+mc26.3.jar'));
		await writeFile(path.join(template, 'mods', 'lithium-fabric-0.2+mc26.3.jar'), 'lithium 0.2');
		const asIs = await play();
		assert.equal(asIs.seen.template, template);
		assert.equal(asIs.done.template, 'template-26.3');

		// A copy that cannot be made ends the room at once with the reason on every arm, instead of running into the timeout.
		const broken = await play([path.join(dir, 'inputs', 'missing-0.1.jar')]);
		assert.equal(broken.run.status, 1);
		assert.match(broken.done.error, /missing-0\.1\.jar/);
		assert.deepEqual(Object.keys(broken.done.arms).sort(), ['new', 'old']);
		assert.equal(broken.done.arms.new.exit, null);
		assert.match(broken.done.arms.old.error, /server template with missing-0\.1\.jar/);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('the batch summary says in how many arms every server log listed each added server mod', () => {
	assert.equal(serverModsLine([{ room: 'a', arms: { x: { exit: 0 } } }]), null, 'no mods added: no line');
	const line = serverModsLine([
		{ room: 'a', arms: { new: { serverMods: { logs: 2, listed: { lithium: 2 } } }, old: { serverMods: { logs: 2, listed: { lithium: 1 } } } } },
		{ room: 'b', lost: true },
		{ room: 'c', arms: { new: { serverMods: { logs: 0, listed: { lithium: 0 } } } } },
	]);
	assert.equal(line, 'server mods: lithium listed in every server log of 1 of 3 arms (not in a/old, c/new)');
});

const REGION = 'server/world/dimensions/minecraft/overworld/region/r.0.0.mca';
/** An arm folder as a room leaves it: region and entity files, the small world files, logs, Watcher rows and its own results. */
async function writeWorldArm(dir, files = {}) {
	const put = async (rel, data) => { await mkdir(path.dirname(path.join(dir, rel)), { recursive: true }); await writeFile(path.join(dir, rel), data); };
	await put(REGION, Buffer.alloc(4096));
	await put('server/world/dimensions/minecraft/overworld/region/c.0.0.mcc', Buffer.alloc(100));
	await put('server/world/dimensions/minecraft/overworld/entities/r.0.0.mca', Buffer.alloc(1000));
	for (const rel of ['server/world/level.dat', 'server/logs/latest.log', 'server/arena-watch/a-danger.jsonl']) await put(rel, 'x');
	for (const [rel, data] of Object.entries(files)) await put(rel, typeof data === 'string' ? data : JSON.stringify(data));
}

test('a room home drops the region files of each arm that passed, judged as the scorer judges it, and keeps a failed or unproven arm\'s', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'room-worlds-'));
	try {
		const ok = { exit: 0, signal: null, error: null, timedOut: false };
		const arms = {
			// finishRun's rows and summary
			pass: [ok, { 'result.json': [row('a')], 'result-summary.json': { planned: 1, status: 'PASS' } }],
			failRow: [ok, { 'result.json': [row('a', { pass: false })], 'result-summary.json': { planned: 1 } }],
			short: [ok, { 'result.json': [row('a')], 'result-summary.json': { planned: 2 } }],
			noSummary: [ok, { 'result.json': [row('a')] }],
			garbled: [ok, { 'result.json': [row('a')], 'result-summary.json': '{' }],
			// a fixture outside finishRun: its exit code and its own JSON
			exitOnly: [ok, { 'tick.json': { ticks: 5 } }],
			exit1: [{ ...ok, exit: 1 }, { 'tick.json': { ticks: 5 } }],
			timedOut: [{ ...ok, exit: null, timedOut: true }, {}],
			died: [ok, { 'results.json': [{ died: true }] }],
			passFalse: [ok, { 'results.json': { pass: false } }],
			errorTxt: [ok, { 'error.txt': 'boom' }],
			corrupt: [ok, { 'results.json': '{' }],
			asked: [ok, { 'tick.json': { ticks: 5 } }],
			askedZero: [ok, { 'tick.json': { ticks: 5 } }],
			integrity: [ok, { 'results.json': { integrity: [{ file: 'samples.jsonl', error: 'cut short' }] } }],
			// Documented gap: without the room's definition a survival room with no death record cannot be failed here.
			noDeathRecord: [ok, { 'results.json': { pearls: 3 } }],
		};
		const done = { room: 'r', arms: {} };
		for (const [arm, [run, files]] of Object.entries(arms)) { done.arms[arm] = run; await writeWorldArm(path.join(dir, arm), files); }
		const worlds = await slimRoom({ roomDir: dir, done, lines: [{ arm: 'asked', env: { KEEP_WORLDS: '1' } }, { arm: 'askedZero', env: { BUILD_KEEP: '0' } }, { arm: 'exitOnly', env: { ARENA_FIXTURE_KEEP: '' } }] });
		const kept = { failRow: 'row FAIL', short: 'a planned row is missing', noSummary: 'missing or corrupt summary', garbled: 'missing or corrupt summary',
			exit1: 'did not exit 0', timedOut: 'did not exit 0', died: 'died', passFalse: 'pass false', errorTxt: 'error.txt', corrupt: 'corrupt JSON', asked: 'keep switch', askedZero: 'keep switch', integrity: 'integrity' };
		for (const arm of ['pass', 'exitOnly', 'noDeathRecord']) {
			assert.deepEqual(worlds[arm], { files: 3, bytes: 5196, dropped: 3 }, arm);
			assert.deepEqual(await regionFiles(path.join(dir, arm)), [], `${arm}: region files dropped`);
			for (const rel of ['server/world/level.dat', 'server/logs/latest.log', 'server/arena-watch/a-danger.jsonl']) assert.ok(existsSync(path.join(dir, arm, rel)), `${arm}: ${rel} stays`);
		}
		for (const [arm, reason] of Object.entries(kept)) {
			assert.deepEqual(worlds[arm], { files: 3, bytes: 5196, kept: reason }, arm);
			assert.ok(existsSync(path.join(dir, arm, REGION)), `${arm}: region file kept`);
		}
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('runBatch drops a passing arm\'s region files as its room lands and records it in the outcome, and --keep-worlds keeps them', async () => {
	for (const keepWorlds of [false, true]) {
		const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-keep-'));
		try {
			const pool = {
				async create() { return { id: 'vm1' }; },
				async prepare() { return { code: '/c', out: '/o', jars: { new: '/j/new.jar', old: '/j/old.jar' }, inputs: {}, javaHome: '/jdk', template: '/t' }; },
				async start() {},
				async poll() { return 'done'; },
				async alive() { return true; },
				async fetch(vm, roomName) {
					await writeRoom(out, roomName, 'new', [row(`spot-${roomName}`)]);
					await writeRoom(out, roomName, 'old', [row(`spot-${roomName}`, { pass: false })]);
					for (const arm of ['new', 'old']) await writeWorldArm(path.join(out, 'rooms', roomName, arm));
					return { seconds: 5, arms: { new: { exit: 0 }, old: { exit: 0 } }, machine: {} };
				},
				async keepAlive() {},
				async usage() { return { seconds: 1 }; },
				async destroy() {},
			};
			const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms: parseCommands(`@a ${LINE}`, ['new', 'old']), arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 1, out, pollMs: 1, log: () => {}, keepWorlds });
			const arms = result.outcomes[0].arms;
			assert.deepEqual(arms.old.worlds, { files: 3, bytes: 5196, kept: keepWorlds ? 'keepWorlds' : 'row FAIL' });
			assert.deepEqual(arms.new.worlds, keepWorlds ? { files: 3, bytes: 5196, kept: 'keepWorlds' } : { files: 3, bytes: 5196, dropped: 3 });
			assert.equal(existsSync(path.join(out, 'rooms/a/new', REGION)), keepWorlds);
			assert.ok(existsSync(path.join(out, 'rooms/a/old', REGION)));
			assert.equal(result.merged.new.summary.status, 'PASS', 'the merge reads the slimmed room the same');
			assert.equal(result.merged.old.summary.status, 'FAIL');
		} finally { await rm(out, { recursive: true, force: true }); }
	}
});

test('a Windows PC packs a room with the same excludes as a boat machine', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'room-batch-winpack-'));
	try {
		await mkdir(path.join(dir, 'src/r'), { recursive: true });
		await writeFile(path.join(dir, 'src/r/done.json'), JSON.stringify({ room: 'r', arms: {} }));
		const scripts = [];
		const pool = windowsPool({
			hosts: [{ host: 'pc-a', slots: 1, slotBase: 0 }], batchName: 'win-pack', bundle: { codeTar: '/tmp/c.tgz', helper: '/tmp/h.mjs', jars: {}, inputs: [] }, log: () => {},
			runUpload: async () => {},
			runDownload: async (host, remotePath, local) => { execFileSync('tar', ['-czf', local, '-C', path.join(dir, 'src'), 'r']); },
			runPs: async (host, script) => { scripts.push(script); return script.includes('ConvertTo-Json') ? JSON.stringify({ node: 'C:\\node.exe', excluded: '' }) : ''; },
		});
		const vm = await pool.create();
		await pool.prepare(vm);
		vm.outDir = 'C:/aa-runs/x/out';
		const done = await pool.fetch(vm, 'r', path.join(dir, 'rooms'));
		assert.equal(done.room, 'r');
		const pack = scripts.find(script => script.includes('-czf'));
		for (const item of PACK_EXCLUDES) assert.ok(pack.includes(`--exclude='${item}'`), `${item} excluded: ${pack}`);
		assert.ok(PACK_EXCLUDES.includes('.fabric'));
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('a stopped batch deletes its machines and reports unfinished rooms as stopped', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-stop-'));
	try {
		const controller = new AbortController();
		const deleted = [];
		const pool = {
			async create() { return { id: 'vm1' }; },
			async prepare() { return { code: '/c', out: '/o', jars: { new: '/j/new.jar', old: '/j/old.jar' }, inputs: {}, javaHome: '/jdk', template: '/t' }; },
			async start() { controller.abort(); },
			async poll() { return 'running'; },
			async alive() { return true; },
			async fetch() { throw new Error('never fetched'); },
			async keepAlive() {},
			async usage() { return { seconds: 1 }; },
			async destroy(vm) { deleted.push(vm.id); },
		};
		const rooms = parseCommands(`@a ${LINE}\n@b ${LINE}`, ['new', 'old']);
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 1, out, pollMs: 1, log: () => {}, signal: controller.signal });
		assert.deepEqual(deleted, ['vm1']);
		assert.deepEqual(result.outcomes.map(outcome => [outcome.room, outcome.lost, outcome.reason]), [['a', true, 'batch stopped'], ['b', true, 'batch stopped']]);
		assert.equal(result.merged.new.summary.status, 'INVALID');
		assert.equal(result.merged.new.summary.notStarted, 2);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a machine that cannot start its room is deleted at once and the room plays on a replacement', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-start-'));
	try {
		const events = [];
		let made = 0;
		const pool = {
			async create() { const vm = { id: `vm${++made}` }; events.push(`create ${vm.id}`); return vm; },
			async prepare() { return { code: '/c', out: '/o', jars: { new: '/j/new.jar', old: '/j/old.jar' }, inputs: {}, javaHome: '/jdk', template: '/t' }; },
			async start(vm) { if (vm.id === 'vm1') throw new Error('server not responding'); events.push(`start ${vm.id}`); },
			async poll() { return 'done'; },
			async alive() { return true; },
			async fetch(vm, roomName) {
				for (const arm of ['new', 'old']) await writeRoom(out, roomName, arm, [row(`spot-${roomName}`)]);
				return { seconds: 5, arms: { new: { exit: 0 }, old: { exit: 0 } }, machine: {} };
			},
			async keepAlive() {},
			async usage() { return { seconds: 1 }; },
			async destroy(vm) { events.push(`delete ${vm.id}`); },
		};
		const rooms = parseCommands(`@a ${LINE}`, ['new', 'old']);
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 1, out, pollMs: 1, retryMs: 1, log: () => {} });
		assert.deepEqual(events, ['create vm1', 'delete vm1', 'create vm2', 'start vm2', 'delete vm2']);
		assert.equal(result.outcomes[0].attempts, 2);
		assert.equal(result.merged.new.summary.status, 'PASS');
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('Windows PCs: the host list, one port range per arm from the slot base, slots spread over PCs, reserved ports and paths', () => {
	assert.deepEqual(parseWindowsHosts('pc-a:4:0, pc-b:5:4'), [{ host: 'pc-a', slots: 4, slotBase: 0 }, { host: 'pc-b', slots: 5, slotBase: 4 }]);
	assert.deepEqual(parseWindowsHosts('pc-a:2'), [{ host: 'pc-a', slots: 2, slotBase: 0 }]);
	for (const bad of ['', 'pc-a', 'pc-a:0:0', 'pc-a:x:0', 'pc a:1:0', 'pc-a:1:0:9', 'pc-a:1:0,pc-a:2:0']) assert.throws(() => parseWindowsHosts(bad), undefined, bad);
	assert.equal(slotPortBase(0, 0, 2), 28000);
	assert.equal(slotPortBase(0, 1, 2), 28200, 'the second room starts after both arms of the first');
	assert.equal(slotPortBase(4, 0, 2), 28400);
	assert.equal(slotPortBase(4, 2, 3), 29000);
	const hosts = [{ host: 'a', slots: 2 }, { host: 'b', slots: 1 }];
	const busy = new Set();
	const order = [];
	for (let free; (free = nextSlot(hosts, busy)); ) { busy.add(`${free.host}:${free.slot}`); order.push(`${free.host}:${free.slot}`); }
	assert.deepEqual(order, ['a:0', 'b:0', 'a:1']);
	busy.delete('b:0');
	assert.deepEqual(nextSlot(hosts, busy), { host: 'b', slot: 0 }, 'a freed slot is handed out again');
	const netsh = 'Protocol tcp Port Exclusion Ranges\r\n\r\nStart Port    End Port\r\n----------    --------\r\n      5357        5357\r\n     28385       28385\r\n     50000       50059     *\r\n\r\n* - Administered port exclusions.\r\n';
	assert.deepEqual(portClashes(netsh, 28000, 28399), [[28385, 28385]]);
	assert.deepEqual(portClashes(netsh, 28400, 29399), []);
	assert.deepEqual(portClashes(netsh, 50059, 50100), [[50000, 50059]]);
	assert.equal(windowsPath('C:/aa-runs/batches/b/w0/jobs/r.json'), 'C:\\aa-runs\\batches\\b\\w0\\jobs\\r.json');
	for (const badName of ['', '.', '..', '...', '.hidden', 'a..b', 'trail.', 'a/b', 'a\\b', 'bad name']) {
		assert.throws(() => windowsBatchDir('C:/aa-runs', badName), undefined, badName);
	}
	const dir1 = windowsBatchDir('C:/aa-runs', 'smoke-1');
	const dir2 = windowsBatchDir('C:/aa-runs', 'smoke-1');
	assert.match(dir1, /^C:\/aa-runs\/batches\/smoke-1-\d+-[0-9a-f]{8}$/);
	assert.notEqual(dir1, dir2, 'two concurrent batches with the same name get separate directories');
});

test('the room launch returns at once and leaves only the helper running, so ssh never waits out a room', { skip: process.platform === 'win32', timeout: 60_000 }, async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'room-batch-launch-'));
	try {
		const helper = path.join(dir, 'helper.mjs');
		// The helper plays its room until the test, back from the launch, says go. A launch that waited for the helper would
		// never get to say it, so the helper gives up after 20 s and leaves that answer.
		await writeFile(helper, `import { existsSync, renameSync, writeFileSync } from 'node:fs';
const job = process.argv[2], began = Date.now();
const timer = setInterval(() => {
	const go = existsSync(job + '.go');
	if (!go && Date.now() - began < 20_000) return;
	clearInterval(timer);
	writeFileSync(job + '.tmp', go ? 'yes' : 'the launch waited for the helper');
	renameSync(job + '.tmp', job + '.ran');
}, 20);\n`);
		await mkdir(path.join(dir, 'out', 'r'), { recursive: true });
		const script = launchScript({ outDir: path.join(dir, 'out', 'r'), code: dir, helper, jobFile: path.join(dir, 'job.json'), log: path.join(dir, 'job.log'), node: process.execPath });
		const { spawn } = await import('node:child_process');
		// Like boat ssh: the call ends only when every holder of the output pipe has closed it.
		const output = await new Promise((resolve, reject) => {
			const child = spawn('bash', ['-c', script], { stdio: ['ignore', 'pipe', 'pipe'] });
			let text = '';
			child.stdout.on('data', chunk => { text += chunk; });
			child.on('error', reject);
			child.stdout.on('end', () => resolve(text));
		});
		assert.equal(output.trim(), 'started');
		await writeFile(path.join(dir, 'job.json.go'), '');
		// The helper answers within 20 s even when it is never told to go; past that it is not running at all.
		let ran = null;
		const until = Date.now() + 30_000;
		while (ran === null && Date.now() < until) { ran = await readFile(path.join(dir, 'job.json.ran'), 'utf8').catch(() => null); if (ran === null) await new Promise(done => setTimeout(done, 25)); }
		assert.equal(ran, 'yes', 'the launch returned while the helper was still running');
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('a worker that finds the queue empty is released at once; a room lost after that goes to a replacement', async () => {
	const released = [], played = [];
	let made = 0;
	const outcomes = await runQueue({ rooms: ['a', 'b'].map(room), workers: [worker('w1'), worker('w2')],
		attempt: async (w, entry, tries) => {
			played.push(`${w.id}:${entry.room}`);
			await new Promise(done => setTimeout(done, w.id === 'w2' ? 20 : 1));
			return w.id === 'w2' && tries === 1 ? { lost: true, reason: 'machine gone' } : { lost: false, arms: {} };
		},
		release: async w => { released.push(w.id); },
		replace: async () => worker(`r${++made}`) });
	assert.ok(outcomes.every(outcome => !outcome.lost));
	assert.deepEqual(released.sort(), ['r1', 'w1']);
	assert.deepEqual(played, ['w1:a', 'w2:b', 'r1:b']);
});

const covered = relative => relative === '' || BUNDLE_PATHS.some(entry => relative === entry || relative.startsWith(`${entry}/`));

test('the batch bundle holds every file the live fixtures import and every repository file they name', () => {
	const quality = path.join(repoRoot, 'scripts/quality');
	const queue = readdirSync(quality).filter(name => /^test-.*-live\.mjs$|^watch-replay\.mjs$/.test(name)).map(name => path.join(quality, name));
	assert.ok(queue.length > 10);
	const seen = new Set(), missing = new Set(), bare = new Set();
	while (queue.length) {
		const file = queue.pop();
		if (seen.has(file)) continue;
		seen.add(file);
		const text = readFileSync(file, 'utf8');
		for (const match of text.matchAll(/(?:import|export)\s[^'"`;]*?from\s*['"]([^'"]+)['"]|import\(\s*['"]([^'"]+)['"]\s*\)|new URL\(\s*['"]([^'"]+)['"]\s*,\s*import\.meta\.url/g)) {
			const spec = match[1] ?? match[2] ?? match[3];
			if (spec.startsWith('node:')) continue;
			if (!spec.startsWith('.')) { bare.add(spec.split('/')[0]); continue; }
			const target = path.resolve(path.dirname(file), spec);
			const relative = path.relative(repoRoot, target).split(path.sep).join('/');
			// A path the repository lacks (a private evals/ file) was never in the code archive either.
			if (!covered(relative) && existsSync(target)) missing.add(`${relative} (imported by ${path.relative(repoRoot, file)})`);
			else if (/\.m?js$/.test(target) && existsSync(target)) queue.push(target);
		}
		// Files a fixture reads by repository path, such as a file under coordinator/test/fixtures.
		for (const match of text.matchAll(/['"`]((?:coordinator\/(?:test|test-support|fixtures)|src|docs|server-template|voice-addon|gradle)\/[\w./-]+)/g)) {
			if (!covered(match[1]) && existsSync(path.join(repoRoot, match[1]))) missing.add(`${match[1]} (named by ${path.relative(repoRoot, file)})`);
		}
	}
	assert.deepEqual([...missing], []);
	for (const name of bare) assert.ok(existsSync(path.join(repoRoot, 'coordinator/node_modules', name)), `${name} is imported but not in coordinator/node_modules`);
});

for (const zstd of [true, false]) test(`a ${zstd ? 'zstd' : 'gzip'} bundle unpacks on the machine side into code, helper, jars and inputs, and prepare checks the image`, { skip: process.platform === 'win32' || !existsSync(path.join(repoRoot, '.git')) || (zstd && !hasZstd()) }, async () => {
	const dir = await mkdtemp(path.join(bulkTempRoot, 'room-batch-bundle-'));
	try {
		await mkdir(path.join(dir, 'local'));
		for (const [name, text] of [['new.jar', 'new jar'], ['old.jar', 'old jar'], ['spots.json', '[]']]) await writeFile(path.join(dir, 'local', name), text);
		const work = path.join(dir, 'work');
		await mkdir(work);
		const bundle = await buildBundle({ root: repoRoot, ref: 'HEAD', jars: { new: path.join(dir, 'local/new.jar'), old: path.join(dir, 'local/old.jar') },
			inputs: [{ local: path.join(dir, 'local/spots.json'), name: '1-spots.json' }], helper: path.join(repoRoot, 'scripts/quality/lib/room-batch-remote.mjs'), work, zstd });
		assert.equal(bundle.unpack.split(' ')[0], zstd ? 'zstd' : 'gzip');
		const home = path.join(dir, 'home'), bin = path.join(dir, 'bin');
		await mkdir(path.join(home, 'rooms/jdk/bin'), { recursive: true });
		await mkdir(path.join(home, 'rooms/template-26.3'), { recursive: true });
		await mkdir(bin);
		await writeFile(path.join(home, 'rooms/jdk/bin/java'), '#!/bin/sh\n', { mode: 0o755 });
		await writeFile(path.join(bin, 'eatmydata'), '#!/bin/sh\nexec "$@"\n', { mode: 0o755 });
		const run = (env) => spawnSync('bash', ['-c', `(\n${prepareScript({ unpack: bundle.unpack })}\n)`], { input: readFileSync(bundle.file), encoding: 'utf8', env: { ...process.env, HOME: home, PATH: `${bin}:${process.env.PATH}`, ...env } });
		const noTemplate = run();
		assert.notEqual(noTemplate.status, 0);
		assert.match(noTemplate.stdout, /no server template/);
		await writeFile(path.join(home, 'rooms/template-26.3/server.jar'), 'jar');
		const ok = run();
		assert.equal(ok.status, 0, ok.stdout + ok.stderr);
		assert.match(ok.stdout, new RegExp(`^HOME=${home}$`, 'm'));
		assert.match(ok.stdout, /^STEPS=\d+\.\d,\d+\.\d$/m, 'prepare reports where its seconds went');
		const batch = path.join(home, 'batch');
		assert.equal(readFileSync(path.join(batch, 'jars/old.jar'), 'utf8'), 'old jar');
		assert.equal(readFileSync(path.join(batch, 'inputs/1-spots.json'), 'utf8'), '[]');
		assert.ok(existsSync(path.join(batch, 'room-batch-remote.mjs')));
		assert.ok(existsSync(path.join(batch, 'code/scripts/quality/test-build-live.mjs')));
		assert.ok(existsSync(path.join(batch, 'code/coordinator/src/dynamic-main.mjs')));
		assert.ok(existsSync(path.join(batch, 'code/coordinator/node_modules/acorn/package.json')));
		assert.ok(!existsSync(path.join(batch, 'code/src')), 'the Java sources stay home');
		assert.ok(!existsSync(path.join(batch, 'code/.room-batch')));
		for (const name of ['jobs', 'out']) assert.ok(existsSync(path.join(batch, name)));
		assert.deepEqual(bundle.jars, ['new', 'old']);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('the long poll says RUNNING while a room plays, the room folder as soon as done.json appears, and no output is no answer', { skip: process.platform === 'win32' }, async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'room-batch-wait-'));
	try {
		await mkdir(path.join(dir, 'out/r/new'), { recursive: true });
		await writeFile(path.join(dir, 'out/r/new/result.json'), '[]');
		await writeFile(path.join(dir, 'out/r/new/secret.txt'), 'rcon');
		for (const file of ['server/.fabric/processedMods/fabric-api.jar', 'server/libraries/a.jar', 'server/mods/m.jar', 'server/versions/v.jar', 'server/server.jar',
			'server/logs/latest.log', 'server/arena-watch/a-danger.jsonl', 'server/world/level.dat', 'server/server.properties']) {
			await mkdir(path.dirname(path.join(dir, 'out/r/new', file)), { recursive: true });
			await writeFile(path.join(dir, 'out/r/new', file), 'x');
		}
		// Stands in for the machine's sleep: notes each pause it is asked for, and the room ends during the third.
		const pauses = path.join(dir, 'pauses'), end = path.join(dir, 'out/r/done.json');
		const sleep = `sleep() { echo "$1" >> '${pauses}'; case $(wc -l < '${pauses}') in 1|2) ;; 3) echo '{"seconds":3}' > '${end}';; *) command sleep "$1";; esac; }\n`;
		const waitFor = (seconds) => new Promise((resolve, reject) => {
			const child = spawn('bash', ['-c', sleep + waitAndPackScript({ outDir: path.join(dir, 'out'), room: 'r', seconds })], { stdio: ['ignore', 'pipe', 'inherit'] });
			const chunks = [];
			child.stdout.on('data', chunk => chunks.push(chunk));
			child.on('error', reject);
			child.on('close', code => resolve({ code, data: Buffer.concat(chunks) }));
		});
		const idle = await waitFor(0);
		assert.equal(idle.code, 0);
		assert.equal(readWait('vm1', idle.data), 'running');
		assert.throws(() => readWait('vm1', Buffer.alloc(0)), /no answer from vm1/);
		assert.throws(() => readWait('vm1', Buffer.from('ssh: connection closed')), /no answer from vm1: ssh: connection closed/);
		const done = await waitFor(30);
		assert.equal(done.code, 0);
		assert.ok(Buffer.isBuffer(readWait('vm1', done.data)));
		const asked = readFileSync(pauses, 'utf8').trim().split('\n').map(Number);
		assert.equal(asked.length, 3, 'the end was seen at the first look after it');
		assert.ok(asked.every((seconds) => seconds <= 0.5), `pauses between looks: ${asked.join(', ')} s`);
		await mkdir(path.join(dir, 'back'));
		const untar = spawnSync('tar', ['-xz', '-C', path.join(dir, 'back')], { input: done.data });
		assert.equal(untar.status, 0);
		assert.equal(readFileSync(path.join(dir, 'back/r/done.json'), 'utf8').trim(), '{"seconds":3}');
		assert.ok(existsSync(path.join(dir, 'back/r/new/result.json')));
		assert.ok(!existsSync(path.join(dir, 'back/r/new/secret.txt')), 'the RCON secret stays on the machine');
		for (const gone of ['server/.fabric', 'server/libraries', 'server/mods', 'server/versions', 'server/server.jar']) assert.ok(!existsSync(path.join(dir, 'back/r/new', gone)), `${gone} stays on the machine`);
		for (const kept of ['server/logs/latest.log', 'server/arena-watch/a-danger.jsonl', 'server/world/level.dat', 'server/server.properties']) assert.ok(existsSync(path.join(dir, 'back/r/new', kept)), `${kept} comes home`);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('the room launch writes its job file in the same call', { skip: process.platform === 'win32' }, async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'room-batch-job-'));
	try {
		const helper = path.join(dir, 'helper.mjs');
		await writeFile(helper, `import { readFileSync, renameSync, writeFileSync } from 'node:fs'; writeFileSync(process.argv[2] + '.part', JSON.parse(readFileSync(process.argv[2], 'utf8')).room); renameSync(process.argv[2] + '.part', process.argv[2] + '.seen');\n`);
		const job = { room: "it's", lines: [{ args: ['$OUT', 'a "quoted" word'] }] };
		const jobFile = path.join(dir, 'jobs', 'r.json');
		const script = launchScript({ outDir: path.join(dir, 'out', 'r'), code: dir, helper, jobFile, log: path.join(dir, 'job.log'), node: process.execPath, job });
		assert.equal(spawnSync('bash', ['-c', script], { encoding: 'utf8' }).stdout.trim(), 'started');
		assert.deepEqual(JSON.parse(readFileSync(jobFile, 'utf8')), job);
		const deadline = Date.now() + 10_000;
		while (Date.now() < deadline && !existsSync(`${jobFile}.seen`)) await new Promise(done => setTimeout(done, 100));
		assert.equal(readFileSync(`${jobFile}.seen`, 'utf8'), "it's");
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('a poll that fails on a live machine is retried after a pause, and a stop cuts a running poll short', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-retry-'));
	try {
		const polls = [];
		let failures = 1;
		const pool = {
			async create() { return { id: 'vm1' }; },
			async prepare() { return { code: '/c', out: '/o', jars: { new: '/j/new.jar', old: '/j/old.jar' }, inputs: {}, javaHome: '/jdk', template: '/t' }; },
			async start() {},
			async poll(vm, roomName, options) { polls.push({ at: Date.now(), signal: options?.signal ?? null }); if (failures-- > 0) throw new Error('ssh dropped'); return 'done'; },
			async alive() { return true; },
			async fetch(vm, roomName) {
				for (const arm of ['new', 'old']) await writeRoom(out, roomName, arm, [row(`spot-${roomName}`)]);
				return { seconds: 5, arms: { new: { exit: 0 }, old: { exit: 0 } }, machine: {} };
			},
			async keepAlive() {},
			async usage() { return { seconds: 1 }; },
			async destroy() {},
		};
		const controller = new AbortController();
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms: parseCommands(`@a ${LINE}`, ['new', 'old']), arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 1, out, retryMs: 200, log: () => {}, signal: controller.signal });
		assert.equal(polls.length, 2);
		assert.ok(polls[1].at - polls[0].at >= 190, 'the failed poll was retried at once');
		assert.equal(polls[0].signal, controller.signal, 'the poll gets the batch signal so a stop can cut it short');

		const stopOut = await mkdtemp(path.join(os.tmpdir(), 'room-batch-retry-stop-'));
		try {
			const stopper = new AbortController();
			const stopping = { ...pool, poll: (vm, roomName, { signal }) => new Promise((resolve, reject) => { signal.addEventListener('abort', () => reject(new Error('stopped'))); setTimeout(() => stopper.abort(), 20); }) };
			const began = Date.now();
			const stopped = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms: parseCommands(`@a ${LINE}`, ['new', 'old']), arms: [{ name: 'new' }, { name: 'old' }], pool: stopping, vms: 1, out: stopOut, log: () => {}, signal: stopper.signal });
			assert.equal(stopped.outcomes[0].reason, 'batch stopped');
			assert.ok(Date.now() - began < 2000);
		} finally { await rm(stopOut, { recursive: true, force: true }); }
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a full disk is told from a broken copy by what tar says', () => {
	for (const [said, full] of [['tar: server/world: Cannot mkdir: No space left on device', true], ['tar: big: Wrote only 8704 of 10240 bytes', true], ['gzip: stdin: unexpected end of file', false]]) assert.equal(diskFull(tarError(2, said)), full, said);
	assert.ok(diskFull(Object.assign(new Error('write failed'), { code: 'ENOSPC' })));
});

test('a full disk here holds the finished room on its machine until there is space, and costs neither', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-full-'));
	try {
		const play = async (full, options = {}) => {
			const starts = [], destroyed = [], lines = [];
			let copies = 0, made = 0;
			const dir = path.join(out, `${full}-${options.diskFullWaitMs ?? 'default'}`), pool = {
				async create() { return { id: `vm${++made}` }; },
				async prepare() { return { code: '/c', out: '/o', jars: { new: '/j/new.jar', old: '/j/old.jar' }, inputs: {}, javaHome: '/jdk', template: '/t' }; },
				async start(vm, job) { starts.push(`${job.room} on ${vm.id}`); },
				async poll() { return 'done'; },
				async alive() { return true; },
				async fetch(vm, roomName) {
					if (++copies <= full) throw copies % 2 ? new Error('tar exited 2: No space left on device') : Object.assign(new Error('write failed'), { code: 'ENOSPC' });
					for (const arm of ['new', 'old']) await writeRoom(dir, roomName, arm, [row(`spot-${roomName}`)]);
					return { seconds: 5, arms: { new: { exit: 0 }, old: { exit: 0 } }, machine: {} };
				},
				async keepAlive() {},
				async usage() { return { seconds: 1 }; },
				async destroy(vm) { destroyed.push(vm.id); },
			};
			const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms: parseCommands(`@a ${LINE}\n@b ${LINE}`, ['new', 'old']), arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 1, out: dir, retryMs: 5, log: line => lines.push(line), ...options });
			return { result, starts, copies, made, lines };
		};
		const waited = await play(3);
		assert.deepEqual(waited.starts, ['a on vm1', 'b on vm1'], 'no room is played twice, and the machine stays in the batch');
		assert.deepEqual([waited.copies, waited.made, waited.result.outcomes.filter(room => room.lost).length], [5, 1, 0]);
		assert.equal(waited.lines.filter(line => /disk here is full: room a waits on vm1/.test(line)).length, 3);
		// Never for ever: after the wait the room is lost as before, and says why.
		const gaveUp = await play(Infinity, { diskFullWaitMs: 20, replacements: 0 });
		assert.ok(gaveUp.result.outcomes.every(room => room.lost));
		assert.match(gaveUp.result.outcomes[0].reason, /copy failed: .*(No space left|write failed)|no other machine left/);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('the merge ignores rows a lost room left behind, calls a killed arm invalid and counts planned rows per arm', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-guard-'));
	try {
		const rooms = parseCommands(`@a BUILD_ONLY=a ${LINE}\n@b:new BUILD_ONLY= ${LINE}\n@b:old BUILD_ONLY=x,y ${LINE}\n@c ${LINE}`, ['new', 'old']);
		await writeRoom(out, 'a', 'new', [row('spot-a')]);
		await writeRoom(out, 'a', 'old', [row('spot-a')]);
		await writeRoom(out, 'b', 'old', [row('spot-x'), row('spot-y')]);
		await writeRoom(out, 'c', 'new', [row('spot-c')]);
		await writeRoom(out, 'c', 'old', [row('spot-c')]);
		const outcomes = [
			{ room: 'a', lost: false, worker: 'vm1', attempts: 1, arms: { new: { exit: 0, seconds: 9 }, old: { exit: 0, seconds: 9 } } },
			{ room: 'b', lost: true, reason: 'copy failed: tar exited 2', attempts: 2 },
			{ room: 'c', lost: false, worker: 'vm2', attempts: 1, arms: { new: { exit: null, signal: 'SIGKILL', timedOut: true, seconds: 2400 }, old: { exit: 0, seconds: 50 } } },
		];
		const merged = await mergeArms({ out, rooms, arms: ['new', 'old'], outcomes });
		assert.equal(merged.old.summary.planned, 4, 'arm old selects two rows in room b');
		assert.equal(merged.old.summary.notStarted, 2, 'the rows a lost room left on disk are not counted');
		assert.equal(merged.old.summary.status, 'INVALID');
		assert.equal(merged.new.summary.invalid, 2, 'the row of an arm the room timeout killed, and the lost room\'s own row, are invalid');
		assert.match(merged.new.rows.find(item => item.room === 'c').integrity.join(), /arm killed \(room timeout\)/);
		assert.equal(merged.new.summary.status, 'INVALID');
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a delete that fails is tried again when the batch ends, and a failed liveness lookup keeps the grace period', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-delete-'));
	try {
		const deletes = [];
		let polls = 0;
		const pool = {
			async create() { return { id: 'vm1' }; },
			async prepare() { return { code: '/c', out: '/o', jars: { new: '/j/new.jar', old: '/j/old.jar' }, inputs: {}, javaHome: '/jdk', template: '/t' }; },
			async start() {},
			async poll() { if (++polls === 1) throw new Error('ssh hiccup'); return 'done'; },
			async alive() { throw new Error('boat api hiccup'); },
			async fetch(vm, roomName) { for (const arm of ['new', 'old']) await writeRoom(out, roomName, arm, [row(`spot-${roomName}`)]); return { seconds: 5, arms: { new: { exit: 0 }, old: { exit: 0 } }, machine: {} }; },
			async keepAlive() {},
			async usage() { return { seconds: 1 }; },
			async destroy(vm) { deletes.push(vm.id); if (deletes.length === 1) throw new Error('boat busy'); },
		};
		const rooms = parseCommands(`@a ${LINE}`, ['new', 'old']);
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 1, out, pollMs: 1, retryMs: 1, log: () => {} });
		assert.equal(result.outcomes[0].lost, false, 'one failed poll and one failed lookup do not lose the room');
		assert.deepEqual(deletes, ['vm1', 'vm1']);
		assert.equal(result.machines[0].destroyed, true);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a machine that cannot set up the server template leaves the batch and its room is played on another one', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-template-'));
	try {
		let made = 0;
		const played = [], lines = [];
		const pool = {
			async create() { return { id: `vm${++made}` }; },
			async prepare() { return { code: '/c', out: '/o', jars: { new: '/j/new.jar', old: '/j/old.jar' }, inputs: {}, javaHome: '/jdk', template: '/t' }; },
			async start() {},
			async poll() { return 'done'; },
			async alive() { return true; },
			async fetch(vm, roomName) {
				played.push(`${vm.id}:${roomName}`);
				const reason = 'server template with lithium-fabric-0.2+mc26.3.jar: ENOSPC: no space left on device';
				if (vm.id === 'vm1') return { room: roomName, error: reason, seconds: 0, arms: { new: { exit: null, error: reason }, old: { exit: null, error: reason } }, machine: {} };
				for (const arm of ['new', 'old']) await writeRoom(out, roomName, arm, [row(`spot-${roomName}`)]);
				return { seconds: 5, arms: { new: { exit: 0 }, old: { exit: 0 } }, machine: {} };
			},
			async keepAlive() {},
			async usage() { return { seconds: 1 }; },
			async destroy() {},
		};
		const rooms = parseCommands(`@a ${LINE}\n@b ${LINE}\n@c ${LINE}`, ['new', 'old']);
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 2, out, pollMs: 1, log: line => lines.push(line) });
		assert.equal(played.filter(entry => entry.startsWith('vm1:')).length, 1, 'the broken machine plays no second room');
		assert.deepEqual(result.outcomes.map(outcome => outcome.lost), [false, false, false], 'every room is played on a working machine');
		assert.ok(lines.some(line => /could not start on vm1: .*ENOSPC/.test(line)), 'the reason is in the log');
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a fetched room replaces an earlier attempt only once its copy unpacks, and a failed copy leaves nothing', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'room-batch-stage-'));
	try {
		const { execFileSync } = await import('node:child_process');
		const src = path.join(dir, 'src');
		await mkdir(path.join(src, 'r', 'new'), { recursive: true });
		await writeFile(path.join(src, 'r', 'done.json'), JSON.stringify({ room: 'r', arms: { new: { exit: 0 } } }));
		await writeFile(path.join(src, 'r', 'new', 'result.json'), '[]');
		const archive = path.join(dir, 'r.tgz');
		execFileSync('tar', ['-czf', archive, '-C', src, 'r']);
		const roomsDir = path.join(dir, 'rooms');
		await mkdir(path.join(roomsDir, 'r', 'old'), { recursive: true });
		await writeFile(path.join(roomsDir, 'r', 'old', 'result.json'), '[{"pass":true}]');
		await assert.rejects(stageRoom({ roomsDir, room: 'r', download: async () => { throw new Error('copy failed'); } }), /copy failed/);
		assert.equal(await readFile(path.join(roomsDir, 'r', 'old', 'result.json'), 'utf8'), '[{"pass":true}]', 'a failed copy changes nothing');
		const done = await stageRoom({ roomsDir, room: 'r', download: async local => { const { copyFile } = await import('node:fs/promises'); await copyFile(archive, local); } });
		assert.equal(done.room, 'r');
		assert.deepEqual((await readdir(roomsDir)).sort(), ['r'], 'no staging folder is left');
		assert.deepEqual((await readdir(path.join(roomsDir, 'r'))).sort(), ['done.json', 'new'], 'the earlier attempt\'s files are gone');
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('room-image waits for an in-flight machine creation and deletes it when cancelled', { skip: process.platform === 'win32' }, async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'room-image-cancel-'));
	try {
		const tpl = path.join(dir, 'tpl'), logFile = path.join(dir, 'boat.log'), fakeBoat = path.join(dir, 'fake-boat.mjs');
		await mkdir(tpl, { recursive: true });
		await writeFile(path.join(tpl, 'server.jar'), 'stub');
		await writeFile(fakeBoat, `#!/usr/bin/env node
import { appendFileSync } from 'node:fs';
const args = process.argv.slice(2);
appendFileSync(${JSON.stringify(logFile)}, JSON.stringify(args) + '\\n');
if (args.includes('new')) {
	process.stdout.write(JSON.stringify({ event: 'ready', id: 'bx_cancel_test' }) + '\\n');
	setTimeout(() => process.exit(0), 300);
} else {
	process.exit(0);
}
`, { mode: 0o755 });
		const { spawn } = await import('node:child_process');
		const script = fileURLToPath(new URL('../../scripts/quality/room-image.mjs', import.meta.url));
		const child = spawn(process.execPath, [script, '--template', tpl, '--snapshot', 'cancel-snap'], {
			env: { ...process.env, BOAT_BIN: fakeBoat },
			stdio: ['ignore', 'pipe', 'pipe'],
		});
		const deadline = Date.now() + 5000;
		while (Date.now() < deadline) {
			const calls = await readFile(logFile, 'utf8').catch(() => '');
			if (calls.includes('"new"')) break;
			await new Promise(done => setTimeout(done, 25));
		}
		child.kill('SIGTERM');
		const exitCode = await new Promise((resolve, reject) => {
			child.on('error', reject);
			child.on('close', code => resolve(code));
		});
		assert.equal(exitCode, 130);
		const calls = (await readFile(logFile, 'utf8')).trim().split('\n').map(line => JSON.parse(line));
		assert.ok(calls.some(args => args.includes('new')), 'machine creation started');
		assert.ok(calls.some(args => args.includes('delete') && args.includes('bx_cancel_test')), 'created machine was deleted before exit');
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('mergeArms marks an arm INVALID when a room summary is missing, corrupt, or INVALID with planned 0', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-invalid-summary-'));
	try {
		const rooms = parseCommands(`@a ${LINE}\n@b ${LINE}`, ['new']);
		await writeRoom(out, 'a', 'new', [row('spot-a')]);
		const dirB = path.join(out, 'rooms', 'b', 'new');
		await mkdir(dirB, { recursive: true });
		await writeFile(path.join(dirB, 'result.json'), JSON.stringify([row('spot-b')]));
		const outcomes = [
			{ room: 'a', lost: false, worker: 'vm1', attempts: 1, arms: { new: { exit: 0, seconds: 5 } } },
			{ room: 'b', lost: false, worker: 'vm1', attempts: 1, arms: { new: { exit: 1, seconds: 5 } } },
		];
		const missingSummary = await mergeArms({ out, rooms, arms: ['new'], outcomes });
		assert.equal(missingSummary.new.summary.status, 'INVALID', 'missing room summary must never read as PASS');
		await writeFile(path.join(dirB, 'result.json'), '[]');
		await writeFile(path.join(dirB, 'result-summary.json'), JSON.stringify({ status: 'INVALID', planned: 0 }));
		const zeroPlanned = await mergeArms({ out, rooms, arms: ['new'], outcomes });
		assert.equal(zeroPlanned.new.summary.status, 'INVALID', 'an INVALID planned:0 room summary must stay INVALID');
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('cancelling a batch while machines are preparing deletes them at once without waiting for prepare', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-cancel-prep-'));
	try {
		const controller = new AbortController();
		const deleted = [];
		const pool = {
			async create() { return { id: 'vm-prep' }; },
			async prepare() {
				setTimeout(() => controller.abort(), 10);
				return new Promise(() => {});
			},
			async start() { throw new Error('should not start'); },
			async poll() { return 'running'; },
			async alive() { return true; },
			async fetch() { throw new Error('should not fetch'); },
			async keepAlive() {},
			async usage() { return { seconds: 1 }; },
			async destroy(vm) { deleted.push(vm.id); },
		};
		const rooms = parseCommands(`@a ${LINE}`, ['new']);
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }], pool, vms: 1, out, pollMs: 1, log: () => {}, signal: controller.signal });
		assert.deepEqual(deleted, ['vm-prep']);
		assert.equal(result.machines[0].destroyed, true);
		assert.deepEqual(result.outcomes.map(outcome => [outcome.room, outcome.lost, outcome.reason]), [['a', true, 'batch stopped']]);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('windowsPool isolates worker cleanup markers, propagates SSH errors in alive, retries batch cleanup, and serializes replacement prepare', async () => {
	const scripts = [];
	let batchDeletes = 0, releaseDelete = null;
	const pool = windowsPool({
		hosts: [{ host: 'pc-a', slots: 2, slotBase: 0 }],
		batchName: 'win-test',
		bundle: { codeTar: '/tmp/c.tgz', helper: '/tmp/h.mjs', jars: { new: '/tmp/n.jar' }, inputs: [] },
		log: () => {},
		runUpload: async () => {},
		runDownload: async () => {},
		runPs: async (host, script) => {
			scripts.push(script);
			if (script === `'ok'`) throw new Error('ssh timeout');
			if (script.includes('ConvertTo-Json')) return JSON.stringify({ node: 'C:\\node.exe', excluded: '' });
			if (script.includes('refusing to delete outside batches root')) {
				batchDeletes++;
				if (batchDeletes === 1) throw new Error('busy lock');
				if (batchDeletes === 2) await new Promise(resolve => { releaseDelete = resolve; });
			}
			return '';
		},
	});
	const vm1 = await pool.create();
	await pool.prepare(vm1);
	await assert.rejects(() => pool.alive(vm1), /ssh timeout/);
	// First destroy fails on shared batch cleanup; retry must attempt shared batch cleanup again without underflowing workers.
	await assert.rejects(() => pool.destroy(vm1), /busy lock/);
	assert.equal(batchDeletes, 1);
	// Worker cleanup script uses trailing path separators so w0/ never matches w00/.
	const workerCleanup = scripts.find(s => s.includes('$mark ='));
	assert.match(workerCleanup, /\/w0\/', '.*\\w0\\'/);
	// Second destroy enters deferred batch cleanup; a concurrent replacement prepare must wait until it finishes.
	const retryDestroy = pool.destroy(vm1);
	while (!releaseDelete) await new Promise(done => setImmediate(done));
	const vm2 = await pool.create();
	let prepDone = false;
	const prepPromise = pool.prepare(vm2).then(() => { prepDone = true; });
	await new Promise(done => setTimeout(done, 20));
	assert.equal(prepDone, false, 'replacement prepare must wait for in-flight shared cleanup');
	releaseDelete();
	await Promise.all([retryDestroy, prepPromise]);
	assert.equal(batchDeletes, 2);
	assert.equal(prepDone, true);
});

test('windowsPool deletes its own stale batch folder before a re-prepare claims it again', async () => {
	const scripts = [];
	let uploads = 0;
	const pool = windowsPool({
		hosts: [{ host: 'pc-a', slots: 1, slotBase: 0 }],
		batchName: 'win-stale',
		bundle: { codeTar: '/tmp/c.tgz', helper: '/tmp/h.mjs', jars: { new: '/tmp/n.jar' }, inputs: [] },
		log: () => {},
		runUpload: async () => { if (++uploads === 1) throw new Error('scp failed'); },
		runDownload: async () => {},
		runPs: async (host, script) => {
			scripts.push(script.includes('ConvertTo-Json') ? 'claim' : script.includes('refusing to delete outside batches root') ? 'clean' : 'other');
			return script.includes('ConvertTo-Json') ? JSON.stringify({ node: 'C:\\node.exe', excluded: '' }) : '';
		},
	});
	const vm = await pool.create();
	// The upload fails after the batch folder was claimed: the folder is left behind.
	await assert.rejects(() => pool.prepare(vm), /scp failed/);
	assert.deepEqual(scripts, ['claim']);
	await pool.prepare(vm);
	assert.deepEqual(scripts.slice(0, 3), ['claim', 'clean', 'claim'], 'the stale folder is deleted before it is claimed again');
});

test('a row that ran safely but missed its bar counts and reads as a fail, as the scorer scores it', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-bar-'));
	try {
		const rooms = parseCommands(`@slow ${LINE}\n@bad ${LINE}`, ['new']);
		await writeRoom(out, 'slow', 'new', [row('spot-slow', { bar: false })]);
		await writeRoom(out, 'bad', 'new', [row('spot-bad', { measurementStatus: 'INVALID' })]);
		const outcomes = ['slow', 'bad'].map(name => ({ room: name, lost: false, worker: 'vm1', attempts: 1, arms: { new: { exit: 0, seconds: 5 } } }));
		const merged = await mergeArms({ out, rooms, arms: ['new'], outcomes });
		const totals = armTotals(merged.new);
		assert.equal(totals.pass, 0, 'neither row met acceptance');
		assert.equal(totals.fail, 1);
		assert.equal(totals.invalid, 1);
		const text = formatSummary({ batch: { name: 'b', code: 'abc12345' }, merged, arms: ['new'], wallSeconds: 10, vms: 1, rooms });
		assert.match(text, /^slow: fail /m);
		assert.match(text, /^bad: INVALID /m);
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('windowsPool refuses arm names that differ only in case', () => {
	assert.throws(() => fakeWindows({ jars: { A: '/tmp/a.jar', a: '/tmp/b.jar' } }), /differ in more than case/);
});

test('windowsPool refuses a port range another batch on the PC holds, and deletes the folder it claimed', async () => {
	const scripts = [];
	const pool = fakeWindows({ scripts, claim: async script => {
		assert.match(script, /ports\.json/, 'the claim records its port range');
		return JSON.stringify({ overlap: ['other-batch-1'], node: 'C:\\node.exe', excluded: '' });
	} });
	const vm = await pool.create();
	await assert.rejects(() => pool.prepare(vm), /may be in use by another batch \(other-batch-1/);
	await pool.destroy(vm);
	assert.deepEqual(scripts, ['claim', 'other', 'clean'], 'the worker sweep, then its own claimed folder is deleted');
});

test('windowsPool cleanup after Ctrl-C waits for an in-flight prepare, which stops before uploading', async () => {
	const scripts = [], uploads = [];
	let answer;
	const pool = fakeWindows({ scripts, uploads, claim: () => new Promise(resolve => { answer = resolve; }) });
	const controller = new AbortController();
	const vm = await pool.create();
	const prep = pool.prepare(vm, { signal: controller.signal });
	prep.catch(() => {});
	while (!answer) await new Promise(done => setImmediate(done));
	controller.abort();
	let destroyed = false;
	const destroy = pool.destroy(vm).then(() => { destroyed = true; });
	await new Promise(done => setTimeout(done, 20));
	assert.equal(destroyed, false, 'cleanup waits while the first ssh answer is still out');
	answer(JSON.stringify({ node: 'C:\\node.exe', excluded: '' }));
	await destroy;
	await assert.rejects(prep, /batch stopped/);
	assert.deepEqual(uploads, [], 'nothing is uploaded after the stop');
	assert.deepEqual(scripts, ['claim', 'other', 'clean'], 'the folder the late claim made is deleted');
});

test('windowsPool deletes a batch folder whose claim made it but never answered', async () => {
	const scripts = [];
	const pool = fakeWindows({ scripts, claim: async () => { throw new Error('ssh connection closed'); } });
	const vm = await pool.create();
	await assert.rejects(() => pool.prepare(vm), /ssh connection closed/);
	await pool.destroy(vm);
	assert.deepEqual(scripts, ['claim', 'other', 'clean'], 'the folder the claim may have made is deleted');
});

});

// Mock time outside the concurrent suite. Only advance it once the runner reaches the step under test.
async function diskRetry(t, overrides, options = {}) {
	t.mock.timers.enable({ apis: ['Date', 'setTimeout'], now: 100 });
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-retry-disk-'));
	t.after(() => rm(out, { recursive: true, force: true }));
	const waiting = Promise.withResolvers(), stop = new AbortController();
	const pool = {
		async create() { return { id: 'vm1' }; },
		async prepare() { return { out: '/o', jars: { new: '/j.jar' } }; },
		async start() {}, async poll() { return 'done'; }, async usage() { return {}; }, async destroy() {},
		...overrides,
	};
	const result = runBatch({ batch: { name: 't', code: 'abc12345' }, rooms: parseCommands(`@a ${LINE}`, ['new']), arms: [{ name: 'new' }],
		pool, vms: 1, replacements: 0, out, retryMs: 10, keepAliveMs: 5, diskFullWaitMs: 50, signal: stop.signal,
		log: line => { if (line.includes('disk here is full')) waiting.resolve(); }, ...options });
	return { waiting: waiting.promise, result, stop, out };
}

for (const phase of ['wait', 'renewal']) for (const cause of ['stop', 'cutoff', 'timeout']) {
	test(`a full disk: ${cause} during the ${phase} prevents a new copy`, async t => {
		const calls = [], renewing = Promise.withResolvers(), finish = Promise.withResolvers();
		let cutoff = cause === 'cutoff' && phase === 'wait' ? 120 : null;
		const { waiting, result, stop } = await diskRetry(t, {
			closesAt: () => cutoff,
			async fetch() { calls.push('copy'); throw new Error('No space left on device'); },
			async keepAlive(vm, { signal }) { calls.push('renew'); renewing.resolve(signal); await finish.promise; },
		}, { retryMs: phase === 'wait' ? 500 : 10 });
		await waiting;
		if (phase === 'renewal') {
			t.mock.timers.tick(10);
			await renewing.promise;
		}
		if (cause === 'stop') stop.abort();
		else if (cause === 'cutoff' && phase === 'renewal') cutoff = Date.now(); // Moved while renewing.
		else t.mock.timers.tick((cutoff ?? 150) - Date.now());
		if (phase === 'renewal' && cause === 'cutoff') finish.resolve();
		const { outcomes } = await result;
		if (phase === 'renewal' && cause !== 'cutoff') {
			assert.ok((await renewing.promise).aborted);
			finish.reject(new Error('late renewal failure'));
		}
		assert.equal(outcomes[0].lost, true);
		if (cause === 'stop') assert.equal(outcomes[0].reason, 'batch stopped');
		assert.deepEqual(calls, phase === 'wait' ? ['copy'] : ['copy', 'renew']);
		assert.equal(getEventListeners(stop.signal, 'abort').length, 0);
	});
}

test('a full disk: the Windows retry stops a slow download at the cutoff and removes staging', async t => {
	const copying = Promise.withResolvers(), packs = [];
	let downloads = 0;
	const windows = windowsPool({
		hosts: [{ host: 'pc-a', slots: 1, slotBase: 0 }], batchName: 'retry', bundle: { jars: {} },
		runPs: async (host, script, { signal }) => { packs.push(signal); },
		runDownload: async (host, remote, local, { signal }) => {
			if (++downloads === 1) throw new Error('No space left on device');
			copying.resolve(signal);
			await once(signal, 'abort');
			throw new Error('download interrupted');
		},
	});
	const { waiting, result, out } = await diskRetry(t, { fetch: windows.fetch, keepAlive: windows.keepAlive, closesAt: () => 130 });
	await waiting;
	t.mock.timers.tick(10);
	const signal = await copying.promise;
	assert.equal(packs[0], undefined, 'the first copy has its ordinary timeout');
	assert.equal(packs[1], signal);
	assert.equal(signal.aborted, false);
	t.mock.timers.tick(20);
	assert.equal(signal.aborted, true);
	assert.equal((await result).outcomes[0].lost, true);
	assert.equal(downloads, 2);
	assert.deepEqual(await readdir(path.join(out, 'rooms')), []);
});

for (const cause of ['stop', 'timeout']) test(`a full disk: a ${cause} during retry cleanup still counts the published room`, async t => {
	let copies = 0;
	const cleaning = Promise.withResolvers(), finish = Promise.withResolvers();
	const { waiting, result, stop, out } = await diskRetry(t, {
		async fetch(vm, name, dir, { signal } = {}) {
			if (++copies === 1) throw new Error('No space left on device');
			await writeRoom(out, name, 'new', [row('spot-a')]);
			try { return { seconds: 5, arms: { new: { exit: 0 } } }; }
			finally { cleaning.resolve(signal); await finish.promise; }
		},
	}, { keepAliveMs: 100 });
	await waiting;
	t.mock.timers.tick(10);
	const signal = await cleaning.promise;
	if (cause === 'stop') stop.abort();
	else t.mock.timers.tick(40);
	finish.resolve();
	const { outcomes, merged } = await result;
	assert.ok(signal.aborted);
	assert.equal(outcomes[0].lost, false);
	assert.equal(armTotals(merged.new).pass, 1);
	assert.equal(copies, 2);
});

test('a full disk: an unrelated error on the next copy ends the wait and clears its timer', async t => {
	const copies = [];
	const { waiting, result, stop } = await diskRetry(t, {
		async fetch(vm, name, dir, { signal } = {}) {
			copies.push(signal);
			throw new Error(copies.length === 1 ? 'No space left on device' : 'corrupt archive');
		},
		async keepAlive() { throw new Error('temporary failure'); },
	});
	await waiting;
	t.mock.timers.tick(10);
	assert.equal((await result).outcomes[0].lost, true);
	t.mock.timers.tick(100);
	assert.equal(copies.length, 2);
	assert.equal(copies[1].aborted, false, 'the old deadline cannot fire');
	assert.equal(getEventListeners(stop.signal, 'abort').length, 0);
});

// The warm pool against a fake boat: sandboxes are files, exec runs the script here with HOME at the sandbox's own folder.
const FAKE_BOAT = `import { appendFileSync, existsSync, mkdirSync, readdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { randomBytes } from 'node:crypto';
import { spawnSync } from 'node:child_process';
import path from 'node:path';
const dir = process.env.FAKE_BOAT_DIR, boxes = path.join(dir, 'sandboxes');
mkdirSync(boxes, { recursive: true });
const args = process.argv.slice(2).filter(arg => arg !== '--no-update');
appendFileSync(path.join(dir, 'calls.log'), JSON.stringify(args) + '\\n');
const opt = name => { const at = args.indexOf(name); return at < 0 ? null : args[at + 1]; };
const iso = ms => new Date(ms).toISOString();
const home = id => path.join(dir, 'homes', id);
const read = id => existsSync(path.join(boxes, id + '.json')) ? JSON.parse(readFileSync(path.join(boxes, id + '.json'), 'utf8')) : null;
const save = box => writeFileSync(path.join(boxes, box.id + '.json'), JSON.stringify(box));
const out = value => console.log(JSON.stringify(value));
const [command, id] = args;
if (command === 'new') {
	if (process.env.FAKE_BOAT_LIMIT_ONCE && !existsSync(path.join(dir, 'limited'))) { writeFileSync(path.join(dir, 'limited'), '1'); console.error('429 rate_limited: the start limit for this minute is full, retryAfterSeconds 0.05'); process.exit(1); }
	const box = { id: 'bx_' + randomBytes(4).toString('hex'), name: opt('--name'), type: opt('--type'), state: 'idle', createdAt: iso(Date.now()), archiveAfter: iso(Date.now() + Number(opt('--ttl')) * 1000) };
	mkdirSync(path.join(home(box.id), 'rooms/jdk/bin'), { recursive: true });
	mkdirSync(path.join(home(box.id), 'rooms/template-26.3'), { recursive: true });
	writeFileSync(path.join(home(box.id), 'rooms/jdk/bin/java'), '#!/bin/sh\\n', { mode: 0o755 });
	writeFileSync(path.join(home(box.id), 'rooms/template-26.3/server.jar'), '');
	save(box); out({ event: 'ready', id: box.id });
} else if (command === 'list') out({ sandboxes: readdirSync(boxes).map(file => JSON.parse(readFileSync(path.join(boxes, file), 'utf8'))) });
else if (command === 'snapshots') out({ named: process.env.FAKE_BOAT_SNAPSHOTS ? JSON.parse(process.env.FAKE_BOAT_SNAPSHOTS) : [{ name: 'img', snapshotId: process.env.FAKE_BOAT_SNAPSHOT_ID ?? 'sid-1' }] });
else if (command === 'limits') out(process.env.FAKE_BOAT_LIMITS ? JSON.parse(process.env.FAKE_BOAT_LIMITS) : { starts: { minute: { remaining: 30 }, hour: { remaining: Number(process.env.FAKE_BOAT_HOUR_LEFT ?? 100) }, day: { remaining: 500 } } });
else if (command === 'info') { const box = read(id); if (!box) { console.error('sandbox not found'); process.exit(1); } out({ sandbox: { ...box, hydrated: Date.now() - Date.parse(box.createdAt) >= Number(process.env.FAKE_BOAT_HYDRATE_MS ?? 0) } }); }
else if (command === 'extend') { const box = read(id); box.archiveAfter = iso(Date.now() + Number(opt('--ttl')) * 1000); save(box); out({}); }
else if (command === 'delete') { rmSync(path.join(boxes, id + '.json'), { force: true }); out({}); }
else if (command === 'usage') out({ seconds: 1 });
else if (command === 'exec') {
	if (!read(id)) { out({ success: false, error: 'sandbox not found' }); process.exit(0); }
	const run = spawnSync('bash', ['-c', args.at(-1)], { env: { ...process.env, HOME: home(id), PATH: path.join(dir, 'bin') + ':' + process.env.PATH }, encoding: 'utf8' });
	out({ success: run.status === 0, exitCode: run.status, stdout: run.stdout, stderr: run.stderr });
} else { console.error('fake boat cannot ' + command); process.exit(1); }
`;

function execBashAsync(script, env) {
	return new Promise((resolve) => {
		const child = spawn('bash', ['-c', script], { env, stdio: ['ignore', 'pipe', 'pipe'] });
		let stdout = '', stderr = '';
		child.stdout.on('data', chunk => { stdout += chunk; });
		child.stderr.on('data', chunk => { stderr += chunk; });
		child.on('error', error => resolve({ status: 1, stdout, stderr: `${stderr}\n${error.message}` }));
		child.on('close', code => resolve({ status: code ?? 1, stdout, stderr }));
	});
}

async function runFakeBoatInProcess(rawArgs, { dir, env = {}, binary = false, anyExit = false } = {}) {
	const boxes = path.join(dir, 'sandboxes');
	mkdirSync(boxes, { recursive: true });
	const args = rawArgs.filter(arg => arg !== '--no-update');
	appendFileSync(path.join(dir, 'calls.log'), JSON.stringify(args) + '\n');
	const opt = name => { const at = args.indexOf(name); return at < 0 ? null : args[at + 1]; };
	const iso = ms => new Date(ms).toISOString();
	const home = id => path.join(dir, 'homes', id);
	const read = id => existsSync(path.join(boxes, id + '.json')) ? JSON.parse(readFileSync(path.join(boxes, id + '.json'), 'utf8')) : null;
	const save = box => writeFileSync(path.join(boxes, box.id + '.json'), JSON.stringify(box));
	const getEnv = key => env[key] ?? process.env[key];
	let stdoutText = '', stderrText = '', code = 0;
	const out = value => { stdoutText += JSON.stringify(value) + '\n'; };
	const [command, id] = args;
	if (command === 'new') {
		if (getEnv('FAKE_BOAT_LIMIT_ONCE') && !existsSync(path.join(dir, 'limited'))) { writeFileSync(path.join(dir, 'limited'), '1'); stderrText = '429 rate_limited: the start limit for this minute is full, retryAfterSeconds 0.05\n'; code = 1; }
		else {
			const box = { id: 'bx_' + randomBytes(4).toString('hex'), name: opt('--name'), type: opt('--type'), state: 'idle', createdAt: iso(Date.now()), archiveAfter: iso(Date.now() + Number(opt('--ttl')) * 1000) };
			mkdirSync(path.join(home(box.id), 'rooms/jdk/bin'), { recursive: true });
			mkdirSync(path.join(home(box.id), 'rooms/template-26.3'), { recursive: true });
			writeFileSync(path.join(home(box.id), 'rooms/jdk/bin/java'), '#!/bin/sh\n', { mode: 0o755 });
			writeFileSync(path.join(home(box.id), 'rooms/template-26.3/server.jar'), '');
			save(box); out({ event: 'ready', id: box.id });
		}
	} else if (command === 'list') out({ sandboxes: readdirSync(boxes).map(file => JSON.parse(readFileSync(path.join(boxes, file), 'utf8'))) });
	else if (command === 'snapshots') out({ named: getEnv('FAKE_BOAT_SNAPSHOTS') ? JSON.parse(getEnv('FAKE_BOAT_SNAPSHOTS')) : [{ name: 'img', snapshotId: getEnv('FAKE_BOAT_SNAPSHOT_ID') ?? 'sid-1' }] });
	else if (command === 'limits') out(getEnv('FAKE_BOAT_LIMITS') ? JSON.parse(getEnv('FAKE_BOAT_LIMITS')) : { starts: { minute: { remaining: 30 }, hour: { remaining: Number(getEnv('FAKE_BOAT_HOUR_LEFT') ?? 100) }, day: { remaining: 500 } } });
	else if (command === 'info') { const box = read(id); if (!box) { stderrText = 'sandbox not found\n'; code = 1; } else out({ sandbox: { ...box, hydrated: Date.now() - Date.parse(box.createdAt) >= Number(getEnv('FAKE_BOAT_HYDRATE_MS') ?? 0) } }); }
	else if (command === 'extend') { const box = read(id); box.archiveAfter = iso(Date.now() + Number(opt('--ttl')) * 1000); save(box); out({}); }
	else if (command === 'delete') { rmSync(path.join(boxes, id + '.json'), { force: true }); out({}); }
	else if (command === 'usage') out({ seconds: 1 });
	else if (command === 'exec' && getEnv('FAKE_BOAT_EXEC_DOWN')) { out({ success: false, error: 'api unavailable' }); }
	else if (command === 'exec') {
		if (!read(id)) { out({ success: false, error: 'sandbox not found' }); }
		else {
			const run = await execBashAsync(args.at(-1), { ...process.env, ...env, HOME: home(id), PATH: path.join(dir, 'bin') + ':' + process.env.PATH });
			out({ success: run.status === 0, exitCode: run.status, stdout: run.stdout, stderr: run.stderr });
		}
	} else { stderrText = 'fake boat cannot ' + command + '\n'; code = 1; }
	const stdout = binary ? Buffer.from(stdoutText) : stdoutText;
	if (code === 0 || anyExit) return stdout;
	throw Object.assign(new Error(`boat ${args[0]} exited ${code}: ${(stderrText || stdoutText).trim().split('\n').slice(-2).join(' ').slice(0, 400)}`), { stdout });
}

function fakeBoat(initialEnv = {}) {
	const dir = mkdtempSync(path.join(bulkTempRoot, 'fake-boat-'));
	mkdirSync(path.join(dir, 'bin'), { recursive: true });
	writeFileSync(path.join(dir, 'bin/eatmydata'), '#!/bin/sh\nexec "$@"\n', { mode: 0o755 });
	// A fake machine has no listening ports of its own: this computer's (other live rooms) must not show through.
	writeFileSync(path.join(dir, 'bin/ss'), '#!/bin/sh\nexit 0\n', { mode: 0o755 });
	const boatMjs = path.join(dir, 'boat.mjs');
	const boatBin = path.join(dir, 'boat');
	writeFileSync(boatMjs, FAKE_BOAT);
	const initialMjsStat = statSync(boatMjs);
	writeFileSync(boatBin, `#!/bin/sh\nexec "${process.execPath}" "${boatMjs}" "$@"\n`, { mode: 0o755 });
	const fakeEnv = { ...initialEnv };
	const previousRunner = currentBoatRunner();
	const currentRunner = (args, options) => {
		if (options?.signal?.aborted) return Promise.reject(new Error('stopped'));
		const mjsChanged = !existsSync(boatMjs) || (() => { const s = statSync(boatMjs); return s.mtimeMs !== initialMjsStat.mtimeMs || s.size !== initialMjsStat.size; })();
		if (mjsChanged) {
			const spawnEnv = { ...process.env, BOAT_BIN: boatBin, FAKE_BOAT_DIR: dir, ROOM_BATCH_STARTS_PER_MINUTE: '6000', ...fakeEnv };
			return withBoatRunner(null, () => defaultBoat(args, { ...options, env: spawnEnv }));
		}
		return runFakeBoatInProcess(args, { dir, env: fakeEnv, binary: options?.binary, anyExit: options?.anyExit });
	};
	enterBoatRunner(currentRunner);
	return {
		dir, boatBin, env: fakeEnv, poolDir: path.join(dir, 'pool'),
		home: id => path.join(dir, 'homes', id),
		calls: async kind => (await readFile(path.join(dir, 'calls.log'), 'utf8').catch(() => '')).trim().split('\n').filter(Boolean).map(line => JSON.parse(line)).filter(args => args[0] === kind),
		exists: id => existsSync(path.join(dir, 'sandboxes', `${id}.json`)),
		async close() {
			if (currentBoatRunner() === currentRunner) enterBoatRunner(previousRunner);
			await rm(dir, { recursive: true, force: true });
		},
	};
}
const { leaseStore } = await import('../../scripts/quality/lib/pool-leases.mjs');
const { warmBoatPool, rateLimited, poolMember, machineName, startWindows, extraStartsWanted } = await import('../../scripts/quality/lib/boat-warm.mjs');
const quiet = process.env.POOL_TEST_LOG ? message => console.log(`${Date.now() % 100000} ${message}`) : () => {};
const warm = (fake, extra = {}) => warmBoatPool({ snapshot: 'img', type: 'default', store: leaseStore({ dir: fake.poolDir }), log: quiet, roomPorts: [1, 0], startsPerMinute: 6000, ...extra });
const exited = child => new Promise(resolve => { if (child.exitCode !== null || child.signalCode !== null) resolve(); else child.once('exit', resolve); });

describe('warm boat pool', { concurrency: 8 }, () => {
	before(() => setBoatRunner(() => Promise.reject(new Error('unexpected real boat call in unit test'))));
	after(() => setBoatRunner(null));

test('a machine goes back to the warm pool killed and wiped, and the next batch leases it with no boat start', { skip: process.platform === 'win32' }, async () => {
	const fake = await fakeBoat();
	try {
		const first = warm(fake);
		const vm = await first.create();
		assert.equal(vm.reused, false);
		assert.equal((await fake.calls('new')).length, 1);
		// What a batch leaves behind: its folder, a fixture world and a room process still running under ~/batch.
		const batchDir = path.join(fake.home(vm.id), 'batch');
		await mkdir(path.join(batchDir, 'out/r1'), { recursive: true });
		await mkdir(path.join(fake.home(vm.id), '.cache/mineagen/fixtures/worlds/w1'), { recursive: true });
		await mkdir(path.join(fake.home(vm.id), '.cache/mineagen/fixtures/servers/s1'), { recursive: true });
		const room = spawn('sleep', ['300'], { cwd: path.join(batchDir, 'out/r1'), stdio: 'ignore', detached: true });
		assert.equal(await first.release(vm), true);
		let exitTimer;
		await Promise.race([exited(room), new Promise((_, reject) => { exitTimer = setTimeout(() => reject(new Error('the room process outlived the release')), 5000); })]).finally(() => clearTimeout(exitTimer));
		assert.equal(existsSync(batchDir), false, 'the batch folder is wiped');
		assert.equal(existsSync(path.join(fake.home(vm.id), '.cache/mineagen/fixtures/worlds')), false, 'fixture worlds go, as on a fresh machine');
		assert.ok(existsSync(path.join(fake.home(vm.id), '.cache/mineagen/fixtures/servers/s1')), 'prepared servers stay');
		assert.ok(existsSync(path.join(fake.home(vm.id), 'rooms/jdk/bin/java')), 'the image stays');
		assert.ok(fake.exists(vm.id), 'the machine is still running');

		// A second batch (its own lease store, as another thread would have) gets the same machine without a start.
		const second = warm(fake);
		const again = await second.create();
		assert.equal(again.id, vm.id);
		assert.equal(again.reused, true);
		assert.equal((await fake.calls('new')).length, 1, 'no new machine for the second batch');
		const other = await first.create();
		assert.notEqual(other.id, vm.id);
		assert.equal((await fake.calls('new')).length, 2);
		assert.deepEqual((await fake.calls('delete')), [], 'nothing was deleted');
		first.store.stop(); second.store.stop();
	} finally { await fake.close(); }
});

test('with deleteStarted a machine the batch started is deleted when it is done, and a reused one goes back running', { skip: process.platform === 'win32' }, async () => {
	const fake = await fakeBoat();
	try {
		const keep = warm(fake);
		const old = await keep.create();
		assert.equal(await keep.release(old), true);
		const pool = warm(fake, { deleteStarted: true });
		const reused = await pool.create();
		assert.equal(reused.id, old.id); assert.equal(reused.reused, true);
		const started = await pool.create();
		assert.equal(started.reused, false);
		assert.equal(await pool.release(started), false, 'the caller counts it deleted');
		assert.equal(await pool.release(reused), true);
		const deletes = await fake.calls('delete');
		assert.equal(deletes.length, 1); assert.ok(deletes[0].includes(started.id), 'only the started machine is deleted');
		assert.equal(fake.exists(started.id), false);
		assert.ok(fake.exists(reused.id), 'the reused machine is back in the pool, running');
		const next = await warm(fake).create();
		assert.equal(next.id, reused.id, 'the next batch leases the returned machine');
		keep.store.stop(); pool.store.stop();
	} finally { await fake.close(); }
});

test('a warm machine that fails its check, or comes from a rebuilt image, is never handed out', { skip: process.platform === 'win32' }, async () => {
	const fake = await fakeBoat();
	try {
		const pool = warm(fake);
		const vm = await pool.create();
		await pool.release(vm);
		await writeFile(path.join(fake.home(vm.id), '.mineagen-pool.json'), '{"someone":"else"}');
		const second = warm(fake);
		const next = await second.create();
		assert.notEqual(next.id, vm.id);
		assert.ok(fake.exists(vm.id), 'the broken machine is set aside, still running, never deleted by a batch');
		assert.deepEqual(await fake.calls('delete'), []);
		assert.deepEqual((await leaseStore({ dir: fake.poolDir }).asideList()).map(item => item.name), [vm.name]);
		assert.equal((await fake.calls('new')).length, 2);
		await second.release(next);
		const third = warm(fake);
		assert.equal((await third.create()).id, next.id, 'a set-aside machine is never leased again');
		third.store.stop();
		// The image was saved again under the same name: its old machines do not match and a new one starts.
		fake.env.FAKE_BOAT_SNAPSHOT_ID = 'sid-2';
		const rebuilt = await warm(fake).create();
		assert.notEqual(rebuilt.id, next.id);
		assert.ok(fake.exists(next.id), 'an old-image machine is left for prune or its idle deadline, not taken');
	} finally { await fake.close(); }
});

test('machines named with --machines are leased, cleaned and given back, and never created or deleted', { skip: process.platform === 'win32' }, async () => {
	const fake = await fakeBoat();
	try {
		const owner = warm(fake);
		const made = await owner.startNew();
		// While the pool holds it, a --machines batch cannot have it: both lease by the machine's name.
		await assert.rejects(warm(fake, { machines: [made.id] }).create(), /no machine named with --machines is free: 1 held by a live batch: rbpool-.* by batch \?/);
		await owner.release(made);
		const pool = warm(fake, { machines: [made.id, 'bx_missing'] });
		const vm = await pool.create();
		assert.equal(vm.id, made.id);
		await assert.rejects(warm(fake, { machines: [made.id] }).create(), /no machine named with --machines is free: 1 held by a live batch/);
		await rm(path.join(fake.home(vm.id), 'rooms/jdk'), { recursive: true });
		assert.equal(await pool.release(vm), true, 'a named machine that fails its check is left running');
		await pool.destroy(vm);
		assert.ok(fake.exists(vm.id));
		assert.equal((await fake.calls('new')).length, 1);
		assert.deepEqual(await fake.calls('delete'), []);
	} finally { await fake.close(); }
});

test('leases are exclusive across processes, the lease of a batch that died is broken, and a live one is kept however old its heartbeat', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'pool-leases-'));
	try {
		const lib = new URL('../../scripts/quality/lib/pool-leases.mjs', import.meta.url).href;
		const racer = `const { leaseStore } = await import(${JSON.stringify(lib)}); const store = leaseStore({ dir: ${JSON.stringify(dir)} });
process.stdout.write(JSON.stringify(await store.take(['m1', 'm2'], { batch: String(process.pid) })) + '\\n'); process.stdin.resume(); process.stdin.on('end', () => process.exit(0));`;
		const children = Array.from({ length: 6 }, () => spawn(process.execPath, ['--input-type=module', '-e', racer], { stdio: ['pipe', 'pipe', 'inherit'] }));
		// Every racer lives, holding what it took, until all six have answered: a racer that starts late must find a live
		// holder's lease, not one its holder left behind.
		const closed = children.map(child => new Promise(resolve => child.on('close', resolve)));
		let taken;
		try {
			taken = await Promise.all(children.map((child, index) => new Promise((resolve, reject) => {
				let text = '';
				child.stdout.on('data', chunk => { text += chunk; if (text.endsWith('\n')) resolve(JSON.parse(text)); });
				closed[index].then(code => reject(new Error(`a racer exited ${code} before it answered`)));
			})));
		} finally { for (const child of children) child.stdin.end(); }
		await Promise.all(closed);
		assert.deepEqual(taken.filter(Boolean).sort(), ['m1', 'm2'], 'each machine went to exactly one of six racing batches');
		const store = leaseStore({ dir });
		// Every racer has exited: their leases are stale and the next batch breaks them.
		assert.equal(await store.take(['m1']), 'm1');
		await writeFile(path.join(dir, 'leases/m2.json'), JSON.stringify({ token: 'x', pid: process.pid, heartbeatAt: Date.now() - 10 * 60_000 }));
		await writeFile(path.join(dir, 'leases/m3.json'), JSON.stringify({ token: 'y', pid: process.pid, heartbeatAt: Date.now() }));
		assert.equal(await leaseStore({ dir }).take(['m3', 'm2']), null, 'a live process keeps its lease even with no heartbeat for 10 min (older code wrote no start time)');
		assert.equal(await leaseStore({ dir }).take(['m3']), null);
		// A mutex left by a crashed holder is broken.
		await writeFile(path.join(dir, 'mutex'), JSON.stringify({ pid: 999999999, at: Date.now() }));
		assert.equal(await leaseStore({ dir }).take(['m4']), 'm4');
		store.stop();
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('a lease file that cannot be read is in use, never free', { skip: process.platform === 'win32' || process.getuid?.() === 0 ? 'needs a file this user cannot read' : false }, async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'lease-unreadable-'));
	const holder = leaseStore({ dir }), other = leaseStore({ dir });
	try {
		assert.equal(await holder.take(['m1']), 'm1');
		const file = path.join(dir, 'leases', 'm1.json');
		await chmod(file, 0o000);
		assert.equal(await other.take(['m1']), null, 'no second batch takes the machine');
		assert.equal(await other.clear('m1'), false, 'the lease stays');
		assert.deepEqual((await other.list()).map(item => [item.name, item.stale]), [['m1', null]]);
		assert.equal(await holder.verify('m1'), false, 'nobody acts on a lease they could not check');
		await chmod(file, 0o600);
		assert.equal(await holder.verify('m1'), true, 'the holder still has its machine');
	} finally { holder.stop(); other.stop(); await rm(dir, { recursive: true, force: true }); }
});

test('machine starts are paced over every batch on the computer, a full minute is retried and a nearly full hour stops creation', { skip: process.platform === 'win32' }, async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'pool-pace-'));
	try {
		const began = Date.now();
		const a = leaseStore({ dir }), b = leaseStore({ dir });
		await Promise.all([a.reserveStart({ perMinute: 100, minGapMs: 40 }), b.reserveStart({ perMinute: 100, minGapMs: 40 }), a.reserveStart({ perMinute: 100, minGapMs: 40 })]);
		assert.ok(Date.now() - began >= 70, 'three starts from two batches are spaced by the gap');
		assert.equal(await a.recentStarts(), 3);
		const controller = new AbortController();
		setTimeout(() => controller.abort(), 80);
		await assert.rejects(b.reserveStart({ perMinute: 3, minGapMs: 0, signal: controller.signal }), /batch stopped/, 'a fourth start in the minute waits');
	} finally { await rm(dir, { recursive: true, force: true }); }
	assert.deepEqual(rateLimited(new Error('boat new exited 1: 429 rate_limited window hour, retryAfterSeconds 1800')), { window: 'hour', retryAfterSeconds: 1800, concurrent: false });
	assert.equal(rateLimited(new Error('boat new exited 1: no_ready_machine')), null);
	const limited = await fakeBoat({ FAKE_BOAT_LIMIT_ONCE: '1' });
	try {
		const vm = await warm(limited).create();
		assert.ok(limited.exists(vm.id));
		assert.equal((await limited.calls('new')).length, 2, 'one refused start, then one that worked');
	} finally { await limited.close(); }
	const full = await fakeBoat({ FAKE_BOAT_HOUR_LEFT: '3' });
	try {
		await assert.rejects(warm(full).create(), /hour sandbox start limit has 3 starts left/);
		assert.equal((await full.calls('new')).length, 0);
	} finally { await full.close(); }
});

// Made-up limits: the plan allows 100 starts a day and 25 an hour, the wallet 600 and 150.
const limitsJson = ({ dayUsed, hourUsed = 10, wallet = { perDay: 600, perHour: 150, perMinute: 90 } }) => JSON.stringify({
	starts: { minute: { limit: 30, remaining: 30, used: 0 }, hour: { limit: 25, remaining: Math.max(25 - hourUsed, 0), used: hourUsed }, day: { limit: 100, remaining: Math.max(100 - dayUsed, 0), used: dayUsed }, unlimited: false },
	...(wallet ? { startLimitsWithWallet: wallet } : {}),
});

test('extra starts check the wallet\'s start windows, keep the reserve, and say once a batch that a start went past the plan', { skip: process.platform === 'win32' }, async () => {
	const limits = JSON.parse(limitsJson({ dayUsed: 104 }));
	assert.equal(startWindows(limits), limits.starts, 'off: the plan\'s windows');
	const on = startWindows(limits, { extraStarts: true });
	assert.deepEqual(on.day, { limit: 600, remaining: 496, used: 104, planLimit: 100, planRemaining: -4 }, 'counted from used: the plan\'s remaining stops at 0');
	assert.deepEqual(on.hour, { limit: 150, remaining: 140, used: 10, planLimit: 25, planRemaining: 15 });
	assert.deepEqual(on.minute, limits.starts.minute, 'the minute window is the plan\'s');
	const missing = [];
	assert.deepEqual(startWindows(JSON.parse(limitsJson({ dayUsed: 104, wallet: null })), { extraStarts: true, fallback: window => missing.push(window) }).day, limits.starts.day, 'no wallet limits: the plan\'s window');
	assert.deepEqual(missing, ['hour', 'day']);
	for (const [flag, env, want] of [[true, undefined, true], [undefined, '1', true], [undefined, 'on', true], [undefined, ' TRUE ', true], [undefined, '0', false], [undefined, '', false], [undefined, 'false', false], [undefined, undefined, false]]) assert.equal(extraStartsWanted(flag, env), want, `flag ${flag} env ${env}`);

	const logged = () => { const lines = []; return { lines, log: line => lines.push(line) }; };
	// The plan's day window is full: off refuses a new machine.
	const full = await fakeBoat({ FAKE_BOAT_LIMITS: limitsJson({ dayUsed: 104 }) });
	try {
		await assert.rejects(warm(full).create(), /the day sandbox start limit has 0 starts left, keeping 5 in reserve/);
		assert.equal((await full.calls('new')).length, 0);
		// On: three starts go ahead under the wallet's window, and the batch says once that they are past the plan.
		const { lines, log } = logged();
		const pool = warm(full, { extraStarts: true, log });
		for (let i = 0; i < 3; i++) await pool.startNew();
		assert.equal((await full.calls('new')).length, 3);
		const past = lines.filter(line => /past the plan/.test(line));
		assert.equal(past.length, 1, lines.join('\n'));
		assert.match(past[0], /day start 105 of 100/);
		assert.doesNotMatch(past[0], /hour/, 'the hour window is still inside the plan');
		pool.store.stop();
	} finally { await full.close(); }

	// One start left in the plan's day: the first start is inside it and says nothing, the second goes past it.
	const edge = await fakeBoat({ FAKE_BOAT_LIMITS: limitsJson({ dayUsed: 99 }) });
	try {
		const { lines, log } = logged();
		const pool = warm(edge, { extraStarts: true, log });
		await pool.startNew();
		assert.deepEqual(lines.filter(line => /past the plan/.test(line)), []);
		await pool.startNew();
		assert.match(lines.filter(line => /past the plan/.test(line)).join('\n'), /^[^\n]*day start 101 of 100[^\n]*$/);
		pool.store.stop();
	} finally { await edge.close(); }

	// Starts in the 30 s before the read are already in its used count: they keep the reserve strict but are not counted again toward the plan.
	const ledgerDir = await mkdtemp(path.join(os.tmpdir(), 'pool-extra-'));
	try {
		const store = leaseStore({ dir: ledgerDir });
		const readAt = Date.now();
		await store.poolId();
		await writeFile(path.join(ledgerDir, 'starts.json'), JSON.stringify(Array.from({ length: 8 }, (_, i) => readAt - 5_000 - i * 2_500)));
		const read = startWindows(JSON.parse(limitsJson({ dayUsed: 95, wallet: { perDay: 600, perHour: 150 } })), { extraStarts: true });
		const calls = [];
		await store.reserveStart({ perMinute: 600, minGapMs: 0, budget: { starts: read, readAt, reserve: 5 }, onPastPlan: windows => calls.push(windows) });
		assert.deepEqual(calls, [], 'start 96 of 100 is inside the plan');
		for (let i = 0; i < 5; i++) await store.reserveStart({ perMinute: 600, minGapMs: 0, budget: { starts: read, readAt, reserve: 5 }, onPastPlan: windows => calls.push(windows) });
		assert.deepEqual(calls, [[{ window: 'day', start: 101, planLimit: 100 }]], 'only the sixth start after the read (start 101) is past the plan');
		store.stop();
	} finally { await rm(ledgerDir, { recursive: true, force: true }); }

	// The wallet's day window at the reserve still refuses, and names the extra starts.
	const wallet = await fakeBoat({ FAKE_BOAT_LIMITS: limitsJson({ dayUsed: 104, wallet: { perDay: 107, perHour: 150, perMinute: 90 } }) });
	try {
		await assert.rejects(warm(wallet, { extraStarts: true }).create(), /the day sandbox start limit with extra starts has 3 starts left, keeping 5 in reserve/);
		assert.equal((await wallet.calls('new')).length, 0);
	} finally { await wallet.close(); }

	// No wallet limits in the read: the plan's window applies, and the batch says why once.
	const none = await fakeBoat({ FAKE_BOAT_LIMITS: limitsJson({ dayUsed: 104, wallet: null }) });
	try {
		const { lines, log } = logged();
		const pool = warm(none, { extraStarts: true, log });
		await assert.rejects(pool.create(), /the day sandbox start limit has 0 starts left/);
		await assert.rejects(pool.startNew(), /the day sandbox start limit has 0 starts left/);
		assert.equal(lines.filter(line => /gave no wallet day limit/.test(line)).length, 1, lines.join('\n'));
		assert.equal((await none.calls('new')).length, 0);
	} finally { await none.close(); }

	// boat-pool.mjs warm takes --extra-starts as a switch (the --snapshot after it is still read), and the env var also turns it on.
	for (const [args, env] of [[['warm', '1', '--extra-starts', '--snapshot', 'img'], {}], [['warm', '1', '--snapshot', 'img'], { ROOM_BATCH_EXTRA_STARTS: '1' }], [['warm', '1', '--snapshot', 'img'], {}]]) {
		const fake = await fakeBoat({ FAKE_BOAT_LIMITS: limitsJson({ dayUsed: 104 }) });
		try {
			const run = await runBoatPoolCli(args, { env: { ...process.env, ROOM_BATCH_POOL_DIR: fake.poolDir, ROOM_BATCH_STARTS_PER_MINUTE: '6000', ROOM_BATCH_EXTRA_STARTS: '', ...env } });
			const on = args.includes('--extra-starts') || env.ROOM_BATCH_EXTRA_STARTS;
			assert.equal(run.status, on ? 0 : 1, run.stdout + run.stderr);
			assert.equal((await fake.calls('new')).length, on ? 1 : 0);
			assert.equal((run.stdout.match(/past the plan/g) ?? []).length, on ? 1 : 0, run.stdout);
		} finally { await fake.close(); }
	}
});

test('only machines this computer\'s pool named are members', () => {
	const name = machineName({ poolId: 'ab12cd', type: 'large', snapshot: 'mineagen-rooms-263', snapshotId: 'sid', rand: 'beef' });
	assert.match(name, /^rbpool-ab12cd-large-mineagenrooms263-[0-9a-f]{8}-beef$/);
	assert.equal(poolMember({ id: 'bx_1', name, state: 'idle', archiveAfter: null }, 'ab12cd').remainingMs, Infinity);
	assert.equal(poolMember({ id: 'bx_1', name, state: 'idle' }, 'ffffff'), null, 'another computer\'s pool');
	assert.equal(poolMember({ id: 'bx_2', name: 'tbcave-27', state: 'idle' }, 'ab12cd'), null, 'a machine another tool started');
});

test('rooms start on the first machine while a later one is still coming up, and a pool with release() keeps its machines', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-run-'));
	try {
		const events = [];
		let made = 0, started, lateTimer;
		// The second machine comes up only once a room has started on the first, or after ten seconds if none does.
		const firstStart = new Promise(done => { started = done; });
		const pool = {
			async create() { const vm = { id: `vm${++made}` }; if (vm.id === 'vm2') { await Promise.race([firstStart, new Promise(done => { lateTimer = setTimeout(done, 10_000); })]); clearTimeout(lateTimer); events.push('vm2 up'); } return vm; },
			async prepare() { return { code: '/c', out: '/o', jars: { new: '/j/new.jar', old: '/j/old.jar' }, inputs: {}, javaHome: '/jdk', template: '/t' }; },
			async start(vm, job) { events.push(`start ${vm.id} ${job.room}`); started(); },
			async poll() { await new Promise(done => setTimeout(done, 150)); return 'done'; },
			async alive() { return true; },
			async fetch(vm, roomName) { for (const arm of ['new', 'old']) await writeRoom(out, roomName, arm, [row(`spot-${roomName}`)]); return { seconds: 1, arms: { new: { exit: 0 }, old: { exit: 0 } }, machine: {} }; },
			async keepAlive() {}, async usage() { return {}; },
			async release(vm) { events.push(`release ${vm.id}`); return true; },
			async destroy(vm) { events.push(`delete ${vm.id}`); },
		};
		const rooms = parseCommands(`@a ${LINE}\n@b ${LINE}\n@c ${LINE}\n@d ${LINE}`, ['new', 'old']);
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 2, out, log: quiet });
		assert.ok(events[0].startsWith('start vm1'), 'the first room did not wait for the late machine');
		assert.ok(events.some(event => event.startsWith('start vm2')), 'the late machine joined the queue');
		assert.ok(result.outcomes.every(outcome => !outcome.lost));
		assert.deepEqual(events.filter(event => event.startsWith('delete')), []);
		assert.ok(result.machines.every(vm => vm.returned && !vm.destroyed));
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('the merge finds rows finishRun wrote under another name, and calls several candidates invalid', async () => {
	const { armRows } = await import('../../scripts/quality/lib/room-batch-core.mjs');
	const dir = await mkdtemp(path.join(os.tmpdir(), 'arm-rows-'));
	try {
		// drawn-bow: acceptance.json + acceptance-summary.json, no result.json.
		await mkdir(path.join(dir, 'bow'));
		await writeFile(path.join(dir, 'bow/acceptance.json'), JSON.stringify([row('bow')]));
		await writeFile(path.join(dir, 'bow/acceptance-summary.json'), JSON.stringify({ planned: 1 }));
		await writeFile(path.join(dir, 'bow/results.json'), JSON.stringify({ drawnBow: {} }));
		assert.deepEqual(await armRows(path.join(dir, 'bow')), { rows: [row('bow')], summary: { planned: 1 }, file: 'acceptance.json', problem: null });
		// end-breath: result.json is its own report (an object); the rows are runs.json.
		await mkdir(path.join(dir, 'breath'));
		await writeFile(path.join(dir, 'breath/result.json'), JSON.stringify({ arm: 'new', runs: [] }));
		await writeFile(path.join(dir, 'breath/runs.json'), JSON.stringify([row('r1'), row('r2')]));
		await writeFile(path.join(dir, 'breath/runs-summary.json'), JSON.stringify({ planned: 2 }));
		assert.equal((await armRows(path.join(dir, 'breath'))).file, 'runs.json');
		await writeFile(path.join(dir, 'breath/acceptance.json'), JSON.stringify([row('x')]));
		await writeFile(path.join(dir, 'breath/acceptance-summary.json'), JSON.stringify({ planned: 1 }));
		assert.match((await armRows(path.join(dir, 'breath'))).problem, /several row files \(acceptance\.json, runs\.json\)/);
		const out = path.join(dir, 'out');
		for (const arm of ['new', 'old']) {
			await mkdir(path.join(out, 'rooms/end-breath', arm), { recursive: true });
			await writeFile(path.join(out, 'rooms/end-breath', arm, 'result.json'), JSON.stringify({ arm, runs: [] }));
			await writeFile(path.join(out, 'rooms/end-breath', arm, 'runs.json'), JSON.stringify([row('r1')]));
			await writeFile(path.join(out, 'rooms/end-breath', arm, 'runs-summary.json'), JSON.stringify({ planned: 1 }));
		}
		const rooms = [room('end-breath')];
		const merged = await mergeArms({ out, rooms, arms: ['new', 'old'], outcomes: [{ room: 'end-breath', lost: false, arms: { new: { exit: 0, seconds: 3 }, old: { exit: 0, seconds: 3 } } }] });
		assert.equal(merged.new.summary.status, 'PASS');
		const text = formatSummary({ batch: { name: 'b', code: 'abcdef12' }, merged, arms: ['new', 'old'], wallSeconds: 1, vms: 1, rooms });
		assert.doesNotMatch(text, /no rows/);
		assert.match(text, /end-breath: pass d=0 dmg=0/);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('a machine the pool hands back to the same batch after a release is never deleted at the batch end', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-run-'));
	try {
		const destroyed = [], released = [];
		let leases = 0;
		// One machine only: every create() is a new lease of bx_same, as a warm pool gives after a release.
		const pool = {
			async create() { leases++; return { id: 'bx_same' }; },
			async prepare() { return { code: '/c', out: '/o', jars: { new: '/j/new.jar', old: '/j/old.jar' }, inputs: {}, javaHome: '/jdk', template: '/t' }; },
			async start() {},
			async poll() { return 'done'; },
			async alive() { return true; },
			// The first copy fails, so the room is lost on the first lease and re-queued for a replacement.
			async fetch(vm, roomName) { if (leases === 1) throw new Error('cut'); for (const arm of ['new', 'old']) await writeRoom(out, roomName, arm, [row(`spot-${roomName}`)]); return { seconds: 1, arms: {}, machine: {} }; },
			async keepAlive() {}, async usage() { return {}; },
			async release(vm) { released.push(vm.id); return true; },
			async destroy(vm) { destroyed.push(vm.id); },
		};
		const rooms = parseCommands(`@a ${LINE}`, ['new', 'old']);
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 1, out, log: quiet });
		assert.equal(leases, 2);
		assert.deepEqual(destroyed, [], 'no boat delete for a machine that went back to the pool');
		assert.deepEqual(released, ['bx_same', 'bx_same'], 'each lease is given back on its own');
		assert.ok(result.machines.every(vm => vm.returned));
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a warm machine whose check gets no answer is skipped and kept, never deleted', { skip: process.platform === 'win32' }, async () => {
	const fake = await fakeBoat();
	try {
		const pool = warm(fake);
		const vm = await pool.create();
		await pool.release(vm);
		// The next check cannot reach the machine (exec fails the way a boat API error does), so it is not reused.
		fake.env.FAKE_BOAT_EXEC_DOWN = '1';
		const other = await warm(fake).create().catch(error => error);
		assert.ok(other instanceof Error, 'the new machine cannot be checked either');
		assert.ok(fake.exists(vm.id), 'the unreachable warm machine is still there');
		assert.deepEqual(await leaseStore({ dir: fake.poolDir }).asideList(), [], 'a check that got no answer sets nothing aside, a new machine included');
		delete fake.env.FAKE_BOAT_EXEC_DOWN;
		const again = await warm(fake).create();
		assert.equal(again.id, vm.id, 'once it answers, it is reused');
	} finally { await fake.close(); }
});

test('a machine with auto-stop turned off keeps it through a lease and a return', { skip: process.platform === 'win32' }, async () => {
	const fake = await fakeBoat();
	try {
		const owner = warm(fake);
		const made = await owner.startNew();
		await owner.release(made);
		const file = path.join(fake.dir, 'sandboxes', `${made.id}.json`);
		await writeFile(file, JSON.stringify({ ...JSON.parse(await readFile(file, 'utf8')), archiveAfter: null }));
		const extendsBefore = (await fake.calls('extend')).length;
		const pool = warm(fake, { machines: [made.id] });
		const vm = await pool.create();
		await pool.keepAlive(vm);
		await pool.release(vm);
		assert.equal((await fake.calls('extend')).length, extendsBefore, 'no extend --ttl put a deadline on it');
		assert.equal(JSON.parse(await readFile(file, 'utf8')).archiveAfter, null);
	} finally { await fake.close(); }
});

test('a stop during prepare gives a machine back to the pool only once its upload has ended', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-run-'));
	try {
		const events = [];
		const controller = new AbortController();
		const pool = {
			async create() { return { id: 'vm1' }; },
			async prepare() { controller.abort(); await new Promise(done => setTimeout(done, 300)); events.push('prepare ended'); return { code: '/c', out: '/o', jars: {}, inputs: {}, javaHome: '/jdk', template: '/t' }; },
			async start() {}, async poll() { return 'done'; }, async alive() { return true; }, async fetch() { return {}; },
			async keepAlive() {}, async usage() { return {}; },
			async release() { events.push('release'); return true; },
			async destroy() { events.push('delete'); },
		};
		const rooms = parseCommands(`@a ${LINE}`, ['new']);
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }], pool, vms: 1, out, log: quiet, signal: controller.signal });
		assert.deepEqual(events, ['prepare ended', 'release']);
		assert.equal(result.outcomes[0].reason, 'batch stopped');
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a PC cutoff: parsed as the next time the local clock shows it, and a PC past it gets no slot', () => {
	const at = (hours, minutes) => { const day = new Date(2026, 10, 21, hours, minutes, 0, 0); return day.getTime(); };
	assert.equal(nextClockTime(1, 30, at(0, 30)), at(1, 30), 'later the same night');
	assert.equal(nextClockTime(1, 30, at(23, 0)), new Date(2026, 10, 22, 1, 30).getTime(), 'after midnight');
	assert.equal(nextClockTime(1, 30, at(1, 30)), new Date(2026, 10, 22, 1, 30).getTime(), 'at the cutoff itself the next one is tomorrow');
	assert.deepEqual(parseWindowsHosts('pc-a:4:0, pc-b:5:4@01:30', at(0, 0)), [{ host: 'pc-a', slots: 4, slotBase: 0 }, { host: 'pc-b', slots: 5, slotBase: 4, cutoff: '01:30', cutoffAt: at(1, 30) }]);
	assert.deepEqual(parseWindowsHosts('pc-a:2@9:05', at(0, 0)), [{ host: 'pc-a', slots: 2, slotBase: 0, cutoff: '09:05', cutoffAt: at(9, 5) }]);
	for (const bad of ['pc-a:1:0@24:00', 'pc-a:1:0@01:60', 'pc-a:1:0@1:5', 'pc-a:1:0@0130', 'pc-a:1:0@', 'pc-a:1:0@01:30-', 'pc-a:1:0@01:30-01:30', 'pc-a:1:0@01:30-25:00']) assert.throws(() => parseWindowsHosts(bad), undefined, bad);
	// A closed window: before it, the cutoff is its start; inside it, the PC is closed now; after it, the next night.
	assert.deepEqual(parseWindowsHosts('pc-b:5:4@1:30-09:00', at(0, 0)), [{ host: 'pc-b', slots: 5, slotBase: 4, cutoff: '01:30-09:00', cutoffAt: at(1, 30) }]);
	assert.equal(cutoffTime([1, 30], [9, 0], at(1, 30)), at(1, 30), 'closed from its first minute');
	assert.equal(cutoffTime([1, 30], [9, 0], at(2, 0)), at(2, 0), 'a batch started inside the window gets no time there');
	assert.equal(cutoffTime([1, 30], [9, 0], at(9, 0)), new Date(2026, 10, 22, 1, 30).getTime(), 'open again at 09:00');
	assert.equal(cutoffTime([23, 0], [7, 0], at(3, 0)), at(3, 0), 'a window across midnight, seen after midnight');
	assert.equal(cutoffTime([23, 0], [7, 0], at(22, 0)), at(23, 0), 'and seen before it');
	assert.equal(cutoffTime([1, 30], null, at(2, 0)), new Date(2026, 10, 22, 1, 30).getTime(), 'with no reopen time only the next cutoff counts');
	const hosts = [{ host: 'a', slots: 1, cutoffAt: at(1, 30) }, { host: 'b', slots: 1 }];
	assert.equal(pastCutoff(hosts[0], at(1, 29)), false);
	assert.equal(pastCutoff(hosts[0], at(1, 30)), true);
	assert.deepEqual(nextSlot(hosts, new Set(), at(1, 0)), { host: 'a', slot: 0 });
	assert.deepEqual(nextSlot(hosts, new Set(), at(1, 30)), { host: 'b', slot: 0 }, 'a PC past its cutoff is skipped');
	assert.equal(nextSlot(hosts, new Set(['b:0']), at(1, 30)), null);
});

test('windowsPool hands out no slot on a PC past its cutoff and tells the batch when each PC closes', async () => {
	let clock = 1_000;
	const pool = windowsPool({ hosts: [{ host: 'pc-a', slots: 1, slotBase: 0, cutoff: '01:30', cutoffAt: 2_000 }, { host: 'pc-b', slots: 1, slotBase: 4 }],
		batchName: 'cutoff', bundle: { codeTar: '/c', helper: '/h', jars: { new: '/n' }, inputs: [] }, log: () => {}, runPs: async () => '', runUpload: async () => {}, runDownload: async () => {}, now: () => clock });
	const first = await pool.create();
	assert.equal(first.host, 'pc-a');
	assert.equal(pool.closesAt(first), 2_000);
	clock = 2_000;
	const second = await pool.create();
	assert.equal(second.host, 'pc-b');
	assert.equal(pool.closesAt(second), null);
	await assert.rejects(pool.create(), /every Windows slot is taken/);
	await pool.destroy(second);
	const only = windowsPool({ hosts: [{ host: 'pc-a', slots: 1, slotBase: 0, cutoffAt: 2_000 }], batchName: 'cutoff', bundle: { codeTar: '/c', helper: '/h', jars: { new: '/n' }, inputs: [] },
		log: () => {}, runPs: async () => '', runUpload: async () => {}, runDownload: async () => {}, now: () => clock });
	await assert.rejects(only.create(), /every Windows PC is past its cutoff/);
});

test('at a machine\'s cutoff its room is stopped and re-queued without spending a try, and no room starts there after it', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-cutoff-'));
	try {
		const events = [], logs = [];
		// The cutoff falls once the other machine has been released, so the re-queued room can only go to a fresh machine.
		let closesAt = null;
		const past = () => closesAt !== null && Date.now() >= closesAt ? 'after' : 'before';
		let made = 0;
		const pool = {
			async create() { return { id: `vm${++made}`, closes: made === 1 }; },
			async prepare() { return { code: '/c', out: '/o', jars: { new: '/j/new.jar', old: '/j/old.jar' }, inputs: {}, javaHome: '/jdk', template: '/t' }; },
			async start(vm, job) { events.push(`start ${vm.id} ${job.room} ${past()}`); },
			// The closing machine's room plays past the cutoff; the other machine finishes every room.
			async poll(vm) { return vm.closes ? 'running' : 'done'; },
			async alive() { return true; },
			async fetch(vm, roomName) {
				for (const arm of ['new', 'old']) await writeRoom(out, roomName, arm, [row(`spot-${roomName}`)]);
				return { seconds: 1, arms: { new: { exit: 0, seconds: 1 }, old: { exit: 0, seconds: 1 } }, machine: {} };
			},
			async keepAlive() {},
			usage: () => ({}),
			async destroy(vm) { events.push(`delete ${vm.id} ${past()}`); if (vm.id === 'vm2') closesAt = Date.now(); },
			closesAt: vm => vm.closes ? closesAt : null,
		};
		const rooms = parseCommands(`@a BUILD_ONLY=a ${LINE}\n@b BUILD_ONLY=b ${LINE}\n@c BUILD_ONLY=c ${LINE}`, ['new', 'old']);
		const result = await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms, arms: [{ name: 'new' }, { name: 'old' }], pool, vms: 2, out, pollMs: 5, replacements: 0, log: line => logs.push(line) });
		assert.ok(result.outcomes.every(outcome => !outcome.lost), JSON.stringify(result.outcomes));
		assert.ok(result.outcomes.every(outcome => outcome.worker !== 'vm1'), 'every room counted ran on a machine without a cutoff');
		const cut = events.find(event => event.startsWith('start vm1')).split(' ')[2];
		assert.equal(result.outcomes.find(outcome => outcome.room === cut).attempts, 1, 'the stopped try does not count');
		assert.deepEqual(events.filter(event => event.startsWith('start vm1')).map(event => event.split(' ')[3]), ['before'], 'no room starts there after the cutoff');
		assert.ok(events.includes('delete vm1 after'), 'the machine is retired at the cutoff, which kills its room');
		assert.ok(logs.some(line => line.includes(`room ${cut} back in the queue from vm1`)));
		// The re-queued room went to a fresh machine even with no replacement budget: a cutoff is planned and spends none.
		assert.equal(result.outcomes.find(outcome => outcome.room === cut).worker, 'vm3');
		assert.equal(result.merged.new.summary.status, 'PASS');
	} finally { await rm(out, { recursive: true, force: true }); }
});

test('a cutoff window is read off the local calendar across a daylight-saving change', () => {
	// New York leaves daylight saving at 02:00 on 1 Nov 2026 and enters it at 02:00 on 8 Mar 2026: a 01:30-09:00 window
	// then lasts 8.5 or 6.5 hours of elapsed time, and still opens at 09:00 on the wall clock.
	const code = `import { cutoffTime } from ${JSON.stringify(new URL('../../scripts/quality/lib/windows-pool.mjs', import.meta.url).href)};
const at = (y, m, d, h, min) => new Date(y, m, d, h, min).getTime();
console.log(JSON.stringify([
	cutoffTime([1, 30], [9, 0], at(2026, 10, 1, 8, 30)) === at(2026, 10, 1, 8, 30),
	cutoffTime([1, 30], [9, 0], at(2026, 10, 1, 9, 30)) === at(2026, 10, 2, 1, 30),
	cutoffTime([1, 30], [9, 0], at(2026, 2, 8, 8, 30)) === at(2026, 2, 8, 8, 30),
	cutoffTime([1, 30], [9, 0], at(2026, 2, 8, 9, 30)) === at(2026, 2, 9, 1, 30),
]));`;
	const run = spawnSync(process.execPath, ['--input-type=module', '-e', code], { env: { ...process.env, TZ: 'America/New_York' }, encoding: 'utf8' });
	assert.equal(run.status, 0, run.stderr);
	assert.deepEqual(JSON.parse(run.stdout), [true, true, true, true], 'closed at 08:30 and open at 09:30 on both change days');
});

test('windowsPool never launches a room whose upload outlasted the PC cutoff, and destroy waits for that start', async () => {
	const scripts = [];
	let armed = false, cut = false;
	const pool = fakeWindows({ scripts, uploads: { push() { if (armed) cut = true; } } });
	const vm = await pool.create();
	await pool.prepare(vm);
	const before = scripts.length;
	armed = true;
	const start = pool.start(vm, { room: 'r', outDir: 'C:/x/out/r' }, { closed: () => cut });
	await assert.rejects(start, /past its cutoff/);
	assert.equal(scripts.length, before, 'no launch script was sent after the cutoff');
	await pool.destroy(vm);
	await assert.rejects(pool.start(vm, { room: 'r2', outDir: 'C:/x/out/r2' }, { closed: () => true }), /past its cutoff/);
});

test('review fixes: a stuck upload is set aside, a never-written mutex is broken, and machines started at once share one start budget', { skip: process.platform === 'win32' }, async () => {
	// A stop during a prepare that outlasts the grace: the machine is not given back, it is set aside (destroy).
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-run-'));
	try {
		const events = [];
		const controller = new AbortController();
		const pool = {
			async create() { return { id: 'vm1' }; },
			prepare: () => { controller.abort(); return new Promise(() => {}); },
			async start() {}, async poll() { return 'done'; }, async alive() { return true; }, async fetch() { return {}; },
			async keepAlive() {}, async usage() { return {}; },
			async release() { events.push('release'); return true; },
			async destroy() { events.push('set aside'); },
		};
		await runBatch({ batch: { name: 't', code: 'abc12345' }, rooms: parseCommands(`@a ${LINE}`, ['new']), arms: [{ name: 'new' }], pool, vms: 1, out, log: quiet, signal: controller.signal, prepareGraceMs: 100 });
		assert.deepEqual(events, ['set aside']);
	} finally { await rm(out, { recursive: true, force: true }); }

	const dir = await mkdtemp(path.join(os.tmpdir(), 'pool-mutex-'));
	try {
		const store = leaseStore({ dir, mutexStaleMs: 1000 });
		await store.poolId();
		await writeFile(path.join(dir, 'mutex'), '');
		const { utimes } = await import('node:fs/promises');
		await utimes(path.join(dir, 'mutex'), new Date(Date.now() - 5000), new Date(Date.now() - 5000));
		assert.equal(await store.take(['m1']), 'm1', 'an empty mutex left by a crash is broken by its age');
		store.stop();
	} finally { await rm(dir, { recursive: true, force: true }); }

	// 7 starts left in the hour and 5 kept in reserve: of three machines started at once, exactly two may start.
	const fake = await fakeBoat({ FAKE_BOAT_HOUR_LEFT: '7' });
	try {
		const pool = warm(fake);
		const results = await Promise.allSettled([pool.startNew(), pool.startNew(), pool.startNew()]);
		assert.equal(results.filter(item => item.status === 'fulfilled').length, 2);
		assert.match(results.find(item => item.status === 'rejected').reason.message, /hour sandbox start limit has 5 starts left/);
		assert.equal((await fake.calls('new')).length, 2);
		pool.store.stop();
	} finally { await fake.close(); }
});

test('review fixes: a replacement never leases the machine its room was lost on, and images sharing a short name stay apart', { skip: process.platform === 'win32' }, async () => {
	const fake = await fakeBoat();
	try {
		const first = warm(fake);
		const vm = await first.create();
		await first.release(vm);
		const again = await warm(fake).create({ avoid: [vm.id] });
		assert.notEqual(again.id, vm.id, 'the machine the room was lost on is avoided');
	} finally { await fake.close(); }

	const images = await fakeBoat({ FAKE_BOAT_SNAPSHOTS: JSON.stringify([{ name: 'room-image', snapshotId: 'a' }, { name: 'roomimage', snapshotId: 'b' }]) });
	try {
		for (const snapshot of ['room-image', 'roomimage']) await warmBoatPool({ snapshot, type: 'default', store: leaseStore({ dir: images.poolDir }), log: quiet, roomPorts: [1, 0], startsPerMinute: 6000 }).startNew();
		const cli = fileURLToPath(new URL('../../scripts/quality/boat-pool.mjs', import.meta.url));
		const run = spawnSync(process.execPath, [cli, 'status', '--json'], { env: { ...process.env, BOAT_BIN: images.boatBin, FAKE_BOAT_DIR: images.dir, ...images.env, ROOM_BATCH_POOL_DIR: images.poolDir }, encoding: 'utf8' });
		assert.equal(run.status, 0, run.stderr);
		const members = JSON.parse(run.stdout).members;
		assert.deepEqual(members.map(item => [item.image, item.currentImage]).sort(), [['room-image', true], ['roomimage', true]]);
	} finally { await images.close(); }
});

test('second review: a stale mutex broken by many processes at once still admits one holder at a time', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'pool-mutex-race-'));
	try {
		await mkdir(dir, { recursive: true });
		await writeFile(path.join(dir, 'mutex'), JSON.stringify({ pid: 999999999, token: 'dead', at: Date.now() }));
		const lib = new URL('../../scripts/quality/lib/pool-leases.mjs', import.meta.url).href;
		const log = path.join(dir, 'sections.log');
		const racer = `const { leaseStore } = await import(${JSON.stringify(lib)}); const { appendFileSync } = await import('node:fs');
const store = leaseStore({ dir: ${JSON.stringify(dir)} });
for (let i = 0; i < 3; i++) await store.withMutex(async () => { appendFileSync(${JSON.stringify(log)}, 'in\\n'); await new Promise(done => setTimeout(done, 20)); appendFileSync(${JSON.stringify(log)}, 'out\\n'); });`;
		await Promise.all(Array.from({ length: 8 }, () => new Promise((resolve, reject) => {
			const child = spawn(process.execPath, ['--input-type=module', '-e', racer], { stdio: ['ignore', 'ignore', 'inherit'] });
			child.on('exit', code => code === 0 ? resolve() : reject(new Error(`racer exited ${code}`)));
		})));
		const lines = (await readFile(log, 'utf8')).trim().split('\n');
		assert.equal(lines.length, 48);
		for (let i = 0; i < lines.length; i += 2) assert.deepEqual(lines.slice(i, i + 2), ['in', 'out'], `sections overlapped at line ${i}`);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('second review: a lost lease stops the batch touching the machine, named machines keep their own Java processes, and a near-deadline machine is reused', { skip: process.platform === 'win32' }, async () => {
	const fake = await fakeBoat();
	try {
		const pool = warm(fake);
		const vm = await pool.create();
		// Another batch broke the lease while this one stalled.
		const leaseFile = path.join(fake.poolDir, 'leases', `${vm.name}.json`);
		await writeFile(leaseFile, JSON.stringify({ token: 'theirs', pid: process.pid, heartbeatAt: Date.now() }));
		await assert.rejects(pool.start(vm, { room: 'r', outDir: '/x/out/r', code: '/x' }), /broken by another batch/);
		await mkdir(path.join(fake.home(vm.id), 'batch/theirs'), { recursive: true });
		assert.equal(await pool.release(vm), true);
		assert.ok(existsSync(path.join(fake.home(vm.id), 'batch/theirs')), 'their batch folder was not wiped');
		await rm(leaseFile);

		// Named sleep: a multi-call coreutils binary picks what to run from its name.
		const java = path.join(fake.home(vm.id), 'rooms/jdk/bin/sleep');
		const { copyFile } = await import('node:fs/promises');
		await copyFile('/bin/sleep', java);
		const service = spawn(java, ['300'], { cwd: fake.home(vm.id), stdio: 'ignore', detached: true });
		const named = warm(fake, { machines: [vm.id] });
		const leased = await named.create();
		await named.release(leased);
		assert.equal(service.exitCode ?? service.signalCode, null, 'the named machine kept its own process on the image Java');
		const again = await warm(fake).create();
		assert.equal(again.id, vm.id);
		let serviceTimer;
		await Promise.race([exited(service), new Promise((_, reject) => { serviceTimer = setTimeout(() => reject(new Error('a pool machine kept a process on the image Java')), 5000); })]).finally(() => clearTimeout(serviceTimer));

		// Five minutes from auto-stop is still worth leasing: the lease pushes the deadline back instead of paying a start.
		const box = path.join(fake.dir, 'sandboxes', `${again.id}.json`);
		const other = warm(fake);
		await warm(fake).release(again).catch(() => {});
		await rm(path.join(fake.poolDir, 'leases', `${again.name}.json`), { force: true });
		await writeFile(box, JSON.stringify({ ...JSON.parse(await readFile(box, 'utf8')), archiveAfter: new Date(Date.now() + 5 * 60_000).toISOString() }));
		const near = await other.create();
		assert.equal(near.id, vm.id);
		assert.ok(Date.parse(JSON.parse(await readFile(box, 'utf8')).archiveAfter) - Date.now() > 60 * 60_000, 'its deadline was pushed back');
		assert.equal((await fake.calls('new')).length, 1);
	} finally { await fake.close(); }
});

test('second review: a bare failing result.json next to a passing pair reads as ambiguous, and a pace of 0 is refused', async () => {
	const { armRows } = await import('../../scripts/quality/lib/room-batch-core.mjs');
	const dir = await mkdtemp(path.join(os.tmpdir(), 'arm-rows-'));
	try {
		await writeFile(path.join(dir, 'result.json'), JSON.stringify([row('r', { pass: false })]));
		await writeFile(path.join(dir, 'acceptance.json'), JSON.stringify([row('a')]));
		await writeFile(path.join(dir, 'acceptance-summary.json'), JSON.stringify({ planned: 1 }));
		assert.match((await armRows(dir)).problem, /several row files \(result\.json without its summary, acceptance\.json\)/);
	} finally { await rm(dir, { recursive: true, force: true }); }
	const ledger = await mkdtemp(path.join(os.tmpdir(), 'pool-pace-'));
	try { await assert.rejects(leaseStore({ dir: ledger }).reserveStart({ perMinute: 0 }), /at least 1/); }
	finally { await rm(ledger, { recursive: true, force: true }); }
});

test('second review: a contender that judged a lock stale never removes the fresh lock another put in its place', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'pool-mutex-fresh-'));
	try {
		await writeFile(path.join(dir, 'mutex'), JSON.stringify({ pid: 999999999, token: 'dead', at: Date.now() }));
		let freedAt = null, enteredAt = null, swapped = false;
		// Between this contender's stale judgment and its break, another breaks the old lock and takes a fresh one.
		const store = leaseStore({ dir, onStale: async file => {
			if (swapped) return;
			swapped = true;
			await writeFile(file, JSON.stringify({ pid: process.pid, token: 'fresh', at: Date.now() }));
			setTimeout(() => { freedAt = Date.now(); rm(file, { force: true }); }, 300);
		} });
		await store.withMutex(async () => { enteredAt = Date.now(); });
		assert.ok(freedAt !== null && enteredAt >= freedAt, 'it waited for the fresh holder instead of removing its lock');
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('third review: warm does not count a set-aside machine, and prune deletes one', { skip: process.platform === 'win32' }, async () => {
	const fake = await fakeBoat();
	try {
		const store = leaseStore({ dir: fake.poolDir });
		const pool = warmBoatPool({ snapshot: 'img', type: 'default', store, log: quiet, roomPorts: [1, 0], startsPerMinute: 6000 });
		const vm = await pool.startNew();
		await pool.release(vm);
		await store.setAside(vm.name, 'test');
		const run = args => runBoatPoolCli(args, { env: { ...process.env, ROOM_BATCH_POOL_DIR: fake.poolDir, ROOM_BATCH_STARTS_PER_MINUTE: '6000' } });
		const warmed = await run(['warm', '1', '--snapshot', 'img']);
		assert.equal(warmed.status, 0, warmed.stdout + warmed.stderr);
		assert.equal((await fake.calls('new')).length, 2, 'warm 1 started a machine: the set-aside one is not capacity');
		const pruned = await run(['prune']);
		assert.equal(pruned.status, 0, pruned.stdout + pruned.stderr);
		assert.equal(fake.exists(vm.id), false, 'prune deleted the set-aside machine');
		assert.deepEqual(await store.asideList(), []);
		assert.equal((await fake.calls('delete')).length, 1, 'only the set-aside machine was deleted');
		store.stop();
	} finally { await fake.close(); }
});

test('fourth review: a new machine whose drawn name is already reserved draws another before it is created', { skip: process.platform === 'win32' }, async () => {
	const fake = await fakeBoat();
	try {
		const real = leaseStore({ dir: fake.poolDir });
		const taken = [];
		let refused = false;
		const store = Object.assign(Object.create(real), real, { take: async (names, options) => {
			taken.push(names[0]);
			if (!refused) { refused = true; return null; }
			return real.take(names, options);
		} });
		const vm = await warmBoatPool({ snapshot: 'img', type: 'default', store, log: quiet, roomPorts: [1, 0], startsPerMinute: 6000 }).startNew();
		assert.equal(taken.length, 2, 'a second name was drawn');
		assert.equal(vm.name, taken[1]);
		assert.ok(real.holds(vm.name), 'the machine was created under a lease this batch holds');
		assert.equal((await fake.calls('new')).length, 1);
		assert.ok((await fake.calls('new'))[0].includes(taken[1]));
		real.stop();
	} finally { await fake.close(); }
});

test('fifth review: two batches filling the pool at once share the hour budget', { skip: process.platform === 'win32' }, async () => {
	const fake = await fakeBoat({ FAKE_BOAT_HOUR_LEFT: '6' });
	try {
		// Separate pools and lease stores, as two batch processes have, over one pool folder.
		const a = warm(fake), b = warm(fake);
		const results = await Promise.allSettled([a.startNew(), b.startNew()]);
		assert.equal(results.filter(item => item.status === 'fulfilled').length, 1, '6 left with 5 in reserve allows one start between them');
		assert.match(results.find(item => item.status === 'rejected').reason.message, /hour sandbox start limit has 5 starts left/);
		assert.equal((await fake.calls('new')).length, 1);
		a.store.stop(); b.store.stop();
	} finally { await fake.close(); }
});

test('sixth review: a lock taken after a wait longer than the stale limit is stamped when it is taken', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'pool-mutex-stamp-'));
	try {
		let clock = 1_000_000;
		const store = leaseStore({ dir, mutexStaleMs: 1000, now: () => clock });
		await store.poolId();
		// A live holder keeps the mutex while the clock moves past the stale limit, then lets go.
		await writeFile(path.join(dir, 'mutex'), JSON.stringify({ pid: process.pid, token: 'live', at: clock }));
		setTimeout(() => { clock += 5000; rm(path.join(dir, 'mutex'), { force: true }); }, 100);
		let written = null;
		await store.withMutex(async () => { written = JSON.parse(await readFile(path.join(dir, 'mutex'), 'utf8')); });
		assert.equal(written.at, clock, 'the lock carries the time it was taken, not the time the wait began');
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('keepalive --warm keeps the most recently used idle machines, deletes the rest longest idle first, and spares one with a room still running', { skip: process.platform === 'win32' }, async () => {
	const fake = await fakeBoat();
	try {
		const store = leaseStore({ dir: fake.poolDir });
		const pool = warmBoatPool({ snapshot: 'img', type: 'default', store, log: quiet, roomPorts: [1, 0], startsPerMinute: 6000 });
		const vms = [];
		for (let i = 0; i < 4; i++) vms.push(await pool.startNew());
		for (const vm of vms) { await pool.release(vm); await new Promise(done => setTimeout(done, 20)); }
		// vms[0] was given back first (longest idle) but still has a room running: it must be spared.
		const room = spawn('sleep', ['300'], { cwd: (await mkdir(path.join(fake.home(vms[0].id), 'batch/out/r'), { recursive: true }), path.join(fake.home(vms[0].id), 'batch/out/r')), stdio: 'ignore', detached: true });
		try {
			const spareBox = path.join(fake.dir, 'sandboxes', `${vms[0].id}.json`);
			await writeFile(spareBox, JSON.stringify({ ...JSON.parse(await readFile(spareBox, 'utf8')), archiveAfter: new Date(Date.now() + 5 * 60_000).toISOString() }));
			const run = await runBoatPoolCli(['keepalive', '--warm', '2', '--grace', '0'], { env: { ...process.env, ROOM_BATCH_POOL_DIR: fake.poolDir } });
			assert.equal(run.status, 0, run.stdout + run.stderr);
			assert.ok(fake.exists(vms[3].id) && fake.exists(vms[2].id), 'the two most recently used stay warm');
			assert.equal(fake.exists(vms[1].id), false, 'an idle one beyond the warm two is deleted');
			assert.ok(fake.exists(vms[0].id), 'the one with a room still running is spared');
			const box = JSON.parse(await readFile(path.join(fake.dir, 'sandboxes', `${vms[0].id}.json`), 'utf8'));
			assert.ok(Date.parse(box.archiveAfter) - Date.now() > 50 * 60_000, 'the spared machine got its deadline pushed back');
			assert.match(run.stdout, /1 deleted, 1 kept \(in use, or work on them\)/);
		} finally { room.kill('SIGKILL'); }
		store.stop();
	} finally { await fake.close(); }
});

test('a live batch keeps its lease however stale its heartbeat, and --machines refuses its machine and names it', { skip: process.platform !== 'linux' }, async () => {
	const fake = await fakeBoat();
	try {
		// The holder: a real live process, recorded with its start time, whose heartbeat stopped 10 minutes ago.
		const holder = spawn(process.execPath, ['-e', 'setTimeout(() => {}, 60000)'], { stdio: 'ignore' });
		try {
			const { processStart } = await import('../../scripts/quality/lib/pool-leases.mjs');
			const made = await warm(fake).startNew();
			const leaseFile = path.join(fake.poolDir, 'leases', `${made.name}.json`);
			const stale = Date.now() - 10 * 60_000;
			await writeFile(leaseFile, JSON.stringify({ token: 'theirs', pid: holder.pid, pidStart: processStart(holder.pid), batch: 'rr-pack', heartbeatAt: stale }));
			await assert.rejects(warm(fake, { machines: [made.id] }).create(), /no machine named with --machines is free: 1 held by a live batch: rbpool-\S+ by batch rr-pack \(pid \d+\)/);
			assert.equal(JSON.parse(await readFile(leaseFile, 'utf8')).token, 'theirs', 'the live lease was not broken');
			// The same pid under a different start time is a reused pid: that lease is stale.
			await writeFile(leaseFile, JSON.stringify({ token: 'theirs', pid: holder.pid, pidStart: '1', batch: 'rr-pack', heartbeatAt: Date.now() }));
			assert.equal((await warm(fake, { machines: [made.id] }).create()).id, made.id);
		} finally { holder.kill('SIGKILL'); }
	} finally { await fake.close(); }
});

test('keepalive --warm never deletes a pool machine matching --keep, and a lease dropped only to inspect a machine records no idle time', { skip: process.platform === 'win32' }, async () => {
	const fake = await fakeBoat();
	try {
		const store = leaseStore({ dir: fake.poolDir });
		const pool = warmBoatPool({ snapshot: 'img', type: 'default', store, log: quiet, roomPorts: [1, 0], startsPerMinute: 6000 });
		const vm = await pool.startNew();
		await pool.release(vm);
		const before = (await store.idleSince())[vm.name];
		await store.take([vm.name]);
		await store.drop(vm.name, { idle: false });
		assert.equal((await store.idleSince())[vm.name], before, 'an inspection lease leaves the idle time alone');
		const run = await runBoatPoolCli(['keepalive', '--warm', '0', '--grace', '0', '--keep', 'rbpool-'], { env: { ...process.env, ROOM_BATCH_POOL_DIR: fake.poolDir } });
		assert.equal(run.status, 0, run.stdout + run.stderr);
		assert.ok(fake.exists(vm.id), 'a pool machine matching --keep is not deleted');
		assert.match(run.stdout, /0 deleted/);
		store.stop();
	} finally { await fake.close(); }
});

test('idle records: gone machines are forgotten, a dead batch counts from its last heartbeat, and only a batch give-back writes one', { skip: process.platform === 'win32' }, async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'pool-idle-'));
	try {
		let clock = 1_000_000;
		const store = leaseStore({ dir, now: () => clock });
		for (const name of ['alive', 'gone', 'late']) { await store.take([name]); clock += 1000; await store.drop(name); }
		// 'late' was given back at or after the listing was read: its machine may be newer than the listing, so it stays.
		assert.equal(await store.forgetGone(['alive'], 1_002_500), 1);
		assert.deepEqual(Object.keys(await store.idleSince()).sort(), ['alive', 'late']);
		await assert.rejects(store.forgetGone([], undefined), /needs the time/);
		// A batch that died holding 'alive' long after its give-back: breaking that lease moves the idle time to its last beat.
		await writeFile(path.join(dir, 'leases/alive.json'), JSON.stringify({ token: 'dead', pid: 999999999, batch: 'gone-batch', heartbeatAt: 5_000_000 }));
		clock = 9_000_000;
		assert.equal(await store.take(['alive']), 'alive');
		assert.equal((await store.idleSince()).alive, 5_000_000);
		await store.drop('alive', { idle: false });
		// An older heartbeat never moves a newer record back.
		await writeFile(path.join(dir, 'leases/alive.json'), JSON.stringify({ token: 'dead', pid: 999999999, heartbeatAt: 10 }));
		await store.take(['alive']);
		assert.equal((await store.idleSince()).alive, 5_000_000);
		await store.drop('alive', { idle: false });
		// keepalive killed while it held a lease to delete the machine: that lease ran no room and moves nothing.
		await writeFile(path.join(dir, 'leases/alive.json'), JSON.stringify({ token: 'dead', pid: 999999999, batch: 'boat-pool keepalive', heartbeatAt: 8_000_000 }));
		assert.equal(await store.clear('alive'), true);
		assert.equal((await store.idleSince()).alive, 5_000_000);
		store.stop();
	} finally { await rm(dir, { recursive: true, force: true }); }
	const fake = await fakeBoat();
	try {
		const store = leaseStore({ dir: fake.poolDir });
		const pool = warmBoatPool({ snapshot: 'img', type: 'default', store, log: quiet, roomPorts: [1, 0], startsPerMinute: 6000 });
		const made = await pool.startNew();
		await pool.release(made);
		await store.forgetIdle(made.name);
		// A machine set aside after a failed check is not idle in the pool: no record either.
		const vm = await pool.create();
		await pool.destroy(vm);
		assert.equal((await store.idleSince())[vm.name], undefined, 'a set-aside machine gets no idle record');
		// A start that fails leaves no record under the name it reserved for a machine that never came.
		await rm(path.join(fake.dir, 'boat.mjs'));
		await writeFile(path.join(fake.dir, 'boat.mjs'), "console.error('boat is down'); process.exit(1);\n");
		await assert.rejects(pool.startNew(), /boat is down/);
		assert.deepEqual(Object.keys(await store.idleSince()), [], 'no record for a machine that was never made');
		store.stop();
	} finally { await fake.close(); }
});

test('explicitly selected machines record give-back only for members of this pool', { skip: process.platform === 'win32' }, async () => {
	const fake = await fakeBoat();
	try {
		let clock = Date.now();
		const store = leaseStore({ dir: fake.poolDir, now: () => clock });
		const pool = warm(fake, { store });
		const made = await pool.startNew();
		await pool.release(made);
		const snapshotsBefore = (await fake.calls('snapshots')).length;
		const named = warm(fake, { store, machines: [made.id] });
		const vm = await named.create();
		clock += 1000;
		await named.release(vm);
		assert.equal((await store.idleSince())[made.name], clock, 'an explicit lease of a pool machine refreshes its idle time');

		const unchecked = await named.create();
		const script = path.join(fake.dir, 'boat.mjs');
		await writeFile(script, FAKE_BOAT.replace("else if (command === 'exec') {", "else if (command === 'exec') { out({ success: false, error: 'api unavailable' }); process.exit(0);"));
		clock += 1000;
		await named.release(unchecked);
		assert.equal((await store.idleSince())[made.name], clock, 'an unchecked return also refreshes its idle time');
		await writeFile(script, FAKE_BOAT);

		const box = path.join(fake.dir, 'sandboxes', `${made.id}.json`);
		const otherPool = (await store.poolId()) + '0';
		const externalName = machineName({ poolId: otherPool, type: 'default', snapshot: 'img', snapshotId: 'sid-1' });
		await writeFile(box, JSON.stringify({ ...JSON.parse(await readFile(box, 'utf8')), name: externalName }));
		const external = warm(fake, { store, machines: [made.id] });
		await external.release(await external.create());
		assert.equal((await store.idleSince())[externalName], undefined, 'a different pool has no idle record here');
		assert.equal((await fake.calls('snapshots')).length, snapshotsBefore, 'explicit selection needs no snapshot lookup');
		store.stop();
	} finally { await fake.close(); }
});

test('keepalive ranks idle machines by when they were last used and forgets gone ones; prune forgets them too', { skip: process.platform === 'win32' }, async () => {
	const fake = await fakeBoat();
	try {
		const store = leaseStore({ dir: fake.poolDir });
		const pool = warmBoatPool({ snapshot: 'img', type: 'default', store, log: quiet, roomPorts: [1, 0], startsPerMinute: 6000 });
		const [old, used, fresh] = [await pool.startNew(), await pool.startNew(), await pool.startNew()];
		for (const vm of [old, used]) await pool.release(vm);
		const idleDir = path.join(fake.poolDir, 'idle');
		const hoursAgo = hours => Date.now() - hours * 3_600_000;
		// 'old' was given back 2 hours ago; 'used' too, but a batch then used it and died holding it a minute ago; 'fresh' has no idle record.
		for (const vm of [old, used, fresh]) {
			const box = path.join(fake.dir, 'sandboxes', `${vm.id}.json`);
			await writeFile(box, JSON.stringify({ ...JSON.parse(await readFile(box, 'utf8')), createdAt: new Date(hoursAgo(2)).toISOString() }));
		}
		await writeFile(path.join(idleDir, `${old.name}.json`), JSON.stringify({ at: hoursAgo(2) }));
		await writeFile(path.join(idleDir, `${used.name}.json`), JSON.stringify({ at: hoursAgo(2) }));
		// A newer inspection lease must neither move 'old' ahead of 'used' nor prevent its deletion.
		await writeFile(path.join(fake.poolDir, 'leases', `${old.name}.json`), JSON.stringify({ token: 'dead', pid: 999999999, batch: 'boat-pool keepalive', heartbeatAt: Date.now() }));
		await writeFile(path.join(fake.poolDir, 'leases', `${used.name}.json`), JSON.stringify({ token: 'dead', pid: 999999999, batch: 'b', heartbeatAt: hoursAgo(1 / 60) }));
		store.stop();
		await writeFile(path.join(fake.poolDir, 'leases', `${fresh.name}.json`), JSON.stringify({ token: 'dead', pid: 999999999, batch: 'b' }));
		// Records of machines long gone: one of this pool, one of a named machine.
		await writeFile(path.join(idleDir, 'rbpool-gone-default-img-00000000-1.json'), JSON.stringify({ at: hoursAgo(30) }));
		await writeFile(path.join(idleDir, 'named-box-1.json'), JSON.stringify({ at: hoursAgo(6) }));
		const run = args => runBoatPoolCli(args, { env: { ...process.env, ROOM_BATCH_POOL_DIR: fake.poolDir } });
		const kept = await run(['keepalive', '--warm', '1', '--grace', '30']);
		assert.equal(kept.status, 0, kept.stdout + kept.stderr);
		assert.match(kept.stdout, /forgot the idle records of 2 machines that no longer exist/);
		assert.ok(fake.exists(used.id), 'the machine a batch used a minute ago is the warm one');
		assert.equal(fake.exists(old.id), false, 'the longest idle machine is deleted');
		assert.match(kept.stdout, /idle 120 min\)/, 'its idle time is the real two hours');
		assert.equal(fake.exists(fresh.id), false, 'the machine with no record counts as idle from when it was made, not forever');
		assert.match(kept.stdout, /idle 120 min \(no idle record: counted from when it was made\)/);
		assert.doesNotMatch(kept.stdout, /since before idle times were kept/);
		assert.deepEqual(readdirSync(idleDir).sort(), [`${used.name}.json`], 'only the machine still there keeps a record');
		// prune: a record whose machine went away between runs is forgotten as well.
		await writeFile(path.join(idleDir, 'rbpool-gone-default-img-00000000-2.json'), JSON.stringify({ at: hoursAgo(1) }));
		const pruned = await run(['prune']);
		assert.equal(pruned.status, 0, pruned.stdout + pruned.stderr);
		assert.match(pruned.stdout, /forgot 1 idle records of machines that no longer exist/);
		assert.deepEqual(readdirSync(idleDir), [`${used.name}.json`]);
		assert.ok(JSON.parse(readFileSync(path.join(idleDir, `${used.name}.json`), 'utf8')).at > hoursAgo(0.1), 'its record holds the dead batch\'s last heartbeat');
		assert.equal(existsSync(path.join(fake.poolDir, 'leases', `${used.name}.json`)), false, 'the stale lease is cleared');
	} finally { await fake.close(); }
});

test('a lock file another process holds or is deleting reads as held on Windows, not as an error', async () => {
	const { lockHeld, lockWait } = await import('../../scripts/quality/lib/pool-leases.mjs');
	const error = code => Object.assign(new Error(code), { code });
	assert.equal(lockHeld(error('EEXIST'), 'linux'), true);
	assert.equal(lockHeld(error('EEXIST'), 'win32'), true);
	for (const code of ['EPERM', 'EBUSY']) {
		assert.equal(lockHeld(error(code), 'win32'), true, `${code} on Windows: a lock being held or released`);
		assert.equal(lockHeld(error(code), 'linux'), false, `${code} elsewhere is a real error`);
	}
	assert.equal(lockHeld(error('EACCES'), 'win32'), false, 'EACCES is a permanent condition on Windows');
	// A Windows code is waited on only for a few seconds: a folder that refuses the file fails, never hangs.
	let t = 0;
	const waits = lockWait({ platform: 'win32', clock: () => t, heldMs: 5_000 });
	assert.equal(waits(error('EPERM')), true);
	t = 4_000; assert.equal(waits(error('EBUSY')), true);
	t = 4_500; assert.equal(waits(error('EEXIST')), true, 'a real lock resets the wait');
	t = 9_000; assert.equal(waits(error('EPERM')), true);
	t = 14_001; assert.throws(() => waits(error('EPERM')), /EPERM/);
	assert.throws(() => lockWait({ platform: 'linux' })(error('EPERM')), /EPERM/);
	assert.equal(lockHeld(error('ENOSPC'), 'win32'), false);
	assert.equal(lockHeld(null, 'win32'), false);
});

test('an exit-code room (no rows file) is judged by its exit code and own JSON, as the benchmark scorer judges it', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-exit-only-'));
	try {
		const EXIT = 'node scripts/quality/test-lavawork-live.mjs $OUT $JAR';
		const rooms = parseCommands(`@lava-a.c1 ${EXIT}\n@lava-b ${EXIT}\n@lava-c ${EXIT}\n@lava-d ${EXIT}`, ['new']);
		const own = async (name, value) => { const dir = path.join(out, 'rooms', name, 'new'); await mkdir(dir, { recursive: true }); if (value) await writeFile(path.join(dir, 'report.json'), JSON.stringify(value)); };
		await own('lava-a.c1', { runs: [{ died: false, damageTaken: 2 }] });
		await own('lava-b', { runs: [{ died: false }] });
		await own('lava-c', { runs: [{ died: true, damageTaken: 20 }] });
		await own('lava-d', null);
		const exits = { 'lava-a.c1': 0, 'lava-b': 1, 'lava-c': 0, 'lava-d': 0 };
		const outcomes = Object.entries(exits).map(([name, exit]) => ({ room: name, lost: false, worker: 'vm1', attempts: 1, arms: { new: { exit, seconds: 30 } } }));
		// lava-c's bar is survival (bar "none"), so its exit 0 with a death is a fail; lava-d's has no death record.
		const meta = { 'lava-a': { room: 'lava-a' }, 'lava-c': { room: 'lava-c', bar: 'none' }, 'lava-d': { room: 'lava-d', bar: 'none' } };
		const merged = await mergeArms({ out, rooms, arms: ['new'], outcomes, meta });
		const totals = armTotals(merged.new);
		assert.deepEqual([totals.pass, totals.fail, totals.invalid, totals.notStarted], [1, 2, 1, 0]);
		assert.equal(totals.deaths, null, 'lava-d recorded no deaths, so the total is unknown');
		const text = formatSummary({ batch: { name: 'b', code: 'abc12345' }, merged, arms: ['new'], wallSeconds: 10, vms: 1, rooms });
		assert.match(text, /^lava-a\.c1: pass d=0 dmg=2 /m);
		assert.match(text, /^lava-b: fail /m);
		assert.match(text, /^lava-c: fail d=1 dmg=20 /m);
		assert.match(text, /^lava-d: INVALID /m);
		assert.doesNotMatch(text, /no rows/);
		const { armValidRuns } = await import('../../scripts/quality/lib/room-batch-core.mjs');
		const script = 'scripts/quality/test-lavawork-live.mjs';
		assert.deepEqual(await armValidRuns(path.join(out, 'rooms', 'lava-a.c1', 'new'), { exit: 0 }, { script }), { valid: 1, rows: 1 });
		assert.deepEqual(await armValidRuns(path.join(out, 'rooms', 'lava-b', 'new'), { exit: 3 }, { script }), { valid: 0, rows: 1 });
		// With its survival bar, lava-d's run (no death record) is no valid run for --valid either, as the merge reads it.
		assert.deepEqual(await armValidRuns(path.join(out, 'rooms', 'lava-d', 'new'), { exit: 0 }, { script, bar: meta['lava-d'] }), { valid: 0, rows: 1 });
		// A finishRun fixture with no selector that crashed before writing its rows is INVALID, not an exit-code fail.
		const water = parseCommands('@water-x node scripts/quality/test-water-live.mjs $OUT $JAR', ['new']);
		await mkdir(path.join(out, 'rooms', 'water-x', 'new'), { recursive: true });
		const crash = await mergeArms({ out, rooms: water, arms: ['new'], outcomes: [{ room: 'water-x', lost: false, worker: 'vm1', attempts: 1, arms: { new: { exit: 1, seconds: 2 } } }] });
		assert.deepEqual([armTotals(crash.new).fail, armTotals(crash.new).invalid], [0, 1]);
		assert.deepEqual(await armValidRuns(path.join(out, 'rooms', 'water-x', 'new'), { exit: 1 }, { script: 'scripts/quality/test-water-live.mjs' }), { valid: 0, rows: null });
		// A line that plans several rows is a finishRun fixture: writing nothing means it crashed, so all three stay INVALID.
		const crashed = parseCommands(`@build-x BUILD_ONLY=a,b,c ${LINE}`, ['new']);
		await mkdir(path.join(out, 'rooms', 'build-x', 'new'), { recursive: true });
		const broken = await mergeArms({ out, rooms: crashed, arms: ['new'], outcomes: [{ room: 'build-x', lost: false, worker: 'vm1', attempts: 1, arms: { new: { exit: 1, seconds: 2 } } }] });
		assert.deepEqual([armTotals(broken.new).fail, armTotals(broken.new).invalid, broken.new.summary.status], [0, 3, 'INVALID']);
		assert.deepEqual(await armValidRuns(path.join(out, 'rooms', 'build-x', 'new'), { exit: 1 }, { linePlanned: 3 }), { valid: 0, rows: null });
		// A finishRun summary without its rows file is missing evidence, never an exit-code pass.
		const orphan = parseCommands(`@orphan ${EXIT}`, ['new']);
		await mkdir(path.join(out, 'rooms', 'orphan', 'new'), { recursive: true });
		await writeFile(path.join(out, 'rooms', 'orphan', 'new', 'result-summary.json'), JSON.stringify({ planned: 3, status: 'PASS' }));
		const lostRows = await mergeArms({ out, rooms: orphan, arms: ['new'], outcomes: [{ room: 'orphan', lost: false, worker: 'vm1', attempts: 1, arms: { new: { exit: 0, seconds: 2 } } }] });
		assert.deepEqual([armTotals(lostRows.new).pass, lostRows.new.summary.status], [0, 'INVALID']);
		assert.deepEqual(await armValidRuns(path.join(out, 'rooms', 'orphan', 'new'), { exit: 0 }, { script }), { valid: 0, rows: null });
		// A line through with-jar.mjs is read by the fixture after the wrapper.
		const { lineScript } = await import('../../scripts/quality/lib/room-batch-core.mjs');
		assert.equal(lineScript(parseCommands('@w node scripts/quality/lib/with-jar.mjs $JAR scripts/quality/test-end-refill-live.mjs $OUT', ['new'])[0], 'new'), 'scripts/quality/test-end-refill-live.mjs');
		// An arm that never launched did not start its row.
		const unlaunched = await mergeArms({ out, rooms: rooms.slice(1, 2), arms: ['new'], outcomes: [{ room: 'lava-b', lost: false, worker: 'vm1', attempts: 1, arms: { new: { error: 'spawn failed' } } }] });
		assert.deepEqual([armTotals(unlaunched.new).invalid, armTotals(unlaunched.new).notStarted, armTotals(unlaunched.new).deaths, armTotals(unlaunched.new).damage], [1, 1, null, null]);
	} finally { await rm(out, { recursive: true, force: true }); }
});

});

test('a new machine gets its first room only once its image has fully arrived', { skip: process.platform === 'win32' }, async () => {
	const savedPoll = process.env.ROOM_BATCH_HYDRATE_POLL_MS;
	process.env.ROOM_BATCH_HYDRATE_POLL_MS = '20';
	const fake = await fakeBoat({ FAKE_BOAT_HYDRATE_MS: '80' });
	try {
		const began = Date.now();
		const vm = await warm(fake).create();
		assert.ok(Date.now() - began >= 75, 'create waited for hydration');
		const infos = (await fake.calls('info')).filter(args => args[1] === vm.id);
		assert.ok(infos.length >= 2, 'it asked boat until the machine said hydrated');
	} finally { if (savedPoll === undefined) delete process.env.ROOM_BATCH_HYDRATE_POLL_MS; else process.env.ROOM_BATCH_HYDRATE_POLL_MS = savedPoll; await fake.close(); }
});

test('the summary flags a room that hurt or moved the body before play start, and leaves clean rooms as they were', async () => {
	const out = await mkdtemp(path.join(os.tmpdir(), 'room-batch-preplay-'));
	try {
		const rooms = parseCommands(`@clean ${LINE}\n@dipped ${LINE}\n@unread ${LINE}`, ['new']);
		await writeRoom(out, 'clean', 'new', [row('spot-a', { preplay: { standDamage: 0, placedDamage: 0, placedMoved: 0.1 } })]);
		await writeRoom(out, 'dipped', 'new', [row('spot-b', { preplay: { standDamage: 4.5, placedDamage: 0, placedMoved: 2.3 } })]);
		await writeRoom(out, 'unread', 'new', [row('spot-c', { preplay: { standDamage: null, placedDamage: 0, placedMoved: null } })]);
		const outcomes = ['clean', 'dipped', 'unread'].map(room => ({ room, lost: false, worker: 'vm1', attempts: 1, arms: { new: { exit: 0, seconds: 5 } } }));
		const merged = await mergeArms({ out, rooms, arms: ['new'], outcomes });
		const text = formatSummary({ batch: { name: 'b', code: 'abcdef12' }, merged, arms: ['new'], wallSeconds: 1, vms: 1, rooms });
		assert.match(text, /^clean: pass d=0 dmg=0 \d/m);
		assert.match(text, /^dipped: pass d=0 dmg=0 BEFORE-START\(stand dmg=4\.5 moved=2\.3\) /m);
		// An unreadable value is shown as unknown, never dropped as clean.
		assert.match(text, /^unread: pass d=0 dmg=0 BEFORE-START\(stand dmg=\? moved=\?\) /m);
	} finally { await rm(out, { recursive: true, force: true }); }
});
