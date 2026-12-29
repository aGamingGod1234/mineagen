import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, mkdir, writeFile, copyFile, rm, readFile } from 'node:fs/promises';
import { spawnSync } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
const root = fileURLToPath(new URL('../../', import.meta.url));
test('shared runner omits only unavailable private selections and fails an undeclared regression', async () => {
 const dir = await mkdtemp(path.join(root, '.public-scope-test-'));
 try {
  await mkdir(path.join(dir, 'scripts'));
  await mkdir(path.join(dir, 'test'));
  for (const name of ['run-public-suite.mjs', 'private-inputs.mjs']) await copyFile(path.join(root, 'coordinator/scripts', name), path.join(dir, 'scripts', name));
  await writeFile(path.join(dir, 'test/private-inputs.json'), JSON.stringify({ tests: [
   { file: 'test/missing.test.mjs', test: '*', inputs: ['private-recording.json'] },
   { file: 'test/mixed.test.mjs', test: 'private sample 1', inputs: ['private-recording.json'] },
  ] }));
  await writeFile(path.join(dir, 'test/missing.test.mjs'), "throw Error('module needs private recording');");
  // The title is deliberately generated: source text validation must not reject valid runtime names.
  await writeFile(path.join(dir, 'test/mixed.test.mjs'), "import test from 'node:test'; for (const n of [1]) test(`private sample ${n}`, () => { throw Error('private recording missing'); }); test('independent', () => {});");
  const env = { ...process.env }; delete env.NODE_TEST_CONTEXT; delete env.ARENA_PRIVATE_INPUTS;
  const run = () => spawnSync(process.execPath, [path.join(dir, 'scripts/run-public-suite.mjs')], { encoding: 'utf8', env });
  const passed = run();
  assert.equal(passed.status, 0, passed.stdout + passed.stderr);
  assert.match(passed.stdout, /2 tests need private fixtures and were not run/);
  assert.match(passed.stdout, /# pass 1/);
  assert.doesNotMatch(passed.stdout, /# Subtest: private sample 1/); // Node name filters omit rather than count skipped cases.
  const full = spawnSync(process.execPath, ['--test'], { cwd: dir, encoding: 'utf8', env });
  assert.equal(full.status, 1, 'default full discovery must still execute private-dependent tests');
  assert.match(full.stdout + full.stderr, /private recording/);
  const enabled = spawnSync(process.execPath, [path.join(dir, 'scripts/run-public-suite.mjs')], { encoding: 'utf8', env: { ...env, ARENA_PRIVATE_INPUTS: dir } });
  assert.equal(enabled.status, 1, 'setting an archive runs the original bodies and exposes missing/corrupt inputs');
  assert.match(enabled.stdout, /0 tests need private fixtures/);
  assert.match(enabled.stdout + enabled.stderr, /private recording/);
  await writeFile(path.join(dir, 'test/private-inputs.json'), JSON.stringify({ tests: [
   { file: 'test/missing.test.mjs', test: '*', source: 'checkout', inputs: ['private-recording.json'] },
   { file: 'test/mixed.test.mjs', test: 'private sample 1', inputs: ['private-recording.json'] },
  ] }));
  const checkoutOnly = spawnSync(process.execPath, [path.join(dir, 'scripts/run-public-suite.mjs')], { encoding: 'utf8', env: { ...env, ARENA_PRIVATE_INPUTS: dir } });
  assert.match(checkoutOnly.stdout, /1 tests need private fixtures/, 'an archive cannot supply a checkout-only input, so that selection stays omitted');
  assert.doesNotMatch(checkoutOnly.stdout + checkoutOnly.stderr, /module needs private recording/);
  assert.match(checkoutOnly.stdout + checkoutOnly.stderr, /private recording missing/, 'the archive-backed selection still runs and fails');
  await writeFile(path.join(dir, 'test/private-inputs.json'), JSON.stringify({ tests: [
   { file: 'test/missing.test.mjs', test: '*', inputs: ['private-recording.json'] },
   { file: 'test/mixed.test.mjs', test: 'private sample 1', inputs: ['private-recording.json'] },
  ] }));
  await writeFile(path.join(dir, 'test/missing.test.mjs'), "import test from 'node:test'; test('restored module', () => {});");
  await writeFile(path.join(dir, 'test/mixed.test.mjs'), "import test from 'node:test'; test('private sample 1', () => {}); test('independent', () => {});");
  const restored = spawnSync(process.execPath, [path.join(dir, 'scripts/run-public-suite.mjs')], { encoding: 'utf8', env: { ...env, ARENA_PRIVATE_INPUTS: dir } });
  assert.equal(restored.status, 0, restored.stdout + restored.stderr);
  assert.match(restored.stdout, /# pass 3/);
  await writeFile(path.join(dir, 'test/regression.test.mjs'), "import test from 'node:test'; test('new regression', () => { throw Error('must fail'); });");
  assert.equal(run().status, 1, 'an unlisted failure must stay red');
  // The real FileHandle refuses to flush a closed writer. A process-wide fake silently succeeds, even in forked bots.
  await writeFile(path.join(dir, 'test/private-inputs.json'), '{"tests":[]}');
  const probe = `import assert from 'node:assert/strict';
    import { open } from 'node:fs/promises';
    const file = await open('probe-' + process.pid, 'w');
    await file.close();
    await assert.rejects(file.sync(), { code: 'EBADF' });`;
  await writeFile(path.join(dir, 'bot.mjs'), probe);
  await writeFile(path.join(dir, 'test/regression.test.mjs'), `import test from 'node:test';
    import { fork } from 'node:child_process';
    import { once } from 'node:events';
    test('forked bot', async () => {
      const [code] = await once(fork('./bot.mjs'), 'exit');
      if (code !== 0) throw Error('bot failed');
    });`);
  await writeFile(path.join(dir, 'test/ordinary.test.mjs'), probe);
  for (const files of [[], ['test/ordinary.test.mjs', 'test/regression.test.mjs']]) {
   const checked = spawnSync(process.execPath, [path.join(dir, 'scripts/run-public-suite.mjs'), ...files], { encoding: 'utf8', env });
   assert.equal(checked.status, 0, checked.stdout + checked.stderr);
  }
  const pkg = JSON.parse(await readFile(path.join(root, 'coordinator/package.json'), 'utf8'));
  assert.equal(pkg.scripts.test, 'node scripts/run-public-suite.mjs', 'both trees share the private-input runner');
 } finally { await rm(dir, { recursive: true, force: true }); }
});
