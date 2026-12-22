import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { existsSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { HEAVY_TEST_WEIGHTS, WINDOWS_HEAVY_TEST_WEIGHTS, defaultShardWeights, parseShardFlag, partitionShard, runWorker, topLevelTestTimes } from '../scripts/run-public-suite.mjs';

test('parseShardFlag parses both = and space forms and strips --test-shard from remaining args', () => {
	assert.deepEqual(parseShardFlag(['--test-timeout=120000', '--test-shard=2/3', 'test/a.test.mjs']), {
		shard: { index: 2, total: 3 },
		rest: ['--test-timeout=120000', 'test/a.test.mjs'],
	});
	assert.deepEqual(parseShardFlag(['--test-shard', '1/2']), { shard: { index: 1, total: 2 }, rest: [] });
	assert.deepEqual(parseShardFlag(['--test-timeout=60000']), { shard: null, rest: ['--test-timeout=60000'] });
	assert.throws(() => parseShardFlag(['--test-shard=0/2']), /Invalid --test-shard/);
	assert.throws(() => parseShardFlag(['--test-shard=3/2']), /Invalid --test-shard/);
	assert.throws(() => parseShardFlag(['--test-shard=bad']), /Invalid --test-shard/);
});

test('partitionShard assigns every file to exactly one shard and balances heavy files', () => {
	const files = [
		...Object.keys(HEAVY_TEST_WEIGHTS),
		...Array.from({ length: 40 }, (_, i) => `test/light-${String(i).padStart(2, '0')}.test.mjs`),
	].sort();
	for (const total of [1, 2, 3, 4]) {
		const shards = Array.from({ length: total }, (_, idx) => partitionShard(files, idx + 1, total, HEAVY_TEST_WEIGHTS));
		const seen = shards.flat();
		assert.equal(seen.length, files.length, `total=${total}: no missing or duplicated files`);
		assert.deepEqual([...seen].sort(), files, `total=${total}: union matches input files exactly`);
		if (total === 2) {
			const load = (list) => list.reduce((sum, f) => sum + (HEAVY_TEST_WEIGHTS[f] ?? 1), 0);
			assert.ok(Math.abs(load(shards[0]) - load(shards[1])) <= 2, `2-shard loads stay balanced: ${load(shards[0])} vs ${load(shards[1])}`);
		}
	}
	assert.equal(defaultShardWeights('win32'), WINDOWS_HEAVY_TEST_WEIGHTS);
	assert.equal(defaultShardWeights('linux'), HEAVY_TEST_WEIGHTS);
	const winFiles = [...Object.keys(WINDOWS_HEAVY_TEST_WEIGHTS), ...Array.from({ length: 20 }, (_, i) => `test/wlight-${String(i).padStart(2, '0')}.test.mjs`)].sort();
	const winS1 = partitionShard(winFiles, 1, 2, WINDOWS_HEAVY_TEST_WEIGHTS);
	const winS2 = partitionShard(winFiles, 2, 2, WINDOWS_HEAVY_TEST_WEIGHTS);
	assert.deepEqual([...winS1, ...winS2].sort(), winFiles);
	const winLoad = (list) => list.reduce((sum, f) => sum + (WINDOWS_HEAVY_TEST_WEIGHTS[f] ?? 1), 0);
	assert.ok(Math.abs(winLoad(winS1) - winLoad(winS2)) <= 3, `Windows 2-shard loads stay balanced: ${winLoad(winS1)} vs ${winLoad(winS2)}`);
});

test('a shard with nothing to test fails, and every heavy file it balances still exists', () => {
	const root = fileURLToPath(new URL('../', import.meta.url));
	const run = spawnSync(process.execPath, ['scripts/run-public-suite.mjs', '--test-shard=99999/99999'], { cwd: root, encoding: 'utf8' });
	assert.equal(run.status, 1, run.stdout + run.stderr);
	assert.match(run.stderr, /shard 99999\/99999 selected no test files/);
	const stale = [...Object.keys(HEAVY_TEST_WEIGHTS), ...Object.keys(WINDOWS_HEAVY_TEST_WEIGHTS)].filter((file) => !existsSync(root + file));
	assert.deepEqual(stale, []);
});

test('the slow-test report reads each top-level test once, not its subtests', () => {
	const report = ['TAP version 13', '# Subtest: outer', '    # Subtest: inner', '    ok 1 - inner', '      ---', '      duration_ms: 5', '      ...', '    1..1', 'ok 1 - outer', '  ---', '  duration_ms: 12.5', '  ...', 'not ok 2 - failed', '  ---', '  duration_ms: 7', '  ...', '# duration_ms 20'].join('\r\n');
	assert.deepEqual(topLevelTestTimes(report), [{ title: 'outer', ms: 12.5 }, { title: 'failed', ms: 7 }]);
});

test('a test process that stays open after its last test is killed and reported, not waited for', async () => {
	const dir = mkdtempSync(path.join(os.tmpdir(), 'stuck-suite-'));
	try {
		const file = path.join(dir, 'left-open.test.mjs');
		// It passes, but leaves a timer running, and a child process that holds the output pipe.
		writeFileSync(file, `import test from 'node:test'; import { spawn } from 'node:child_process';
			test('passes', () => { setInterval(() => {}, 1000); spawn(process.execPath, ['-e', 'setTimeout(() => {}, 20000)'], { stdio: 'inherit', cwd: ${JSON.stringify(os.tmpdir())} }); });`);
		const env = { ...process.env };
		delete env.NODE_TEST_CONTEXT;
		const startedAt = Date.now();
		const result = await runWorker(['--test', '--test-reporter=tap', '--experimental-test-isolation=none', file], { cwd: dir, env, limitMs: 2_500 });
		assert.ok(Date.now() - startedAt < 15_000);
		assert.equal(result.signal, 'SIGKILL');
		assert.match(result.stderr, /still running after 3 s, killed/);
	} finally { rmSync(dir, { recursive: true, force: true, maxRetries: 10, retryDelay: 100 }); }
});
