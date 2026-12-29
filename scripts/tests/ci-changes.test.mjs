import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { mkdtemp, mkdir, writeFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
	classifyChanges,
	detectChangedFiles,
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

test('every file the shipped coordinator imports ships with it', () => {
	const seen = new Set(), missing = [], queue = [
		'coordinator/src/dynamic-main.mjs', 'coordinator/src/job-gate.mjs', 'coordinator/src/posix-process-wrapper.mjs', 'coordinator/scripts/read-decisions.mjs',
	];
	while (queue.length > 0) {
		const file = queue.pop();
		if (seen.has(file)) continue;
		seen.add(file);
		if (!isCoordinatorRuntimeFile(file)) { missing.push(file); continue; }
		if (!file.endsWith('.mjs')) continue;
		for (const [, target] of readRepo(file).matchAll(/(?:\bfrom|\bimport|\bimport\(|\bnew URL\()\s*['"](\.{1,2}\/[^'"]+\.(?:mjs|js|json))['"]/g)) {
			queue.push(path.posix.join(path.posix.dirname(file), target));
		}
	}
	assert.ok(seen.size > 100, `Only ${seen.size} files were followed`);
	assert.deepEqual(missing, []);
});

test('a gameplay switch file runs the Java build as well, because the jar carries it', () => {
	const res = classifyChanges(['coordinator/src/switches/dig.layFloor.txt'], { event: 'pull_request', draft: false });
	assert.equal(res.run_java_targets, true);
	assert.equal(res.mc_matrix, JSON.stringify(['26.3']));
	assert.equal(res.run_node_tests, true);
	const code = classifyChanges(['coordinator/src/switches.mjs'], { event: 'pull_request', draft: false });
	assert.equal(code.run_java_targets, false);
});

test('docs-only changes skip all test jobs except docs/distribution', () => {
	assert.equal(isDocOnly('docs/goal-progress.md'), true);
	assert.equal(isDocOnly('README.md'), true);
	assert.equal(isDocOnly('AGENTS.md'), true);
	assert.equal(isDocOnly('coordinator/config/minecraft-agent/AGENTS.md'), false);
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
	assert.equal(isCoordinatorRuntimeFile('coordinator/src/nested/deep/helper.mjs'), true);
	assert.equal(isCoordinatorRuntimeFile('coordinator/src/voice/tts-cache.mjs'), true);
	assert.equal(isCoordinatorRuntimeFile('coordinator/config/minecraft-agent/AGENTS.md'), true);
	assert.equal(isCoordinatorRuntimeFile('coordinator/config/minecraft-agent/.codex/skills/minecraft-control/SKILL.md'), true);
	assert.equal(isCoordinatorRuntimeFile('coordinator/node_modules/acorn/dist/acorn.mjs'), false);
	assert.equal(isCoordinatorRuntimeFile('coordinator/src/benchmark/jsonl-stream.mjs'), false);
	assert.equal(isCoordinatorRuntimeFile('coordinator/src/benchmark/windows/foo.mjs'), false);
	assert.equal(isCoordinatorRuntimeFile('coordinator/src/decision-eval/judge.mjs'), false);
	assert.equal(isCoordinatorRuntimeFile('coordinator/src/voice/__pycache__/x.pyc'), false);
	assert.equal(isCoordinatorRuntimeFile('coordinator/src/deep/cache.pyc'), false);
	assert.equal(isCoordinatorRuntimeFile('coordinator/test/eye-pickup.test.mjs'), false);

	const files = ['coordinator/src/eye-pickup.mjs', 'coordinator/test/eye-pickup.test.mjs'];
	const pr = classifyChanges(files, { event: 'pull_request', draft: false });
	assert.equal(pr.code, true);
	assert.equal(pr.run_node_tests, true);
	assert.equal(pr.run_java_core, true);
	assert.equal(pr.run_java_targets, false);
	assert.equal(pr.win_coord, false);
	assert.equal(pr.win_pkg, false);

	const nestedConfigPr = classifyChanges(['coordinator/config/minecraft-agent/AGENTS.md'], { event: 'pull_request', draft: false });
	assert.equal(nestedConfigPr.run_node_tests, true);
	assert.equal(nestedConfigPr.run_java_core, true);
	assert.equal(nestedConfigPr.run_java_targets, false);

	const nestedVoicePr = classifyChanges(['coordinator/src/voice/tts-cache.mjs'], { event: 'pull_request', draft: false });
	assert.equal(nestedVoicePr.run_node_tests, true);
	assert.equal(nestedVoicePr.run_java_core, false);
	assert.equal(nestedVoicePr.run_java_targets, true);
	assert.deepEqual(JSON.parse(nestedVoicePr.mc_matrix), ['26.3']);
	assert.equal(nestedVoicePr.win_coord, true);
	assert.equal(nestedVoicePr.win_pkg, true);

	const nestedVoicePush = classifyChanges(['coordinator/src/voice/tts-cache.mjs'], { event: 'push' });
	assert.equal(nestedVoicePush.run_java_targets, true);
	assert.equal(nestedVoicePush.win_coord, true);
	assert.equal(nestedVoicePush.win_pkg, true);

	const push = classifyChanges(files, { event: 'push' });
	assert.equal(push.run_node_tests, true);
	assert.equal(push.run_java_core, false);
	assert.equal(push.run_java_targets, true);
	assert.deepEqual(JSON.parse(push.mc_matrix), ['26.3']);
	assert.equal(push.win_coord, true);
	assert.equal(push.win_pkg, true);
	assert.equal(push.win_all_targets, false);
});

test('detectChangedFiles fails open when a push base or PR merge parent is missing from a shallow checkout', async () => {
	const dir = await mkdtemp(path.join(tmpdir(), 'mineagen-ci-detect-'));
	const origin = path.join(dir, 'origin');
	const shallowPush = path.join(dir, 'shallow-push');
	const shallowPr = path.join(dir, 'shallow-pr');
	const git = (cwd, ...args) => execFileSync('git', ['-c', 'user.name=Test', '-c', 'user.email=test@example.invalid', ...args], {
		cwd,
		encoding: 'utf8',
	}).trim();
	try {
		await mkdir(origin, { recursive: true });
		git(origin, 'init', '-q', '-b', 'main');
		git(origin, 'config', 'commit.gpgsign', 'false');
		await writeFile(path.join(origin, 'README.md'), 'init\n');
		git(origin, 'add', '.');
		git(origin, 'commit', '-q', '-m', 'init');
		const baseSha = git(origin, 'rev-parse', 'HEAD');

		// Commit 1 touches Java; commit 2 touches only a coordinator test.
		await mkdir(path.join(origin, 'src'), { recursive: true });
		await writeFile(path.join(origin, 'src/A.java'), 'class A {}\n');
		git(origin, 'add', '.');
		git(origin, 'commit', '-q', '-m', 'java');
		const midSha = git(origin, 'rev-parse', 'HEAD');

		await mkdir(path.join(origin, 'coordinator/test'), { recursive: true });
		await writeFile(path.join(origin, 'coordinator/test/a.test.mjs'), '// test\n');
		git(origin, 'add', '.');
		git(origin, 'commit', '-q', '-m', 'test');

		// Depth-2 clone holds HEAD and midSha (HEAD^1), but not baseSha (HEAD~2).
		git(dir, 'clone', '-q', '--depth=2', `file://${origin}`, shallowPush);
		assert.deepEqual(
			detectChangedFiles({ event: 'push', base: midSha, cwd: shallowPush }),
			['coordinator/test/a.test.mjs'],
		);
		assert.equal(
			detectChangedFiles({ event: 'push', base: baseSha, cwd: shallowPush }),
			null,
			'multi-commit push whose base is outside fetch-depth: 2 must fail open',
		);
		assert.equal(
			detectChangedFiles({ event: 'push', base: '0'.repeat(40), cwd: shallowPush }),
			null,
			'new-branch zero base must fail open',
		);
		assert.equal(
			detectChangedFiles({ event: 'push', base: '', cwd: shallowPush }),
			null,
			'missing push base must fail open',
		);
		assert.equal(
			detectChangedFiles({ event: 'pull_request', cwd: shallowPush }),
			null,
			'non-merge linear checkout on pull_request must fail open',
		);

		// Simulate GitHub's synthetic PR merge commit fetched with depth 2.
		git(origin, 'checkout', '-q', '-b', 'pr-branch', baseSha);
		await mkdir(path.join(origin, 'coordinator/src/voice'), { recursive: true });
		await writeFile(path.join(origin, 'coordinator/src/voice/tts.mjs'), 'export const x = 1;\n');
		git(origin, 'add', '.');
		git(origin, 'commit', '-q', '-m', 'pr commit 1');
		await writeFile(path.join(origin, 'docs-note.txt'), 'note\n');
		git(origin, 'add', '.');
		git(origin, 'commit', '-q', '-m', 'pr commit 2');
		git(origin, 'checkout', '-q', 'main');
		git(origin, 'merge', '-q', '--no-ff', 'pr-branch', '-m', 'Merge PR');

		git(dir, 'clone', '-q', '--depth=2', `file://${origin}`, shallowPr);
		const prFiles = detectChangedFiles({ event: 'pull_request', cwd: shallowPr });
		assert.deepEqual(prFiles.sort(), ['coordinator/src/voice/tts.mjs', 'docs-note.txt']);
	} finally {
		await rm(dir, { recursive: true, force: true });
	}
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

	// These write many small files; #671 passed on Linux and failed on the slower Windows disk once it was on main.
	assert.equal(classifyChanges(['coordinator/test/fixtures/rough-line.mjs'], { event: 'pull_request', draft: false }).win_coord, true);
});

test('Java-referenced coordinator and quality fixtures trigger the owning Java verification', () => {
	for (const file of [
		'coordinator/test/fixtures/reflex-danger-rows.jsonl',
		'scripts/quality/ladder.json',
		'scripts/quality/test-progress-live.mjs',
		'scripts/run-headless-provider-matrix.mjs',
	]) {
		for (const event of ['pull_request', 'push']) {
			const res = classifyChanges([file], { event, draft: false });
			assert.equal(res.run_java_targets, true, `${file} (${event}) must run Java verification`);
			assert.deepEqual(JSON.parse(res.mc_matrix), ['26.3']);
			assert.equal(res.run_node_tests, true);
		}
		const draft = classifyChanges([file], { event: 'pull_request', draft: true });
		assert.equal(draft.run_java_core, true, `${file} (draft) must run java-core`);
	}

	const ownedJobPs1 = classifyChanges(['coordinator/src/owned-windows-job.ps1'], { event: 'pull_request', draft: false });
	assert.equal(ownedJobPs1.run_java_targets, true);
	assert.deepEqual(JSON.parse(ownedJobPs1.mc_matrix), ['26.3']);
	assert.equal(ownedJobPs1.run_python_script_tests, true);
	assert.equal(ownedJobPs1.win_coord, true);

	const voice = classifyChanges(['coordinator/fixtures/voice-worker-cross-runtime-fixture.mjs'], { event: 'pull_request', draft: false });
	assert.equal(voice.run_java_targets, true);
	assert.deepEqual(JSON.parse(voice.mc_matrix), ['26.3']);
	assert.equal(voice.win_coord, true);

	const strategy = classifyChanges(
		['coordinator/config/minecraft-agent/.codex/skills/minecraft-control/references/strategy-guide.md'],
		{ event: 'pull_request', draft: false },
	);
	assert.equal(strategy.run_java_targets, true);
	assert.deepEqual(JSON.parse(strategy.mc_matrix), ['26.1', '26.2', '26.3', '26.4']);
});

test('Java changes run all four targets on ready PRs, core-only on drafts, and never both', () => {
	const draft = classifyChanges(['src/main/java/dev/agaminggod/mineagen/Mineagen.java'], { event: 'pull_request', draft: true });
	assert.equal(draft.run_node_tests, true);
	assert.equal(draft.run_java_core, true);
	assert.equal(draft.run_java_targets, false);

	const ready = classifyChanges(['src/main/java/dev/agaminggod/mineagen/Mineagen.java'], { event: 'pull_request', draft: false });
	assert.equal(ready.run_node_tests, true);
	assert.equal(ready.run_java_core, false);
	assert.equal(ready.run_java_targets, true);
	assert.deepEqual(JSON.parse(ready.mc_matrix), ['26.1', '26.2', '26.3', '26.4']);
	assert.equal(ready.run_python_script_tests, true);
	assert.equal(ready.win_coord, false);
	assert.equal(ready.win_pkg, true);
	assert.equal(ready.win_all_targets, true);

	// Gameplay Java on a pull request leaves the Windows package job to main; one packaging file among it brings it back.
	const base = 'src/main/java/dev/agaminggod/mineagen/server/';
	const play = [base + 'runtime/controller/NavigationMotion.java', base + 'Switches.java', 'src/test/java/A.java'];
	assert.equal(classifyChanges(play, { event: 'pull_request', draft: false }).win_pkg, false);
	assert.equal(classifyChanges(play, { event: 'push' }).win_pkg, true);
	for (const file of ['BundledCoordinatorInstaller.java', 'CoordinatorProcessSupervisor.java', 'bridge/BridgeSession.java']) {
		assert.equal(classifyChanges([...play, base + file], { event: 'pull_request', draft: false }).win_pkg, true, file);
	}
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
		assert.deepEqual(JSON.parse(result.mc_matrix), ['26.1', '26.2', '26.3', '26.4']);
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
		await mkdir(path.join(dir, 'gradle/locks/26.4'), { recursive: true });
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

		const k264Before = computeGradleCacheKey(dir, '26.4');
		const allBefore264 = computeGradleCacheKey(dir, 'all');
		await write('gradle/locks/26.4/mineagen.lockfile', 'lock-264-a\n');
		assert.notEqual(computeGradleCacheKey(dir, '26.4'), k264Before);
		assert.notEqual(computeGradleCacheKey(dir, 'all'), allBefore264);
		assert.equal(computeGradleCacheKey(dir, '26.3'), k263Before);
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

test('the required check fails unless every job the gate asked for ran', { skip: process.platform === 'win32' }, () => {
	const step = readRepo('.github/workflows/coordinator.yml').split('- name: Require every expected Linux job to pass')[1];
	const script = step.split('run: |\n')[1].split('\n').map(line => line.slice(10)).join('\n');
	const all = { ran_26_1: 'true', ran_26_2: 'true', ran_26_3: 'true', ran_26_4: 'true' };
	const shards = { ran_1: 'true', ran_2: 'true' };
	const ready = { GATE: 'success', RUN_NODE: 'true', NODE_TESTS: 'success', NODE_RAN: JSON.stringify(shards),
		RUN_CORE: 'false', JAVA_CORE: 'success', CORE_RAN: '{"ran_core":""}',
		RUN_TARGETS: 'true', TARGETS_START: 'true', JAVA_TARGETS: 'success', WANT_VERSIONS: '["26.1","26.2","26.3","26.4"]', TARGETS_RAN: JSON.stringify(all) };
	const passes = changes => spawnSync('bash', ['-e', '-c', script], { env: { PATH: process.env.PATH, ...ready, ...changes } }).status === 0;
	const none = { RUN_TARGETS: 'false', TARGETS_RAN: '{"ran_26_1":"","ran_26_2":"","ran_26_3":"","ran_26_4":""}' };
	const only263 = { WANT_VERSIONS: '["26.3"]', TARGETS_RAN: '{"ran_26_3":"true"}' };
	const draft = { ...none, RUN_CORE: 'true', CORE_RAN: '{"ran_core":"true"}', TARGETS_START: 'false', JAVA_TARGETS: 'skipped', TARGETS_RAN: '{}' };
	const docsOnly = { ...none, RUN_NODE: 'false', NODE_RAN: '{"ran_1":"","ran_2":""}' };

	assert.ok(passes({}), 'all four versions');
	assert.ok(passes(only263), 'only 26.3');
	assert.ok(passes(none), 'no Java in the diff: the mod jobs start and skip their steps');
	assert.ok(passes(draft), 'a draft');
	assert.ok(passes(docsOnly) && passes({ ...docsOnly, NODE_RAN: '{}' }), 'only documents: every job starts and skips its steps');

	for (const result of ['failure', 'cancelled', 'skipped', '']) assert.ok(!passes({ GATE: result }), `gate: ${result}`);
	for (const job of ['NODE_TESTS', 'JAVA_CORE', 'JAVA_TARGETS']) {
		for (const result of ['failure', 'cancelled', 'skipped', '']) assert.ok(!passes({ [job]: result }), `${job}: ${result}`);
	}
	assert.ok(!passes({ NODE_RAN: '{"ran_1":"true","ran_2":""}' }), 'one Node shard skipped its steps');
	assert.ok(!passes({ NODE_RAN: '{}' }) && !passes({ NODE_RAN: '' }), 'no Node shard said that it ran');
	assert.ok(!passes({ ...draft, CORE_RAN: '{"ran_core":""}' }) && !passes({ ...draft, CORE_RAN: '' }), 'the Java core skipped its steps');
	for (const version of Object.keys(all)) {
		assert.ok(!passes({ TARGETS_RAN: JSON.stringify({ ...all, [version]: '' }) }), version + ' skipped its steps');
	}
	assert.ok(!passes({ TARGETS_RAN: none.TARGETS_RAN }), 'every version skipped its steps');
	assert.ok(!passes({ TARGETS_RAN: '{}' }), 'no version said that it ran');
	assert.ok(!passes({ TARGETS_RAN: '' }) && !passes({ WANT_VERSIONS: '' }), 'missing outputs');
	for (const want of ['RUN_NODE', 'RUN_CORE', 'RUN_TARGETS']) assert.ok(!passes({ ...docsOnly, [want]: '' }), `the gate did not say: ${want}`);
	for (const lost of ['', '[]', '{']) assert.ok(!passes({ WANT_VERSIONS: lost, TARGETS_RAN: none.TARGETS_RAN }), `both sides lost their versions: ${lost}`);
	assert.ok(!passes({ ...draft, JAVA_CORE: 'failure' }), 'a draft whose Java core failed');
});

test('only one job may publish gameplay results, after privacy passes on a same-repository PR that needs Node tests', () => {
	const workflow = readRepo('.github/workflows/coordinator.yml');
	const jobs = workflow.split(/^  (?=[a-z-]+:$)/m);
	const publish = jobs.find(part => part.startsWith('gameplay-stake:\n'));
	assert.ok(publish, 'publication needs its own job so both test shards can start with read-only access');
	assert.match(publish, /^    needs: gate$/m);
	assert.deepEqual(publish.match(/^    if: (.+)$/m)[1].split(' && '), [
		"needs.gate.result == 'success'",
		"needs.gate.outputs.run_node_tests == 'true'",
		"github.event_name == 'pull_request'",
		'github.event.pull_request.head.repo.full_name == github.repository',
	]);
	assert.doesNotMatch(publish, /matrix:/);
	assert.match(publish, /^    concurrency: gameplay-stake-\$\{\{ github\.event\.pull_request\.number \}\}$/m);
	assert.match(publish, /^      pull-requests: write$/m);
	assert.match(publish, /^      statuses: write$/m);
	assert.match(publish, /fetch-depth: 2/);
	assert.match(publish, /continue-on-error: true[\s\S]*GH_TOKEN: \$\{\{ github\.token \}\}[\s\S]*run: node scripts\/quality\/stake-ci\.mjs --post-status/);
	assert.equal(workflow.match(/--post-status/g)?.length, 1);
	assert.doesNotMatch(workflow.replace(publish, ''), /: write\b|GH_TOKEN:/);
});

test('a job that starts beside the gate asks before every step and says that it ran last', () => {
	const jobs = readRepo('.github/workflows/coordinator.yml').split(/^  (?=[a-z-]+:$)/m);
	for (const [job, output] of [['node-tests', 'run_node_tests'], ['java-core', 'run_java_core'], ['java-targets', 'run_target']]) {
		const text = jobs.find(part => part.startsWith(`${job}:\n`));
		assert.doesNotMatch(text, /^    needs:/m, `${job} waits for another job`);
		const steps = text.split('    steps:\n')[1].split(/^      - /m).slice(1);
		assert.match(steps[0], /^uses: actions\/checkout@/);
		assert.match(steps[1], /scripts\/ci-changes\.mjs/);
		for (const step of steps.slice(2)) assert.match(step, new RegExp(`^        if: steps\\.changes\\.outputs\\.${output} == 'true'`, 'm'), `${job}: ${step.split('\n')[0]}`);
		assert.match(steps.at(-1), /^        id: done$/m);
	}
});

test('a mod job asks only about its own Minecraft version', () => {
	const ask = (file, target) => /^run_target=true$/m.test(spawnSync(process.execPath,
		['scripts/ci-changes.mjs', '--event', 'pull_request', '--files-stdin', '--target', target], { cwd: ROOT, input: file, encoding: 'utf8' }).stdout);
	assert.deepEqual(['26.1', '26.2', '26.3', '26.4'].map(target => ask('src/main/java/A.java', target)), [true, true, true, true]);
	assert.deepEqual(['26.1', '26.2', '26.3', '26.4'].map(target => ask('LICENSE', target)), [false, false, true, false]);
	assert.deepEqual(['26.1', '26.2', '26.3', '26.4'].map(target => ask('coordinator/test/a.test.mjs', target)), [false, false, false, false]);
});
