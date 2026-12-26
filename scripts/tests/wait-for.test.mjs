import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { chmodSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const script = fileURLToPath(new URL('../wait-for.mjs', import.meta.url));
const skip = process.platform === 'win32' && 'the wait is a POSIX shell script';
const folder = t => { const dir = mkdtempSync(path.join(os.tmpdir(), 'wait-for-')); t.after(() => rmSync(dir, { recursive: true, force: true })); return dir; };
const wait = (args, env = {}) => new Promise(resolve => {
	const child = spawn(process.execPath, [script, ...args], { env: { ...process.env, ...env } });
	let out = '';
	child.stdout.on('data', data => { out += data; });
	child.stderr.on('data', data => { out += data; });
	child.on('close', code => resolve({ code, out, at: Date.now() }));
});

test('returns soon after the line is written, in a file that did not exist yet', { skip }, async t => {
	const file = path.join(folder(t), "it's a log.txt");
	const waiting = wait([file, '--match', '^done [0-9]+$', '--timeout', '30']);
	await new Promise(resolve => setTimeout(resolve, 1200));
	const written = Date.now();
	writeFileSync(file, 'start\ndone 7\n');
	const { code, out, at } = await waiting;
	assert.equal(code, 0, out);
	assert.match(out, /done 7/);
	assert.ok(at - written < 10_000, `${at - written} ms`);
});

test('a failure line, a dead process and the timeout each have their own answer', { skip }, async t => {
	const file = path.join(folder(t), 'log');
	writeFileSync(file, 'BUILD FAILED, done\n');
	const dead = spawnSync(process.execPath, ['-e', '']).pid;
	const [failed, gone, wrote, slow] = await Promise.all([
		wait([file, '--match', 'done', '--fail', 'FAILED']),
		wait([file, '--match', 'never', '--pid', String(dead)]),
		wait([file, '--match', 'done', '--pid', String(dead)]),
		wait([file, '--match', 'never', '--pid', String(process.pid), '--timeout', '1']),
	]);
	assert.equal(failed.code, 1, failed.out);
	assert.equal(gone.code, 1, gone.out);
	assert.match(gone.out, /is gone and no line matched/);
	assert.equal(wrote.code, 0, 'a job that finished and exited is done, not failed');
	assert.equal(slow.code, 3, slow.out);
	assert.match(slow.out, /still running after 1 s/);
});

test('a machine is asked over one connection, and a lost one is not an answer about the job', { skip }, async t => {
	const dir = folder(t), file = path.join(dir, 'log'), calls = path.join(dir, 'calls');
	writeFileSync(file, 'done\n');
	writeFileSync(path.join(dir, 'boat'), `#!/bin/sh\necho "$1 $2 $3 $4" >> '${calls}'\n[ "$3" = lost ] && exit 1\nsh -c "$5" || exit 1\n`);
	chmodSync(path.join(dir, 'boat'), 0o755);
	const env = { PATH: `${dir}:${process.env.PATH}` };
	const [there, slow, lost] = await Promise.all([wait([file, '--match', 'done', '--boat', 'bx_1'], env), wait([file, '--match', 'never', '--timeout', '1', '--boat', 'bx_1'], env), wait([file, '--match', 'done', '--boat', 'lost'], env)]);
	assert.equal(there.code, 0, there.out);
	assert.equal(there.out.trim(), 'done');
	// The real command ends with 1 for every exit code that is not 0, so the answer cannot be the exit code.
	assert.equal(slow.code, 3, slow.out);
	assert.equal(lost.code, 4, lost.out);
	assert.match(lost.out, /connection to lost was lost/);
});

test('wrong arguments stop at once', { skip }, async t => {
	const file = path.join(folder(t), 'log');
	for (const args of [[file], ['--match', 'x'], [file, '--match', '(open'], [file, '--match', 'x', '--timeout', 'soon'], [file, '--match', 'x', '--pid', '1; true']]) assert.equal((await wait(args)).code, 2, args.join(' '));
});
