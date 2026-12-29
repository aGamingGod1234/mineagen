import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import test from 'node:test';
import { createDynamicCoordinator, DEATH, eventually, FakePlanner, FakeProvider } from './fixtures/dynamic-main-fixture.mjs';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { MultiplexedServerBridge, createBridgeAuthenticationProof } from '../src/protocol-v2.mjs';
import { goalSpecFingerprint } from '../src/goal-spec.mjs';

// Minecraft sends every bot's record, and every unanswered wake, again on each new link. One of them that the AI side cannot
// read used to close the link each time: every bot of that world stayed cut off for ever.

const SECRET = 's'.repeat(32);
const NO_WORDS = '\u00a0';
const spec = (originalRequest) => {
	const fields = { originalRequest, predicate: { type: 'operator_confirmed' }, createdAtTick: 0 };
	return { ...fields, fingerprint: goalSpecFingerprint(fields) };
};
const bot = (agentId, more = {}) => ({ schemaVersion: 1, agentId, provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'high', serviceTier: 'default',
	gameMode: 'survival', skinVariant: 'variant-1', state: 'IDLE', goalRevision: 0, queue: [], createdAtEpochMs: 1, updatedAtEpochMs: 1, ...more });
const working = (agentId, goal = 'Get wood', more = {}) => bot(agentId, { state: 'PAUSED', goalRevision: 3, currentGoal: goal, currentGoalSpec: spec(goal), ...more });
const envelope = (type, agentId, messageId, payload) => ({ protocolVersion: 2, serverInstanceId: 'server-instance', agentId, type, messageId, payload });

class Game extends EventEmitter {
	constructor(registry, oneByOne) { super(); this.registry = registry; this.oneByOne = oneByOne; this.heard = []; this.count = 0; this.writable = true; this.destroyed = false; }
	say(type, agentId, payload) { const messageId = `server-${++this.count}`; this.emit('data', Buffer.from(`${JSON.stringify(envelope(type, agentId, messageId, payload))}\n`)); return messageId; }
	write(line) {
		const { type, messageId, payload, agentId } = JSON.parse(line);
		if (type === 'conversation_wake_ack') this.emit('receipt');
		if (type === 'auth_challenge') {
			const proof = { clientNonce: payload.clientNonce, serverNonce: Buffer.alloc(32, 7).toString('base64url') };
			this.say('auth_response', 'server', { replyTo: messageId, ...proof, proof: createBridgeAuthenticationProof(SECRET, 'server', { ...proof, serverInstanceId: 'server-instance' }) });
		} else if (type === 'hello' && !this.oneByOne) this.say('hello_ack', 'server', { replyTo: messageId, authenticated: true, registry: this.registry });
		else if (type === 'hello') {
			const replyTo = this.say('hello_ack', 'server', { replyTo: messageId, authenticated: true, registry: [], registryCount: this.registry.length });
			for (const entry of this.registry) this.say('registry_entry', entry.agentId, entry);
			this.say('registry_complete', 'server', { replyTo, count: this.registry.length });
		} else this.heard.push({ type, agentId, payload });
		return true;
	}
	setNoDelay() {} pause() {} resume() {}
	destroy() { if (!this.destroyed) { this.destroyed = true; this.emit('close'); } }
}

async function play(t, registry, { oneByOne = false, coordinated = false } = {}) {
	const game = new Game(registry, oneByOne);
	const got = [];
	let bots = null;
	const bridge = new MultiplexedServerBridge({ port: 25570, secret: SECRET }, { socketFactory: () => game, schedule: () => 1, cancelSchedule: () => {} });
	bridge.on('protocolError', () => {});
	bridge.on('ready', (connection) => { bots = new Map(connection.registry.map((entry) => [entry.agentId, entry])); });
	for (const type of ['goal_control', 'conversation_wake', 'agent_registered', 'agent_removed']) bridge.on(type, (event) => got.push(event));
	const agents = new AgentRegistry();
	const planner = new FakePlanner(agents);
	if (coordinated) {
		const provider = new FakeProvider();
		provider.catalog.refresh = async () => ({ models: [], refreshedAtEpochMs: 1 });
		const begin = planner.beginReconcile.bind(planner);
		planner.beginReconcile = (...args) => {
			const result = begin(...args);
			return { ...result, complete: result.complete.then(async (value) => ({ ...value,
				providers: { ...value.providers, catalog: await provider.catalog.refresh() } })) };
		};
		const coordinator = createDynamicCoordinator({ bridge: { port: 25570, secret: SECRET }, codex: {} },
			{ bridge, registry: agents, planner, codexService: provider });
		await coordinator.start();
		t.after(() => coordinator.stop());
	} else {
		bridge.start();
		t.after(() => bridge.stop());
	}
	game.emit('connect');
	if (coordinated) await eventually(() => game.heard.some(({ type }) => type === 'agent_ready'));
	else await turn();
	return { game, bridge, got, agents, planner, notices: () => game.heard.filter(({ type }) => type === 'agent_notice'), get bots() { return bots; }, up: () => !game.destroyed && bridge.ready };
}
const turn = () => new Promise((resolve) => setTimeout(resolve, 5));

for (const oneByOne of [false, true]) {
	const way = oneByOne ? 'sent one by one' : 'sent together';
	test(`a bot saved with an order without words costs only its own order (${way})`, async (t) => {
		const run = await play(t, [working('agent-a'), working('agent-b', NO_WORDS), working('agent-c')], { oneByOne });
		assert.equal(run.up(), true, 'the link stays up');
		assert.deepEqual([...run.bots.values()].map(({ agentId, state, currentGoal }) => [agentId, state, currentGoal]),
			[['agent-a', 'PAUSED', 'Get wood'], ['agent-b', 'ERROR', null], ['agent-c', 'PAUSED', 'Get wood']]);
		assert.deepEqual(run.notices().map(({ agentId, payload }) => [agentId, payload.code]), [['agent-b', 'ORDER_UNREADABLE']]);
		run.game.say('goal_control', 'agent-b', { operation: 'replace', goalRevision: 4, updatedAtEpochMs: 2, goal: 'Get stone', goalSpec: spec('Get stone') });
		await turn();
		assert.equal(run.got.at(-1).payload.goal, 'Get stone', 'a new order reaches it');
	});

	test(`waiting orders that cannot be read leave the bot its work (${way})`, async (t) => {
		const run = await play(t, [working('agent-a', 'Get wood', { queue: ['Get stone', NO_WORDS], queueGoalSpecs: [spec('Get stone'), spec(NO_WORDS)] })], { oneByOne });
		assert.deepEqual([run.up(), run.bots.get('agent-a').currentGoal, run.bots.get('agent-a').queue.map((entry) => entry.goal ?? entry.orderLost)], [true, 'Get wood', ['Get stone', true]]);
		assert.deepEqual(run.notices().map(({ payload }) => payload.code), ['QUEUE_UNREADABLE']);
	});

	test(`a last word or a fact nobody knows costs the bot nothing (${way})`, async (t) => {
		const run = await play(t, [working('agent-a', 'Get wood', { lastSummary: NO_WORDS, somethingNew: 7 }), bot('agent-b', { state: 'ERROR', lastError: { code: 'X', message: NO_WORDS } })], { oneByOne });
		assert.deepEqual([run.up(), run.bots.get('agent-a')?.currentGoal, run.bots.get('agent-a')?.lastSummary, run.bots.get('agent-b')?.state], [true, 'Get wood', null, 'ERROR']);
		assert.deepEqual(run.notices(), []);
	});

	test(`a bot nobody can make out is passed over, with all that comes for it (${way})`, async (t) => {
		const run = await play(t, [working('agent-a'), working('agent-b', 'Get wood', { model: 5 })], { oneByOne });
		assert.deepEqual([run.up(), [...run.bots.keys()]], [true, ['agent-a']]);
		run.game.say('goal_control', 'agent-b', { operation: 'resume', goalRevision: 4, updatedAtEpochMs: 2 });
		run.game.say('goal_control', 'agent-b', { operation: 'replace', goalRevision: 5, updatedAtEpochMs: 2, goal: NO_WORDS });
		run.game.say('goal_control', 'agent-a', { operation: 'resume', goalRevision: 4, updatedAtEpochMs: 2 });
		await turn();
		assert.deepEqual([run.up(), run.got.map(({ agentId }) => agentId)], [true, ['agent-a']]);
		run.game.say('agent_registered', 'agent-b', working('agent-b', 'Get wood', { goalRevision: 6 }));
		run.game.say('goal_control', 'agent-b', { operation: 'resume', goalRevision: 7, updatedAtEpochMs: 2 });
		await turn();
		assert.deepEqual([run.up(), run.got.at(-1).agentId, run.got.at(-1).payload.operation], [true, 'agent-b', 'resume'], 'a record that can be read brings it back');
	});
}

test('a new order that cannot be read ends the old one, on both sides, and the others play on', async (t) => {
	const run = await play(t, [working('agent-a'), working('agent-b')], { coordinated: true });
	for (const [agentId, operation, goalRevision] of [['agent-b', 'replace', 4], ['agent-b', 'steer', 5]])
		run.game.say('goal_control', agentId, { operation, goalRevision, updatedAtEpochMs: 2, goal: NO_WORDS });
	run.game.say('goal_control', 'agent-b', { operation: 'queue', goalRevision: 5, updatedAtEpochMs: 2, goal: NO_WORDS });
	run.game.say('goal_control', 'agent-a', { operation: 'resume', goalRevision: 4, updatedAtEpochMs: 2 });
	await eventually(() => run.notices().length === 2);
	assert.equal(run.up(), true);
	assert.deepEqual(run.got.map(({ agentId, payload }) => [agentId, payload.operation, payload.goalRevision]),
		[['agent-b', 'replace', 4], ['agent-b', 'steer', 5], ['agent-b', 'queue', 5], ['agent-a', 'resume', 4]]);
	assert.deepEqual(run.notices().map(({ payload }) => payload.code), ['ORDER_UNREADABLE', 'QUEUE_UNREADABLE']);
	assert.equal(run.agents.get('agent-b').state, 'ERROR');
	assert.equal(run.agents.get('agent-a').state, 'STARTING');
});

test('stopped and told to go on, a bot does not take up the order that an unreadable one replaced', async (t) => {
	const run = await play(t, [working('agent-b')]);
	run.game.say('goal_control', 'agent-b', { operation: 'replace', goalRevision: 4, updatedAtEpochMs: 2, goal: NO_WORDS });
	await turn();
	const registry = new AgentRegistry();
	registry.register(working('agent-b', 'Get wood', { queue: [{ goal: 'Get sand', goalRevision: 3 }] }));
	registry.applyGoalControl('agent-b', run.got.at(-1).payload);
	registry.applyGoalControl('agent-b', { operation: 'stop', goalRevision: 5, updatedAtEpochMs: 3 });
	registry.applyGoalControl('agent-b', { operation: 'resume', goalRevision: 6, updatedAtEpochMs: 4 });
	const { state, currentGoal, lastError, queue } = registry.get('agent-b');
	assert.deepEqual([state, currentGoal, lastError.code, queue.map(({ goal }) => goal)], ['ERROR', null, 'ORDER_UNREADABLE', ['Get sand']]);
	assert.equal(registry.applyGoalControl('agent-b', { operation: 'start', goalRevision: 7, updatedAtEpochMs: 5, goal: 'Get stone' }).currentGoal, 'Get stone');
});

test('a bot made while playing with a record that cannot be read costs only itself', async (t) => {
	const run = await play(t, [working('agent-a')]);
	run.game.say('agent_registered', 'agent-b', working('agent-b', NO_WORDS));
	run.game.say('agent_registered', 'agent-c', bot('agent-c', { model: 5 }));
	await turn();
	assert.deepEqual([run.up(), run.got.map(({ agentId, payload }) => [agentId, payload.state])], [true, [['agent-b', 'ERROR']]]);
	assert.deepEqual(run.notices().map(({ agentId }) => agentId), ['agent-b']);
});

const wake = (text = NO_WORDS, goal = 'Get stone', goalRevision = 4) => ({
	transactionId: 'wake-1',
	event: { sequence: 1, kind: 'player_message', sourceId: 'player', recipientId: 'agent-b', scope: 'direct',
		goalRevision: goalRevision - 1, observedAtEpochMs: 1, text },
	control: { operation: 'replace', goalRevision, updatedAtEpochMs: 2, goal, goalSpec: spec(goal) },
});
const acks = (run) => run.game.heard.filter(({ type }) => type === 'conversation_wake_ack').map(({ agentId, payload }) => [agentId, payload.transactionId, payload.goalRevision]);

test('a damaged wake gets no receipt just for arriving at the bridge', async (t) => {
	const run = await play(t, [working('agent-b')]);
	run.game.say('conversation_wake', 'agent-b', wake());
	await turn();
	assert.deepEqual(acks(run), []);
});

for (const [what, change] of [
	['recipient', ({ event }) => { event.recipientId = 'agent-a'; }],
	['event revision', ({ event }) => { event.goalRevision = 2; }],
	['missing revision', ({ event }) => { delete event.goalRevision; }],
	['operation', ({ control }) => { control.operation = 'steer'; }],
	['missing transaction', (message) => { delete message.transactionId; }],
	['unexpected death', ({ control }) => { control.death = DEATH; }],
	['future revision', ({ event, control }) => { event.goalRevision = 4; control.goalRevision = 5; }],
	['stale revision', ({ event, control }) => { event.goalRevision = 1; control.goalRevision = 2; }],
]) test(`reject a damaged wake before admission or receipt (${what})`, async (t) => {
	const run = await play(t, [working('agent-a'), working('agent-b')]);
	const message = wake();
	change(message);
	run.game.say('conversation_wake', 'agent-b', message);
	await turn();
	assert.deepEqual([run.got, acks(run), run.notices()], [[], [], []]);
});

test('only the coordinator can confirm a recovered replacement and its exact replay', async (t) => {
	const run = await play(t, [working('agent-b')], { coordinated: true });
	const receipts = [];
	run.game.on('receipt', () => receipts.push(run.agents.get('agent-b').currentGoal));
	for (const count of [1, 2]) {
		run.game.say('conversation_wake', 'agent-b', wake());
		await eventually(() => acks(run).length === count);
	}
	assert.deepEqual(receipts, ['Get stone', 'Get stone']);
	assert.deepEqual(acks(run), [['agent-b', 'wake-1', 4], ['agent-b', 'wake-1', 4]]);
	assert.deepEqual(run.notices(), []);
	assert.equal(run.agents.get('agent-b').goalRevision, 4);
	assert.equal(run.planner.requests.length, 0, 'no fabricated chat enters the planner');
});

test('a damaged wake cannot claim another goal at the same revision', async (t) => {
	const run = await play(t, [working('agent-b', 'Get wood', { goalRevision: 4 })], { coordinated: true });
	run.game.say('conversation_wake', 'agent-b', wake());
	await turn();
	assert.deepEqual(acks(run), []);
	assert.equal(run.agents.get('agent-b').currentGoal, 'Get wood');
});

test('a replay after reconnect must match both the saved goal and its completion condition', async (t) => {
	const run = await play(t, [working('agent-b', 'Get stone', { goalRevision: 4 })], { coordinated: true });
	const other = wake();
	other.control.goalSpec = spec('Get wood');
	run.game.say('conversation_wake', 'agent-b', other);
	run.game.say('conversation_wake', 'agent-b', { ...wake(), transactionId: 'matches' });
	await eventually(() => acks(run).some(([, id]) => id === 'matches'));
	assert.deepEqual(acks(run), [['agent-b', 'matches', 4]]);
	assert.equal(run.agents.get('agent-b').state, 'STARTING');
});

test('a lost order in the saved record can confirm its replay without reviving discarded work', async (t) => {
	const run = await play(t, [working('agent-b', NO_WORDS, { goalRevision: 4 })], { coordinated: true });
	run.game.say('conversation_wake', 'agent-b', wake('Hello', NO_WORDS));
	await eventually(() => acks(run).length === 1);
	assert.deepEqual(acks(run), [['agent-b', 'wake-1', 4]]);
	assert.deepEqual(run.notices().map(({ payload }) => payload.code), ['ORDER_UNREADABLE']);
	assert.equal(run.agents.get('agent-b').currentGoal, null);
	assert.equal(run.agents.get('agent-b').state, 'ERROR');
	assert.equal(run.planner.requests.length, 0);
});

test('a damaged wake cannot start unrelated work over an active goal', async (t) => {
	const run = await play(t, [working('agent-b', 'Get wood', { state: 'STARTING' })], { coordinated: true });
	const message = wake();
	message.control.operation = 'start';
	run.game.say('conversation_wake', 'agent-b', message);
	await turn();
	assert.deepEqual(acks(run), []);
	assert.equal(run.agents.get('agent-b').currentGoal, 'Get wood');
});

test('an unreadable replacement retires the old order before the receipt and never wakes the planner', async (t) => {
	const run = await play(t, [working('agent-b')], { coordinated: true });
	const receipts = [];
	run.game.on('receipt', () => receipts.push(run.agents.get('agent-b').state));
	run.game.say('conversation_wake', 'agent-b', wake('Hello', NO_WORDS));
	await eventually(() => acks(run).length === 1);
	assert.deepEqual(receipts, ['ERROR']);
	assert.deepEqual(acks(run), [['agent-b', 'wake-1', 4]]);
	assert.deepEqual(run.notices().map(({ payload }) => payload.code), ['ORDER_UNREADABLE']);
	assert.equal(run.agents.get('agent-b').currentGoal, null);
	assert.equal(run.planner.requests.length, 0);
	assert.equal(run.up(), true);
});

for (const oneByOne of [false, true]) test(`death and respawn survive an unreadable order (streamed: ${oneByOne})`, async (t) => {
	const run = await play(t, [working('agent-a'), working('agent-b', NO_WORDS, { state: 'DEAD', death: DEATH })], { oneByOne, coordinated: true });
	const dead = run.agents.get('agent-b');
	assert.deepEqual([dead.state, dead.death, dead.currentGoal, dead.lastError.code], ['DEAD', DEATH, null, 'ORDER_UNREADABLE']);
	run.game.say('goal_control', 'agent-b', { operation: 'respawn', goalRevision: 3, updatedAtEpochMs: 4, resumeGoal: true });
	run.game.say('goal_control', 'agent-a', { operation: 'resume', goalRevision: 4, updatedAtEpochMs: 4 });
	await turn();
	const alive = run.agents.get('agent-b');
	assert.deepEqual([alive.state, alive.death, alive.currentGoal, alive.goalRevision], ['IDLE', null, null, 3]);
	assert.equal(run.agents.get('agent-a').state, 'STARTING');
	assert.equal(run.up(), true);
});

test('a damaged registration cannot replace another bot', async (t) => {
	const run = await play(t, [working('agent-a')]);
	run.game.say('agent_registered', 'agent-a', working('agent-b', NO_WORDS));
	await turn();
	assert.deepEqual([run.got, run.notices()], [[], []]);
});

test('a damaged registration cannot roll back a newer order', async (t) => {
	const run = await play(t, [working('agent-a')]);
	run.game.say('agent_registered', 'agent-a', working('agent-a', NO_WORDS, { goalRevision: 2 }));
	await turn();
	assert.deepEqual([run.got, run.notices()], [[], []]);
});

test('a changed replay cannot claim an earlier receipt or install a different order', async (t) => {
	const run = await play(t, [working('agent-b')], { coordinated: true });
	run.game.say('conversation_wake', 'agent-b', wake());
	await eventually(() => acks(run).length === 1);
	run.game.say('conversation_wake', 'agent-b', wake(NO_WORDS, 'Get iron'));
	run.game.say('conversation_wake', 'agent-b', wake());
	await eventually(() => acks(run).length >= 2);
	await turn();
	assert.equal(acks(run).length, 2);
	assert.equal(run.agents.get('agent-b').currentGoal, 'Get stone');
});

test('a bad queued order cannot advance the current revision', async (t) => {
	const run = await play(t, [working('agent-b')]);
	run.game.say('goal_control', 'agent-b', { operation: 'queue', goalRevision: 4, updatedAtEpochMs: 2, goal: NO_WORDS });
	await turn();
	assert.deepEqual([run.got, run.notices(), run.up()], [[], [], false]);
});

test('a lost queue entry can be rejected without losing the next goal or its completion condition', async (t) => {
	const run = await play(t, [working('agent-b', 'Get wood', { state: 'COMPLETED',
		queue: [NO_WORDS, 'Get food'], queueGoalSpecs: [spec(NO_WORDS), spec('Get food')] })], { coordinated: true });
	run.game.say('goal_control', 'agent-b', { operation: 'dequeue', goalRevision: 3, updatedAtEpochMs: 2, goal: NO_WORDS, goalSpec: spec(NO_WORDS) });
	run.game.say('goal_control', 'agent-b', { operation: 'start', goalRevision: 4, updatedAtEpochMs: 3, goal: 'Get food' });
	await eventually(() => run.agents.get('agent-b').goalRevision === 4);
	const record = run.agents.get('agent-b');
	assert.deepEqual([record.currentGoal, record.currentGoalSpec, record.queue], ['Get food', spec('Get food'), []]);
});

for (const resumeGoal of [false, true]) test(`a damaged queue preserves a dead bot's explicit respawn choice (${resumeGoal})`, async (t) => {
	const run = await play(t, [working('agent-b', 'Get wood', { state: 'DEAD', death: DEATH, queue: [NO_WORDS] })]);
	const registry = new AgentRegistry();
	registry.register(run.bots.get('agent-b'));
	const alive = registry.applyGoalControl('agent-b', { operation: 'respawn', goalRevision: 3, resumeGoal });
	assert.deepEqual([alive.state, alive.death, alive.currentGoal], [resumeGoal ? 'STARTING' : 'PAUSED', null, 'Get wood']);
});

test('a missing queued order keeps its place between two readable orders', async (t) => {
	const run = await play(t, [working('agent-b', 'Get wood', { state: 'ACTING', queue: ['Get stone', NO_WORDS, 'Get food'],
		queueGoalSpecs: [spec('Get stone'), spec(NO_WORDS), spec('Get food')] })]);
	const registry = new AgentRegistry();
	registry.register(run.bots.get('agent-b'));
	const first = registry.applyGoalControl('agent-b', { operation: 'start', goalRevision: 4, goal: 'Get stone' });
	assert.equal(first.currentGoalSpec.fingerprint, spec('Get stone').fingerprint);
	const second = registry.applyGoalControl('agent-b', { operation: 'start', goalRevision: 5, goal: 'Get iron', goalSpec: spec('Get iron') });
	assert.equal(second.currentGoal, 'Get iron');
	assert.deepEqual(second.queue.map(({ goal }) => goal), ['Get food']);
});

test('what says nothing about which order came first still closes the link', async (t) => {
	const run = await play(t, [working('agent-a')]);
	run.game.say('goal_control', 'agent-a', { operation: 'resume', goalRevision: -1, updatedAtEpochMs: 2 });
	await turn();
	assert.equal(run.game.destroyed, true);
});
