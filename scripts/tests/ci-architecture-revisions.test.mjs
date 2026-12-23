import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { copyFileSync, mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { javaSuites } from '../architecture/coverage.mjs';
import { architectureRevisions } from '../ci-architecture-revisions.mjs';

const selector = fileURLToPath(new URL('../ci-architecture-revisions.mjs', import.meta.url));
const workflow = readFileSync(new URL('../../.github/workflows/coordinator.yml', import.meta.url), 'utf8');
const zero = '0'.repeat(40);

function history(t) {
	const root = mkdtempSync(path.join(tmpdir(), 'ci-revisions-'));
	t.after(() => rmSync(root, { recursive: true, force: true }));
	const cwd = path.join(root, 'repository');
	mkdirSync(cwd);
	const git = (...args) => execFileSync('git', args, { cwd, encoding: 'utf8' }).trim();
	git('init', '-q', '-b', 'main');
	git('config', 'user.name', 'Test');
	git('config', 'user.email', 'test@example.invalid');
	git('config', 'commit.gpgsign', 'false');
	git('config', 'tag.gpgsign', 'false');
	const commit = (message, file = 'README.md') => {
		writeFileSync(path.join(cwd, file), message + '\n');
		git('add', '--', file);
		git('commit', '-q', '-m', message);
		return git('rev-parse', 'HEAD');
	};
	const base = commit('Existing history before architecture checks');
	git('update-ref', 'refs/remotes/origin/main', base);
	git('switch', '-qc', 'topic');
	const push = (before, after, extra = {}) => architectureRevisions({
		cwd, event: 'push', revision: after,
		payload: {
			ref: 'refs/heads/topic', before, after, created: before === zero, deleted: false,
			repository: { default_branch: 'main' }, commits: [], ...extra,
		},
	});
	return { root, cwd, git, commit, base, push };
}

test('multi-commit push includes side history and a reverted change despite an incomplete payload', t => {
	const { git, commit, base, push } = history(t);
	const first = commit('temporary regression', 'code');
	git('switch', '-qc', 'side');
	const side = commit('side change', 'side.txt');
	git('switch', '-q', 'topic');
	git('revert', '--no-edit', first);
	const second = git('rev-parse', 'HEAD');
	git('merge', '-q', '--no-ff', 'side', '-m', 'include side');
	const merge = git('rev-parse', 'HEAD');
	const last = commit('only docs in last commit');
	const expected = new Set([first, side, second, merge, last]);
	for (const before of [base, zero]) {
		const actual = push(before, last, { commits: [{ id: last }], size: 5 });
		assert.deepEqual(new Set(actual), expected);
		assert.equal(actual.length, 5);
		assert.equal(actual.at(-1), last);
	}
	assert.deepEqual(push(merge, last, { ref: 'refs/heads/main' }), [last]);
	assert.throws(() => push(base, last, { size: 6 }), /Incomplete push/);
	assert.throws(() => push(base, last, { size: 'unknown' }), /Incomplete push/);
});

test('new branches and tag-only pushes cover off-main commits and never drop a moved tip', t => {
	const { git, base, commit, push } = history(t);
	const first = commit('first');
	const last = commit('last');
	for (const ref of ['refs/heads/topic', 'refs/tags/test']) {
		assert.deepEqual(push(zero, last, { ref }), [first, last]);
	}
	git('tag', '-a', 'annotated', '-m', 'tag');
	const tag = git('rev-parse', 'refs/tags/annotated');
	assert.deepEqual(push(zero, last, { ref: 'refs/tags/annotated', after: tag }), [first, last]);
	git('update-ref', 'refs/remotes/origin/main', last);
	assert.deepEqual(push(zero, last, { commits: [{ id: first }, { id: last }] }), [first, last]);
	assert.deepEqual(push(zero, last, { ref: 'refs/tags/release' }), [last]);
	assert.deepEqual(push(zero, last, { ref: 'refs/heads/main' }), [base, first, last]);
	assert.throws(() => push(zero, last, { repository: {} }), /default branch/);
	assert.throws(() => push(zero, last, { commits: undefined }), /commit list/);
});

test('force-push fetches an unreachable old tip by SHA and a rewind still checks its destination', t => {
	const { cwd, root, git, base, commit, push } = history(t);
	const old = commit('old tip');
	git('reset', '-q', '--hard', base);
	const first = commit('replacement');
	const last = commit('another replacement');
	const fresh = path.join(root, 'clone');
	git('clone', '-q', '--no-local', '--single-branch', cwd, fresh);
	const event = {
		cwd: fresh, event: 'push', revision: last,
		payload: { before: old, after: last, forced: true, created: false, deleted: false, ref: 'refs/heads/topic' },
	};
	assert.throws(() => architectureRevisions({ ...event, payload: { ...event.payload, forced: false } }));
	assert.deepEqual(architectureRevisions(event), [first, last]);
	git('reset', '-q', '--hard', first);
	assert.deepEqual(push(last, first, { forced: true }), [first]);
	assert.throws(() => push('f'.repeat(40), first, { forced: true }));
	assert.throws(() => push(base, first, { commits: [{ id: old }] }));
});

test('fork PR checks all head commits plus the exact merge, including drafts and base changes', t => {
	const { cwd, git, commit } = history(t);
	const first = commit('proposal');
	const head = commit('docs');
	git('switch', '-q', 'main');
	const base = commit('base has advanced', 'other-file');
	git('merge', '-q', '--no-ff', 'topic', '-m', 'proposed merge');
	const merge = git('rev-parse', 'HEAD');
	const select = (extra = {}, revision = merge) => architectureRevisions({
		cwd, event: 'pull_request', revision,
		payload: { pull_request: { base: { sha: base }, head: { sha: head, repo: { fork: true } }, commits: 2, draft: false, ...extra } },
	});
	assert.deepEqual(select(), [first, head, merge]);
	assert.deepEqual(select({ draft: true }), [first, head, merge]);
	assert.throws(() => select({ head: { sha: first } }), /PR merge/);
	assert.throws(() => select({ base: { sha: first } }), /PR merge/);
	assert.throws(() => select({ draft: undefined }), /PR merge/);
	assert.throws(() => select({ commits: 3 }), /Incomplete PR/);
	assert.throws(() => select({}, head), /Checkout/);
	git('switch', '-q', 'topic');
	assert.throws(() => select({}, head), /PR merge/);
});

test('merge queue checks the full proposed group and rejects mismatched endpoints', t => {
	const { cwd, base, commit } = history(t);
	const first = commit('first PR');
	const revision = commit('second PR');
	const select = (head_sha = revision, base_sha = base, action = 'checks_requested') => architectureRevisions({
		cwd, event: 'merge_group', revision, payload: { action, merge_group: { head_sha, base_sha } },
	});
	assert.deepEqual(select(), [first, revision]);
	assert.throws(() => select(first), /merge group/);
	assert.throws(() => select(revision, revision), /merge group/);
	assert.throws(() => select(revision, base, 'destroyed'), /merge group/);
});

test('shallow, deleted, malformed, unknown and mismatched events cannot return a green subset', t => {
	const { root, cwd, git, push, base, commit } = history(t);
	const revision = commit('head');
	const shallow = path.join(root, 'shallow');
	git('clone', '-q', '--depth=1', pathToFileURL(cwd).href, shallow);
	assert.throws(() => architectureRevisions({ cwd: shallow, revision, event: 'push' }), /Full history/);
	assert.throws(() => architectureRevisions({ cwd, revision, event: 'workflow_dispatch' }), /Unsupported/);
	assert.throws(() => push(base, revision, { deleted: true }), /deleted ref/);
	assert.throws(() => push(base, revision, { created: true }), /Invalid push/);
	assert.throws(() => push(base, revision, { after: base }), /differs/);
	assert.throws(() => push('--all', revision), /invalid push before/);
	assert.throws(() => push(base, revision, { commits: [{ id: 'not-a-sha' }] }), /invalid pushed commit/);
});

test('matrix overflow rejects the whole plan instead of dropping revisions', t => {
	const { cwd, git, push } = history(t);
	// Generate a long linear history in one Git process.
	const stream = Array.from({ length: 257 }, (_, i) =>
		`commit refs/heads/batch\nmark :${i + 1}\ncommitter Test <test@example.invalid> 1 +0000\ndata 1\nx\n` +
		(i ? `from :${i}\n` : '') + '\n').join('');
	execFileSync('git', ['fast-import', '--quiet'], { cwd, input: stream });
	git('switch', '-q', 'batch');
	const tip = git('rev-parse', 'HEAD');
	assert.equal(push(git('rev-parse', 'HEAD~256'), tip).length, 256);
	assert.throws(() => push(zero, tip), /257 revisions exceed/);
});

test('the selector CLI publishes a non-empty JSON matrix only after validation', t => {
	const { cwd, base, commit } = history(t);
	const revision = commit('docs');
	const file = path.join(cwd, 'event.json');
	const output = path.join(cwd, 'output');
	const env = { ...process.env, GITHUB_EVENT_NAME: 'push', GITHUB_EVENT_PATH: file, GITHUB_OUTPUT: output, GITHUB_SHA: revision };
	const invoke = () => spawnSync(process.execPath, [selector], { cwd, env, encoding: 'utf8' });
	writeFileSync(file, JSON.stringify({ ref: 'refs/heads/topic', before: base, after: revision, created: false, deleted: false }));
	const run = invoke();
	assert.equal(run.status, 0, run.stderr);
	const expected = 'commits=' + JSON.stringify([revision]) + '\n';
	assert.equal(readFileSync(output, 'utf8'), expected);
	writeFileSync(file, '{}');
	assert.notEqual(invoke().status, 0);
	assert.equal(readFileSync(output, 'utf8'), expected);
});

function job(name) {
	const start = workflow.indexOf(`\n  ${name}:\n`);
	assert.notEqual(start, -1, name);
	return workflow.slice(start + 1).split(/\n  [a-z-]+:\n/)[0];
}

// Run the actual Linux workflow code, with the runner's default bash -e behavior.
function runBlock(name, env, cwd, index = 0) {
	const block = [...job(name).matchAll(/^        run: \|\n((?:          .*\n?)+)/gm)][index];
	assert.ok(block, name);
	const script = block[1].replace(/^          /gm, '');
	const run = spawnSync('bash', ['-e', '-c', script], { cwd, env: { ...process.env, ...env }, encoding: 'utf8' });
	assert.ifError(run.error);
	return run.status;
}

test('workflow checks each selected commit in isolation, irrespective of changed paths or PR origin', () => {
	assert.match(workflow, /pull_request:\s+types:|pull_request:\s+#.*\s+types:/);
	assert.match(workflow, /types: \[opened, synchronize, reopened, ready_for_review, converted_to_draft, edited\]/);
	assert.match(workflow, /merge_group:\s+types: \[checks_requested\]/);
	assert.match(workflow, /^  push:\s+permissions:\s+contents: read/m);
	assert.doesNotMatch(workflow, /pull_request_target/);
	assert.match(job('revisions'), /fetch-depth: 0/);
	assert.match(job('revisions'), /node scripts\/ci-architecture-revisions\.mjs/);
	const checks = job('architecture');
	assert.ok(checks.includes('run: node --test scripts/architecture/index.test.mjs scripts/tests/architecture-*.test.mjs scripts/tests/ci-architecture-revisions.test.mjs'));
	assert.match(checks, /needs: revisions/);
	assert.match(checks, /fail-fast: false/);
	assert.match(checks, /revision: \$\{\{ fromJSON\(needs\.revisions\.outputs\.commits\) \}\}/);
	assert.match(checks, /ref: \$\{\{ matrix\.revision \}\}/);
	assert.match(checks, /working-directory: coordinator\s+run: npm ci --ignore-scripts --omit=dev/);
	assert.match(checks, /node scripts\/check-architecture\.mjs/);
	assert.match(checks, /actions\/setup-java@v5[\s\S]*java-version: '25'[\s\S]*node scripts\/check-architecture/);
	assert.match(checks, /gradle-cache-key\.mjs 26\.3[\s\S]*actions\/cache\/restore@v5[\s\S]*run: \.\/scripts\/fetch-libs\.sh\s/);
	assert.match(checks, /\.\/gradlew verifyCore --rerun :voice-addon:verifyVoiceAddon --rerun jar :voice-addon:jar --no-daemon --console=plain -x sourcesJar/);
	assert.match(checks, /python3 -B scripts\/live-server\.py --target 26\.3 --skip-build --architecture/);
	assert.doesNotMatch(checks, /cache\/save|actions\/cache@/);
	assert.doesNotMatch(checks, /continue-on-error|\bif:|\bwrite\b|\|\| true/);
	assert.doesNotMatch(job('node-tests') + job('revisions'), /: write/);
	assert.match(job('gameplay-stake'), /github\.event_name == 'pull_request' && github\.event\.pull_request\.head\.repo\.full_name == github\.repository/);
	assert.match(job('gate'), /github\.event_name != 'push' \|\| \(github\.event\.ref == 'refs\/heads\/main' && !github\.event\.deleted\)/);
	assert.match(job('gate'), /if: \$\{\{ !github\.event\.repository\.private && github\.event_name != 'merge_group' \}\}[\s\S]*node scripts\/pull-request-text\.mjs[\s\S]*check-public-tree\.mjs --text/);
	assert.doesNotMatch(workflow, /java-core:|run_java_core/);
	for (const name of ['java-targets', 'node-tests']) {
		assert.match(job(name), /needs: gate\s+if: needs\.gate\.outputs\.run_\w+ == 'true'/);
	}
});

test('the workflow rejects missing, empty, failed or interrupted Node checks and the wrong revision', t => {
	const { cwd, base, commit } = history(t);
	const run = REVISION => runBlock('architecture', { REVISION, RUNNER_TEMP: cwd }, cwd);
	assert.notEqual(run(base), 0);
	mkdirSync(path.join(cwd, 'scripts'));
	const runner = 'scripts/check-architecture.mjs';
	const pass = "console.log('PASS: architecture checks')";
	assert.notEqual(run(commit('process.exitCode = 0', runner)), 0);
	assert.notEqual(run(commit(pass + '; process.exitCode = 1', runner)), 0);
	assert.notEqual(run(commit(pass + "; console.log('unfinished')", runner)), 0);
	const good = commit(pass, runner);
	assert.equal(run(good), 0);
	assert.notEqual(run(base), 0);
});

test('Java requires every core suite, voice assertions and a successful Gradle exit', t => {
	const { cwd } = history(t);
	const dir = path.join(cwd, 'scripts/architecture');
	mkdirSync(dir, { recursive: true });
	for (const file of ['java-results.mjs', 'coverage.mjs'])
		copyFileSync(new URL('../architecture/' + file, import.meta.url), path.join(dir, file));
	const run = (line, code = 0) => {
		writeFileSync(path.join(cwd, 'gradlew'), `#!/bin/sh\necho '${line}'\nexit ${code}\n`, { mode: 0o755 });
		return runBlock('architecture', { RUNNER_TEMP: cwd }, cwd, 1);
	};
	const suites = javaSuites.map(name => 'PASS: Java suite ' + name + ' 1');
	const voice = 'PASS: 5 voice-addon assertions';
	const pass = ['> Task :verifyCore', ...suites, 'PASS: 1000 protocol and core assertions', voice, 'BUILD SUCCESSFUL in 1s'].join('\n');
	assert.equal(run(pass), 0);
	assert.notEqual(run(pass, 1), 0);
	for (const marker of [suites[0], voice, '1000 protocol and core assertions'])
		assert.notEqual(run(pass.replace(marker, '')), 0, marker);
	assert.notEqual(run(pass.replace(voice, 'PASS: 0 voice-addon assertions')), 0);
	assert.notEqual(run(pass.replace('Task :verifyCore', 'Task :verifyCore SKIPPED')), 0);
	assert.notEqual(run(''), 0);
});

test('the live Survival job needs a completed game check and a clean exit', t => {
	const { cwd } = history(t);
	mkdirSync(path.join(cwd, 'scripts'));
	const run = code => {
		writeFileSync(path.join(cwd, 'scripts/live-server.py'), code);
		return runBlock('architecture', { RUNNER_TEMP: cwd }, cwd, 2);
	};
	const pass = "print('PASS: live Survival architecture')";
	assert.equal(run(pass), 0);
	assert.notEqual(run(''), 0);
	assert.notEqual(run(pass + "\nprint('aborted')"), 0);
	assert.notEqual(run(pass + '\nraise SystemExit(1)'), 0);
});

test('ready PRs and merge groups require every expected result, even for docs and after interruption', () => {
	const aggregate = job('coordinator-linux');
	assert.match(aggregate, /'Coordinator \(Linux, draft\)' \|\| \(github\.event_name == 'pull_request' \|\| github\.event_name == 'merge_group'\) && 'Coordinator \(Linux\)' \|\| 'Coordinator \(Linux, push\)'/);
	assert.match(aggregate, /needs: \[revisions, architecture, gate, node-tests, java-targets\]/);
	assert.match(aggregate, /if: always\(\) && \(github\.event_name != 'push' \|\| !github\.event\.deleted\)/);
	assert.match(aggregate, /if: cancelled\(\)\s+run: exit 1/);
	assert.match(aggregate, /ARCHITECTURE: \$\{\{ needs\.architecture\.result \}\}/);
	assert.match(aggregate, /REVISIONS: \$\{\{ needs\.revisions\.result \}\}/);
	const head = 'a'.repeat(40);
	const merge = 'b'.repeat(40);
	const docs = {
		GITHUB_EVENT_NAME: 'pull_request', GITHUB_REF: 'refs/pull/1/merge',
		PR_HEAD: head, GITHUB_SHA: merge,
		REVISIONS: 'success', COMMITS: JSON.stringify([head, merge]), ARCHITECTURE: 'success', GATE: 'success',
		RUN_NODE: 'false', RUN_TARGETS: 'false',
		NODE_TESTS: 'skipped', JAVA_TARGETS: 'skipped',
	};
	const check = changes => runBlock('coordinator-linux', { ...docs, ...changes });
	assert.equal(check({}), 0);
	assert.equal(check({ GITHUB_EVENT_NAME: 'merge_group', RUN_NODE: 'true', NODE_TESTS: 'success' }), 0);
	assert.notEqual(check({ GITHUB_EVENT_NAME: 'merge_group', ARCHITECTURE: 'cancelled' }), 0);
	for (const key of ['ARCHITECTURE', 'REVISIONS', 'GATE']) {
		for (const result of ['', 'failure', 'skipped', 'cancelled', 'neutral']) {
			assert.notEqual(check({ [key]: result }), 0, `${key}=${result}`);
		}
	}
	for (const key of ['COMMITS', 'RUN_NODE', 'RUN_TARGETS']) assert.notEqual(check({ [key]: '' }), 0, key);
	for (const plan of [[], [head], [merge], [head, merge, 'bogus'], null]) {
		assert.notEqual(check({ COMMITS: JSON.stringify(plan) }), 0);
	}
	assert.notEqual(check({ RUN_NODE: 'true' }), 0);
	assert.notEqual(check({ RUN_NODE: 'true', NODE_TESTS: 'cancelled' }), 0);
	assert.notEqual(check({ RUN_TARGETS: 'true', JAVA_TARGETS: 'failure' }), 0);
	const push = { GITHUB_EVENT_NAME: 'push', GITHUB_REF: 'refs/heads/topic', GATE: 'skipped' };
	assert.equal(check(push), 0);
	for (const ref of ['refs/heads/main', 'refs/heads/topic']) {
		assert.notEqual(check({ GITHUB_EVENT_NAME: 'push', GITHUB_REF: ref, COMMITS: JSON.stringify([head]) }), 0);
	}
	assert.equal(check({ ...push, GITHUB_REF: 'refs/tags/example', COMMITS: JSON.stringify([head]) }), 0);
	assert.notEqual(check({ ...push, ARCHITECTURE: 'skipped' }), 0);
	assert.notEqual(check({ ...push, GITHUB_REF: 'refs/heads/main' }), 0);
});
