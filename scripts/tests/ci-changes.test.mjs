import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { mkdtemp, mkdir, writeFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
	classifyChanges,
	isCoordinatorRuntimeFile,
	isDocOnly,
	COORDINATOR_RUNTIME_INCLUDES,
	COORDINATOR_RUNTIME_EXCLUDES,
} from '../ci-changes.mjs';
import { computeGradleCacheKey } from '../gradle-cache-key.mjs';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../..');

function readRepo(rel) {
	return readFileSync(path.join(ROOT, rel), 'utf8');
}

function extractGroovyList(source, name) {
	const match = source.match(new RegExp(`def ${name}\\s*=\\s*\\[([\\s\\S]*?)\\n\\]`));
	assert.ok(match, `Expected Groovy list ${name} in build.gradle`);
	return [...match[1].matchAll(/^\s*'([^']+)',\s*$/gm)].map((item) => item[1]);
}

test('coordinator runtime include/exclude lists match build.gradle verbatim', () => {
	const gradle = readRepo('build.gradle');
	assert.deepEqual([...COORDINATOR_RUNTIME_INCLUDES], extractGroovyList(gradle, 'coordinatorRuntimeIncludes'));
	assert.deepEqual([...COORDINATOR_RUNTIME_EXCLUDES], extractGroovyList(gradle, 'coordinatorRuntimeExcludes'));
});

test('docs-only changes skip all test jobs except docs/distribution', () => {
	assert.equal(isDocOnly('docs/goal-progress.md'), true);
	assert.equal(isDocOnly('README.md'), true);
	assert.equal(isDocOnly('evals/run.json'), true);
	assert.equal(isDocOnly('ops/note.md'), true);
	assert.equal(isDocOnly('.github/pull_request_template.md'), true);
	assert.equal(isDocOnly('docs/distribution/README.md'), false);

	const docs = classifyChanges(['docs/goal-progress.md', 'README.md'], { event: 'pull_request', draft: false });
	assert.equal(docs.code, false);
	assert.equal(docs.run_node_tests, false);
	assert.equal(docs.run_java_core, false);
	assert.equal(docs.run_java_targets, false);
	assert.equal(docs.win_coord, false);
	assert.equal(docs.win_pkg, false);
	assert.ok(JSON.parse(docs.mc_matrix).length > 0, 'mc_matrix stays non-empty even when skipped');

	const dist = classifyChanges(['docs/distribution/README.md'], { event: 'pull_request', draft: false });
	assert.equal(dist.code, true);
	assert.equal(dist.run_node_tests, false);
	assert.equal(dist.run_java_core, false);
	assert.equal(dist.run_java_targets, false);
	assert.equal(dist.win_pkg, true);
	assert.equal(dist.win_all_targets, true);
});

test('pure gameplay coordinator runtime PR runs node tests and java-core only; push to main runs 26.3 and Windows', () => {
	assert.equal(isCoordinatorRuntimeFile('coordinator/src/eye-pickup.mjs'), true);
	assert.equal(isCoordinatorRuntimeFile('coordinator/src/benchmark/jsonl-stream.mjs'), false);
	assert.equal(isCoordinatorRuntimeFile('coordinator/test/eye-pickup.test.mjs'), false);

	const files = ['coordinator/src/eye-pickup.mjs', 'coordinator/test/eye-pickup.test.mjs'];
	const pr = classifyChanges(files, { event: 'pull_request', draft: false });
	assert.equal(pr.code, true);
	assert.equal(pr.run_node_tests, true);
	assert.equal(pr.run_java_core, true);
	assert.equal(pr.run_java_targets, false);
	assert.equal(pr.win_coord, false);
	assert.equal(pr.win_pkg, false);

	const push = classifyChanges(files, { event: 'push' });
	assert.equal(push.run_node_tests, true);
	assert.equal(push.run_java_core, false);
	assert.equal(push.run_java_targets, true);
	assert.deepEqual(JSON.parse(push.mc_matrix), ['26.3']);
	assert.equal(push.win_coord, true);
	assert.equal(push.win_pkg, true);
	assert.equal(push.win_all_targets, false);
});

test('non-runtime coordinator test or benchmark changes skip Java and Windows packaging', () => {
	const testOnly = classifyChanges(['coordinator/test/eye-pickup.test.mjs'], { event: 'pull_request', draft: false });
	assert.equal(testOnly.run_node_tests, true);
	assert.equal(testOnly.run_java_core, false);
	assert.equal(testOnly.run_java_targets, false);
	assert.equal(testOnly.win_coord, false);
	assert.equal(testOnly.win_pkg, false);

	const bench = classifyChanges(['coordinator/src/benchmark/jsonl-stream.mjs'], { event: 'push' });
	assert.equal(bench.run_node_tests, true);
	assert.equal(bench.run_java_core, false);
	assert.equal(bench.run_java_targets, false);
	assert.equal(bench.win_coord, true);
	assert.equal(bench.win_pkg, false);

	const liveRoom = classifyChanges(['scripts/quality/test-dig-live.mjs', 'scripts/quality/benchmark-rooms.json'], { event: 'pull_request', draft: false });
	assert.equal(liveRoom.run_node_tests, true);
	assert.equal(liveRoom.run_java_core, false);
	assert.equal(liveRoom.run_java_targets, false);
	assert.equal(liveRoom.win_coord, false);
	assert.equal(liveRoom.win_pkg, false);
});

test('Windows-sensitive coordinator or script changes trigger Windows coordinator on PR', () => {
	const lifecycle = classifyChanges(['coordinator/src/child-process-lifecycle.mjs'], { event: 'pull_request', draft: false });
	assert.equal(lifecycle.win_coord, true);
	assert.equal(lifecycle.run_java_core, true);

	const entry = classifyChanges(['coordinator/src/dynamic-main.mjs'], { event: 'pull_request', draft: false });
	assert.equal(entry.win_coord, true);
	assert.equal(entry.win_pkg, true);

	const ps1 = classifyChanges(['scripts/install-distribution.ps1'], { event: 'pull_request', draft: false });
	assert.equal(ps1.node_tests, undefined);
	assert.equal(ps1.run_node_tests, true);
	assert.equal(ps1.win_coord, true);
	assert.equal(ps1.win_pkg, true);
});

test('Java-referenced coordinator fixtures trigger the owning Java verification', () => {
	const danger = classifyChanges(['coordinator/test/fixtures/reflex-danger-rows.jsonl'], { event: 'pull_request', draft: false });
	assert.equal(danger.run_java_targets, true);
	assert.deepEqual(JSON.parse(danger.mc_matrix), ['26.3']);

	const voice = classifyChanges(['coordinator/fixtures/voice-worker-cross-runtime-fixture.mjs'], { event: 'pull_request', draft: false });
	assert.equal(voice.run_java_targets, true);
	assert.deepEqual(JSON.parse(voice.mc_matrix), ['26.3']);
	assert.equal(voice.win_coord, true);

	const strategy = classifyChanges(
		['coordinator/config/minecraft-agent/.codex/skills/minecraft-control/references/strategy-guide.md'],
		{ event: 'pull_request', draft: false },
	);
	assert.equal(strategy.run_java_targets, true);
	assert.deepEqual(JSON.parse(strategy.mc_matrix), ['26.1', '26.2', '26.3']);
});

test('Java changes run all three targets on ready PRs, core-only on drafts, and never both', () => {
	const draft = classifyChanges(['src/main/java/dev/agaminggod/mineagen/Mineagen.java'], { event: 'pull_request', draft: true });
	assert.equal(draft.run_node_tests, true);
	assert.equal(draft.run_java_core, true);
	assert.equal(draft.run_java_targets, false);

	const ready = classifyChanges(['src/main/java/dev/agaminggod/mineagen/Mineagen.java'], { event: 'pull_request', draft: false });
	assert.equal(ready.run_node_tests, true);
	assert.equal(ready.run_java_core, false);
	assert.equal(ready.run_java_targets, true);
	assert.deepEqual(JSON.parse(ready.mc_matrix), ['26.1', '26.2', '26.3']);
	assert.equal(ready.run_python_script_tests, true);
	assert.equal(ready.win_coord, false);
	assert.equal(ready.win_pkg, true);
	assert.equal(ready.win_all_targets, true);
});

test('empty diffs, workflow edits, unknown events, and unrecognized paths fail open', () => {
	for (const result of [
		classifyChanges([], { event: 'pull_request', draft: false }),
		classifyChanges(null, { event: 'push' }),
		classifyChanges(['coordinator/test/a.test.mjs'], { event: 'workflow_dispatch' }),
		classifyChanges(['.github/workflows/coordinator.yml'], { event: 'pull_request', draft: false }),
		classifyChanges(['brand-new-top-level-file.txt'], { event: 'pull_request', draft: false }),
	]) {
		assert.equal(result.run_node_tests, true);
		assert.equal(result.run_java_targets, true);
		assert.deepEqual(JSON.parse(result.mc_matrix), ['26.1', '26.2', '26.3']);
		assert.equal(result.win_coord, true);
		assert.equal(result.win_pkg, true);
	}
});

test('gradle cache key ignores mod_version bumps and isolates target-specific lockfiles', async () => {
	const dir = await mkdtemp(path.join(tmpdir(), 'mineagen-cache-key-'));
	try {
		await mkdir(path.join(dir, 'voice-addon'), { recursive: true });
		await mkdir(path.join(dir, 'gradle/wrapper'), { recursive: true });
		await mkdir(path.join(dir, 'gradle/mc'), { recursive: true });
		await mkdir(path.join(dir, 'gradle/locks/26.1'), { recursive: true });
		await mkdir(path.join(dir, 'gradle/locks/26.2'), { recursive: true });
		const write = (rel, content) => writeFile(path.join(dir, rel), content, 'utf8');
		await write('build.gradle', 'plugins {}\n');
		await write('voice-addon/build.gradle', 'plugins {}\n');
		await write('settings.gradle', 'rootProject.name = "mineagen"\n');
		await write('gradle/wrapper/gradle-wrapper.properties', 'distributionUrl=x\n');
		await write('gradle.properties', 'minecraft_version=26.3\nmod_version=0.3.0-test.6\n');
		await write('gradle.lockfile', 'lock-263-a\n');
		await write('voice-addon/gradle.lockfile', 'vlock-263\n');
		await write('gradle/mc/26.1.properties', 'minecraft_version=26.1.2\n');
		await write('gradle/locks/26.1/mineagen.lockfile', 'lock-261-a\n');
		await write('gradle/locks/26.1/voice-addon.lockfile', 'vlock-261\n');
		await write('gradle/mc/26.2.properties', 'minecraft_version=26.2\n');
		await write('gradle/locks/26.2/mineagen.lockfile', 'lock-262-a\n');
		await write('gradle/locks/26.2/voice-addon.lockfile', 'vlock-262\n');

		const k263Before = computeGradleCacheKey(dir, '26.3');
		const k261Before = computeGradleCacheKey(dir, '26.1');
		const kAllBefore = computeGradleCacheKey(dir, 'all');

		await write('gradle.properties', 'minecraft_version=26.3\r\nmod_version=0.4.0\r\n');
		assert.equal(computeGradleCacheKey(dir, '26.3'), k263Before, 'mod_version bump and CRLF keep key stable');
		assert.equal(computeGradleCacheKey(dir, 'all'), kAllBefore, 'all-target key ignores mod_version bump');

		await write('gradle/locks/26.1/mineagen.lockfile', 'lock-261-b\n');
		assert.notEqual(computeGradleCacheKey(dir, '26.1'), k261Before, '26.1 lockfile change invalidates 26.1');
		assert.equal(computeGradleCacheKey(dir, '26.3'), k263Before, '26.1 lockfile change leaves 26.3 intact');
		assert.notEqual(computeGradleCacheKey(dir, 'all'), kAllBefore, '26.1 lockfile change invalidates all');
	} finally {
		await rm(dir, { recursive: true, force: true });
	}
});

test('workflow files enforce core invariants', () => {
	const coord = readRepo('.github/workflows/coordinator.yml');
	const rel = readRepo('.github/workflows/reliability.yml');
	const release = readRepo('.github/workflows/release.yml');
	const meta = readRepo('.github/workflows/pr-metadata-gate.yml');

	for (const [name, text] of [['coordinator.yml', coord], ['reliability.yml', rel], ['release.yml', release], ['pr-metadata-gate.yml', meta]]) {
		for (const [, action] of text.matchAll(/^\s*(?:- )?uses: ([^\s@]+)@/gm)) {
			assert.match(action, /^actions\//, `${name} must use GitHub-owned actions only: ${action}`);
		}
		const lines = text.split(/\r?\n/);
		for (let i = 0; i < lines.length; i++) {
			const match = lines[i].match(/^([ \t]*)-[ \t]+uses:\s*actions\/checkout@/);
			if (!match) continue;
			const indent = match[1].length;
			const block = [];
			for (let j = i + 1; j < lines.length; j++) {
				if (lines[j].trim() === '') continue;
				const nextIndent = lines[j].match(/^([ \t]*)/)[1].length;
				if (nextIndent <= indent) break;
				block.push(lines[j]);
			}
			assert.match(block.join('\n'), /persist-credentials:\s*false/, `${name}:${i + 1} checkout must set persist-credentials: false`);
		}
	}

	assert.match(coord, /group: \$\{\{ github\.workflow \}\}-\$\{\{ github\.event\.pull_request\.number \|\| github\.sha \}\}-\$\{\{ github\.event\.pull_request\.draft \}\}/);
	assert.match(coord, /'Coordinator \(Linux, draft\)'/);
	assert.match(coord, /'docs\/distribution\/\*\*'/);
	assert.match(rel, /'docs\/distribution\/\*\*'/);
	assert.match(release, /--prerelease/);
	assert.match(release, /default_mc/);
	assert.doesNotMatch(release, /actions\/cache/);
	assert.match(meta, /types:\s*\[edited\]/);
	assert.match(meta, /pull-request-text\.mjs/);
});
