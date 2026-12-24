import assert from 'node:assert/strict';
import { fileURLToPath } from 'node:url';
import test from 'node:test';
import { syncCalls, syncCallsFrom } from './helpers/sync-calls.mjs';

// The AI side has one thread. While a call here waits for the disk or another program, no message from the game is read, no
// order leaves and no bot is steered. Use the promise form (node:fs/promises, execFile). If waiting is right, name the call
// here with how often it happens, and what it cost when this was written (a fast disk, a busy small computer).
const ALLOWED = {
	'as the files load, before a game': ['minecraft-control-reference.mjs: (load) > readFileSync', 'minecraft-strategy-reference.mjs: (load) > readFileSync'],
	'as the files load, before a game: one small file per gameplay switch, 97 files, 53 KB, 1 to 5 ms': ['readFileSync', 'readdirSync'].map((call) => `switches.mjs: switchFiles > ${call}`),
	'once at the start: which way the AI is reached, 2 to 5 ms': ['codex-route.mjs: codexRoute > readFileSync'],
	'once at the start, and only with the shared experience on: where its folder really is': ['lstatSync', 'readlinkSync', 'realpathSync'].map((call) => `experience-store.mjs: realPathOf > ${call}`),
	'once in a game, at the first question about a recipe or a source: 5 ms, 316 KB': ['howto.mjs: howtoIndex > readFileSync'],
	'once in a game, at the first question about loot': ['loot-sources.mjs: config > readFileSync'],
	'an AI program is started, about 0.3 ms: no await may stand between its secret file and its start': [
		'claude-service.mjs: #startProcess > rmSync',
		...['closeSync', 'openSync', 'rmSync', 'writeFileSync'].map((call) => `claude-service.mjs: writeMcpConfigFile > ${call}`),
	],
	'an AI program is started or looked for: up to 0.6 ms for one search of the PATH': [
		'claude-service.mjs: resolveClaudeLaunch > existsSync',
		...['codexNpmEntrypoint', 'pendingWindowsPackageDiscovery', 'resolveCodexLaunch'].map((name) => `codex-app-server.mjs: ${name} > existsSync`),
		'provider-cli-health.mjs: probeProviderCli > existsSync',
		'provider-environment.mjs: findExecutableOnPath > existsSync', 'provider-environment.mjs: findNpmEntrypointBesideShim > existsSync',
	],
	'Windows only, an AI program is started: a new version is copied once, the lookup of packages has run before': [
		...['copyFileSync', 'existsSync', 'mkdirSync', 'readdirSync', 'renameSync', 'spawnSync', 'statSync', 'unlinkSync'].map((call) => `codex-app-server.mjs: cacheInstalledCodexDesktopCli > ${call}`),
		...['existsSync', 'readdirSync', 'statSync'].map((call) => `codex-app-server.mjs: findCompleteCachedDesktopCli > ${call}`),
	],
	'a player moves the bot to a machine of Boat': ['boat-runner.mjs: bundleCoordinator > existsSync'],
	'only with a trace switched on by hand': ['obtain-runner.mjs: fillTrace > appendFileSync'],
};

test('nothing in the AI side waits for a file or another program, but for the places named here', () => {
	const { files, calls } = syncCallsFrom(fileURLToPath(new URL('../src/dynamic-main.mjs', import.meta.url)));
	assert.ok(files > 150, `the whole AI side was read, not ${files} files`);
	const allowed = Object.values(ALLOWED).flat();
	assert.deepEqual(calls.filter((call) => !allowed.includes(call)), [], 'these hold up the whole AI side: do them with a promise, or give the reason in ALLOWED');
	assert.deepEqual(allowed.filter((call) => !calls.includes(call)), [], 'these are gone: take them off ALLOWED');
});

test('a waiting call is named however it is written', () => {
	const calls = (text) => syncCalls(text).sort();
	assert.deepEqual(calls("import { writeFileSync as save } from 'node:fs'; class A { #keep(x) { return () => save('a', x); } }"), ['#keep > writeFileSync']);
	assert.deepEqual(calls("import fs, { promises } from 'fs'; import * as child from 'node:child_process'; function a() { fs.fsyncSync(1); promises.readFile('a'); } const b = () => child.execSync('a');"), ['a > fsyncSync', 'b > execSync']);
	assert.deepEqual(calls("import fs from 'node:fs'; const { readFileSync } = fs; export function a(name) { return fs[name]('a'); }"), ['(load) > readFileSync', 'a > [any]']);
	assert.deepEqual(calls("import { existsSync } from 'node:fs'; export function a({ there = existsSync } = {}) { return there('a'); }"), ['a > existsSync'], 'handed on as a default');
	assert.deepEqual(calls("import fs from 'node:fs'; export const save = { row(x) { fs.appendFileSync('a', x); } }; on('message', () => Atomics.wait(cell, 0, 0));"), ['(unnamed) > Atomics.wait', 'row > appendFileSync']);
	assert.deepEqual(calls("import fs from 'node:fs'; const disk = fs; function a({ io = fs } = {}) { io.rmSync('a'); use(fs.promises); }"), ['(load) > the whole of fs', 'a > the whole of fs'], 'under another name');
	assert.deepEqual(calls("import { default as disk } from 'node:fs'; class A { #a() { this.io = disk; } b({ io = disk } = {}) { io.rmSync('a'); } }"), ['#a > the whole of disk', 'b > the whole of disk']);
	assert.deepEqual(calls("export { readFileSync as read, promises } from 'node:fs'; export * from 'node:child_process';"), ['(load) > readFileSync', '(load) > the whole of node:child_process'], 'handed on to another file');
	assert.deepEqual(calls("async function a() { (await import('node:fs')).rmSync('a'); } const b = () => process.getBuiltinModule('fs').rmSync('a');"), ['a > the whole of node:fs', 'b > getBuiltinModule']);
	assert.deepEqual(calls("import { createRequire } from 'node:module'; const load = createRequire(import.meta.url); load('fs').rmSync('a');"), ['(load) > require']);
	assert.deepEqual(calls("import * as fs from 'node:fs'; function a() { fs.default.rmSync('a'); }"), ['a > default']);
	assert.deepEqual(calls("import { DatabaseSync } from 'node:sqlite'; function a() { return new DatabaseSync('a'); }"), ['a > DatabaseSync']);
	assert.deepEqual(calls("import { existsSync } from './mine.mjs'; import { readFile } from 'node:fs'; function a(o) { readFile('a', o); o.existsSync(1); return { existsSync: 1 }; }"), []);
});
