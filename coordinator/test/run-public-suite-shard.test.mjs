import assert from 'node:assert/strict';
import test from 'node:test';
import { spawnSync } from 'node:child_process';
import { copyFile, mkdir, mkdtemp, readdir, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { HEAVY_TEST_WEIGHTS, WINDOWS_HEAVY_TEST_WEIGHTS, defaultShardWeights, discoverTestFiles, isCi, parseShardFlag, partitionShard, planSelection, selectionReceipt, selectionSummary } from '../scripts/run-public-suite.mjs';

const coordinatorRoot = fileURLToPath(new URL('../', import.meta.url));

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

test('on the real tree, each weight set splits every eligible file into exactly one CI shard', async () => {
	const discovered = await discoverTestFiles(coordinatorRoot);
	const manifest = JSON.parse(await readFile(path.join(coordinatorRoot, 'test/private-inputs.json'), 'utf8'));
	const files = await readdir(path.join(coordinatorRoot, 'test'), { recursive: true });
	const expected = files.filter(file => file.endsWith('.test.mjs')).map(file => 'test/' + file.split(path.sep).join('/')).sort();
	assert.deepEqual(discovered, expected, 'discovery includes every test in nested directories');
	assert.equal(new Set(discovered).size, discovered.length);
	for (const [platform, weights] of [['linux', HEAVY_TEST_WEIGHTS], ['win32', WINDOWS_HEAVY_TEST_WEIGHTS]]) {
		// A weight for a renamed or deleted file balances nothing.
		for (const file of Object.keys(weights)) assert.ok(discovered.includes(file), `${platform} weight names a missing file: ${file}`);
		// Without the archive (public CI) and with it (a runner that holds it).
		for (const archive of [null, 'archive']) {
			const shards = [1, 2].map(index => planSelection({ discovered, manifest, archive, argv: [`--test-shard=${index}/2`], platform, ci: true }));
			const [first, second] = shards;
			assert.equal(first.eligibleDigest, second.eligibleDigest, 'both shards split the same eligible set');
			assert.ok(first.eligible.length > 0 && first.eligible.length <= discovered.length);
			for (const plan of shards) {
				assert.equal(plan.emptyFailure, null, selectionReceipt(plan));
				assert.ok(plan.selected.length > 0);
				assert.equal(plan.weightSet, platform === 'win32' ? 'windows' : 'default');
				assert.deepEqual(plan.selected, partitionShard(plan.eligible, plan.shard.index, 2, weights), 'the runner uses its platform weights');
				for (const file of plan.skippedModules) assert.ok(!plan.selected.includes(file), `an unavailable private module is never selected: ${file}`);
			}
			const union = [...first.selected, ...second.selected];
			assert.equal(new Set(union).size, union.length, `${platform}: no file runs on both shards`);
			assert.deepEqual(union.sort(), [...first.eligible].sort(), `${platform}: every eligible file runs on one shard`);
			assert.equal(first.load.selected + second.load.selected, first.load.eligible);
			const full = planSelection({ discovered, manifest, archive, argv: [], platform, ci: true });
			assert.deepEqual(full.selected, first.eligible, 'a full-suite run selects the same eligible set the shards split');
		}
	}
});

test('selection plan: CI fails empty full-suite and shard runs, explicit private-only requests may select nothing', () => {
	const manifest = { tests: [{ file: 'test/private.test.mjs', test: '*', inputs: ['no-such-private-recording-for-selection-test.json'] }] };
	const discovered = ['test/private.test.mjs', 'test/public.test.mjs'];
	const plan = argv => planSelection({ discovered, manifest, archive: null, argv, platform: 'linux', ci: true });
	const full = plan([]);
	assert.equal(full.emptyFailure, null);
	assert.deepEqual(full.selected, ['test/public.test.mjs']);
	assert.match(selectionReceipt(full), /^Test selection: full suite; 2 test files discovered; 1 private selection unavailable here \(1 whole file, 0 tests by name; archive unset\); 1 eligible, 1 selected; /);
	assert.match(plan(['--test-shard=2/2']).emptyFailure, /^shard 2\/2 selected no test files of 1 eligible$/);
	assert.equal(plan(['--test-shard=1/2']).emptyFailure, null);
	const explicit = plan(['test/private.test.mjs']);
	assert.equal(explicit.emptyFailure, null, 'an explicit request keeps its meaning');
	assert.deepEqual(explicit.selected, []);
	assert.match(planSelection({ discovered: ['test/private.test.mjs'], manifest, archive: null, argv: [], ci: true }).emptyFailure, /full suite selected no test files of 1 discovered/);
	assert.match(planSelection({ discovered: [], manifest: { tests: [] }, archive: null, argv: [], ci: true }).emptyFailure, /no test files were discovered/);
	assert.match(selectionSummary(full), /\| Selected in this run \| 1 /);
	const custom = plan([path.resolve('sensitive-name`<details>.test.mjs')]);
	assert.doesNotMatch(selectionSummary(custom) + selectionReceipt(custom), /sensitive-name|<details>/);
	assert.equal(isCi({ GITHUB_ACTIONS: 'true' }), true);
	assert.equal(isCi({ CI: 'true' }), true);
	assert.equal(isCi({ CI: 'false' }), false);
	assert.equal(isCi({}), false);
});

test('the runner fails closed in CI on an empty or invalid selection and writes its receipt to the step summary', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'public-suite-selection-'));
	try {
		await mkdir(path.join(dir, 'scripts'));
		await mkdir(path.join(dir, 'test'));
		for (const name of ['run-public-suite.mjs', 'private-inputs.mjs']) await copyFile(path.join(coordinatorRoot, 'scripts', name), path.join(dir, 'scripts', name));
		const summary = path.join(dir, 'step-summary.md');
		const base = { ...process.env };
		for (const key of ['NODE_TEST_CONTEXT', 'ARENA_PRIVATE_INPUTS', 'CI', 'GITHUB_ACTIONS', 'GITHUB_STEP_SUMMARY']) delete base[key];
		const run = (args, ci = true) => {
			const env = ci ? { ...base, GITHUB_ACTIONS: 'true', GITHUB_STEP_SUMMARY: summary } : base;
			return spawnSync(process.execPath, [path.join(dir, 'scripts/run-public-suite.mjs'), ...args], { encoding: 'utf8', env });
		};
		const manifest = tests => writeFile(path.join(dir, 'test/private-inputs.json'), JSON.stringify({ tests }));

		await manifest([]);
		const none = run([]);
		assert.equal(none.status, 1, 'discovering no test files is never a pass');
		assert.match(none.stderr, /FAIL test selection: no test files were discovered/);

		await manifest([{ file: 'test/private.test.mjs', test: '*', inputs: ['no-such-private-recording-for-selection-test.json'] }]);
		await writeFile(path.join(dir, 'test/private.test.mjs'), "throw Error('needs a private recording');");
		for (const args of [[], ['--test-shard=1/2']]) {
			const empty = run(args);
			assert.equal(empty.status, 1, `CI with ${args.join(' ') || 'no shard'} must not pass an empty run`);
			assert.match(empty.stdout, /SKIP test\/private\.test\.mjs: \*: private input unavailable/, 'each skip keeps its reason');
			assert.match(empty.stdout, /Test selection: .*0 eligible, 0 selected/);
			assert.match(empty.stderr, /FAIL test selection: .*selected no test files/);
		}
		const local = run([], false);
		assert.equal(local.status, 0, 'outside CI the empty run still exits 0');
		assert.match(local.stderr, /WARN test selection: .*CI fails this run/);
		const explicit = run(['test/private.test.mjs']);
		assert.equal(explicit.status, 0, 'an explicit private-only request selects nothing and passes, even in CI');
		assert.match(explicit.stdout, /Test selection: 1 requested file; .*0 eligible, 0 selected/);

		await writeFile(path.join(dir, 'test/public.test.mjs'), "import test from 'node:test'; test('public', () => {});");
		await rm(summary, { force: true });
		const passed = run(['--test-shard=1/2']);
		assert.equal(passed.status, 0, passed.stdout + passed.stderr);
		assert.match(passed.stdout, /Test selection: shard 1\/2; 2 test files discovered; 1 private selection unavailable here .*; 1 eligible, 1 selected \(load 1 of 1, \w+ weights\)/);
		assert.match(passed.stdout, /# pass 1/);
		const written = await readFile(summary, 'utf8');
		assert.match(written, /### Coordinator test selection \(shard 1\/2\)/);
		assert.match(written, /Selected in this run \| 1 .*selection `[0-9a-f]{12}`/);
		assert.match(written, /\*\*Result: passed\.?\*\* for 1 selected file\./);
		assert.doesNotMatch(written, new RegExp(dir.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')), 'the summary names no local paths');
		const emptyShard = run(['--test-shard=2/2']);
		assert.equal(emptyShard.status, 1, 'a CI shard left with no files fails');
		assert.match(emptyShard.stderr, /shard 2\/2 selected no test files of 1 eligible/);
		assert.match(await readFile(summary, 'utf8'), /\*\*Result: failed\.\*\* shard 2\/2 selected no test files/);
	} finally { await rm(dir, { recursive: true, force: true }); }
});
