// What a server's owner meets when they change the settings file (runtime/dynamic-agents.json).
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { FakeBridge, createDynamicCoordinator, eventually, realPlannerProvider, record } from './fixtures/dynamic-main-fixture.mjs';
import { SETTINGS_INVALID, SETTINGS_INVALID_EXIT_CODE, loadDynamicConfig, normalizeDynamicConfig } from '../src/dynamic-config.mjs';

const MAIN = fileURLToPath(new URL('../src/dynamic-main.mjs', import.meta.url));
const SHIPPED = readFileSync(new URL('../config/dynamic-agents.json', import.meta.url), 'utf8');
const shippedWith = (limits) => {
	const settings = JSON.parse(SHIPPED);
	return { ...settings, limits: { ...settings.limits, ...limits } };
};

async function withFile(text, run) {
	const directory = mkdtempSync(path.join(os.tmpdir(), 'owner-settings-'));
	try {
		const file = path.join(directory, 'dynamic-agents.json');
		writeFileSync(file, text);
		return await run(file);
	} finally {
		rmSync(directory, { recursive: true, force: true });
	}
}

test('an owner can lower the number of agents by changing that one number', () => {
	for (const agentCap of [1, 2, 4, 8, 15]) {
		const { limits } = normalizeDynamicConfig(shippedWith({ agentCap }));
		assert.equal(limits.agentCap, agentCap);
		assert.equal(limits.planningConcurrency, agentCap);
	}
	assert.equal(normalizeDynamicConfig(shippedWith({})).limits.planningConcurrency, 16);
	assert.throws(() => normalizeDynamicConfig(shippedWith({ agentCap: 17 })), /limits\.agentCap must not exceed 16/);
	assert.throws(() => normalizeDynamicConfig(shippedWith({ planningConcurrency: 17 })), /limits\.planningConcurrency must not exceed 16/);
});

// An update never changes an owner's file, and a refused one stops every agent. So never edit this fixture: add the next release's file beside it.
test('the settings file written by the six 0.3.0 test releases still loads', async () => {
	const file = fileURLToPath(new URL('./fixtures/settings-file-0.3.0-tests.json', import.meta.url));
	const { limits } = await loadDynamicConfig(file);
	assert.equal(limits.agentCap, 16);
	assert.equal(limits.planningConcurrency, 16);
});

test('a file saved with a byte order mark loads', async () => {
	await withFile(`\uFEFF${SHIPPED}`, async (file) => assert.equal((await loadDynamicConfig(file)).limits.agentCap, 16));
});

test('a refused file never puts its own text in the reason', async () => {
	for (const text of ['{"bridge": hunter2-hunter2}', '{"bridge": {"secret": "hunter2-hunter2",}}', '{"voice": {"secret": "hunter2-hunter2"']) {
		await withFile(text, (file) => assert.rejects(loadDynamicConfig(file), (error) => {
			assert.equal(error.code, SETTINGS_INVALID);
			assert.match(error.message, /^the file is not valid JSON/);
			assert.doesNotMatch(`${error.message}${error.stack}`, /hunter2/);
			return true;
		}));
	}
});

test('a mistake ends the coordinator with its own exit code and one line the mod can read', async () => {
	const cases = [
		[JSON.stringify(shippedWith({ agentcap: 4 })), "Unknown dynamic coordinator config key 'limits.agentcap'"],
		[JSON.stringify(shippedWith({ agentCap: 32 })), 'limits.agentCap must not exceed 16'],
		[SHIPPED.replace('"limits":', '"limits"'), 'the file is not valid JSON at line 7 column 12'],
	];
	for (const [text, reason] of cases) {
		await withFile(text, (file) => {
			const run = spawnSync(process.execPath, [MAIN, '--config', file], { encoding: 'utf8', timeout: 30_000 });
			assert.equal(run.status, SETTINGS_INVALID_EXIT_CODE, run.stderr);
			assert.equal(run.stderr.split('\n')[0], `[dynamic-coordinator] ${SETTINGS_INVALID}: ${reason} phase=startup`);
		});
	}
});

test('agents and waiting tasks above a lowered limit are still taken in and answered', async () => {
	const bridge = new FakeBridge();
	const coordinator = createDynamicCoordinator(
		{ ...shippedWith({ agentCap: 2, goalQueueCap: 1 }), bridge: { port: 25570, secret: 's'.repeat(32) } },
		{ bridge, codexService: realPlannerProvider(async () => ({ status: 'completed', toolCalls: 0 })) },
	);
	await coordinator.start();
	try {
		const names = ['agent-a', 'agent-b', 'agent-c', 'agent-d', 'agent-e'];
		bridge.emit('ready', { serverInstanceId: 'test', registry: names.slice(0, 4).map((name) => ({ ...record(name), queue: Array.from({ length: 32 }, (_, index) => `Task ${index}.`) })) });
		bridge.emit('agent_registered', { agentId: 'agent-e', payload: { record: record('agent-e') } });
		await eventually(() => bridge.sent.filter(({ type }) => type === 'agent_ready').length === names.length, 'all five agents ready');
		assert.deepEqual(bridge.sent.filter(({ type }) => type === 'agent_ready').map(({ agentId }) => agentId).sort(), names);
	} finally {
		await coordinator.stop();
	}
});
