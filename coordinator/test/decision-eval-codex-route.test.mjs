import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

import { codexRoute, describeCodexRoute } from '../src/decision-eval/codex-route.mjs';
import { createCodexAdapter } from '../src/decision-eval/runner.mjs';
import { MinecraftAgentWorkspace } from '../src/minecraft-agent-workspace.mjs';

const repositoryRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..');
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

async function codexHome(t, config) {
	const home = await mkdtemp(path.join(os.tmpdir(), 'decision-eval-route-'));
	t.after(() => rm(home, { recursive: true, force: true }));
	if (config !== null) await writeFile(path.join(home, 'config.toml'), config);
	return home;
}

test('the route is read from the operator Codex config: a relay, OPENAI_BASE_URL, or none', async (t) => {
	const relay = codexRoute({ env: { CODEX_HOME: await codexHome(t, RELAY_CONFIG) } });
	assert.equal(relay.kind, 'relay');
	assert.equal(relay.provider, 'pool');
	assert.equal(relay.baseUrl, 'http://127.0.0.1:9/v1');
	assert.equal(relay.config.top, 'model_provider = "pool"\n');
	assert.equal(relay.config.tables, '\n[model_providers.pool]\nname = "pool"\nbase_url = "http://127.0.0.1:9/v1"\nwire_api = "responses"\nexperimental_bearer_token = "stand-in-token"\nrequires_openai_auth = true\n');
	const line = describeCodexRoute(relay);
	assert.equal(line, 'relay "pool" at 127.0.0.1:9');
	assert.doesNotMatch(line, /stand-in-token/);

	assert.deepEqual(codexRoute({ env: { CODEX_HOME: await codexHome(t, 'model = "m"\n'), OPENAI_BASE_URL: 'http://127.0.0.1:7/v1' } }), { kind: 'base-url', baseUrl: 'http://127.0.0.1:7/v1' });
	assert.equal(codexRoute({ env: { CODEX_HOME: await codexHome(t, 'model = "m"\n') } }).kind, 'none');
	assert.equal(codexRoute({ env: { CODEX_HOME: await codexHome(t, null) } }).kind, 'none');
	// A provider named without its table, and a model_provider set only inside a profile, are no route.
	assert.match(codexRoute({ env: { CODEX_HOME: await codexHome(t, 'model_provider = "pool"\n') } }).reason, /no \[model_providers\.pool\] table/);
	assert.equal(codexRoute({ env: { CODEX_HOME: await codexHome(t, '[profiles.p]\nmodel_provider = "pool"\n') } }).kind, 'none');
	assert.equal(codexRoute({ env: { CODEX_HOME: await codexHome(t, 'model_provider = "openai"\n') } }).kind, 'none');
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
	if (process.platform !== 'win32') assert.equal((await import('node:fs')).statSync(path.join(prepared.codexHome, 'config.toml')).mode & 0o077, 0);
	// Without a route the private config is the permissions alone, as before.
	const plain = await new MinecraftAgentWorkspace({ root: path.join(root, 'plain'), templateRoot }).prepare({ sourceCodexHome: emptySignIn });
	assert.match(await readFile(path.join(plain.codexHome, 'config.toml'), 'utf8'), /^default_permissions = "minecraft"\n/);
});

test('a Codex run without a relay setting is refused unless --direct-sign-in, and the route taken is printed', async (t) => {
	// The adapter refuses before it makes the private home or starts Codex.
	const root = await mkdtemp(path.join(os.tmpdir(), 'decision-eval-route-adapter-'));
	t.after(() => rm(root, { recursive: true, force: true }));
	await assert.rejects(createCodexAdapter({ model: 'm', effort: 'low', root, transport: { on() {} } }).start(), /Codex run refused: no relay setting/);
	await assert.rejects(createCodexAdapter({ model: 'm', effort: 'low', root, transport: { on() {} }, route: { kind: 'none', reason: 'no Codex config' } }).start(), /no Codex config/);

	// run.mjs: the refusal comes before any case is read or any call made (the case path does not exist).
	const run = (home, extra = [], env = {}) => new Promise((resolve) => {
		const childEnv = { ...process.env, CODEX_HOME: home, ...env };
		delete childEnv.OPENAI_BASE_URL;
		execFile(process.execPath, [path.join(repositoryRoot, 'scripts', 'decision-eval', 'run.mjs'), '--provider', 'codex', '--model', 'm', '--cases', path.join(root, 'missing.json'), ...extra],
			{ env: childEnv, timeout: 60_000 }, (error, stdout, stderr) => resolve({ code: error?.code ?? 0, stderr }));
	});
	const none = await run(await codexHome(t, 'model = "m"\n'));
	assert.equal(none.code, 2);
	assert.match(none.stderr, /Codex run refused: no relay setting \(the Codex config names no model_provider and OPENAI_BASE_URL is unset\)/);
	assert.doesNotMatch(none.stderr, /Codex route:/);

	const direct = await run(await codexHome(t, 'model = "m"\n'), ['--direct-sign-in']);
	assert.match(direct.stderr, /Codex route: direct sign-in \(--direct-sign-in\)/);
	assert.doesNotMatch(direct.stderr, /refused/);

	const relay = await run(await codexHome(t, RELAY_CONFIG));
	assert.match(relay.stderr, /Codex route: relay "pool" at 127\.0\.0\.1:9\n/);
	assert.doesNotMatch(relay.stderr, /stand-in-token|refused/);
});
