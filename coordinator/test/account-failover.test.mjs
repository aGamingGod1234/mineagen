import assert from 'node:assert/strict';
import path from 'node:path';
import test from 'node:test';

import { AgentRegistry, DynamicAgentState } from '../src/agent-registry.mjs';
import { CodexService, failoverCodexHomes } from '../src/codex-service.mjs';
import { FakeSharedTransport } from './fixtures/codex-service-fixture.mjs';
import { FakePlanner, FakeProvider, eventually, factToWireObservation, start } from './fixtures/dynamic-main-fixture.mjs';

// Placeholder sign-in homes: two accounts, A first and B as the failover.
const HOME_A = 'C:\\sign-ins\\a';
const HOME_B = 'C:\\sign-ins\\b';

function profile(agentId) {
	return { agentId, model: 'gpt-5.6-sol', reasoningEffort: 'high', serviceTier: 'fast' };
}

function twoSignInService({ environment = { CODEX_HOME: HOME_A } } = {}) {
	const transport = new FakeSharedTransport();
	transport.setEnvironment = () => {};
	const sources = [];
	const minecraftWorkspace = {
		async prepare({ sourceCodexHome }) {
			sources.push(sourceCodexHome);
			return { cwd: 'C:\\isolated\\minecraft', codexHome: 'C:\\isolated\\minecraft\\.codex-home', selectedCapabilityRoots: [] };
		},
	};
	const service = new CodexService({ cwd: 'C:\\workspace', environment }, { transport, minecraftWorkspace, failoverCodexHomes: [HOME_B] });
	return { service, transport, sources };
}

test('the failover homes setting lists extra sign-ins in order, separated like PATH', () => {
	assert.deepEqual(failoverCodexHomes({}), []);
	assert.deepEqual(failoverCodexHomes({ MINEAGEN_CODEX_FAILOVER_HOMES: ['/b', ' /c ', ''].join(path.delimiter) }), ['/b', '/c']);
});

test('a used-up allowance on sign-in A moves the provider to sign-in B: sessions end, the app-server restarts on B', async () => {
	const { service, transport, sources } = twoSignInService();
	const agent = await service.createAgent(profile('agent-a'), { controlProtocol: 'native_tools' });
	await agent.setGoalRevision(1);
	assert.equal(sources.at(-1), HOME_A);
	const now = 1_000_000;

	const result = service.failover({ agentId: 'agent-a', code: 'RATE_LIMITED', retryAtEpochMs: now + 3_600_000, now });
	assert.deepEqual({ switched: result.switched, from: result.from, to: result.to, sources: result.sources }, { switched: true, from: 1, to: 2, sources: 2 });
	await eventually(() => transport.calls.some((call) => call.method === '$stop'));
	await assert.rejects(agent.act('event: continue', { goalRevision: 1, executeTool: async () => ({}) }), (error) => error.code === 'SESSION_INVALIDATED');

	await service.createAgent(profile('agent-a'), { controlProtocol: 'native_tools' });
	assert.deepEqual(sources.slice(-2), [HOME_B, HOME_B], 'the restarted app-server and the new session both copy sign-in B');
	assert.equal(transport.calls.filter((call) => call.method === '$start').length, 2);
	await service.stop();
});

test('two bots failing on the same sign-in switch once, never back and forth', async () => {
	const { service } = twoSignInService();
	await service.createAgent(profile('agent-a'), { controlProtocol: 'native_tools' });
	await service.createAgent(profile('agent-b'), { controlProtocol: 'native_tools' });
	const now = 1_000_000;
	const first = service.failover({ agentId: 'agent-a', code: 'RATE_LIMITED', retryAtEpochMs: now + 60_000, now });
	const second = service.failover({ agentId: 'agent-b', code: 'RATE_LIMITED', retryAtEpochMs: now + 60_000, now });
	assert.equal(first.switched, true);
	assert.deepEqual({ switched: second.switched, alreadySwitched: second.alreadySwitched, to: second.to }, { switched: false, alreadySwitched: true, to: 2 });
	await service.stop();
});

test('with every sign-in blocked nothing switches and the wait runs to the earliest reset; after it the first sign-in is used again', async () => {
	const { service, sources } = twoSignInService();
	await service.createAgent(profile('agent-a'), { controlProtocol: 'native_tools' });
	const now = 1_000_000;
	assert.equal(service.failover({ agentId: 'agent-a', code: 'RATE_LIMITED', retryAtEpochMs: now + 300_000, now }).switched, true);
	await service.createAgent(profile('agent-a'), { controlProtocol: 'native_tools' });

	const bothDown = service.failover({ agentId: 'agent-a', code: 'PROVIDER_NOT_AUTHENTICATED', retryAtEpochMs: now + 120_000, now: now + 1_000 });
	assert.equal(bothDown.switched, false);
	assert.equal(bothDown.alreadySwitched, false);
	assert.equal(bothDown.retryAtEpochMs, now + 120_000, 'sign-in B probes first: it is worth trying before A resets');

	const afterReset = service.failover({ agentId: 'agent-a', code: 'RATE_LIMITED', retryAtEpochMs: now + 900_000, now: now + 300_001 });
	assert.deepEqual({ switched: afterReset.switched, from: afterReset.from, to: afterReset.to }, { switched: true, from: 2, to: 1 });
	await service.createAgent(profile('agent-a'), { controlProtocol: 'native_tools' });
	assert.equal(sources.at(-1), HOME_A);
	await service.stop();
});

test('one sign-in, an API key, or an ordinary failure never switches', async () => {
	const single = new CodexService({ cwd: 'C:\\workspace', environment: { CODEX_HOME: HOME_A } }, { transport: new FakeSharedTransport(), minecraftWorkspace: { prepare: async () => ({ cwd: 'C:\\m', selectedCapabilityRoots: [] }) } });
	assert.equal(single.failover({ code: 'RATE_LIMITED', now: 1 }).switched, false);
	const keyed = twoSignInService({ environment: { CODEX_HOME: HOME_A, OPENAI_API_KEY: 'placeholder-key' } }).service;
	assert.equal(keyed.failover({ code: 'RATE_LIMITED', now: 1 }).switched, false);
	const { service } = twoSignInService();
	assert.equal(service.failover({ code: 'TURN_FAILED', now: 1 }).switched, false);
	await Promise.all([single.stop(), keyed.stop(), service.stop()]);
});

async function blockedTurnRun(code, failover) {
	const registry = new AgentRegistry();
	const planner = new FakePlanner(registry);
	let nowMs = Date.now();
	let nextTimerId = 0;
	const pending = new Map();
	const goalSchedule = (callback, delay) => {
		const id = ++nextTimerId;
		pending.set(id, { id, callback, due: nowMs + Math.max(0, delay) });
		return id;
	};
	const cancelGoalSchedule = (id) => { pending.delete(id); };
	const advance = async (ms) => {
		const target = nowMs + ms;
		while (true) {
			let earliest = null;
			for (const entry of pending.values()) {
				if (entry.due <= target && (earliest === null || entry.due < earliest.due || (entry.due === earliest.due && entry.id < earliest.id))) earliest = entry;
			}
			if (earliest === null) break;
			pending.delete(earliest.id);
			nowMs = earliest.due;
			await earliest.callback();
		}
		nowMs = target;
	};
	planner.requestNativeTurn = async (request) => {
		planner.requests.push(request);
		if (planner.requests.length === 1) throw Object.assign(new Error('provider refused the turn'), { code });
		return { status: 'completed', toolCalls: 0 };
	};
	const traces = [];
	const codexService = new FakeProvider();
	if (failover !== undefined) codexService.failover = failover;
	const run = await start({ registry, planner, codexService, epochNow: () => nowMs, goalClock: () => nowMs, goalSchedule, cancelGoalSchedule,
		traceWriter: { write: (event, fields) => { traces.push({ event, ...fields }); } },
		config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
	const failedAt = Date.now();
	run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Collect wood.' } });
	run.bridge.emit('observation', { agentId: 'agent-a', payload: factToWireObservation({ player: { x: 0, y: 64, z: 0, health: 20 } }, 1, 1, false, 1) });
	await eventually(() => traces.some((trace) => trace.event === 'native_turn_failed'));
	const sentAtFailure = run.bridge.sent.length;
	const retries = () => run.bridge.sent.slice(sentAtFailure).filter((message) => message.type === 'request_observation').length;
	return { run, planner, registry, traces, failedAt, retries, advance };
}

test('a blocked sign-in with a second one configured restarts the same goal within seconds on the second sign-in', async () => {
	for (const code of ['RATE_LIMITED', 'PROVIDER_NOT_AUTHENTICATED']) {
		const { service, sources } = twoSignInService();
		await service.createAgent(profile('agent-a'), { controlProtocol: 'native_tools' });
		const calls = [];
		const run = await blockedTurnRun(code, (provider, details) => { calls.push({ provider, ...details }); return service.failover(details); });
		try {
			assert.equal(calls.length, 1);
			assert.equal(calls[0].provider, 'codex');
			const trace = run.traces.find((entry) => entry.event === 'provider_blocked');
			assert.deepEqual({ switchedFrom: trace.switchedFrom, switchedTo: trace.switchedTo, signIns: trace.signIns }, { switchedFrom: 1, switchedTo: 2, signIns: 2 });
			assert.ok(trace.nextProbeAtEpochMs - run.failedAt < 5_000, `${code} restarts within seconds, not at the blocked account's probe`);
			// The recovery lease asks Minecraft for a fresh observation; that request is the restart.
			await run.advance(3_500);
			await eventually(() => run.retries() >= 1, 4_000);
			run.run.bridge.emit('observation', { agentId: 'agent-a', payload: factToWireObservation({ player: { x: 0, y: 64, z: 0, health: 20 } }, 1, 2, false, 1) });
			await eventually(() => run.planner.requests.length >= 2, 4_000);
			assert.equal(run.planner.requests[1].goalRevision, run.planner.requests[0].goalRevision, 'the same goal revision restarts');
			assert.notEqual(run.registry.get('agent-a').state, DynamicAgentState.ERROR);
			const account = run.run.coordinator.usageRoster().accounts.find((row) => row.provider === 'codex');
			assert.notEqual(account?.warning, 'red', 'the switched-away account\'s block does not paint the new sign-in red');
			await service.createAgent(profile('agent-a'), { controlProtocol: 'native_tools' });
			assert.equal(sources.at(-1), HOME_B);
		} finally {
			await run.run.coordinator.stop();
			await service.stop();
		}
	}
});

test('with every sign-in blocked the goal waits for the earliest reset and is not retried within seconds', async () => {
	const bothDownUntil = Date.now() + 300_000;
	const run = await blockedTurnRun('RATE_LIMITED', () => ({ switched: false, alreadySwitched: false, sources: 2, retryAtEpochMs: bothDownUntil }));
	try {
		const trace = run.traces.find((entry) => entry.event === 'provider_blocked');
		assert.equal(trace.nextProbeAtEpochMs, bothDownUntil);
		await run.advance(3_500);
		assert.equal(run.retries(), 0);
		assert.equal(run.planner.requests.length, 1);
	} finally { await run.run.coordinator.stop(); }
});
