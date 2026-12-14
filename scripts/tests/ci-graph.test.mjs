// The CI job graph behind the required Coordinator (Linux) check. It runs the real aggregate and change-detection
// scripts from coordinator.yml, evaluates job conditions and checks the build matrix. Uses Node, bash and git.
import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, writeFile, rm, readFile, readdir, mkdir } from 'node:fs/promises';
import { execFileSync, spawnSync } from 'node:child_process';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
const root = fileURLToPath(new URL('../../', import.meta.url));
const read = name => readFile(path.join(root, '.github/workflows', name), 'utf8');

// A small reader for the workflow layout used here: jobs at two spaces, job keys at four, steps at six.
function jobs(workflow) {
 const body = workflow.slice(workflow.search(/^jobs:\n/m) + 'jobs:\n'.length);
 const out = {};
 for (const block of body.split(/^(?=  [\w-]+:\n)/m)) {
  const id = block.match(/^  ([\w-]+):\n/)?.[1];
  if (id) out[id] = block;
 }
 return out;
}
const key = (job, name) => job.match(new RegExp('^    ' + name + ': (.*)$', 'm'))?.[1];
function steps(job) {
 const list = job.slice(job.indexOf('\n    steps:\n') + '\n    steps:\n'.length);
 return list.split(/^(?=      - )/m).filter(s => s.startsWith('      - ')).map(s => s.replace(/\n+$/, '\n'));
}
function step(job, name) {
 const found = steps(job).filter(s => s.includes('name: ' + name + '\n'));
 assert.equal(found.length, 1, 'one step named ' + name);
 return found[0];
}
function runBlock(text) {
 const lines = text.split('\n');
 const start = lines.findIndex(l => /^ +run: \|$/.test(l));
 assert.ok(start >= 0, 'a multi-line run block');
 const indent = lines[start + 1].match(/^ */)[0].length;
 const body = [];
 for (const line of lines.slice(start + 1)) {
  if (line.trim() && line.match(/^ */)[0].length < indent) break;
  body.push(line.slice(indent));
 }
 return body.join('\n').trimEnd() + '\n';
}
function env(text) {
 const out = {};
 for (const [, name, value] of text.matchAll(/^ {10}([A-Z_]+): (.*)$/gm)) out[name] = value;
 return out;
}

// Evaluates the GitHub expression subset these `if:` lines use: ==, !=, !, &&, ||, parentheses, quoted strings and
// context paths. A context path GitHub would read as null (such as pull_request.draft on a push) is null here too.
function evaluate(expression, context) {
 const source = expression.replace(/^\$\{\{\s*|\s*\}\}$/g, '');
 const tokens = source.match(/'[^']*'|[A-Za-z_][\w.-]*|==|!=|&&|\|\||[!()]/g);
 assert.equal(tokens.join('').replace(/\s+/g, ''), source.replace(/\s+/g, ''), 'only the supported expression subset: ' + source);
 const js = tokens.map(t => {
  if (t.startsWith("'")) return JSON.stringify(t.slice(1, -1));
  if (t === '==') return '===';
  if (t === '!=') return '!==';
  if (/^[A-Za-z_]/.test(t) && !['true', 'false', 'null'].includes(t)) {
   if (t === 'always') return 'always';
   const value = t.split('.').reduce((v, k) => v == null ? null : v[k], context);
   return JSON.stringify(value ?? null);
  }
  return t;
 }).join(' ');
 return new Function('always', 'return (' + js + ');')(() => true);
}

const coordinatorText = await read('coordinator.yml');
const reliabilityText = await read('reliability.yml');
const coordinator = jobs(coordinatorText);
const reliability = jobs(reliabilityText);
const aggregate = coordinator['coordinator-linux'];
const aggregateStep = step(aggregate, 'Require every coordinator job to pass');
const aggregateScript = runBlock(aggregateStep);
const aggregateEnv = env(aggregateStep);
const resultVars = { 'node-tests': 'NODE_TESTS', 'java-core': 'JAVA_CORE', 'java-targets': 'JAVA_TARGETS' };

// Runs the aggregate once per case inside one bash process and returns each case's exit status.
function runAggregate(cases) {
 const names = ['GATE', 'CODE', 'DRAFT', ...Object.values(resultVars)];
 const driver = ['check() {', aggregateScript, '}'];
 for (const c of cases) driver.push('( ' + names.map(n => n + '=' + JSON.stringify(c[n] ?? '')).join(' ') + ' check >/dev/null 2>&1 ); echo $?');
 const out = execFileSync('bash', ['-s'], { input: driver.join('\n') + '\n', encoding: 'utf8', maxBuffer: 1 << 24 });
 return out.trim().split('\n').map(Number);
}

test('Coordinator (Linux) waits for every other coordinator job and always reports', () => {
 assert.match(key(aggregate, 'name'), /^\$\{\{.+\}\}$/);
 assert.equal(key(aggregate, 'if'), 'always()');
 const needs = key(aggregate, 'needs').replace(/[[\]\s]/g, '').split(',').sort();
 assert.deepEqual(needs, Object.keys(coordinator).filter(id => id !== 'coordinator-linux').sort());
 assert.equal(aggregateEnv.GATE, '${{ needs.gate.result }}');
 assert.equal(aggregateEnv.CODE, '${{ needs.gate.outputs.code }}');
 for (const [job, name] of Object.entries(resultVars)) assert.equal(aggregateEnv[name], '${{ needs.' + job + '.result }}');
 assert.deepEqual(Object.keys(aggregateEnv).sort(), ['CODE', 'DRAFT', 'GATE', ...Object.values(resultVars)].sort());
});

test('the aggregate passes only the exact expected result for every combination', () => {
 const results = ['success', 'failure', 'cancelled', 'skipped', ''];
 const cases = [];
 for (const GATE of results) for (const CODE of ['true', 'false', '', 'maybe']) for (const DRAFT of ['true', 'false', ''])
  for (const NODE_TESTS of results) for (const JAVA_CORE of results) for (const JAVA_TARGETS of results) {
   if (GATE !== 'success' && (NODE_TESTS !== 'skipped' || JAVA_CORE !== 'skipped')) continue; // keep the table small
   cases.push({ GATE, CODE, DRAFT, NODE_TESTS, JAVA_CORE, JAVA_TARGETS });
  }
 const expected = c => {
  if (c.GATE !== 'success') return false;
  const want = c.CODE === 'false' && ['true', 'false'].includes(c.DRAFT) ? ['skipped', 'skipped', 'skipped']
   : c.CODE === 'true' && c.DRAFT === 'true' ? ['success', 'success', 'skipped']
   : c.CODE === 'true' && c.DRAFT === 'false' ? ['success', 'skipped', 'success'] : null;
  return Boolean(want) && want.join() === [c.NODE_TESTS, c.JAVA_CORE, c.JAVA_TARGETS].join();
 };
 const statuses = runAggregate(cases);
 assert.equal(statuses.length, cases.length);
 let passes = 0;
 cases.forEach((c, i) => {
  assert.equal(statuses[i] === 0, expected(c), JSON.stringify(c) + ' exited ' + statuses[i]);
  if (statuses[i] === 0) passes++;
 });
 assert.equal(passes, 4, 'docs-only draft, docs-only ready, draft code, and ready code or main');
});

// One row per kind of run. `code` is what the Detect code changes step reports (its own test below covers mixed and
// renamed changes); the Windows workflow skips prose-only changes.
const pr = (draft, fork = false) => ({ event_name: 'pull_request', event: { pull_request: { draft, head: { repo: { full_name: fork ? 'someone/fork' : 'owner/repo' } } }, repository: { private: false } }, repository: 'owner/repo' });
const push = { event_name: 'push', ref: 'refs/heads/main', event: { repository: { private: false } }, repository: 'owner/repo' };
const runs = [
 { label: 'ready code pull request', github: pr(false), code: 'true', coordinator: ['gate', 'node-tests', 'java-targets'] },
 { label: 'ready pull request from a fork', github: pr(false, true), code: 'true', coordinator: ['gate', 'node-tests', 'java-targets'] },
 { label: 'draft code pull request', github: pr(true), code: 'true', coordinator: ['gate', 'node-tests', 'java-core'] },
 { label: 'ready docs-only pull request', github: pr(false), code: 'false', coordinator: ['gate'] },
 { label: 'draft docs-only pull request', github: pr(true), code: 'false', coordinator: ['gate'] },
 { label: 'push to main', github: push, code: 'true', coordinator: ['gate', 'node-tests', 'java-targets'] },
];

test('a draft, even a late re-run on the ready head, never publishes the required name', () => {
 const name = key(aggregate, 'name');
 for (const github of [pr(true), pr(true, true), pr(false), pr(false, true), push]) {
  const draft = github.event.pull_request?.draft === true;
  assert.equal(evaluate(name, { github }), draft ? 'Coordinator (Linux, draft)' : 'Coordinator (Linux)');
 }
 assert.match(coordinatorText, /types: \[[^\]]*ready_for_review/);
});

for (const run of runs) for (const windows of ['on', 'off']) {
 test(`${run.label}, Windows CI ${windows}: the expected jobs run and the required check passes only when all of them pass`, () => {
  // GitHub skips a job whose needs did not all succeed before it reads the job's if.
  const ran = new Set();
  const results = {};
  for (const [id, job] of Object.entries(coordinator)) {
   if (id === 'coordinator-linux') continue;
   const needs = key(job, 'needs');
   const ok = !needs || needs.replace(/[[\]\s]/g, '').split(',').every(n => ran.has(n));
   const cond = key(job, 'if');
   const runs = ok && (!cond || evaluate(cond, { needs: { gate: { outputs: { code: run.code } } }, github: run.github, vars: { WINDOWS_CI: windows } }));
   if (runs) ran.add(id);
   results[id] = runs ? 'success' : 'skipped';
  }
  assert.deepEqual([...ran].sort(), [...run.coordinator].sort());
  const base = { GATE: results.gate, CODE: run.code, DRAFT: String(evaluate(aggregateEnv.DRAFT, { github: run.github })) };
  for (const [job, name] of Object.entries(resultVars)) base[name] = results[job];
  // Every job that ran, failing, cancelled or skipped by mistake instead, must fail the required check.
  const variants = [base];
  for (const [job, name] of Object.entries(resultVars)) if (ran.has(job)) for (const bad of ['failure', 'cancelled', 'skipped', '']) variants.push({ ...base, [name]: bad });
  for (const bad of ['failure', 'cancelled', 'skipped', '']) variants.push({ ...base, GATE: bad });
  const statuses = runAggregate(variants);
  assert.equal(statuses[0], 0, 'the run as planned passes: ' + JSON.stringify(base));
  statuses.slice(1).forEach((s, i) => assert.notEqual(s, 0, 'must fail: ' + JSON.stringify(variants[i + 1])));
  // Reliability: its path filter drops a docs-only run; otherwise drafts skip everything, and Windows follows WINDOWS_CI.
  const context = { github: run.github, vars: { WINDOWS_CI: windows } };
  if (run.code === 'false') return;
  const draft = run.github.event?.pull_request?.draft === true;
  assert.equal(evaluate(key(reliability['coordinator-windows'], 'if'), context), !draft && windows === 'on');
  assert.equal(evaluate(key(reliability['java-and-package'], 'if'), context), !draft && windows === 'on');
 });
}

test('every supported Minecraft target builds exactly once under the required Linux check', async () => {
 const matrix = job => [...job.match(/^        mc: \[(.*)\]$/m)[1].matchAll(/'([^']+)'/g)].map(m => m[1]);
 const required = matrix(coordinator['java-targets']);
 assert.ok(!reliability['java-targets']);
 assert.match(coordinator['java-targets'], /^      fail-fast: false$/m);
 const targets = ['26.3', ...(await readdir(path.join(root, 'gradle/mc'))).filter(f => f.endsWith('.properties')).map(f => f.slice(0, -'.properties'.length))].sort();
 assert.deepEqual(required.sort(), targets);
 assert.equal(key(coordinator['java-targets'], 'name'), 'Mod on Minecraft ${{ matrix.mc }}');
});

test('a late draft event cannot cancel the ready build and packaged documentation triggers CI', () => {
 assert.ok(coordinatorText.includes('group: ${{ github.workflow }}-${{ github.event.pull_request.number || github.sha }}-${{ github.event.pull_request.draft }}'));
 const filter = "paths: ['**', '!docs/**', '!evals/**', '!ops/**', '!README.md', 'docs/distribution/**']";
 assert.equal(coordinatorText.split(filter).length, 2);
 assert.equal(reliabilityText.split(filter).length, 3);
});

test('a failed build, verification or test step cannot be marked optional', () => {
 // The stake reports its own status. Saving an already verified artifact may fail if storage is full.
 const advisory = new Map([
  ['node-tests', ['Gameplay stake headlines and sticky PR comment', 'run: node scripts/quality/stake-ci.mjs --post-status']],
  ['java-targets', ['Upload the ${{ matrix.mc }} mod JAR', 'uses: actions/upload-artifact@']],
  ['java-and-package', ['Upload verified standalone distribution', 'uses: actions/upload-artifact@']],
 ]);
 for (const workflow of [coordinator, reliability]) for (const [id, body] of Object.entries(workflow)) {
  assert.doesNotMatch(body, /^    continue-on-error\s*:/m, id);
  for (const s of steps(body)) {
   if (!/^      (?:- |  )continue-on-error\s*:/m.test(s)) continue;
   const allowed = advisory.get(id);
   assert.ok(allowed && s === step(body, allowed[0]) && s.includes(allowed[1]), id + ' step must fail the job:\n' + s);
  }
 }
});

test('both coordinator shards run their suite and each platform checks contracts', () => {
 for (const [job, shard, flags] of [[coordinator['node-tests'], 2, '--test-timeout=120000 '], [reliability['coordinator-windows'], 1, '']]) {
  assert.match(job, /^        shard: \[1, 2\]$/m);
  assert.match(job, /^      fail-fast: false$/m);
  const suite = step(job, 'Test coordinator (shard ${{ matrix.shard }}/2)');
  assert.doesNotMatch(suite, /^        if:/m);
  assert.ok(suite.includes('node scripts/run-public-suite.mjs ' + flags + '--test-shard=${{ matrix.shard }}/2'));
  const contracts = step(job, 'Check model-facing contracts');
  assert.equal(contracts.match(/^        if: (.+)$/m)?.[1], 'matrix.shard == ' + shard);
  assert.match(contracts, /^        run: npm run test:contracts$/m);
 }
 const scripts = step(coordinator['node-tests'], 'Test publication, test selection and the CI job graph');
 assert.match(scripts, /^        if: matrix.shard == 2$/m);
 assert.match(scripts, /^        run: node --test scripts\/tests\/\*\.test\.mjs$/m);
});

test('the full build runs core verification, mixin checks, the Python suites and a live boot', async () => {
 const harness = step(coordinator['java-targets'], 'Test reviewed server harness');
 assert.match(harness, /^        if: matrix.mc == '26.3'$/m);
 assert.ok(harness.includes("unittest discover -s scripts/tests -p 'test_*.py'"));
 const checks = step(coordinator['java-targets'], 'Test mixin checker and door closing');
 assert.match(checks, /^        if: matrix.mc == '26.2'$/m);
 assert.ok(checks.includes("unittest discover -s scripts -p 'test_mixin_*.py'"));
 assert.match(checks, /python3 scripts\/test-door-close\.py/);
 const boot = step(coordinator['java-targets'], 'Boot a live ${{ matrix.mc }} server with the mod set');
 assert.match(boot, /^        run: python3 scripts\/live-server\.py --target \$\{\{ matrix\.mc \}\}$/m);
 const build = step(coordinator['java-targets'], 'Check, build and check mixin targets for ${{ matrix.mc }}');
 for (const stepText of [build, boot]) assert.doesNotMatch(stepText, /^        if:/m);
 assert.ok(build.includes("verifyMixinTargets ${{ matrix.mc != '26.3' && 'verifyPovPorts' || '' }}"));
 const gradle = await readFile(path.join(root, 'build.gradle'), 'utf8');
 assert.match(gradle, /tasks\.named\('check'\) \{[^}]*dependsOn tasks\.named\('verifyCore'\)/);
 assert.ok(gradle.includes("tasks.register('verifyPovPorts', Exec)"));
 assert.ok(gradle.includes("workingDir 'src/test/python'"));
 assert.ok(gradle.includes("'unittest', 'discover', '-v', '-p', 'test_*.py'"));
 assert.ok(gradle.includes("environment 'POV_MAP_MINECRAFT_JAR', clients.first().absolutePath"));
 assert.ok(gradle.includes("environment(target == '26.1' ? 'POV_LIGHT_261_JAR' : 'POV_LIGHT_262_JAR', clients.first().absolutePath)"));
 for (const method of ['test_available_vanilla_callers_derive_light_from_operator', 'test_exact_target_map_visibility_invocations']) {
  assert.ok(gradle.includes('.' + method + "'"));
 }
 // The core check is in the 26.3 build's Gradle check task; the draft-only job runs it on its own.
 assert.match(step(coordinator['java-targets'], 'Check, build and check mixin targets for ${{ matrix.mc }}'), /gradlew -Pmc=\$\{\{ matrix\.mc \}\} check build verifyMixinTargets/);
 assert.match(step(coordinator['java-core'], 'Test Java POSIX coordinator ownership'), /gradlew verifyCore /);
});

test('core verification installs its startup fixture dependencies even without an earlier assemble', async () => {
 const gradle = await readFile(path.join(root, 'build.gradle'), 'utf8');
 assert.match(gradle, /tasks\.register\('verifyCore', JavaExec\) \{[^}]*dependsOn [^\n]*tasks\.named\('installCoordinatorProductionDependencies'\)/);
 assert.match(gradle, /tasks\.register\('installCoordinatorProductionDependencies', Exec\) \{[^}]*commandLine npmExecutable, 'ci', '--ignore-scripts', '--omit=dev'/);
 for (const job of [coordinator['java-core'], coordinator['java-targets'], reliability['java-and-package']]) {
  assert.match(job, /uses: actions\/setup-node@/);
  assert.doesNotMatch(job, /run: npm ci /, 'Gradle already installs the locked dependencies');
 }
 for (const job of [coordinator['node-tests'], reliability['coordinator-windows']]) {
  assert.match(job, /working-directory: coordinator\n        run: npm ci --ignore-scripts --omit=dev/);
 }
});

test('Windows runs its core checks before merge and preserves both install paths and the real boot', () => {
 const build = reliability['java-and-package'];
 const run = runBlock(step(build, 'Check Windows Java and build the standalone package'));
 assert.match(run, /^\$tasks = @\('clean', 'verifyCore', 'assemble', 'packageWindowsDistribution'\)$/m);
 assert.ok(run.includes("if ($env:GITHUB_EVENT_NAME -eq 'push') { $tasks = @('clean', 'check', 'build', 'packageWindowsDistribution') }"));
 assert.ok(run.includes('if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }'));
 const packageCheck = runBlock(step(build, 'Verify package contents and both Windows installers'));
 const required = ['test-install-normal-profile-update.ps1', 'Expand-Archive', 'Get-FileHash', 'verify-coordinator-packaging.ps1',
  'verify-startup-packaging.ps1', 'verify-windows-distribution.ps1', 'finally {', '$updater.WaitForExit()', '$status = $updater.ExitCode',
  'if ($status -ne 0) { throw', 'test-install-distribution.ps1'];
 let last = -1;
 for (const token of required) {
  const pos = packageCheck.indexOf(token, last + 1);
  assert.ok(pos > last, 'missing or misplaced ' + token);
  last = pos;
 }
 assert.match(step(build, 'Boot exact staged Fabric mod set'), /verify-distribution-fabric-boot\.ps1/);
 for (const script of ['test-minecraft-server-loopback-policy', 'test-runtime-target-isolation', 'verify-distribution-runtime']) {
  const check = steps(reliability['coordinator-windows']).filter(s => s.includes(script + '.ps1'));
  assert.equal(check.length, 1);
  assert.match(check[0], /^        if: matrix.shard == [12]$/m);
  assert.doesNotMatch(check[0], /continue-on-error:/);
 }
});

test('only a passing push to main saves a Gradle cache, and the draft core check restores the 26.3 entry', () => {
 for (const text of [coordinatorText, reliabilityText]) {
  for (const save of text.split(/^(?=      - )/m).filter(s => s.includes('uses: actions/cache/save@'))) {
   assert.match(save, /if: github\.event_name == 'push' && github\.ref == 'refs\/heads\/main' && steps\.[\w-]+\.outputs\.cache-hit != 'true'\n/);
  }
 }
 const core = coordinator['java-core'];
 assert.ok(!core.includes('actions/cache/save@'), 'the draft-only job never saves a cache');
 const restore = step(core, 'Restore the Gradle cache');
 const target = step(coordinator['java-targets'], 'Restore the Gradle cache');
 const keyOf = (s, k) => s.match(new RegExp('^ +' + k + ': (.*)$', 'm'))[1];
 assert.equal(keyOf(restore, 'key'), keyOf(target, 'key').replaceAll('${{ matrix.mc }}', '26.3'));
 assert.equal(keyOf(restore, 'restore-keys'), keyOf(target, 'restore-keys').replaceAll('${{ matrix.mc }}', '26.3'));
});

test('Detect code changes: docs-only changes skip the tests; code, renames out of docs, empty or failed diffs and pushes run them', async () => {
 const script = runBlock(step(coordinator.gate, 'Detect code changes'));
 const dir = await mkdtemp(path.join(os.tmpdir(), 'ci-graph-'));
 const git = (cwd, ...args) => execFileSync('git', ['-c', 'user.name=ci', '-c', 'user.email=ci@example.com', '-c', 'commit.gpgsign=false', ...args], { cwd, encoding: 'utf8' });
 const detect = async (cwd, event = 'pull_request') => {
  const output = path.join(dir, 'output-' + Math.random().toString(36).slice(2));
  await writeFile(output, '');
  const r = spawnSync('bash', ['-c', script], { cwd, encoding: 'utf8', env: { ...process.env, GITHUB_EVENT_NAME: event, GITHUB_OUTPUT: output } });
  assert.equal(r.status, 0, r.stderr);
  return (await readFile(output, 'utf8')).match(/^code=(.*)$/m)[1];
 };
 const repo = async (name, change) => {
  const cwd = path.join(dir, name);
  await mkdir(path.join(cwd, 'docs'), { recursive: true });
  await mkdir(path.join(cwd, 'src'), { recursive: true });
  git(cwd, 'init', '-q');
  await writeFile(path.join(cwd, 'docs/a.md'), 'a\n');
  await writeFile(path.join(cwd, 'src/a.js'), 'a\n');
  await writeFile(path.join(cwd, 'README.md'), 'a\n');
  git(cwd, 'add', '-A'); git(cwd, 'commit', '-qm', 'base');
  if (change) { await change(cwd); git(cwd, 'add', '-A'); git(cwd, 'commit', '-qm', 'change', '--allow-empty'); }
  return cwd;
 };
 try {
  const edit = (...files) => async cwd => { for (const f of files) { await mkdir(path.dirname(path.join(cwd, f)), { recursive: true }); await writeFile(path.join(cwd, f), 'changed\n'); } };
  assert.equal(await detect(await repo('docs', edit('docs/a.md', 'evals/x.json', 'ops/y.md', 'README.md'))), 'false');
  assert.equal(await detect(await repo('distribution', edit('docs/distribution/README.md'))), 'true');
  assert.equal(await detect(await repo('mixed', edit('docs/a.md', 'src/a.js'))), 'true');
  assert.equal(await detect(await repo('nested-readme', edit('docs/a.md', 'src/README.md'))), 'true');
  assert.equal(await detect(await repo('code-out', async cwd => git(cwd, 'mv', 'src/a.js', 'docs/a.js'))), 'true');
  assert.equal(await detect(await repo('code-in', async cwd => git(cwd, 'mv', 'docs/a.md', 'src/a.md'))), 'true');
  assert.equal(await detect(await repo('empty', null).then(async cwd => { git(cwd, 'commit', '-q', '--allow-empty', '-m', 'empty'); return cwd; })), 'true');
  assert.equal(await detect(await repo('no-parent', null)), 'true', 'a missing base parent fails the diff, which runs everything');
  assert.equal(await detect(await repo('push', edit('docs/a.md')), 'push'), 'true');
 } finally {
  await rm(dir, { recursive: true, force: true });
 }
});
