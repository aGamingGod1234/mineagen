import assert from 'node:assert/strict';
import { mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';

import { codexRoutePlan } from '../src/decision-eval/codex-route.mjs';
import { createDynamicCoordinator, createMinecraftAgentWorkspace } from '../src/dynamic-main.mjs';

// An invented relay setting in the operator's Codex config, with a stand-in token that must never be printed.
const RELAY_CONFIG = 'model_provider = "pool"\n\n[model_providers.pool]\nbase_url = "http://127.0.0.1:9/v1"\nexperimental_bearer_token = "stand-in-token"\n';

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
	// No relay: a player (unset) plays on Codex's own sign-in; a runner (required) is refused; a direct launch is allowed and says so.
	assert.deepEqual([plan(undefined, none).refusal, plan(undefined, none).codexConfig, plan(undefined, none).line], [null, null, "codex route: Codex's own sign-in (no relay setting)"]);
	assert.match(plan('required', none).refusal, /^Codex launch refused: no relay setting \(no Codex config\)/);
	assert.equal(plan('direct', none).refusal, null);
	assert.match(plan('direct', none).line, /^codex route: direct sign-in \(MINEAGEN_CODEX_ROUTE=direct\)/);
	// A mistyped mode is refused rather than read as a player.
	assert.match(plan('requird', relay).refusal, /MINEAGEN_CODEX_ROUTE must be unset, "required" or "direct"/);
});

test("the game's Minecraft workspace writes the relay into its private Codex config, and a runner with no relay is refused", async (t) => {
	const root = await folder(t, 'coordinator-route-workspace-');
	const templateRoot = path.join(root, 'templates');
	await mkdir(path.join(templateRoot, '.codex', 'skills', 'minecraft-control'), { recursive: true });
	await writeFile(path.join(templateRoot, 'AGENTS.md'), '# agent\n');
	await writeFile(path.join(templateRoot, '.codex', 'skills', 'minecraft-control', 'SKILL.md'), '# skill\n');
	const emptySignIn = path.join(root, 'no-sign-in');
	await mkdir(emptySignIn);

	const lines = [];
	const relayed = createMinecraftAgentWorkspace({ root: path.join(root, 'relay'), templateRoot, codexEnvironment: { CODEX_HOME: await codexHome(t, RELAY_CONFIG) }, mode: 'required', log: (line) => lines.push(line) });
	const prepared = await relayed.prepare({ sourceCodexHome: emptySignIn });
	const config = await readFile(path.join(prepared.codexHome, 'config.toml'), 'utf8');
	assert.ok(config.startsWith('model_provider = "pool"\n'), 'the relay line opens the private config');
	assert.ok(config.endsWith('\n[model_providers.pool]\nbase_url = "http://127.0.0.1:9/v1"\nexperimental_bearer_token = "stand-in-token"\n'), 'the relay table closes it');
	assert.deepEqual(lines, ['[coordinator] codex route: relay "pool" at 127.0.0.1:9']);

	const noRelay = await codexHome(t, 'model = "m"\n');
	assert.throws(() => createMinecraftAgentWorkspace({ root: path.join(root, 'refused'), templateRoot, codexEnvironment: { CODEX_HOME: noRelay }, mode: 'required', log: () => {} }), /Codex launch refused: no relay setting/);
	// A player's game with no relay is unchanged: the permissions alone, as before.
	const player = createMinecraftAgentWorkspace({ root: path.join(root, 'player'), templateRoot, codexEnvironment: { CODEX_HOME: noRelay }, mode: undefined, log: () => {} });
	assert.match(await readFile(path.join((await player.prepare({ sourceCodexHome: emptySignIn })).codexHome, 'config.toml'), 'utf8'), /^default_permissions = "minecraft"\n/);
});

test('the coordinator refuses to start a runner game with no relay, and starts one that has it', async (t) => {
	const config = { codex: { launchProfile: { model: 'gpt-5.5', reasoningEffort: 'low', serviceTier: 'default', cwd: process.cwd() } }, bridge: { port: 25570, secret: 's'.repeat(32) }, minecraftAgentRoot: await folder(t, 'coordinator-route-agent-') };
	const make = async (codexConfig, mode) => createDynamicCoordinator(config, {
		env: { PATH: process.env.PATH ?? '', CODEX_HOME: await codexHome(t, codexConfig), MINEAGEN_CODEX_ROUTE: mode },
		memoryDirectory: null,
		codexTransportFactory: () => ({ on() {}, start: async () => {}, stop: async () => {}, request: async () => ({}), notify() {} }),
	});
	await assert.rejects(make('model = "m"\n', 'required'), /Codex launch refused: no relay setting/);
	assert.ok(await make(RELAY_CONFIG, 'required'));
	assert.ok(await make('model = "m"\n', 'direct'));
});
