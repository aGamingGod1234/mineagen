import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';

import { codexRoute, codexRoutePlan } from '../src/decision-eval/codex-route.mjs';
import { createDynamicCoordinator } from '../src/dynamic-main.mjs';
import { CodexService } from '../src/codex-service.mjs';
import { codexWorkspace, createMinecraftAgentWorkspace } from '../src/minecraft-agent-route.mjs';
import { codexRouteEnvironment, codexRouteRefusal } from '../../scripts/run-headless-provider-matrix.mjs';
import { prepareCodex } from '../../scripts/quality/run-ai-room.mjs';

// An invented relay setting in the operator's Codex config, with a stand-in token that must never be printed.
const RELAY_CONFIG = 'model_provider = "pool"\n\n[model_providers.pool]\nbase_url = "http://127.0.0.1:9/v1"\nexperimental_bearer_token = "stand-in-token"\n';
// The same relay naming its key through env_key, as a provider table usually does.
const ENV_KEY_CONFIG = 'model_provider = "pool"\n\n[model_providers.pool]\nbase_url = "http://127.0.0.1:9/v1"\nenv_key = "POOL_RELAY_KEY"\nwire_api = "responses"\n';

async function folder(t, prefix) {
	const dir = await mkdtemp(path.join(os.tmpdir(), prefix));
	t.after(() => rm(dir, { recursive: true, force: true }));
	return dir;
}
async function codexHome(t, config) {
	const home = await folder(t, 'coordinator-route-home-');
	if (config !== null) await writeFile(path.join(home, 'config.toml'), config);
	return home;
}
async function template(root) {
	const templateRoot = path.join(root, 'templates');
	await mkdir(path.join(templateRoot, '.codex', 'skills', 'minecraft-control'), { recursive: true });
	await writeFile(path.join(templateRoot, 'AGENTS.md'), '# agent\n');
	await writeFile(path.join(templateRoot, '.codex', 'skills', 'minecraft-control', 'SKILL.md'), '# skill\n');
	const emptySignIn = path.join(root, 'no-sign-in');
	await mkdir(emptySignIn);
	return { templateRoot, emptySignIn };
}

test('the route plan: players are never refused, our runners are refused with no relay, direct is said out loud', () => {
	const relay = { kind: 'relay', provider: 'pool', baseUrl: 'http://127.0.0.1:9/v1', config: { top: 'model_provider = "pool"\n', tables: '\n[model_providers.pool]\n' } };
	const none = { kind: 'none', reason: 'no Codex config' };
	const plan = (mode, route) => codexRoutePlan({ env: {}, mode, read: () => route });

	// A relay passes through whatever the mode.
	for (const mode of [undefined, '', 'required', 'direct', ' Required ']) {
		const relayed = plan(mode, relay);
		assert.equal(relayed.refusal, null);
		assert.equal(relayed.codexConfig, relay.config);
		assert.equal(relayed.line, 'codex route: relay "pool" at 127.0.0.1:9');
	}
	// No relay: a player (unset) plays on Codex's own sign-in and prints nothing, as before; a runner (required) is refused;
	// a direct launch is allowed and says so.
	assert.deepEqual([plan(undefined, none).refusal, plan(undefined, none).codexConfig, plan(undefined, none).line], [null, null, null]);
	assert.match(plan('required', none).refusal, /^Codex launch refused: no relay setting \(no Codex config\)/);
	assert.equal(plan('direct', none).refusal, null);
	assert.match(plan('direct', none).line, /^codex route: direct sign-in \(MINEAGEN_CODEX_ROUTE=direct\)/);
	// A relay setting the config names but this reader cannot carry is never dropped silently: a player gets one warning.
	const dropped = { kind: 'none', dropped: true, reason: 'the [model_providers.<name>] table takes its key from env_key, and that variable is not set' };
	assert.equal(plan(undefined, dropped).refusal, null);
	assert.equal(plan(undefined, dropped).line, 'codex route: warning: the relay setting cannot be carried (the [model_providers.<name>] table takes its key from env_key, and that variable is not set); Codex plays on its own sign-in, straight to the provider');
	assert.match(plan('direct', dropped).line, /^codex route: direct sign-in \(MINEAGEN_CODEX_ROUTE=direct\): the relay setting cannot be carried \(/);
	assert.match(plan('required', dropped).refusal, /^Codex launch refused: no relay setting \(the \[model_providers\.<name>\] table takes its key/);
	// What the reader marks as dropped: a named route it cannot carry, never a config that names none.
	const read = (config) => codexRoute({ env: { CODEX_HOME: '/codex-home' }, readFile: () => config });
	assert.equal(read('model = "m"\n').dropped, undefined);
	// A byte-order mark, as some editors write, is no reason to warn, and does not hide a relay.
	assert.deepEqual(read('\uFEFFmodel = "m"\n'), read('model = "m"\n'));
	assert.equal(read(`\uFEFF${RELAY_CONFIG}`).kind, 'relay');
	// The env_key value is never printed: a key pasted there by mistake can look just like a variable name.
	assert.match(read(ENV_KEY_CONFIG).reason, /env_key, and that variable is not set/);
	for (const secret of ['sk-pasted-secret', 'sk_live_51Hpasted', 'AKIAPASTEDSECRET0', 'pastedSecret123', 'PASTED_SECRET_KEY']) {
		const pasted = read(ENV_KEY_CONFIG.replace('"POOL_RELAY_KEY"', JSON.stringify(secret)));
		assert.equal(pasted.dropped, true, secret);
		assert.ok(!plan(undefined, pasted).line.includes(secret), secret);
	}
	assert.equal(codexRoute({ env: { CODEX_HOME: '/codex-home' }, readFile: () => { throw new Error('ENOENT'); } }).dropped, undefined);
	for (const config of [ENV_KEY_CONFIG, 'model_provider = "pool"\n', 'model_provider = "pool"\n[model_providers.pool]\nname = "p"\n', 'openai_base_url = "ftp://x"\n', 'model_provider = "pool"\nmodel_providers.pool.base_url = "http://127.0.0.1:9/v1"\n']) {
		assert.equal(read(config).dropped, true, config);
	}
	// A mistyped mode is refused rather than read as a player.
	assert.match(plan('requird', relay).refusal, /MINEAGEN_CODEX_ROUTE must be unset, "required" or "direct"/);
	// No config or environment value is printed: a key pasted into the wrong field can look like a name.
	for (const secret of ['sk-pasted-secret', 'pastedSecret123', 'PASTED_SECRET_KEY']) {
		assert.ok(!plan(secret, relay).refusal.includes(secret), `route ${secret}`);
		for (const config of [`model_provider = "${secret}"\n`, `model_provider = "${secret}"\nmodel_providers.${secret}.base_url = "http://h/v1"\n`, `model_provider = "${secret}"\n[model_providers.${secret}]\nname = "p"\n`]) {
			const route = read(config);
			assert.equal(route.dropped, true, config);
			assert.ok(!plan(undefined, route).line.includes(secret) && !plan('required', route).refusal.includes(secret), config);
		}
	}
});

test('a relay that names its key through env_key keeps it: the key goes into the private config as the token', () => {
	const route = (config, env) => codexRoute({ env: { CODEX_HOME: '/codex-home', ...env }, readFile: () => config });
	const carried = route(ENV_KEY_CONFIG, { POOL_RELAY_KEY: 'stand-in-key' });
	assert.equal(carried.kind, 'relay');
	assert.equal(carried.config.tables, '\n[model_providers.pool]\nbase_url = "http://127.0.0.1:9/v1"\nexperimental_bearer_token = "stand-in-key"\nwire_api = "responses"\n');
	// The key is never in what the route prints.
	assert.doesNotMatch(JSON.stringify({ ...carried, config: undefined }), /stand-in-key/);
	// A key that is not set is no relay: Codex would send no key and fail every call.
	const unset = route(ENV_KEY_CONFIG, {});
	assert.equal(unset.kind, 'none');
	assert.match(unset.reason, /env_key, and that variable is not set/);
	// A table that already writes its token keeps the token and drops env_key.
	const both = route(ENV_KEY_CONFIG.replace('wire_api', 'experimental_bearer_token = "written"\nwire_api'), {});
	assert.equal(both.kind, 'relay');
	assert.doesNotMatch(both.config.tables, /env_key/);
	assert.match(both.config.tables, /experimental_bearer_token = "written"/);
	// Header values taken from the environment cannot be carried: refused, with what to write instead.
	for (const headers of ['env_http_headers = { "X-Pool" = "POOL_HEADER" }\n', '[model_providers.pool.env_http_headers]\n"X-Pool" = "POOL_HEADER"\n']) {
		const refused = route(`${ENV_KEY_CONFIG}${headers}`, { POOL_RELAY_KEY: 'k', POOL_HEADER: 'h' });
		assert.equal(refused.kind, 'none', headers);
		assert.match(refused.reason, /env_http_headers.*write them in http_headers/);
	}
});

test("the game's Minecraft workspace writes the relay into its private Codex config, and a runner with no relay is refused", async (t) => {
	const root = await folder(t, 'coordinator-route-workspace-');
	const { templateRoot, emptySignIn } = await template(root);

	const lines = [];
	const relayed = createMinecraftAgentWorkspace({ root: path.join(root, 'relay'), templateRoot, environment: { CODEX_HOME: await codexHome(t, RELAY_CONFIG), MINEAGEN_CODEX_ROUTE: 'required' }, log: (line) => lines.push(line) });
	const prepared = await relayed.prepare({ sourceCodexHome: emptySignIn });
	const config = await readFile(path.join(prepared.codexHome, 'config.toml'), 'utf8');
	assert.ok(config.startsWith('model_provider = "pool"\n'), 'the relay line opens the private config');
	assert.ok(config.endsWith('\n[model_providers.pool]\nbase_url = "http://127.0.0.1:9/v1"\nexperimental_bearer_token = "stand-in-token"\n'), 'the relay table closes it');
	assert.deepEqual(lines, ['[coordinator] codex route: relay "pool" at 127.0.0.1:9']);

	// The env_key relay reads the key from the coordinator's whole environment, not the allowlisted one Codex starts with.
	const keyed = createMinecraftAgentWorkspace({ root: path.join(root, 'keyed'), templateRoot, environment: { CODEX_HOME: await codexHome(t, ENV_KEY_CONFIG), POOL_RELAY_KEY: 'stand-in-key', MINEAGEN_CODEX_ROUTE: 'required' }, log: () => {} });
	assert.match(await readFile(path.join((await keyed.prepare({ sourceCodexHome: emptySignIn })).codexHome, 'config.toml'), 'utf8'), /\nexperimental_bearer_token = "stand-in-key"\n/);

	const noRelay = await codexHome(t, 'model = "m"\n');
	// A runner with no relay: the Codex provider's view refuses every launch, while Claude's view of the same workspace prepares.
	const refusedLines = [];
	const refused = createMinecraftAgentWorkspace({ root: path.join(root, 'refused'), templateRoot, environment: { CODEX_HOME: noRelay, MINEAGEN_CODEX_ROUTE: 'required' }, log: (line) => refusedLines.push(line) });
	await assert.rejects(codexWorkspace(refused).prepare({ sourceCodexHome: emptySignIn }), (error) => /Codex launch refused: no relay setting/.test(error.message) && error.code === 'CODEX_ROUTE_REFUSED');
	assert.ok((await refused.prepare()).cwd, 'Claude agents still get their workspace');
	assert.match(refusedLines.join('\n'), /^\[coordinator\] Codex launch refused: no relay setting/);
	assert.equal(codexWorkspace(relayed), relayed, 'a workspace with a relay is the Codex view itself');
	// A player whose relay cannot be carried is told so, once.
	const warnedLines = [];
	createMinecraftAgentWorkspace({ root: path.join(root, 'warned'), templateRoot, environment: { CODEX_HOME: await codexHome(t, ENV_KEY_CONFIG) }, log: (line) => warnedLines.push(line) });
	assert.equal(warnedLines.length, 1);
	assert.match(warnedLines[0], /^\[coordinator\] codex route: warning: the relay setting cannot be carried \(.*env_key, and that variable is not set\); Codex plays on its own sign-in/);
	// A player's game with no relay is unchanged: no line, and the permissions alone, as before.
	const playerLines = [];
	const player = createMinecraftAgentWorkspace({ root: path.join(root, 'player'), templateRoot, environment: { CODEX_HOME: noRelay }, log: (line) => playerLines.push(line) });
	assert.match(await readFile(path.join((await player.prepare({ sourceCodexHome: emptySignIn })).codexHome, 'config.toml'), 'utf8'), /^default_permissions = "minecraft"\n/);
	assert.deepEqual(playerLines, []);
});

test('MINEAGEN_CODEX_ROUTE=required refuses Codex agents only: a Claude-only coordinator still starts, and Codex never launches', async (t) => {
	const config = { codex: { launchProfile: { model: 'gpt-5.5', reasoningEffort: 'low', serviceTier: 'default', cwd: process.cwd() } }, bridge: { port: 25570, secret: 's'.repeat(32) }, minecraftAgentRoot: await folder(t, 'coordinator-route-agent-') };
	const make = async (codexConfig, mode) => createDynamicCoordinator(config, {
		env: { PATH: process.env.PATH ?? '', CODEX_HOME: await codexHome(t, codexConfig), MINEAGEN_CODEX_ROUTE: mode },
		memoryDirectory: null,
		codexTransportFactory: () => ({ on() {}, start: async () => {}, stop: async () => {}, request: async () => ({}), notify() {} }),
	});
	// The coordinator starts with no relay and the mode set: a game that only runs Claude is never refused.
	assert.ok(await make('model = "m"\n', 'required'));
	assert.ok(await make(RELAY_CONFIG, 'required'));
	assert.ok(await make('model = "m"\n', 'direct'));
	// Its Codex provider gets the refusing view of the workspace.
	const main = await readFile(new URL('../src/dynamic-main.mjs', import.meta.url), 'utf8');
	assert.match(main.match(/new CodexService\([^\n]*\n[^\n]*/)?.[0] ?? '', /minecraftWorkspace: codexWorkspace\(minecraftWorkspace\)/);

	// A Codex agent on that view is refused before Codex starts: the app-server is never launched.
	const root = await folder(t, 'coordinator-route-codex-');
	const { templateRoot, emptySignIn } = await template(root);
	const workspace = createMinecraftAgentWorkspace({ root: path.join(root, 'w'), templateRoot, environment: { CODEX_HOME: await codexHome(t, 'model = "m"\n'), MINEAGEN_CODEX_ROUTE: 'required' }, log: () => {} });
	let launches = 0;
	const transport = { on() {}, setEnvironment() {}, start: async () => { launches += 1; }, stop: async () => {}, request: async () => ({}), notify() {} };
	const service = new CodexService({ cwd: root, environment: { CODEX_HOME: emptySignIn } }, { transport, minecraftWorkspace: codexWorkspace(workspace) });
	// The code makes the refusal terminal for the goal and stops the startup probe; losing it brings back endless retries.
	await assert.rejects(service.start(), { code: 'CODEX_ROUTE_REFUSED', message: /Codex launch refused: no relay setting/ });
	// Creating an agent on a game's transport (it sets the environment) is refused the same way.
	await assert.rejects(service.createAgent({ agentId: 'refused-live', model: 'm', reasoningEffort: 'high' }, { controlProtocol: 'native_tools' }), { code: 'CODEX_ROUTE_REFUSED', message: /Codex launch refused: no relay setting/ });
	assert.equal(launches, 0);
	// A transport with no environment to set starts without the workspace; creating the agent is then refused, with the code.
	const bare = { on() {}, start: async () => {}, stop: async () => {}, request: async (method) => (method === 'model/list' ? { data: [{ id: 'm', model: 'm', supportedReasoningEfforts: ['high'], serviceTiers: [] }] } : {}), notify() {} };
	const late = new CodexService({ cwd: root, environment: { CODEX_HOME: emptySignIn } }, { transport: bare, minecraftWorkspace: codexWorkspace(workspace) });
	await late.start();
	await assert.rejects(late.createAgent({ agentId: 'refused', model: 'm', reasoningEffort: 'high' }, { controlProtocol: 'native_tools' }), { code: 'CODEX_ROUTE_REFUSED', message: /Codex launch refused: no relay setting/ });
	await late.stop?.();
});

test('each launcher says what its Codex games accept', async (t) => {
	// The headless launcher: our Codex games need the relay unless the launch says otherwise; Claude games are untouched.
	assert.deepEqual(codexRouteEnvironment('codex', {}), { MINEAGEN_CODEX_ROUTE: 'required' });
	assert.deepEqual(codexRouteEnvironment('codex', { MINEAGEN_CODEX_ROUTE: 'direct' }), { MINEAGEN_CODEX_ROUTE: 'direct' });
	assert.deepEqual(codexRouteEnvironment('claude', { MINEAGEN_CODEX_ROUTE: 'direct' }), {});
	const matrix = await readFile(new URL('../../scripts/run-headless-provider-matrix.mjs', import.meta.url), 'utf8');
	assert.match(matrix, /\.\.\.codexRouteEnvironment\(scenario\.provider\) \};/, 'the coordinator environment takes the route');

	// A Codex game the coordinator would refuse ends at once: the launcher checks the route before the server starts,
	// instead of waiting minutes for a Codex provider that never becomes ready.
	const noRelay = await codexHome(t, 'model = "m"\n');
	assert.match(codexRouteRefusal('codex', { CODEX_HOME: noRelay }), /^Codex launch refused: no relay setting/);
	assert.equal(codexRouteRefusal('codex', { CODEX_HOME: noRelay, MINEAGEN_CODEX_ROUTE: 'direct' }), null);
	assert.equal(codexRouteRefusal('codex', { CODEX_HOME: await codexHome(t, RELAY_CONFIG) }), null);
	assert.equal(codexRouteRefusal('claude', { CODEX_HOME: noRelay }), null);
	const check = matrix.indexOf('const routeRefusal = codexRouteRefusal(scenario.provider);\n\t\t\t\tif (routeRefusal) throw new Error(routeRefusal);');
	assert.ok(check > 0 && check < matrix.indexOf('server = start('), 'the launcher refuses before the server starts');
	// The Windows launcher runs the same check through a small script, before its server starts.
	const checkScript = fileURLToPath(new URL('../../scripts/codex-route-check.mjs', import.meta.url));
	const runCheck = (env) => spawnSync(process.execPath, [checkScript], { env: { PATH: process.env.PATH, ...env }, encoding: 'utf8' });
	const refusedCheck = runCheck({ CODEX_HOME: noRelay });
	assert.equal(refusedCheck.status, 2);
	assert.match(refusedCheck.stdout, /^Codex launch refused: no relay setting/);
	const directCheck = runCheck({ CODEX_HOME: noRelay, MINEAGEN_CODEX_ROUTE: 'direct' });
	assert.deepEqual([directCheck.status, directCheck.stdout], [0, '']);

	// Its Windows twin sets the same, inside the Codex-only branch.
	// A Windows checkout may give the PowerShell file CRLF line endings.
	const ps1 = (await readFile(new URL('../../scripts/run-headless-provider-matrix.ps1', import.meta.url), 'utf8')).replaceAll('\r\n', '\n');
	const ps1Check = ps1.indexOf("$routeRefusal = & $Node (Join-Path $PSScriptRoot 'codex-route-check.mjs') | Out-String\n\t\tif ($LASTEXITCODE -ne 0) { throw $routeRefusal.Trim() }");
	assert.ok(ps1Check > 0 && ps1Check < ps1.indexOf('fabric-server-launch.jar'), 'the Windows launcher refuses before the server starts');
	assert.match(ps1.slice(ps1Check - 80, ps1Check), /if \(\[string\] \$Scenario\.provider -eq 'codex'\) \{\s*$/);
	assert.match(ps1, /if \(\[string\] \$Scenario\.provider -eq 'codex'\) \{\s*\$coordinatorEnvironment\.MINEAGEN_CODEX_ROUTE = if \(\[string\]::IsNullOrEmpty\(\$env:MINEAGEN_CODEX_ROUTE\)\) \{ 'required' \} else \{ \$env:MINEAGEN_CODEX_ROUTE \}\s*\}/);

	// AI rooms copy a chosen sign-in: direct, unless the launch already said.
	const dir = await folder(t, 'coordinator-route-room-');
	const auth = path.join(dir, 'auth.json');
	await writeFile(auth, '{"t":1}');
	for (const [given, expected] of [[undefined, 'direct'], ['required', 'required']]) {
		const env = { CODEX_AUTH_FILE: auth, PATH: '', ...(given ? { MINEAGEN_CODEX_ROUTE: given } : {}) };
		const codex = await prepareCodex(env, { exec: () => 'codex-cli 0.171.0' });
		assert.equal(env.MINEAGEN_CODEX_ROUTE, expected);
		await codex.cleanup();
	}
	// With no chosen sign-in the room plays on the operator's own Codex home: nothing is set.
	const own = { PATH: '' };
	await prepareCodex(own, { exec: () => 'codex-cli 0.171.0' });
	assert.equal(own.MINEAGEN_CODEX_ROUTE, undefined);
});

test('the checkpoint game script runs Codex games direct and leaves Claude games alone', { skip: process.platform === 'win32' && 'the game script runs in bash on Linux machines' }, async (t) => {
	const dir = await folder(t, 'coordinator-route-batch-');
	// Checkpoint batches copy a chosen sign-in too: their game script runs Codex games direct, and leaves Claude games alone.
	const batch = await readFile(new URL('../../scripts/quality/checkpoint-batch.mjs', import.meta.url), 'utf8');
	const branch = batch.match(/\nif \[ "\$provider" = claude \]; then\n[\s\S]*?\nfi\n/)?.[0];
	assert.ok(branch, 'the game script picks the provider in one if');
	await mkdir(path.join(dir, 'ck', 'claude-home'), { recursive: true });
	await writeFile(path.join(dir, 'ck', 'claude-home', 'auth.json'), '');
	const route = (provider, given) => execFileSync('bash', ['-c', `${branch.replaceAll('\\$', '$')}\nprintf %s "\${MINEAGEN_CODEX_ROUTE-unset}"`], { env: { PATH: process.env.PATH, HOME: dir, provider, model: 'm', effort: 'low', ...(given ? { MINEAGEN_CODEX_ROUTE: given } : {}) }, encoding: 'utf8' });
	assert.equal(route('codex'), 'direct');
	assert.equal(route('codex', 'required'), 'required');
	assert.equal(route('claude'), 'unset');
});
