import assert from 'node:assert/strict';
import test from 'node:test';
import { AgentRegistry, DynamicAgentState } from '../src/agent-registry.mjs';
import { buildNativeEventInput } from '../src/dynamic-main.mjs';
import { LiveTaskViews } from '../src/live-task-view.mjs';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { FakePlanner, eventually, start } from './fixtures/dynamic-main-fixture.mjs';

// Issue 324: an operator message to a bot whose wake is near its size limit failed the whole goal with the message unread.
// Issue 325: a goal that changed while a failed turn's session was disposed crashed the coordinator process.

const GOAL = 'Beat the game';
const BUDGET = 16_384 + Buffer.byteLength(JSON.stringify(GOAL), 'utf8');
const message = sequence => ({ sequence, kind: 'player_message', sourceId: 'operator', scope: 'direct', text: 'come back here', observedAtEpochMs: sequence });
const conversation = (sequences, baseSequence = 0) => ({ mode: 'unread', baseSequence, nextSequence: sequences.at(-1) ?? baseSequence, entries: sequences.map(message) });

function wake(where, filler, sequences, baseSequence) {
	const record = { agentId: 'agent-a', goalRevision: 1, currentGoal: GOAL, ...(where === 'goalSpec' ? { currentGoalSpec: { kind: 'free', text: 'x'.repeat(filler) } } : {}) };
	const input = buildNativeEventInput(record, { event: 'observation', observation: { player: { health: 20 } }, conversation: conversation(sequences, baseSequence),
		...(where === 'doing' ? { doing: 'y'.repeat(filler) } : {}) });
	const line = input.split('\n')[1];
	return { bytes: Buffer.byteLength(line, 'utf8'), payload: JSON.parse(line) };
}

for (const where of ['goalSpec', 'doing']) {
	test(`a wake just under its limit (bulk in ${where}) still delivers the oldest operator message`, () => {
		// Size the filler so the wake with no message is 10 bytes under its limit.
		const probe = wake(where, 15_000, []).bytes;
		const filler = 15_000 + (BUDGET - 10 - probe);
		const alone = wake(where, filler, []);
		assert.ok(alone.bytes <= BUDGET && alone.bytes > BUDGET - 20, `calibrated wake is just under the limit: ${alone.bytes} of ${BUDGET}`);

		const one = wake(where, filler, [1]);
		assert.deepEqual(one.payload.conversation.entries.map(entry => entry.sequence), [1], 'the message is delivered, not refused');
		assert.equal(one.payload.conversation.entries[0].text, 'come back here');
		assert.equal(one.payload.conversation.omittedEntries, 0);
		assert.equal(one.payload.conversation.nextSequence, 1);
		assert.equal(one.payload[where === 'goalSpec' ? 'goalSpec' : 'doing'] !== undefined, true, 'the goal context stays');

		// Two messages: the oldest rides this wake, the second waits for the next one; nothing is acknowledged past it.
		const two = wake(where, filler, [1, 2]);
		assert.deepEqual(two.payload.conversation.entries.map(entry => entry.sequence), [1]);
		assert.equal(two.payload.conversation.omittedEntries, 1);
		assert.equal(two.payload.conversation.nextSequence, 1, 'the second message stays unread');
		const next = wake(where, filler, [2], 1);
		assert.deepEqual(next.payload.conversation.entries.map(entry => entry.sequence), [2], 'the second message arrives on the next wake');
	});
}

test('a wake already over its limit with no message still delivers the oldest message instead of failing the goal', () => {
	const over = wake('doing', 17_000, [1, 2]);
	assert.deepEqual(over.payload.conversation.entries.map(entry => entry.sequence), [1]);
	assert.equal(over.payload.conversation.nextSequence, 1);
});

const NATIVE = { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools', launchProfile: { agentId: 'coordinator', model: 'gpt-5.6-sol', reasoningEffort: 'high', serviceTier: 'fast' } } };
const observation = (goalRevision, eventSequence) => ({ agentId: 'agent-a', payload: { goalRevision, eventSequence, observation: { player: { x: 0, y: 64, z: 0, health: 20 }, items: [], entities: [], blocks: [], inventory: { items: [], tagCounts: {} } } } });
const conversationEvent = (sequence, goalRevision) => ({ agentId: 'agent-a', payload: { sequence, kind: 'player_message', sourceId: 'player-a', recipientId: 'agent-a', scope: 'direct', text: `Come back ${sequence}`, goalRevision, observedAtEpochMs: sequence } });

test('an operator message during a long goal with an oversized wake reaches the model and the goal keeps running', async t => {
	t.mock.method(LiveTaskViews.prototype, 'doingLine', () => 'y'.repeat(16_000));
	const registry = new AgentRegistry(), planner = new FakePlanner(registry);
	planner.requestNativeTurn = async request => { planner.requests.push(request); return { toolCalls: 1 }; };
	const run = await start({ registry, planner, config: NATIVE });
	const entries = request => JSON.parse(request.input.split('\n')[1]).conversation?.entries?.map(entry => entry.sequence) ?? [];
	try {
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Beat the game.' } });
		run.bridge.emit('conversation_event', conversationEvent(1, 1));
		await eventually(() => planner.requests.some(request => entries(request).includes(1)));
		assert.equal(run.bridge.sent.some(sent => sent.type === 'agent_error'), false, 'no agent_error fails the goal');
		assert.notEqual(registry.get('agent-a').state, DynamicAgentState.ERROR);
		run.bridge.emit('conversation_event', conversationEvent(2, 1));
		await eventually(() => planner.requests.some(request => entries(request).includes(2)));
		assert.equal(run.bridge.sent.some(sent => sent.type === 'agent_error'), false);
		assert.equal(registry.get('agent-a').goalRevision, 1);
	} finally { await run.coordinator.stop(); }
});

// The goal moves while the failed turn's session is being disposed.
const CHANGES = {
	replace: { operation: 'replace', goalRevision: 2, goal: 'New goal.' },
	steer: { operation: 'steer', goalRevision: 2, goal: 'Come back here.' },
	'mod-side fail': { operation: 'fail', goalRevision: 2, error: { code: 'AGENT_ERROR', message: 'Agent goal failed' } },
};

async function failDuringDispose(t, change) {
	const rejections = [];
	const onRejection = error => rejections.push(error);
	process.on('unhandledRejection', onRejection);
	t.after(() => process.off('unhandledRejection', onRejection));
	let held = false, release;
	const gate = new Promise(resolve => { release = resolve; });
	const dispose = NativeToolRuntime.prototype.dispose;
	t.mock.method(NativeToolRuntime.prototype, 'dispose', async function (agentId, reason) {
		if (reason === 'native_turn_failed') { held = true; await gate; }
		return dispose.call(this, agentId, reason);
	});
	const registry = new AgentRegistry(), planner = new FakePlanner(registry);
	planner.requestNativeTurn = async request => {
		planner.requests.push(request);
		if (planner.requests.length === 1) throw new TypeError('terminal planner failure');
		return { toolCalls: 1 };
	};
	const run = await start({ registry, planner, config: NATIVE });
	try {
		run.bridge.emit('goal_control', { agentId: 'agent-a', payload: { operation: 'start', goalRevision: 1, goal: 'Keep working.' } });
		run.bridge.emit('observation', observation(1, 1));
		await eventually(() => held);
		if (change) {
			run.bridge.emit('goal_control', { agentId: 'agent-a', payload: change });
			await eventually(() => registry.get('agent-a').goalRevision === 2);
		}
		release();
		// Let the failure handling finish and any rejection surface.
		for (let index = 0; index < 20; index++) await new Promise(resolve => setImmediate(resolve));
		return { run, registry, planner, rejections };
	} catch (error) { release(); await run.coordinator.stop(); throw error; }
}

for (const [name, change] of Object.entries(CHANGES)) {
	test(`a ${name} while a failed turn is disposed keeps the coordinator up and the new goal intact`, async t => {
		const { run, registry, planner, rejections } = await failDuringDispose(t, change);
		try {
			assert.deepEqual(rejections.map(error => error?.code ?? error?.message), [], 'no unhandled rejection ends the process');
			assert.equal(registry.get('agent-a').goalRevision, 2);
			assert.equal(run.bridge.sent.some(sent => sent.type === 'agent_error'), false, 'the old failure sends no agent_error that would fail the new goal');
			if (change.operation === 'fail') assert.equal(registry.get('agent-a').state, DynamicAgentState.ERROR, 'the mod-side failure stands');
			else {
				assert.notEqual(registry.get('agent-a').state, DynamicAgentState.ERROR, 'the new goal is not failed');
				run.bridge.emit('observation', observation(2, 2));
				await eventually(() => planner.requests.some(request => request.goalRevision === 2));
			}
		} finally { await run.coordinator.stop(); }
	});
}

test('a terminal turn failure with the goal unchanged still ends the goal with one agent_error', async t => {
	const { run, registry, rejections } = await failDuringDispose(t, null);
	try {
		await eventually(() => run.bridge.sent.some(sent => sent.type === 'agent_error'));
		assert.deepEqual(rejections, []);
		assert.equal(registry.get('agent-a').state, DynamicAgentState.ERROR);
		const errors = run.bridge.sent.filter(sent => sent.type === 'agent_error');
		assert.equal(errors.length, 1);
		assert.equal(errors[0].payload.goalRevision, 1);
	} finally { await run.coordinator.stop(); }
});
