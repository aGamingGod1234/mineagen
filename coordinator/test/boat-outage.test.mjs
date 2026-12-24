import test from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { boatPool, createMachine, launchScript, throughOutage, withBoatRunner } from '../../scripts/quality/lib/boat-pool.mjs';

process.env.ROOM_BATCH_OUTAGE_UNIT_MS = '1';
const GATEWAY = 'request failed (502): <!doctype html> <title>502 — Bad Gateway</title>';

test('a server error of boat\'s own is waited out; any other failure and a long outage are not', async () => {
	let calls = 0;
	assert.equal(await throughOutage(async () => { if (++calls < 3) throw new Error(GATEWAY); return 'yes'; }), 'yes');
	calls = 0;
	await assert.rejects(throughOutage(async () => { calls++; throw new Error('command failed on bx_1 (1): no space left'); }), /no space/);
	assert.equal(calls, 1);
	calls = 0;
	await assert.rejects(throughOutage(async () => { calls++; throw new Error(GATEWAY); }, { waits: [1, 1] }), /502/);
	assert.equal(calls, 3);
	calls = 0;
	await assert.rejects(throughOutage(async () => { calls++; throw new Error(GATEWAY); }, { stopped: () => true }), /502/);
	assert.equal(calls, 1, 'a stopped batch does not wait');
});

test('a room whose start answered 502 is asked for again on the same machine, as the same start', async () => {
	const scripts = [];
	const boat = async args => { scripts.push(args.at(-1)); return JSON.stringify(scripts.length === 1 ? { success: false, error: GATEWAY } : { success: true, stdout: 'started' }); };
	const pool = boatPool({ namePrefix: 'x', log: () => {} }), job = { room: 'a.c1', outDir: '/b/out/a.c1', code: '/b/code' };
	await withBoatRunner(boat, () => pool.start({ id: 'bx_1' }, job));
	assert.equal(scripts.length, 2);
	assert.equal(scripts[0], scripts[1], 'the same start, so a first one that did begin is not begun twice');
	await withBoatRunner(boat, () => pool.start({ id: 'bx_1' }, job));
	assert.notEqual(scripts[2], scripts[0], 'a later try of the room is a new start');
});

test('one start asked for twice begins its room once', { skip: process.platform === 'win32' }, async t => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'boat-once-'));
	t.after(() => rm(dir, { recursive: true, force: true }));
	const helper = path.join(dir, 'helper.mjs'), jobFile = path.join(dir, 'jobs', 'r.json');
	await writeFile(helper, "import { appendFileSync } from 'node:fs'; appendFileSync(process.argv[2] + '.ran', 'x');\n");
	const start = once => spawnSync('bash', ['-c', launchScript({ outDir: path.join(dir, 'out'), code: dir, helper, jobFile, log: path.join(dir, 'log'), node: process.execPath, job: {}, once })], { encoding: 'utf8' }).stdout.trim();
	const ran = async count => { for (const until = Date.now() + 10_000; Date.now() < until;) { const text = await readFile(`${jobFile}.ran`, 'utf8').catch(() => ''); if (text.length >= count) return text.length; await new Promise(done => setTimeout(done, 25)); } return 0; };
	assert.equal(start('one'), 'started');
	assert.equal(await ran(1), 1);
	assert.equal(start('one'), 'started');
	assert.equal(start('two'), 'started');
	assert.equal(await ran(2), 2, 'the repeated start began nothing');
	// A start that could not leave its mark, on a full disk say, is an error, never "started".
	const unmarked = spawnSync('bash', ['-c', launchScript({ outDir: path.join(dir, 'out'), code: dir, helper, jobFile, log: path.join(dir, 'log'), once: 'missing/three' })], { encoding: 'utf8' });
	assert.deepEqual([unmarked.status, unmarked.stdout], [1, '']);
});

test('a machine whose create failed after it was made is deleted once boat answers, or named', async () => {
	const deleted = [];
	const runner = failures => async args => {
		if (args[0] === 'new') throw Object.assign(new Error(`boat new exited 1: ${GATEWAY}`), { stdout: '{"event":"state","id":"bx_9","state":"starting"}\n' });
		if (failures-- > 0) throw new Error(`boat delete exited 1: ${GATEWAY}`);
		deleted.push(args[1]);
		return '{}';
	};
	await assert.rejects(withBoatRunner(runner(2), () => createMachine({ name: 'x' })), /502/);
	assert.deepEqual(deleted, ['bx_9']);
	await assert.rejects(withBoatRunner(runner(99), () => createMachine({ name: 'x' })), /machine bx_9 was created and could not be deleted/);
});
