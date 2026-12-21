import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { EventEmitter } from 'node:events';
import { statSync } from 'node:fs';
import { mkdir, mkdtemp, readdir, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

import { codexRoute, describeCodexRoute } from '../src/decision-eval/codex-route.mjs';
import { createCodexAdapter, routedWorkspace } from '../src/decision-eval/runner.mjs';
import { CodexService } from '../src/codex-service.mjs';
import { MinecraftAgentWorkspace } from '../src/minecraft-agent-workspace.mjs';
import { synthCase } from './fixtures/decision-eval-synth.mjs';
import { factToWireObservation } from './fixtures/dynamic-main-fixture.mjs';

const repositoryRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..');
const runScript = path.join(repositoryRoot, 'scripts', 'decision-eval', 'run.mjs');
// An invented relay setting in the operator's Codex config, with a stand-in token that must never be printed.
const RELAY_CONFIG = `model_provider = "pool"
model = "some-model"

[model_providers.pool]
name = "pool"
# a comment the copy leaves out
base_url = "http://127.0.0.1:9/v1"
wire_api = "responses"
experimental_bearer_token = "stand-in-token"
requires_openai_auth = true

[profiles.other]
model = "x"
`;
const RELAY_TABLES = '\n[model_providers.pool]\nname = "pool"\nbase_url = "http://127.0.0.1:9/v1"\nwire_api = "responses"\nexperimental_bearer_token = "stand-in-token"\nrequires_openai_auth = true\n';

async function codexHome(t, config) {
	const home = await mkdtemp(path.join(os.tmpdir(), 'decision-eval-route-'));
	t.after(() => rm(home, { recursive: true, force: true }));
	if (config !== null) await writeFile(path.join(home, 'config.toml'), config);
	return home;
}
const ownerOnly = (file) => process.platform === 'win32' || (statSync(file).mode & 0o077) === 0;

test('the route is read from the operator Codex config: a provider table, openai_base_url, or none', async (t) => {
	const route = async (config, env = {}) => codexRoute({ env: { CODEX_HOME: await codexHome(t, config), ...env } });
	const relay = await route(RELAY_CONFIG);
	assert.equal(relay.kind, 'relay');
	assert.equal(relay.provider, 'pool');
	assert.equal(relay.baseUrl, 'http://127.0.0.1:9/v1');
	assert.equal(relay.config.top, 'model_provider = "pool"\n');
	assert.equal(relay.config.tables, RELAY_TABLES);
	const line = describeCodexRoute(relay);
	assert.equal(line, 'relay "pool" at 127.0.0.1:9');
	assert.doesNotMatch(line, /stand-in-token/);

	// The provider table is copied exactly: its sub-tables (headers a relay may check) come along, a multi-line string
	// keeps its blank and # lines, and an array of tables after it ([[hooks]], an operator setting) stays out.
	const whole = await route([
		'model_provider = "pool" # the relay',
		'[model_providers.pool]',
		'base_url = "http://127.0.0.1:9/v1"',
		'note = """',
		'  kept as written',
		'',
		'# not a comment',
		'"""',
		'query_params = { a = "1", b = ["x", "]"] }',
		'[model_providers.pool.http_headers]',
		'X-Relay-Key = "stand-in-token"',
		'[[hooks]]',
		'command = "x"',
		'[model_providers.other]',
		'base_url = "http://elsewhere/v1"',
		'',
	].join('\n'));
	assert.equal(whole.kind, 'relay', whole.reason);
	assert.equal(whole.config.tables, [
		'',
		'[model_providers.pool]',
		'base_url = "http://127.0.0.1:9/v1"',
		'note = """',
		'  kept as written',
		'',
		'# not a comment',
		'"""',
		'query_params = { a = "1", b = ["x", "]"] }',
		'[model_providers.pool.http_headers]',
		'X-Relay-Key = "stand-in-token"',
		'',
	].join('\n'));
	// A quoted header names the same table; a profile's model_provider wins when `profile` picks that profile.
	assert.equal((await route('model_provider = "pool"\n[model_providers."pool"]\nbase_url = "http://127.0.0.1:9/v1"\n')).kind, 'relay');
	const profiled = await route('profile = "p"\n[profiles.p]\nmodel_provider = "pool"\n[model_providers.pool]\nbase_url = "http://127.0.0.1:9/v1"\n');
	assert.equal(profiled.provider, 'pool');
	assert.equal(profiled.config.top, 'model_provider = "pool"\n');

	// openai_base_url moves the built-in provider; the OPENAI_BASE_URL variable does not (Codex 0.177 ignores it).
	const base = await route('openai_base_url = "http://127.0.0.1:7/v1"\n');
	assert.deepEqual({ kind: base.kind, provider: base.provider, config: base.config }, { kind: 'relay', provider: null, config: { top: 'openai_base_url = "http://127.0.0.1:7/v1"\n', tables: '' } });
	assert.equal(describeCodexRoute(base), 'relay at 127.0.0.1:7 (openai_base_url)');
	assert.equal((await route('model = "m"\n', { OPENAI_BASE_URL: 'http://127.0.0.1:7/v1' })).kind, 'none');

	assert.equal((await route('model = "m"\n')).kind, 'none');
	assert.equal((await route(null)).kind, 'none');
	assert.match((await route('model_provider = "pool"\n')).reason, /no \[model_providers\.<name>\] table/);
	assert.match((await route('model_provider = "pool"\nmodel_providers.pool.base_url = "http://h/v1"\n')).reason, /dotted keys or an inline table/);
	assert.match((await route('model_provider = "pool"\n[model_providers]\npool = { base_url = "http://h/v1" }\n')).reason, /dotted keys or an inline table/);
	// A model_provider inside a profile no `profile` picks is no route, nor is the built-in provider.
	assert.equal((await route('[profiles.p]\nmodel_provider = "pool"\n[model_providers.pool]\nbase_url = "http://h/v1"\n')).kind, 'none');
	assert.equal((await route('model_provider = "openai"\n')).kind, 'none');
	assert.match((await route('model_provider = "pool\n')).reason, /not TOML this reader can follow/);
	// A provider table with no base_url sends calls to the provider's own address: no relay, so refused (or run as direct).
	assert.match((await route('model_provider = "pool"\n[model_providers.pool]\nname = "pool"\n')).reason, /names no base_url this reader can use/);
	assert.equal((await route('model_provider = "pool"\n[model_providers.pool]\nbase_url = "not a url"\n')).kind, 'none');
	// A provider or address the reader cannot decode is refused, not read as absent.
	assert.match((await route('model_provider = "\\U0001F600"\nopenai_base_url = "http://127.0.0.1:7/v1"\n')).reason, /model_provider this reader cannot decode/);
	assert.match((await route('openai_base_url = 7\n')).reason, /openai_base_url this reader cannot use/);
});

test("the relay setting is written into the test tool's private Codex config, owner-only", async (t) => {
	const root = await mkdtemp(path.join(os.tmpdir(), 'decision-eval-route-workspace-'));
	t.after(() => rm(root, { recursive: true, force: true }));
	const templateRoot = path.join(root, 'templates');
	await mkdir(path.join(templateRoot, '.codex', 'skills', 'minecraft-control'), { recursive: true });
	await writeFile(path.join(templateRoot, 'AGENTS.md'), '# agent\n');
	await writeFile(path.join(templateRoot, '.codex', 'skills', 'minecraft-control', 'SKILL.md'), '# skill\n');
	const emptySignIn = path.join(root, 'no-sign-in');
	await mkdir(emptySignIn);
	const route = codexRoute({ env: { CODEX_HOME: await codexHome(t, RELAY_CONFIG) } });
	const workspace = new MinecraftAgentWorkspace({ root: path.join(root, 'agent'), templateRoot, codexConfig: route.config });
	const prepared = await workspace.prepare({ sourceCodexHome: emptySignIn });
	const config = await readFile(path.join(prepared.codexHome, 'config.toml'), 'utf8');
	// The provider name is a top-level key, so it must come before the first table; the provider table follows the permissions.
	assert.match(config, /^model_provider = "pool"\ndefault_permissions = "minecraft"\n\n\[permissions\.minecraft\.filesystem\]/);
	assert.ok(config.endsWith(route.config.tables), 'the relay table closes the config');
	assert.match(config, /\[permissions\.minecraft\.network\]\nenabled = false\n\n\[model_providers\.pool\]\n/);
	assert.ok(ownerOnly(path.join(prepared.codexHome, 'config.toml')));
	// Without a route the private config is the permissions alone, as before.
	const plain = await new MinecraftAgentWorkspace({ root: path.join(root, 'plain'), templateRoot }).prepare({ sourceCodexHome: emptySignIn });
	assert.match(await readFile(path.join(plain.codexHome, 'config.toml'), 'utf8'), /^default_permissions = "minecraft"\n/);
});

// A stand-in Codex app-server: answers startup, keeps the environment Codex is launched with, counts thread starts.
class FakeAppServer extends EventEmitter {
	environment = null;
	threadStarts = 0;
	setEnvironment(environment) { this.environment = environment; }
	async start() {}
	async stop() {}
	notify() {}
	async request(method) {
		if (method === 'model/list') return { data: [{ id: 'm', model: 'm', supportedReasoningEfforts: [{ reasoningEffort: 'low', description: 'low' }], serviceTiers: [] }], nextCursor: null };
		if (method === 'thread/start') { this.threadStarts += 1; return { thread: { id: `thread-${this.threadStarts}` } }; }
		return {};
	}
}

async function operatorRelay(t) {
	const operatorHome = await codexHome(t, RELAY_CONFIG);
	const saved = { CODEX_HOME: process.env.CODEX_HOME, OPENAI_API_KEY: process.env.OPENAI_API_KEY, CODEX_API_KEY: process.env.CODEX_API_KEY };
	process.env.CODEX_HOME = operatorHome;
	delete process.env.OPENAI_API_KEY;
	delete process.env.CODEX_API_KEY;
	t.after(() => { for (const [key, value] of Object.entries(saved)) { if (value === undefined) delete process.env[key]; else process.env[key] = value; } });
	return { operatorHome, route: codexRoute({ env: { CODEX_HOME: operatorHome } }) };
}

test('the adapter starts Codex only on a private config it has read back with the relay in it', async (t) => {
	const { operatorHome, route } = await operatorRelay(t);
	const root = await mkdtemp(path.join(os.tmpdir(), 'decision-eval-route-start-'));
	t.after(() => rm(root, { recursive: true, force: true }));

	const appServer = new FakeAppServer();
	const adapter = createCodexAdapter({ model: 'm', effort: 'low', root, transport: appServer, route });
	await adapter.start();
	await adapter.stop();
	const privateHome = appServer.environment?.CODEX_HOME;
	assert.equal(typeof privateHome, 'string', 'Codex was launched with a private home');
	assert.notEqual(path.resolve(privateHome), path.resolve(operatorHome));
	const written = await readFile(path.join(privateHome, 'config.toml'), 'utf8');
	assert.ok(written.startsWith(route.config.top), 'the relay line opens the private config');
	assert.ok(written.endsWith(RELAY_TABLES), 'the relay table closes the private config');
	assert.equal(adapter.routeCheck, true);
	assert.equal(adapter.route, route, 'the adapter reports the route it started on');

	// A transport that starts Codex without preparing its config first: the relay was never checked, so the run is refused.
	const unchecked = { ...new FakeAppServer(), on() {}, start: async () => {}, stop: async () => {}, notify() {}, request: async (method) => new FakeAppServer().request(method) };
	await assert.rejects(createCodexAdapter({ model: 'm', effort: 'low', root: path.join(root, 'unchecked'), transport: unchecked, route }).start(), /relay setting was never checked/);
});

test('a build that writes its private config without the relay is refused before any thread starts, with samples overlapping', async (t) => {
	const { route } = await operatorRelay(t);
	const root = await mkdtemp(path.join(os.tmpdir(), 'decision-eval-route-old-'));
	t.after(() => rm(root, { recursive: true, force: true }));
	// What a build from before the relay fix does on every prepare: rewrite the private config with the permissions alone.
	const oldHome = path.join(root, 'old-build');
	await mkdir(oldHome, { recursive: true });
	const oldBuild = { prepare: async () => { await writeFile(path.join(oldHome, 'config.toml'), 'default_permissions = "minecraft"\n\n[permissions.minecraft.network]\nenabled = false\n'); return { cwd: root, selectedCapabilityRoots: [], codexHome: oldHome }; } };
	const appServer = new FakeAppServer();
	const service = new CodexService({ cwd: root, planningTimeoutMs: 5_000, serviceTier: 'default', launchProfile: { model: 'm', reasoningEffort: 'low', serviceTier: 'default', cwd: root } },
		{ transport: appServer, minecraftWorkspace: routedWorkspace(oldBuild, oldHome, route) });
	// Eight samples at once, as run.mjs runs them: every one is refused, and Codex never starts a thread.
	const samples = await Promise.allSettled(Array.from({ length: 8 }, (_, index) => service.createAgent({ agentId: `sample-${index}`, provider: 'codex', model: 'm', reasoningEffort: 'low', serviceTier: 'default' }, { controlProtocol: 'native_tools' })));
	await service.stop();
	assert.deepEqual(samples.map((sample) => sample.status), Array(8).fill('rejected'));
	for (const sample of samples) assert.match(String(sample.reason?.message), /writes its private Codex config without the relay setting/);
	assert.equal(appServer.threadStarts, 0);
	assert.equal(appServer.environment, null, 'Codex was never launched');
	// The build's file is left as the build wrote it: nothing patches it.
	assert.doesNotMatch(await readFile(path.join(oldHome, 'config.toml'), 'utf8'), /model_provider/);
});

test('a Codex run without a relay setting is refused unless --direct-sign-in, and the route taken is printed', async (t) => {
	// The adapter refuses before it makes the private home or starts Codex.
	const root = await mkdtemp(path.join(os.tmpdir(), 'decision-eval-route-adapter-'));
	t.after(() => rm(root, { recursive: true, force: true }));
	await assert.rejects(createCodexAdapter({ model: 'm', effort: 'low', root, transport: { on() {} } }).start(), /Codex run refused: no relay setting/);
	await assert.rejects(createCodexAdapter({ model: 'm', effort: 'low', root, transport: { on() {} }, route: { kind: 'none', reason: 'no Codex config' } }).start(), /no Codex config/);

	// run.mjs: the refusal comes before any case is read or any call made (the case path does not exist).
	const run = (home, extra = []) => new Promise((resolve) => {
		execFile(process.execPath, [runScript, '--provider', 'codex', '--model', 'm', '--cases', path.join(root, 'missing.json'), ...extra],
			{ env: { ...process.env, CODEX_HOME: home }, timeout: 60_000 }, (error, stdout, stderr) => resolve({ code: error?.code ?? 0, stderr }));
	});
	const none = await run(await codexHome(t, 'model = "m"\n'));
	assert.equal(none.code, 2);
	assert.match(none.stderr, /Codex run refused: no relay setting \(the Codex config names no model_provider and no openai_base_url\)/);
	assert.doesNotMatch(none.stderr, /Codex route:/);

	const direct = await run(await codexHome(t, 'model = "m"\n'), ['--direct-sign-in']);
	assert.match(direct.stderr, /Codex route: direct sign-in \(--direct-sign-in\)/);
	assert.doesNotMatch(direct.stderr, /refused/);

	const relay = await run(await codexHome(t, RELAY_CONFIG));
	assert.match(relay.stderr, /Codex route: relay "pool" at 127\.0\.0\.1:9\n/);
	assert.doesNotMatch(relay.stderr, /stand-in-token|refused/);
});

test('the run file names the route without its token, and a dry run with no route is not refused', async (t) => {
	const root = await mkdtemp(path.join(os.tmpdir(), 'decision-eval-route-runfile-'));
	t.after(() => rm(root, { recursive: true, force: true }));
	const cases = path.join(root, 'cases.json');
	await writeFile(cases, JSON.stringify([synthCase()]));
	const run = (home, out) => new Promise((resolve) => {
		execFile(process.execPath, [runScript, '--provider', 'codex', '--model', 'm', '--cases', cases, '--dry-run', '--out', out],
			{ env: { ...process.env, CODEX_HOME: home }, timeout: 120_000 }, (error, stdout, stderr) => resolve({ code: error?.code ?? 0, stderr }));
	});
	const relayOut = path.join(root, 'relay.json');
	const relay = await run(await codexHome(t, RELAY_CONFIG), relayOut);
	assert.equal(relay.code, 0, relay.stderr);
	const relayFile = await readFile(relayOut, 'utf8');
	assert.doesNotMatch(relayFile, /stand-in-token/);
	// A dry run never starts Codex, so nothing was read back.
	assert.deepEqual(JSON.parse(relayFile).config.codexRoute, { kind: 'relay', description: 'relay "pool" at 127.0.0.1:9', checked: null });

	const noneOut = path.join(root, 'none.json');
	const none = await run(await codexHome(t, 'model = "m"\n'), noneOut);
	assert.equal(none.code, 0, none.stderr);
	assert.equal(JSON.parse(await readFile(noneOut, 'utf8')).config.codexRoute.kind, 'none');
});

test('run.mjs starts Codex on the relay it printed: a public case that renders, with no codex to spawn', { skip: process.platform === 'win32' && 'a PATH with no codex is set up for POSIX' }, async (t) => {
	// A case whose observation has attention set renders a prompt, so a real (non-dry) run reaches the adapter. With no
	// codex on PATH the spawn fails, but only after the launch has written its private Codex config, which is read here.
	const root = await mkdtemp(path.join(os.tmpdir(), 'decision-eval-route-rendered-'));
	t.after(() => rm(root, { recursive: true, force: true }));
	const cases = path.join(root, 'cases.json');
	await writeFile(cases, JSON.stringify([{ id: 'a1', family: 'pub', causeClass: 'pub', split: 'train',
		state: { observation: factToWireObservation({ player: { health: 12 } }, 1, 1, true, 1766300000000), agent: { goal: 'collect 10 oak logs' } },
		expect: { good: [{ tool: 'moveTo' }] } }]));
	const noCodex = path.join(root, 'no-codex');
	await mkdir(noCodex);
	const runRoot = path.join(root, 'run');
	const home = await codexHome(t, RELAY_CONFIG);
	const result = await new Promise((resolve) => {
		execFile(process.execPath, [runScript, '--provider', 'codex', '--model', 'm', '--cases', cases, '--samples', '1', '--root', runRoot],
			{ env: { ...process.env, PATH: noCodex, CODEX_HOME: home, OPENAI_API_KEY: '', CODEX_API_KEY: '' }, timeout: 120_000 }, (error, stdout, stderr) => resolve({ code: error?.code ?? 0, stderr }));
	});
	assert.match(result.stderr, /Codex route: relay "pool" at 127\.0\.0\.1:9\n/, result.stderr);
	assert.doesNotMatch(result.stderr, /stand-in-token/);
	const runs = (await readdir(runRoot)).filter((name) => name.startsWith('codex-'));
	assert.equal(runs.length, 1, `one Codex run folder: ${runs.join(', ')}`);
	const config = await readFile(path.join(runRoot, runs[0], 'minecraft-agent', '.codex-home', 'config.toml'), 'utf8');
	assert.ok(config.startsWith('model_provider = "pool"\n'), `the private config Codex was started on names the relay: ${JSON.stringify(config.slice(0, 40))}`);
	assert.ok(config.includes(RELAY_TABLES), 'and carries its table');
});
