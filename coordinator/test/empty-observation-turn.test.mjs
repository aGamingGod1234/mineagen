import assert from 'node:assert/strict';
import test from 'node:test';
import { AgentRegistry } from '../src/agent-registry.mjs';
import { CodexService } from '../src/codex-service.mjs';
import { buildNativeEventInput, nativeObservationSignature } from '../src/dynamic-main.mjs';
import { decodeModelFacts } from '../src/model-fact-encoding.mjs';
import { adaptObservation } from '../src/observation-adapter.mjs';
import { FakeSharedTransport } from './fixtures/codex-service-fixture.mjs';
import { FakePlanner, NativeLifecycleClock, eventually, factToWireObservation, record, resolveNativeSteerInput, start } from './fixtures/dynamic-main-fixture.mjs';

const pacedSignature = observation => nativeObservationSignature(observation, true);

function sample(sequence) {
	const wire = factToWireObservation({}, 1, sequence, false, sequence * 500);
	wire.reflexes = { rules: [{ id: 'fire', state: 'armed', fired: 0, expiresInS: 600 - sequence }], events: [] };
	wire.heard = [
		{ sound: 'block.lava.pop', direction: 'left', elevation: 'below', distance: 8, count: sequence },
		{ sound: 'block.lava.ambient', direction: 'back', elevation: 'below', distance: 10 + sequence % 2 },
		{ sound: 'entity.zombie.ambient', direction: 'front', elevation: 'level', distance: 12, secondsAgo: sequence },
	];
	return wire;
}

test('timers and repeated sounds refresh live facts without hiding rule changes or approaching sounds', () => {
	const first = adaptObservation(sample(1));
	const second = adaptObservation(sample(2));
	const signature = pacedSignature(first);
	assert.equal(pacedSignature(second), signature);
	assert.equal(second.player.heardLava.count, 2);
	assert.equal(second.reflexes.rules[0].expiresInS, 598);
	for (const change of [
		w => w.reflexes.rules.pop(),
		w => w.reflexes.rules[0].fired++,
		w => w.reflexes.rules[0].state = 'expired',
		w => w.heard[0].distance--,
		w => w.heard[1].distance = 4,
		w => w.heard[2].direction = 'left',
		w => w.heard.pop(),
	]) {
		const wire = sample(2);
		change(wire);
		assert.notEqual(pacedSignature(adaptObservation(wire)), signature);
	}
});

test('reordering equally close lava sounds leaves every bearing in the signature', () => {
	const wire = sample(1);
	wire.heard[1].distance = wire.heard[0].distance;
	const original = adaptObservation(wire);
	wire.heard.reverse();
	const reordered = adaptObservation(wire);
	assert.notEqual(original.player.heardLava.direction, reordered.player.heardLava.direction);
	assert.equal(pacedSignature(original), pacedSignature(reordered));
	wire.heard.pop();
	assert.notEqual(pacedSignature(original), pacedSignature(adaptObservation(wire)));
});

test('empty provider messages force a full next observation without requiring private capture', async t => {
	const transport = new FakeSharedTransport();
	const service = new CodexService({ cwd: process.cwd(), paceEmptyTurns: true }, { transport });
	t.after(() => service.stop());
	const agent = await service.createAgent(record(), { controlProtocol: 'native_tools' });
	await agent.setGoalRevision(1);
	const modes = [];
	for (const text of ['Standing by.', '', 'Ready.']) {
		transport.message = text;
		const input = buildNativeEventInput({ ...record(), goalRevision: 1, currentGoal: 'Find a cave.' }, {
			event: 'observation', observation: { player: { x: 1, y: 64, z: 2 }, world: { worldId: 'cave', dimension: 'minecraft:overworld' } },
		});
		const result = await agent.act(input, { goalRevision: 1, captureCalls: false, executeTool: assert.fail });
		assert.equal(result.emptyReply === true, text === '');
		const sent = transport.calls.findLast(c => c.method === 'turn/start').params.input[0].text;
		modes.push(decodeModelFacts(JSON.parse(sent.slice(sent.indexOf('\n') + 1))).observationView.mode);
	}
	assert.deepEqual(modes, ['full', 'changes', 'full']);
});

test('an empty turn adopted during warmup sends a full observation on retry', async t => {
	const transport = new FakeSharedTransport();
	transport.autoComplete = false;
	transport.message = '';
	const service = new CodexService({ cwd: process.cwd(), paceEmptyTurns: true }, { transport });
	t.after(() => service.stop());
	const agent = await service.createAgent(record(), { controlProtocol: 'native_tools' });
	await agent.setGoalRevision(1);
	const input = buildNativeEventInput({ ...record(), goalRevision: 1, currentGoal: 'Find a cave.' }, {
		event: 'observation', observation: { player: { x: 1, y: 64, z: 2 }, world: { worldId: 'cave', dimension: 'minecraft:overworld' } },
	});
	const warming = agent.prewarm({ goalRevision: 1 });
	await eventually(() => transport.turnSequence === 1);
	const adopted = agent.act(input, { goalRevision: 1, executeTool: assert.fail });
	await eventually(() => transport.calls.some(call => call.method === 'turn/steer'));
	const { threadId, expectedTurnId } = transport.calls.find(call => call.method === 'turn/steer').params;
	transport.complete(threadId, expectedTurnId);
	const [result] = await Promise.all([adopted, warming]);
	assert.equal(result.emptyReply, true);
	transport.autoComplete = true;
	await agent.act(input, { goalRevision: 1, executeTool: assert.fail });
	const sent = transport.calls.findLast(call => call.method === 'turn/start').params.input[0].text;
	assert.equal(decodeModelFacts(JSON.parse(sent.slice(sent.indexOf('\n') + 1))).observationView.mode, 'full');
});

async function play(t, reply, env = { MINEAGEN_PACE_EMPTY_TURNS: 'on' }) {
	const registry = new AgentRegistry();
	const planner = new FakePlanner(registry);
	const clock = new NativeLifecycleClock();
	const traces = [];
	planner.requestNativeTurn = async request => {
		planner.requests.push(request);
		return reply(planner.requests.length);
	};
	const run = await start({ env, registry, planner, ...clock.dependencies(), controlNow: () => clock.now,
		traceWriter: { write(event, fields) { traces.push({ event, ...fields }); } },
		config: { bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } } });
	t.after(() => run.coordinator.stop());
	const agentId = 'agent-a';
	let sequence = 0;
	const observe = (extra = {}) => run.bridge.emit('observation', { agentId, payload: { ...sample(++sequence), ...extra } });
	const completed = n => eventually(() => traces.filter(row => row.event === 'native_turn_completed').length === n);
	const checks = () => run.bridge.sent.filter(m => m.type === 'request_observation').length;
	run.bridge.emit('goal_control', { agentId, payload: { operation: 'start', goalRevision: 1, goal: 'Find a cave.' } });
	observe();
	await eventually(() => planner.requests.length === 1);
	return { observe, completed, clock, checks, requests: planner.requests, planner, bridge: run.bridge, traces };
}

const empty = { status: 'completed', toolCalls: 0, emptyReply: true };

test('a player order delivered mid-turn breaks the streak of idle replies', async t => {
	const gate = Promise.withResolvers();
	const { observe, completed, clock, checks, requests, planner, bridge, traces } = await play(t, n => n === 2 ? gate.promise : empty);
	planner.steerNativeTurn = async request => { await resolveNativeSteerInput(request); };
	await completed(1);
	await clock.advance(2000);
	observe();
	await eventually(() => requests.length === 2);
	bridge.emit('conversation_event', { agentId: 'agent-a', payload: {
		sequence: 1, kind: 'player_message', sourceId: 'player-a', recipientId: 'agent-a',
		scope: 'direct', text: 'Come back now', goalRevision: 1, observedAtEpochMs: clock.now,
	} });
	await eventually(() => traces.some(row => row.event === 'native_turn_steered'));
	gate.resolve(empty);
	await completed(2);
	await clock.advance(2000);
	assert.equal(checks(), 2);
});

test('by default countdowns still wake the model and empty replies keep the usual retry', async t => {
	const { observe, completed, clock, checks } = await play(t, () => empty, {});
	await completed(1);
	observe();
	await completed(2);
	await clock.advance(2000);
	observe();
	await completed(3);
	await clock.advance(2000);
	assert.equal(checks(), 2);

	const transport = new FakeSharedTransport();
	transport.message = '';
	const service = new CodexService({ cwd: process.cwd() }, { transport });
	t.after(() => service.stop());
	const agent = await service.createAgent(record(), { controlProtocol: 'native_tools' });
	await agent.setGoalRevision(1);
	const result = await agent.act('observation', { goalRevision: 1, executeTool: assert.fail });
	assert.equal(result.emptyReply, undefined);
});

test('noise during a turn does not queue a second turn, repeated silence still gets fresh checks', async t => {
	const gate = Promise.withResolvers();
	const { observe, completed, clock, checks, requests } = await play(t, n => n === 1 ? gate.promise : empty);
	await clock.advance(500);
	observe();
	await clock.advance(500);
	gate.resolve(empty);
	await completed(1);
	await clock.advance(1999);
	assert.equal(requests.length, 1);
	assert.equal(checks(), 0);
	await clock.advance(1);
	assert.equal(checks(), 1);
	observe();
	await completed(2);
	await clock.advance(14_999);
	assert.equal(checks(), 1);
	await clock.advance(1);
	assert.equal(checks(), 2);
	observe();
	await completed(3);
	observe({ priority: 'urgent', attention: true, trigger: 'damage' });
	await completed(4);
	assert.equal(requests.at(-1).priority, 'urgent');
});

test('a tool or text reply ends silence, and a changed world wakes during the delay', async t => {
	for (const reply of [{ toolCalls: 1 }, { toolCalls: 0 }]) {
		const { observe, completed, clock, checks } = await play(t, n => n === 3 ? reply : empty);
		await completed(1);
		await clock.advance(2000);
		observe();
		await completed(2);
		observe({ position: { x: 3, y: 64, z: 0 } });
		await completed(3);
		await clock.advance(2000);
		assert.equal(checks(), 2);
	}
});

test('danger on the requested sample keeps the quick retry even if the body has not moved', async t => {
	const { observe, completed, clock, checks, requests } = await play(t, () => empty);
	await completed(1);
	await clock.advance(2000);
	observe({ attention: true, changedFacts: ['threats.swelling'] });
	await completed(2);
	assert.equal(requests.at(-1).priority, 'urgent');
	await clock.advance(2000);
	assert.equal(checks(), 2);
});

test('silence requires a completed turn without text on any delivery path', async t => {
	const transport = new FakeSharedTransport();
	const service = new CodexService({ cwd: process.cwd(), paceEmptyTurns: true }, { transport });
	t.after(() => service.stop());
	const agent = await service.createAgent(record(), { controlProtocol: 'native_tools' });
	await agent.setGoalRevision(1);
	for (const [status, items, delta, silent] of [
		['completed', [], '', true],
		['interrupted', [{ type: 'agentMessage', text: '' }], '', false],
		['completed', [{ type: 'agentMessage', text: 'Waiting.' }], '', false],
		['completed', [{ type: 'agentMessage', text: '' }], 'Waiting.', false],
	]) {
		transport.complete = (threadId, turnId) => {
			if (delta) transport.emit('notification', { method: 'item/agentMessage/delta', params: { threadId, turnId, delta } });
			transport.emit('notification', { method: 'turn/completed', params: { threadId, turn: { id: turnId, status, items } } });
		};
		const result = await agent.act('observation', { goalRevision: 1, executeTool: assert.fail });
		assert.equal(result.emptyReply === true, silent);
	}
});
