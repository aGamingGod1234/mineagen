import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, mkdir, readFile, readdir, rename, symlink, writeFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { scenarioConfig, coordinatorReady, replayRecorderInstalled, replayState, stageServerCopy } from '../../scripts/run-headless-provider-matrix.mjs';

const scenario = { provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', serviceTier: 'priority' };
test('POSIX launcher isolates workspaces and seeds the exact requested Codex profile', () => {
	const source = { bridge: { host: 'example', port: 1 }, codex: { launchProfile: { model: 'other' } } };
	const a = scenarioConfig(source, scenario, 28000, '/tmp/lane-a');
	const b = scenarioConfig(source, scenario, 28100, '/tmp/lane-b');
	assert.equal(a.bridge.host, '127.0.0.1');
	assert.equal(a.bridge.port, 28000);
	assert.equal(a.codex.launchProfile.model, scenario.model);
	assert.equal(a.codex.launchProfile.reasoningEffort, 'low');
	assert.equal(a.codex.launchProfile.serviceTier, 'priority');
	assert.notEqual(a.minecraftAgentRoot, b.minecraftAgentRoot);
	assert.notEqual(a.codex.cwd, b.codex.cwd);
	assert.equal(source.codex.launchProfile.model, 'other');
});
test('POSIX readiness accepts authenticated exact profile or settled provider catalog, tolerating a partial tail', () => {
	const row = (type, payload) => JSON.stringify({ direction: 'coordinator_to_server', envelope: { type, payload } });
	const catalog = row('catalog_snapshot', { models: [{ provider: 'codex', model: scenario.model, reasoningEfforts: ['low'], serviceTiers: ['priority'] }] });
	assert.equal(coordinatorReady(catalog + '\n{"partial"', scenario), true);
	assert.equal(coordinatorReady('', scenario), false);
	assert.equal(coordinatorReady(row('catalog_snapshot', { models: [{ provider: 'codex', model: 'other' }] }), scenario), false);
	const fallback = row('coordinator_status', { components: [{ component: 'provider:codex', state: 'degraded' }] }) + '\n' + row('catalog_snapshot', { models: [{ provider: 'codex', model: 'other' }] });
	assert.equal(coordinatorReady(fallback, scenario), true);
});
test('POSIX launcher records only when the server template carries the ServerReplay mod', async () => {
	const root = await mkdtemp(path.join(tmpdir(), 'replay-mods-'));
	try {
		const mods = path.join(root, 'mods');
		assert.equal(await replayRecorderInstalled(mods), false);
		await mkdir(mods);
		await writeFile(path.join(mods, 'fabric-carpet-26.3.jar'), '');
		assert.equal(await replayRecorderInstalled(mods), false);
		await writeFile(path.join(mods, 'ServerReplay-3.6.0+26.3.jar'), '');
		assert.equal(await replayRecorderInstalled(mods), true);
	} finally { await rm(root, { recursive: true, force: true }); }
});

test('POSIX launcher settles the recording on a close after its stop, or on nothing left to stop with no save running', () => {
	const start = '[01:37:20] [Server thread/INFO]: Starting replay for agent\n';
	const save = '[01:39:48] [Server thread/INFO]: Starting to save replay agent, please do not stop the server!\n';
	const saved = '[01:39:48] [Server thread/INFO]: Successfully saved replay agent to ./recordings/players/agent/2026-11-25--01-37-18.zip, compressed to 4.6 MiB\n';
	const closed = '[01:39:48] [Server thread/INFO]: Successfully closed replay agent\n';
	const gone = '[01:39:48] [Server thread/INFO]: System chat: No player was found\n';
	const files = ['./recordings/players/agent/2026-11-25--01-37-18.zip'];
	assert.deepEqual(replayState(start, start.length), { settled: false, saved: false, files: [] });
	assert.deepEqual(replayState(start + save + saved + closed, start.length), { settled: true, saved: true, files });
	// The agent left (a stopped attempt) and its save is still running when the command finds nobody: wait for the close.
	assert.equal(replayState(start + save + gone, start.length + save.length).settled, false);
	assert.deepEqual(replayState(start + save + gone + saved + closed, start.length + save.length), { settled: true, saved: true, files });
	// The agent left well before the command: its replay already closed.
	const before = start + save + saved + closed;
	assert.deepEqual(replayState(before + gone, before.length), { settled: true, saved: true, files });
	// A 30-minute split closed a replay earlier; the open one still has to close after the command.
	assert.equal(replayState(start + save + saved + closed, (start + save + saved + closed).length).settled, false);
});

test('only a newly staged, unchanged directory can drop install JARs', { skip: process.platform === 'win32' }, async t => {
	const root = await mkdtemp(path.join(tmpdir(), 'server-stage-'));
	t.after(() => rm(root, { recursive: true, force: true }));
	const source = path.join(root, 'original'), copy = path.join(root, 'copy');
	await mkdir(source);
	await writeFile(path.join(source, 'server.jar'), 'original');
	await assert.rejects(stageServerCopy(source, source), { code: 'EEXIST' });
	const finalize = await stageServerCopy(source, copy);
	await symlink(source, path.join(copy, 'libraries'));
	await finalize();
	await finalize();
	await assert.rejects(readFile(path.join(copy, 'server.jar')), { code: 'ENOENT' });
	await rename(copy, path.join(root, 'moved'));
	await symlink(source, copy);
	await assert.rejects(finalize(), /changed before cleanup/);
	assert.equal(await readFile(path.join(source, 'server.jar'), 'utf8'), 'original');
});

test('matrix closes a failed fake server before trimming and preserves its evidence', { skip: process.platform === 'win32' }, async t => {
	const root = await mkdtemp(path.join(tmpdir(), 'matrix-stop-'));
	t.after(() => rm(root, { recursive: true, force: true }));
	const template = path.join(root, 'template'), java = path.join(root, 'fake-server');
	const matrix = path.join(root, 'matrix.json'), jar = path.join(root, 'candidate.jar');
	await mkdir(path.join(template, 'mods'), { recursive: true });
	await mkdir(path.join(root, 'coordinator/config'), { recursive: true });
	await writeFile(path.join(root, 'coordinator/config/dynamic-agents.json'), '{}');
	await writeFile(path.join(template, 'server.jar'), 'original');
	await writeFile(path.join(template, 'mods/candidate.jar'), 'old');
	await writeFile(jar, 'selected');
	await writeFile(matrix, JSON.stringify({ version: 1, scenarios: [{
		id: 'stub', provider: 'claude', model: 'fixture', reasoningEffort: 'low', task: 'Get a diamond pickaxe', timeoutMs: 10000,
		world: { mode: 'natural', seed: '1' }, requireFactualSuccess: true,
		assert: [{ type: 'rcon', command: 'data get entity {agent} Inventory', match: 'diamond_pickaxe' }],
	}] }));
	// Exiting before readiness exercises real teardown without opening a game or contacting a provider.
	await writeFile(java, `#!/bin/sh
set -e
test -f server.jar
mkdir -p versions/test libraries/test .fabric/processedMods recordings logs headless-save
echo boot > logs/latest.log
echo replay > recordings/game.zip
echo save > headless-save/level.dat
echo details > libraries/test/notes.txt
touch versions/test/game.jar libraries/test/dependency.jar .fabric/processedMods/cache.jar
exit 7
`, { mode: 0o700 });
	const { execFile } = await import('node:child_process');
	const { promisify } = await import('node:util');
	const { fileURLToPath } = await import('node:url');
	const launcher = fileURLToPath(new URL('../../scripts/run-headless-provider-matrix.mjs', import.meta.url));
	for (const keep of [false, true]) {
		const project = path.join(root, keep ? 'kept' : 'trimmed');
		await assert.rejects(promisify(execFile)(process.execPath, [launcher, '-ProjectRoot', project, '-CoordinatorRoot', root,
			'-MatrixPath', matrix, '-ServerTemplate', template, '-ModJar', jar, ...(keep ? ['-KeepArtifacts'] : [])],
		{ env: { ...process.env, ARENA_HEADLESS_JAVA: java, ARENA_HEADLESS_KEEP_INSTALL: '0', ARENA_HEADLESS_STARTUP_TIMEOUT_SECONDS: '5' } }),
		error => error.code === 1 && /Fabric readiness: process exited \(7\)/.test(error.stderr));
		const runs = path.join(project, 'runtime/headless-runs');
		const run = path.join(runs, (await readdir(runs))[0]);
		const copy = path.join(run, (await readdir(run)).find(name => name.startsWith('stub-')), 'server');
		for (const file of ['versions/test/game.jar', 'libraries/test/dependency.jar', '.fabric/processedMods/cache.jar', 'server.jar']) {
			if (keep) await readFile(path.join(copy, file));
			else await assert.rejects(readFile(path.join(copy, file)), { code: 'ENOENT' });
		}
		for (const file of ['libraries/test/notes.txt', 'logs/latest.log', 'headless-save/level.dat', 'recordings/game.zip', 'server.properties']) {
			assert.ok((await readFile(path.join(copy, file))).length);
		}
		assert.equal(await readFile(path.join(copy, 'mods/candidate.jar'), 'utf8'), 'selected');
		assert.equal(await readFile(path.join(template, 'mods/candidate.jar'), 'utf8'), 'old');
		assert.equal(await readFile(path.join(template, 'server.jar'), 'utf8'), 'original');
	}
});
