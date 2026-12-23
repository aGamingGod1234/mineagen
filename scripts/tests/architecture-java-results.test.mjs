import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { javaSuites } from '../architecture/coverage.mjs';
import { javaResults } from '../architecture/java-results.mjs';

const names = javaSuites;
const rows = names.map(name => 'PASS: Java suite ' + name + ' 2');
const task = '> Task :verifyCore';
const total = 'PASS: 1000 protocol and core assertions';
const success = 'BUILD SUCCESSFUL in 9s';
const log = (results = rows) => [task, ...results, total, success].join('\n');

test('parallel results can arrive in any order among unrelated Gradle output', () => {
	const results = ['> Task :jar', task, 'diagnostic', ...rows.toReversed(), total, '> Task :check', success];
	assert.deepEqual(javaResults(results.join('\r\n')), { suites: names.length, assertions: 2 * names.length, core: 1000 });
});

test('a core pass alone cannot cover even one skipped gameplay suite', () => {
	assert.throws(() => javaResults(log([])), /Missing Java suite/);
	for (const [i, name] of names.entries()) {
		assert.throws(() => javaResults(log(rows.toSpliced(i, 1))), new RegExp(name));
	}
});

test('rejects duplicate, substituted, malformed or inconsistent results', () => {
	for (const invalid of [rows[1], 'PASS: Java suite UnknownVerification 2', 'trace ' + rows[0], rows[0] + ' extra',
		...['0', '-1', '1.5', '1e2', '2147483648'].map(count => rows[0].replace(/2$/, count))]) {
		assert.throws(() => javaResults(log([invalid, ...rows.slice(1)])));
	}
	assert.throws(() => javaResults(log([...rows, rows[0]])), /repeated/);
	assert.throws(() => javaResults(log().replace('1000', '1')), /core total/);
});

test('requires one executed task, a subsequent positive core pass and a successful build', () => {
	for (const invalid of ['', task + ' SKIPPED', task + ' UP-TO-DATE', task + '\n' + task]) {
		assert.throws(() => javaResults(log().replace(task, invalid)));
	}
	for (const invalid of ['', 'trace ' + total, total + ' extra', total.replace('1000', '0'), total + '\n' + total]) {
		assert.throws(() => javaResults(log().replace(total, invalid)));
	}
	assert.throws(() => javaResults([task, total, ...rows, success].join('\n')));
	assert.throws(() => javaResults(log().replace(success, 'BUILD FAILED in 9s')));
	assert.throws(() => javaResults(log().replace(success, '')));
	assert.throws(() => javaResults(log() + '\n' + log()));
});

test('the CLI emits its pass line only for a complete log', t => {
	const dir = mkdtempSync(join(tmpdir(), 'java-results-'));
	t.after(() => rmSync(dir, { recursive: true, force: true }));
	const script = fileURLToPath(new URL('../architecture/java-results.mjs', import.meta.url));
	const file = join(dir, 'core.log');
	const run = (...args) => spawnSync(process.execPath, [script, ...args], { encoding: 'utf8' });
	assert.equal(run().status, 1);
	writeFileSync(file, log([]));
	const incomplete = run(file);
	assert.equal(incomplete.status, 1);
	assert.match(incomplete.stderr, /Missing Java suite/);
	assert.equal(incomplete.stdout, '');
	writeFileSync(file, log());
	const complete = run(file);
	assert.equal(complete.status, 0, complete.stderr);
	assert.equal(complete.stdout.trimEnd().split('\n').at(-1), 'PASS: Java architecture checks');
});
