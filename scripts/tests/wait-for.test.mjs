import test from 'node:test';
import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { once } from 'node:events';
import { chmodSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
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

const intermediate = 'Client mixin verification passed (18 checks); Minecraft client main was not invoked.\n';

test('a running build can pass a client check before failing. Only an explicit signal returns early', { skip }, async t => {
	const file = path.join(folder(t), "builder's log");
	writeFileSync(file, intermediate + "it's ready\n");
	const args = [file, '--pid', String(process.pid), '--timeout', '1'];
	const [pending, ready, failed] = await Promise.all([
		wait([...args, '--match', 'passed|finished']),
		wait([...args, '--match', "^it's ready$", '--signal']),
		wait([...args, '--match', 'passed', '--fail', "^it's ready$", '--signal']),
	]);
	assert.equal(pending.code, 3, pending.out);
	assert.equal(ready.code, 0, ready.out);
	assert.equal(failed.code, 1, failed.out);

	const dead = spawnSync('sh', ['-c', 'exit 9']).pid;
	const result = await wait([file, '--pid', String(dead), '--match', 'passed|finished', '--timeout', '2']);
	assert.equal(result.code, 1, result.out);
});

test('only an exact final status for the requested job can confirm success', { skip }, async t => {
	const dir = folder(t);
	const cases = [
		['wait-for-exit run.1 0', 0],
		['wait-for-exit run.1 7', 1],
		['wait-for-exit runX1 0', 1],
		['wait-for-exit run.1 0\nrun failed', 1],
		['wait-for-exit run.1 0 trailing', 1],
		['', 1],
	];
	const dead = spawnSync('sh', ['-c', 'exit 0']).pid;
	await Promise.all(cases.map(async ([last, expected], i) => {
		const file = path.join(dir, `job's log ${i}`);
		writeFileSync(file, intermediate + last + '\n');
		const result = await wait([file, '--job', 'run.1', '--pid', String(dead), '--timeout', '2']);
		assert.equal(result.code, expected, result.out);
	}));
});

test('Linux recognizes an unreaped failure and reads the final write before deciding', { skip: process.platform !== 'linux' }, async t => {
	const file = path.join(folder(t), 'log');
	for (const [last, status, expected] of [['', 9, 1], ['wait-for-exit build 9', 9, 1], ['wait-for-exit build 0', 0, 0]]) {
		const child = spawn('sh', ['-c', 'printf "%s\\n" "$1" > "$2"; exit "$3"', 'sh', intermediate + last, file, String(status)]);
		const exited = once(child, 'exit');
		// Keep the event loop blocked so it cannot reap this child until the waiter answers.
		const result = spawnSync(process.execPath, [script, file, '--job', 'build', '--pid', String(child.pid), '--timeout', '2'], { encoding: 'utf8', timeout: 10_000 });
		assert.match(readFileSync(`/proc/${child.pid}/status`, 'utf8'), /^State:\s+Z/m);
		assert.equal((await exited)[0], status);
		assert.equal(result.status, expected, result.stdout + result.stderr);
	}
});

test('a stopped writer can resume, so even a success line must wait for exit', { skip: process.platform !== 'linux' }, async t => {
	const file = path.join(folder(t), 'log');
	writeFileSync(file, 'wait-for-exit build 0\n');
	const child = spawn('sh', ['-c', 'kill -STOP $$; exit 0']);
	t.after(() => child.kill('SIGKILL'));
	const args = [file, '--job', 'build', '--pid', String(child.pid), '--timeout', '1'];
	const stopped = await wait(args);
	assert.match(readFileSync(`/proc/${child.pid}/status`, 'utf8'), /^State:\s+T/m);
	assert.equal(stopped.code, 3, stopped.out);
	const exited = once(child, 'exit');
	child.kill('SIGCONT');
	assert.equal((await exited)[0], 0);
	assert.equal((await wait(args)).code, 0);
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
	const invalid = [
		[file], ['--match', 'x'], [file, '--match', '(open'], [file, '--match', 'x', '--timeout', 'soon'],
		[file, '--match', 'x', '--pid', '1; true'], [file, '--match', 'x', '--signal'],
		[file, '--job', 'build'], [file, '--job', 'build', '--pid', '1', '--match', 'x'],
		[file, '--job', 'build', '--pid', '1', '--signal'], [file, '--pid', '1', '--job', 'bad id'],
	];
	for (const args of invalid) assert.equal((await wait(args)).code, 2, args.join(' '));
});
