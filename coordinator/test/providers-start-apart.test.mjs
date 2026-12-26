import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import test from 'node:test';

import { AgentPlanner } from '../src/agent-planner.mjs';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { createDynamicCoordinator } from '../src/dynamic-main.mjs';
import { PlanningScheduler } from '../src/planning-scheduler.mjs';
import { createBridgeAuthenticationProof, MultiplexedServerBridge } from '../src/protocol-v2.mjs';
import { ProviderService } from '../src/provider-service.mjs';
import { FakeBridge, eventually, record } from './fixtures/dynamic-main-fixture.mjs';

const MODELS = { codex: 'gpt-5.6-sol', claude: 'claude-opus-5-5' };
const OTHER = { codex: 'claude', claude: 'codex' };

/** An AI program that answers each roster only when the test says so. */
class HeldProvider {
	rosters = [];
	created = [];
	removed = [];
	constructor(provider) {
		this.provider = provider;
		const model = { provider, id: MODELS[provider], model: MODELS[provider], displayName: MODELS[provider], reasoningEfforts: ['high'], serviceTiers: provider === 'codex' ? ['priority'] : [] };
		this.catalog = { stale: false, assertSupported() {}, refresh: async () => { await this.listed; return { refreshedAtEpochMs: 1, source: 'live', models: [model] }; } };
	}
	async start() {}
	async stop() { this.close(); }
	close() { this.closed = true; for (const { fail } of this.rosters) fail(new Error('stopped')); }
	getAgent() { return null; }
	async createAgent(profile) { this.created.push(profile.agentId); return { agentId: profile.agentId, provider: this.provider }; }
	async replaceAgent(profile) { return this.createAgent(profile); }
	async removeAgent(agentId) { this.removed.push(agentId); return true; }
	reconcile(records) {
		if (this.closed) return Promise.reject(new Error('stopped'));
		return new Promise((resolve, reject) => {
			this.rosters.push({ records, answer: (invalid = []) => resolve({ valid: records.filter(({ agentId }) => !invalid.some((entry) => entry.agentId === agentId)), invalid, removed: [], catalog: { models: [] } }), fail: reject });
		});
	}
}

const bot = (provider, name = provider) => ({ ...record(`agent-${name}`), provider, model: MODELS[provider] });
const settle = async () => { for (let turn = 0; turn < 60; turn += 1) await new Promise((resolve) => setImmediate(resolve)); };

async function world(roster, { unlisted = null, server = null } = {}) {
	const bridge = server?.bridge ?? new FakeBridge();
	const sent = server?.writes ?? bridge.sent;
	const registry = new AgentRegistry();
	const services = { codex: new HeldProvider('codex'), claude: new HeldProvider('claude') };
	const list = Promise.withResolvers();
	if (unlisted !== null) services[unlisted].listed = list.promise;
	const codexService = new ProviderService(services);
	const planner = new AgentPlanner({ registry, scheduler: new PlanningScheduler(), codexService });
	let tick;
	const coordinator = createDynamicCoordinator({ bridge: { port: 25570, secret: 's'.repeat(32) }, codex: {} }, {
		bridge, registry, planner, codexService, providerCliHealth: null, memoryDirectory: null,
		setStatusInterval: (callback) => { tick = callback; return { id: 'status' }; }, clearStatusInterval: () => {},
	});
	let reconciled = 0;
	const errors = [];
	coordinator.on('runtimeError', (error) => errors.push(error));
	coordinator.on('reconciled', () => { reconciled += 1; });
	coordinator.on('error', () => {});
	await coordinator.start();
	const connect = async (connectionEpoch, agents = roster) => {
		if (server) server.connect(agents);
		else bridge.emit('ready', { connectionEpoch, serverInstanceId: 'test', registry: agents });
		await settle();
	};
	await connect(1);
	return {
		list: list.resolve, bridge, registry, services, codexService, connect, tick: () => tick(), stop: async () => {
			list.resolve();
			for (const service of Object.values(services)) service.close();
			await coordinator.stop();
		}, reconciled: () => reconciled,
		errors,
		ready: (epoch) => sent.filter((message) => message.type === 'agent_ready' && (epoch === undefined || message.connectionEpoch === epoch)).map(({ agentId }) => agentId),
		sent: (type) => sent.filter((message) => message.type === type),
	};
}

/** The bridge forgets a removed ID as soon as Minecraft sends the message, before coordinator cleanup runs. */
function minecraft() {
	const writes = [], socket = new EventEmitter();
	socket.write = (data) => { writes.push(JSON.parse(data)); return true; };
	socket.destroy = () => socket.emit('close');
	const secret = 's'.repeat(32), serverInstanceId = 'test';
	const bridge = new MultiplexedServerBridge({ port: 25570, secret }, { socketFactory: () => socket });
	let serial = 0;
	const send = (type, agentId, payload) => socket.emit('data', JSON.stringify({
		protocolVersion: 2, messageId: `test-${++serial}`, serverInstanceId, type, agentId, payload,
	}) + '\n');
	return { bridge, writes, send, connect(registry) {
		socket.emit('connect');
		const challenge = writes.at(-1), clientNonce = challenge.payload.clientNonce;
		const serverNonce = Buffer.alloc(32, 7).toString('base64url');
		send('auth_response', 'server', { replyTo: challenge.messageId, clientNonce, serverNonce,
			proof: createBridgeAuthenticationProof(secret, 'server', { clientNonce, serverNonce, serverInstanceId }) });
		send('hello_ack', 'server', { replyTo: writes.at(-1).messageId, authenticated: true, registry });
		assert.equal(bridge.ready, true);
	} };
}

const starting = (provider, name) => ({ ...bot(provider, name), schemaVersion: 1, skinVariant: 'teal',
	state: 'STARTING', goalRevision: 1, currentGoal: 'Mine stone.', createdAtEpochMs: 1, updatedAtEpochMs: 1 });

for (const refusal of [null, 'MODEL_UNAVAILABLE', 'PROVIDER_START_TIMEOUT']) {
	test(`a bot removed before the first provider answers (${refusal ?? 'accepted'}) cannot block the next provider`, async () => {
		const server = minecraft();
		const game = await world([starting('claude'), starting('codex')], { server });
		try {
			server.send('agent_removed', 'agent-claude', { goalRevision: 1 });
			assert.deepEqual(server.bridge.knownAgentIds, ['agent-codex']);
			game.services.claude.rosters[0].answer(refusal ? [{ agentId: 'agent-claude', code: refusal }] : []);
			await eventually(() => !game.registry.has('agent-claude'), 'cleanup while Codex is still waiting');
			game.services.codex.rosters[0].answer();
			await eventually(() => game.reconciled() || game.errors.length, 'the final roster check');
			assert.deepEqual(game.ready(), ['agent-codex']);
			assert.deepEqual(game.services.claude.removed, ['agent-claude']);
			assert.deepEqual(game.sent('agent_error'), []);
			assert.deepEqual(game.sent('agent_notice'), []);
			assert.deepEqual(game.errors, []);
			assert.equal(game.reconciled(), 1);
		} finally { await game.stop(); }
	});
}

test('a bot removed before the last provider answers cannot block another bot of the same provider', async () => {
	const server = minecraft();
	const game = await world([starting('claude'), starting('codex'), starting('codex', 'other')], { server });
	try {
		game.services.claude.rosters[0].answer();
		await eventually(() => game.ready().length === 1);
		server.send('agent_removed', 'agent-codex', { goalRevision: 1 });
		game.services.codex.rosters[0].answer();
		await eventually(() => !game.registry.has('agent-codex') && !server.bridge.inboundQueued, 'completed removal');
		assert.deepEqual(game.ready(), ['agent-claude', 'agent-other']);
		assert.deepEqual(game.errors, []);
		assert.equal(game.registry.has('agent-codex'), false);
		assert.equal(game.sent('coordinator_status').at(-1).payload.reconciled, true);
	} finally { await game.stop(); }
});

test('reusing a removed ID during startup readies only the new registration', async () => {
	const server = minecraft();
	const game = await world([starting('claude'), starting('codex')], { server });
	try {
		server.send('agent_removed', 'agent-claude', { goalRevision: 1 });
		server.send('agent_registered', 'agent-claude', { ...starting('claude'), goalRevision: 2 });
		game.services.claude.rosters[0].answer();
		await eventually(() => game.ready().length && !server.bridge.inboundQueued, 'the replacement bot ready');
		assert.deepEqual(game.sent('agent_ready').map(({ payload }) => payload), [{ goalRevision: 2, reconciled: false }]);
		assert.equal(game.registry.get('agent-claude')?.goalRevision, 2);
		game.services.codex.rosters[0].answer();
		await eventually(() => game.reconciled() || game.errors.length, 'the final roster check');
		assert.deepEqual(game.ready(), ['agent-claude', 'agent-codex']);
		assert.deepEqual(game.errors, []);
	} finally { await game.stop(); }
});

test('an unknown ID error without a removal on this connection still fails the roster check', async () => {
	const game = await world([bot('claude'), bot('codex')]);
	try {
		game.bridge.emit('agent_removed', { connectionEpoch: 2, agentId: 'agent-claude', payload: { goalRevision: 0 } });
		const error = Object.assign(new Error('unexpected roster mismatch'), { code: 'UNKNOWN_AGENT' });
		const send = game.bridge.send.bind(game.bridge);
		game.bridge.send = (type, agentId, ...args) => {
			if (type === 'agent_ready' && agentId === 'agent-claude') throw error;
			return send(type, agentId, ...args);
		};
		game.services.claude.rosters[0].answer();
		await settle();
		game.services.codex.rosters[0].answer();
		await eventually(() => game.errors.length || game.reconciled());
		assert.deepEqual(game.errors, [error]);
		assert.equal(game.reconciled(), 0);
		assert.equal(game.registry.has('agent-claude'), true);
	} finally { await game.stop(); }
});

for (const [slow, quick] of Object.entries(OTHER)) {
	test(`${quick} bots play while ${slow} has not answered, and each bot is told once`, async () => {
		const game = await world([bot(slow, 's1'), bot(slow, 's2'), bot(quick, 'q1'), bot(quick, 'q2')]);
		try {
			game.services[quick].rosters[0].answer();
			await eventually(() => game.ready().length === 2, 'the quick bots ready');
			assert.deepEqual(game.ready(), ['agent-q1', 'agent-q2']);
			assert.equal(game.reconciled(), 0, 'the whole roster is not reconciled yet');
			const catalogs = () => game.sent('catalog_snapshot').map(({ payload }) => payload);
			const early = catalogs().at(-1);
			assert.equal(early.partial, true, 'half a catalog says so');
			assert.equal('providers' in early, false);
			assert.deepEqual(early.models.map(({ provider }) => provider), [quick]);
			game.services[slow].rosters[0].answer();
			await eventually(() => game.reconciled() === 1);
			await settle();
			assert.deepEqual(game.ready(), ['agent-q1', 'agent-q2', 'agent-s1', 'agent-s2']);
			const whole = catalogs().at(-1);
			assert.equal(whole.partial, undefined);
			assert.deepEqual(whole.models.map(({ provider }) => provider).sort(), ['claude', 'codex']);
		} finally { await game.stop(); }
	});

	test(`a reconnect while ${slow} is slow cancels both halves and starts them again`, async () => {
		const roster = [bot(slow), bot(quick)];
		const game = await world(roster);
		try {
			game.services[quick].rosters[0].answer();
			await eventually(() => game.ready(1).length === 1, 'the quick bot ready');
			assert.deepEqual(game.ready(1), [`agent-${quick}`]);
			game.bridge.emit('disconnected', { connectionEpoch: 1 });
			await game.connect(2);
			await eventually(() => game.services[quick].rosters.length === 2);
			game.services[slow].rosters[0].answer();
			await settle();
			assert.deepEqual(game.ready(), [`agent-${quick}`], 'the old roster answers for nobody');
			for (const provider of [quick, slow]) game.services[provider].rosters.at(-1).answer();
			await eventually(() => game.reconciled() === 1);
			await settle();
			assert.deepEqual(game.ready(1), [`agent-${quick}`]);
			assert.deepEqual(game.ready(2).sort(), ['agent-claude', 'agent-codex']);
		} finally { await game.stop(); }
	});

	test(`a ${quick} answer that belongs to the link before the reconnect readies nobody`, async () => {
		const game = await world([bot(slow), bot(quick)]);
		try {
			game.bridge.emit('disconnected', { connectionEpoch: 1 });
			await game.connect(2);
			game.services[quick].rosters[0].answer();
			await settle();
			assert.deepEqual(game.ready(), []);
		} finally { await game.stop(); }
	});
}

test('a link dropped before the slow provider listed its models leaves no error that would end the coordinator', async () => {
	const unhandled = [];
	const listener = (error) => unhandled.push(error.code);
	process.prependListener('unhandledRejection', listener);
	const game = await world([bot('codex'), bot('claude')], { unlisted: 'codex' });
	try {
		game.bridge.emit('disconnected', { connectionEpoch: 1 });
		await game.connect(2);
		for (const provider of ['codex', 'claude']) game.services[provider].rosters[0].answer();
		await settle();
		assert.deepEqual(unhandled, []);
	} finally {
		await game.stop();
		process.removeListener('unhandledRejection', listener);
	}
});

test('a provider that fails beside a slow one is reported once, as before, and does not hold the healthy one', async () => {
	const game = await world([bot('codex'), bot('claude')]);
	try {
		game.services.claude.rosters[0].answer();
		await settle();
		game.services.codex.rosters[0].fail(Object.assign(new Error('no such model'), { code: 'MODEL_UNAVAILABLE' }));
		await eventually(() => game.reconciled() === 1);
		await settle();
		assert.deepEqual(game.ready(), ['agent-claude']);
		assert.deepEqual(game.sent('agent_error').map(({ agentId, payload }) => [agentId, payload.code]), [['agent-codex', 'MODEL_UNAVAILABLE']]);
	} finally { await game.stop(); }
});

test('while one provider is started again the ready bots of the other keep taking orders', async () => {
	const game = await world([bot('codex'), bot('claude')]);
	try {
		game.services.claude.rosters[0].answer();
		game.services.codex.rosters[0].fail(Object.assign(new Error('late'), { code: 'PROVIDER_START_TIMEOUT' }));
		await eventually(() => game.reconciled() === 1);
		await settle();
		game.codexService.emit('providerRestored', { provider: 'codex' });
		await eventually(() => game.services.codex.rosters.length === 2);
		game.services.claude.rosters[1].answer();
		await settle();
		game.bridge.emit('agent_removed', { agentId: 'agent-claude', connectionEpoch: 1, payload: { goalRevision: 0, reason: 'left' } });
		await eventually(() => game.registry.get('agent-claude') === null);
		assert.equal(game.reconciled(), 1, 'codex is still starting');
		assert.deepEqual(game.ready(), ['agent-claude'], 'no second agent_ready');
	} finally { await game.stop(); }
});

test('a bot of the slow provider removed during the wait stays removed and is never ready', async () => {
	const game = await world([bot('codex'), bot('claude')]);
	try {
		game.services.claude.rosters[0].answer();
		await settle();
		game.bridge.emit('agent_removed', { agentId: 'agent-codex', connectionEpoch: 1, payload: { goalRevision: 0, reason: 'left' } });
		await settle();
		assert.notEqual(game.registry.get('agent-codex'), null, 'its own provider has not answered, so removal waits');
		game.services.codex.rosters[0].answer();
		await eventually(() => game.registry.get('agent-codex') === null);
		assert.deepEqual(game.ready(), ['agent-claude']);
		assert.deepEqual(game.services.codex.removed, ['agent-codex']);
		assert.equal(game.codexService.getAgent('agent-codex'), null);
	} finally { await game.stop(); }
});

test('with one provider nothing is sent early and no catalog is partial', async () => {
	const game = await world([bot('claude', 'one'), bot('claude', 'two')]);
	try {
		game.services.claude.rosters[0].answer();
		await eventually(() => game.reconciled() === 1);
		assert.deepEqual(game.ready(), ['agent-one', 'agent-two']);
		assert.equal(game.sent('catalog_snapshot').some(({ payload }) => payload.partial !== undefined), false);
	} finally { await game.stop(); }
});

/** ProviderService alone: what the early commit may and may not do. */
function service() {
	const services = { codex: new HeldProvider('codex'), claude: new HeldProvider('claude') };
	return { services, router: new ProviderService(services), early: [] };
}
const profile = (provider, agentId) => ({ agentId, provider, model: MODELS[provider], reasoningEffort: 'high', serviceTier: 'priority' });

test('a handed-over agent can be replaced during the wait and the final commit keeps the newer session', async () => {
	const { services, router, early } = service();
	const complete = router.reconcile([profile('codex', 'x'), profile('claude', 'c')], { onProvider: (entry) => early.push(entry.provider) });
	await settle();
	services.claude.rosters[0].answer();
	await settle();
	assert.deepEqual(early, ['claude']);
	const replaced = await router.replaceAgent(profile('claude', 'c'));
	services.codex.rosters[0].answer();
	const result = await complete;
	assert.deepEqual(result.valid.map(({ agentId }) => agentId).sort(), ['c', 'x']);
	assert.equal(router.getAgent('c'), replaced);
	assert.deepEqual(early, ['claude'], 'the last provider goes through the final commit');
	await router.stop();
});

test('an agent that two providers claim hands neither over, and is refused as before', async () => {
	const { services, router, early } = service();
	const first = router.reconcile([profile('codex', 'moved'), profile('claude', 'c')]);
	await settle();
	services.codex.rosters[0].answer();
	services.claude.rosters[0].answer();
	await first;
	const second = router.reconcile([profile('claude', 'moved'), profile('codex', 'x')], { onProvider: (entry) => early.push(entry.provider) });
	await settle();
	services.claude.rosters[1].answer();
	await settle();
	assert.deepEqual(early, []);
	services.codex.rosters[1].answer();
	await assert.rejects(second, (error) => error.code === 'AGENT_PROFILE_CONFLICT');
	assert.deepEqual(early, []);
	await router.stop();
});

test('a second roster stops the first from handing anyone over', async () => {
	const { services, router, early } = service();
	const roster = [profile('codex', 'x'), profile('claude', 'c')];
	const first = router.reconcile(roster, { onProvider: () => early.push('first') });
	const superseded = assert.rejects(first, (error) => error.code === 'STALE_RECONCILIATION');
	await settle();
	const second = router.reconcile(roster, { onProvider: () => early.push('second') });
	await settle();
	services.claude.rosters[0].answer();
	services.codex.rosters[0].answer();
	await superseded;
	await eventually(() => services.claude.rosters.length === 2);
	services.claude.rosters[1].answer();
	await settle();
	services.codex.rosters[1].answer();
	await second;
	assert.deepEqual(early, ['second']);
	await router.stop();
});
