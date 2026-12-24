import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import test from 'node:test';

import { AgentPlanner } from '../src/agent-planner.mjs';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { createDynamicCoordinator } from '../src/dynamic-main.mjs';
import { PlanningScheduler } from '../src/planning-scheduler.mjs';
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

for (const code of ['PROVIDER_START_TIMEOUT', 'PROVIDER_TIMEOUT', 'PROCESS_EXITED', 'SPAWN_FAILED']) {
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

test('a bot whose model does not exist still ends with the reason', async () => {
	for (const code of ['MODEL_UNAVAILABLE', 'UNSUPPORTED_MODEL', 'PROVIDER_NOT_AUTHENTICATED', 'INVALID_PROFILE']) {
		const world = await loadWorld({ code, failures: 1 });
		try { assert.deepEqual(world.sent('agent_error').map((error) => [error.agentId, error.code]), [['agent-busy', code], ['agent-rest', code]]); } finally { await world.stop(); }
	}
});
