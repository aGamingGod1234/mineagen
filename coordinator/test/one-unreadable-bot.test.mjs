import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import test from 'node:test';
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

async function play(t, registry, { oneByOne = false } = {}) {
	const game = new Game(registry, oneByOne);
	const got = [];
	let bots = null, again = 0;
	const bridge = new MultiplexedServerBridge({ port: 25570, secret: SECRET }, { socketFactory: () => game, schedule: () => { again += 1; return 1; }, cancelSchedule: () => {} });
	bridge.on('protocolError', () => {});
	bridge.on('ready', (connection) => { bots = new Map(connection.registry.map((entry) => [entry.agentId, entry])); });
	for (const type of ['goal_control', 'conversation_wake', 'agent_registered', 'agent_removed']) bridge.on(type, (event) => got.push(event));
	bridge.start();
	game.emit('connect');
	await turn();
	t.after(() => bridge.stop());
	return { game, bridge, got, notices: () => game.heard.filter(({ type }) => type === 'agent_notice'), get bots() { return bots; }, up: () => !game.destroyed && bridge.ready };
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
		assert.deepEqual([run.up(), run.bots.get('agent-a').currentGoal, run.bots.get('agent-a').queue.length], [true, 'Get wood', 0]);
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
	const run = await play(t, [working('agent-a'), working('agent-b')]);
	for (const [agentId, operation, goalRevision] of [['agent-b', 'replace', 4], ['agent-b', 'steer', 5]])
		run.game.say('goal_control', agentId, { operation, goalRevision, updatedAtEpochMs: 2, goal: NO_WORDS });
	run.game.say('goal_control', 'agent-b', { operation: 'queue', goalRevision: 5, updatedAtEpochMs: 2, goal: NO_WORDS });
	run.game.say('goal_control', 'agent-a', { operation: 'resume', goalRevision: 4, updatedAtEpochMs: 2 });
	await turn();
	assert.equal(run.up(), true);
	assert.deepEqual(run.got.map(({ agentId, payload }) => [agentId, payload.operation, payload.goalRevision]), [['agent-b', 'fail', 4], ['agent-b', 'fail', 5], ['agent-a', 'resume', 4]]);
	assert.deepEqual(run.notices().map(({ payload }) => payload.code), ['ORDER_UNREADABLE', 'ORDER_UNREADABLE', 'QUEUE_UNREADABLE']);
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

test('a wake that cannot be read is answered, so that it does not come again on every link', async (t) => {
	const event = { sequence: 1, kind: 'player_message', sourceId: 'player', recipientId: 'agent-b', scope: 'direct', goalRevision: 3, observedAtEpochMs: 1 };
	const wake = (text, goal, goalRevision = 4) => ({ transactionId: 'wake-1', event: { ...event, text, goalRevision: goalRevision - 1 },
		control: { operation: 'replace', goalRevision, updatedAtEpochMs: 2, goal, goalSpec: spec(goal) } });
	const acks = (run) => run.game.heard.filter(({ type }) => type === 'conversation_wake_ack').map(({ payload }) => payload.goalRevision);

	const words = await play(t, [working('agent-b')]);
	words.game.say('conversation_wake', 'agent-b', wake(NO_WORDS, 'Get stone'));
	await turn();
	assert.deepEqual([words.up(), words.got.map(({ type, payload }) => [type, payload.operation, payload.goal]), acks(words)], [true, [['goal_control', 'replace', 'Get stone']], [4]]);
	assert.deepEqual(words.notices(), []);

	const order = await play(t, [working('agent-b')]);
	order.game.say('conversation_wake', 'agent-b', wake('hello', NO_WORDS));
	await turn();
	assert.deepEqual([order.up(), order.got.map(({ type, payload }) => [type, payload.operation]), acks(order)], [true, [['goal_control', 'fail']], [4]]);
	assert.deepEqual(order.notices().map(({ payload }) => payload.code), ['ORDER_UNREADABLE']);

	const again = await play(t, [working('agent-b', 'Get stone', { goalRevision: 4 })]);
	again.game.say('conversation_wake', 'agent-b', wake(NO_WORDS, 'Get stone'));
	await turn();
	assert.deepEqual([again.up(), again.got, acks(again)], [true, [], [4]]);
});

test('what says nothing about which order came first still closes the link', async (t) => {
	const run = await play(t, [working('agent-a')]);
	run.game.say('goal_control', 'agent-a', { operation: 'resume', goalRevision: -1, updatedAtEpochMs: 2 });
	await turn();
	assert.equal(run.game.destroyed, true);
});
