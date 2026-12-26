import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import test from 'node:test';

import { AgentPlanner } from '../src/agent-planner.mjs';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { CodexStdioTransport } from '../src/codex-app-server.mjs';
import { CodexService } from '../src/codex-service.mjs';
import { createDynamicCoordinator } from '../src/dynamic-main.mjs';
import { PlanningScheduler } from '../src/planning-scheduler.mjs';
import { ProviderService } from '../src/provider-service.mjs';
import { FakeBridge, eventually, record } from './fixtures/dynamic-main-fixture.mjs';

/** A world with one bot at work and one at rest loads while the AI program fails to start `failures` times with `code`. */
async function loadWorld({ code, failures, provider: name = 'codex', cli }) {
	const bridge = new FakeBridge();
	const registry = new AgentRegistry();
	const provider = new EventEmitter();
	let attempts = 0, tick;
	Object.assign(provider, {
		catalog: { stale: false, refresh: async () => ({ models: [] }), assertSupported() {} },
		start: async () => {}, stop: async () => {}, getAgent: () => null, removeAgent: async () => true,
		reconcile: async (records) => {
			attempts += 1;
			const failed = attempts <= failures;
			return { valid: failed ? [] : records, catalog: { models: [] },
				invalid: failed ? records.map((profile) => ({ agentId: profile.agentId, profile, code, message: `${name} provider is temporarily unavailable (${code}).` })) : [] };
		},
	});
	const planner = new AgentPlanner({ registry, scheduler: new PlanningScheduler(), codexService: provider });
	const coordinator = createDynamicCoordinator(
		{ bridge: { port: 25570, secret: 's'.repeat(32) }, codex: {} },
		{ bridge, registry, planner, codexService: provider, ...(cli === undefined ? {} : { providerCliHealth: cli }),
			setStatusInterval: (callback) => { tick = callback; return { id: 'status' }; }, clearStatusInterval: () => {} },
	);
	await coordinator.start();
	const working = { ...record('agent-busy'), state: 'STARTING', goalRevision: 3, currentGoal: 'Mine stone.' };
	bridge.emit('ready', { connectionEpoch: 1, serverInstanceId: 'test', registry: [working, record('agent-rest')] });
	await eventually(() => attempts === 1);
	const settle = async () => { for (let index = 0; index < 30; index += 1) await new Promise((resolve) => setImmediate(resolve)); };
	await settle();
	return {
		registry, stop: () => coordinator.stop(), attempts: () => attempts,
		sent: (type) => bridge.sent.filter((message) => message.type === type).map(({ agentId, payload }) => ({ agentId, ...payload })),
		async tryAgain() { const before = attempts; tick(); await eventually(() => attempts > before); await settle(); },
	};
}

for (const code of ['PROVIDER_START_TIMEOUT', 'PROVIDER_TIMEOUT', 'PROCESS_EXITED', 'PROCESS_IO_ERROR', 'SPAWN_FAILED']) {
	test(`an AI program that fails to start as the world loads (${code}) does not end the bot's order`, async () => {
		const world = await loadWorld({ code, failures: 3 });
		try {
			await world.tryAgain();
			await world.tryAgain();
			assert.deepEqual(world.sent('agent_error'), [], 'Minecraft ends the order at the first agent_error');
			assert.deepEqual(world.sent('agent_ready'), []);
			assert.deepEqual(world.sent('agent_notice'), [{ agentId: 'agent-busy', severity: 'warning', code: 'PROVIDER_BLOCKED',
				message: "Codex hasn't started yet. I'll keep trying and carry on by myself once it has." }], 'told once in three tries, and only of the bot with an order');
			await world.tryAgain();
			assert.deepEqual(world.sent('agent_ready').map(({ agentId, goalRevision }) => [agentId, goalRevision]), [['agent-busy', 3], ['agent-rest', 0]]);
			assert.equal(world.registry.get('agent-busy').currentGoal, 'Mine stone.');
		} finally { await world.stop(); }
	});
}

/** A Codex that dies at the first line written to it. `events` is the order in which its two signs of death arrive. */
class DyingCodex extends EventEmitter {
	pid = 12345; killed = false; exitCode = null; signalCode = null;
	stdout = new EventEmitter(); stderr = new EventEmitter(); stdin = new EventEmitter();
	constructor(events) {
		super();
		const signs = {
			pipe: () => this.stdin.emit('error', Object.assign(new Error('write EPIPE'), { code: 'EPIPE' })),
			exit: () => { this.exitCode = 3; this.emit('exit', 3, null); },
		};
		this.stdin.write = () => { queueMicrotask(() => { for (const event of events) signs[event](); }); return true; };
		this.stdin.end = () => {};
	}
	kill() { this.killed = true; return true; }
}

test('a Codex that dies at once keeps the order, whether its exit or its broken pipe is noticed first', async () => {
	const seen = {};
	for (const [events, code] of [[['exit', 'pipe'], 'PROCESS_EXITED'], [['pipe', 'exit'], 'PROCESS_IO_ERROR']]) {
		const losses = [];
		const codex = new CodexService({ cwd: '.', launchProfile: { agentId: 'coordinator', provider: 'codex', model: 'gpt-5.6-sol', reasoningEffort: 'high', serviceTier: 'priority' }, environment: {} }, {
			transportFactory: (config) => {
				const transport = new CodexStdioTransport(config, { usageMirror: null, launch: { platform: 'linux' }, stopTimeoutMs: 1, spawn: () => new DyingCodex(events) });
				transport.on('exit', (error) => losses.push(error.code));
				return transport;
			},
		});
		const bridge = new FakeBridge(), registry = new AgentRegistry();
		const providers = new ProviderService({ codex });
		const planner = new AgentPlanner({ registry, scheduler: new PlanningScheduler(), codexService: providers });
		const coordinator = createDynamicCoordinator({ bridge: { port: 25570, secret: 's'.repeat(32) }, codex: {} },
			{ bridge, registry, planner, codexService: providers, setStatusInterval: () => ({ id: 'status' }), clearStatusInterval: () => {} });
		await coordinator.start();
		try {
			bridge.emit('ready', { connectionEpoch: 1, serverInstanceId: 'test', registry: [{ ...record('agent-busy'), state: 'STARTING', goalRevision: 3, currentGoal: 'Mine stone.' }] });
			await eventually(() => bridge.sent.some(({ type }) => type === 'agent_notice' || type === 'agent_error'));
			assert.equal(losses[0], code, 'the order of the two signs is the one under test');
			seen[code] = bridge.sent.filter(({ type }) => /^agent_/.test(type)).map(({ type, agentId, payload }) => ({ type, agentId, ...payload }));
		} finally { await coordinator.stop(); }
	}
	assert.deepEqual(seen.PROCESS_IO_ERROR, seen.PROCESS_EXITED);
	assert.deepEqual(seen.PROCESS_EXITED, [{ type: 'agent_notice', agentId: 'agent-busy', severity: 'warning', code: 'PROVIDER_BLOCKED',
		message: "Codex hasn't started yet. I'll keep trying and carry on by myself once it has." }]);
});

test('a bot whose model does not exist still ends with the reason', async () => {
	for (const code of ['MODEL_UNAVAILABLE', 'UNSUPPORTED_MODEL', 'PROVIDER_NOT_AUTHENTICATED', 'INVALID_PROFILE']) {
		const world = await loadWorld({ code, failures: 1 });
		try { assert.deepEqual(world.sent('agent_error').map((error) => [error.agentId, error.code]), [['agent-busy', code], ['agent-rest', code]]); } finally { await world.stop(); }
	}
});
