import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import test from 'node:test';

import { CodexService } from '../src/codex-service.mjs';
import { endTurnAtStepStart, shouldEndTurnAtStepStart } from '../src/step-start-turn-end.mjs';

const flush = () => new Promise((resolve) => setImmediate(resolve));
const gate = () => { let resolve; const promise = new Promise((done) => { resolve = done; }); return { promise, resolve }; };
const SWITCH = 'MINEAGEN_CODEX_END_TURN_AT_STEP_START';
const STARTED = { state: 'RUNNING', actionId: 'step-1', step: { verb: 'travel_to', started: true, next: 'End your turn: the step runs on its own.' } };
const STEP_ARGS = { verb: 'travel_to', target: { x: 10, y: 64, z: 10 }, why: 'Walk to the tree line.' };

class Transport extends EventEmitter {
	requests = []; responses = []; sequence = 0;
	async start() {} async stop() {} notify() {}
	async request(method, params) {
		this.requests.push({ method, params });
		if (method === 'initialize') return {};
		if (method === 'model/list') return { data: [{ id: 'fixture', model: 'fixture', supportedReasoningEfforts: ['high'], serviceTiers: ['fast'] }] };
		if (method === 'thread/start') return { thread: { id: 'thread' } };
		if (method === 'turn/start') return { turn: { id: `turn-${++this.sequence}` } };
		if (method === 'turn/interrupt') return {};
		throw new Error(method);
	}
	async respond(id, response) { this.responses.push({ id, response }); }
	call(id, tool, args = {}) { this.emit('serverRequest', { id, method: 'item/tool/call', params: { threadId: 'thread', turnId: `turn-${this.sequence}`, callId: id, tool, arguments: args } }); }
	complete(status = 'completed') { this.emit('notification', { method: 'turn/completed', params: { threadId: 'thread', turn: { id: `turn-${this.sequence}`, status } } }); }
	interrupts() { return this.requests.filter((row) => row.method === 'turn/interrupt').map((row) => row.params); }
}

// The agent reads the switch when it is created, from the coordinator's own environment.
async function harness(t, switchOn) {
	const saved = process.env[SWITCH];
	if (switchOn) process.env[SWITCH] = 'on'; else delete process.env[SWITCH];
	const transport = new Transport();
	const service = new CodexService({ cwd: process.cwd(), schedule: () => ({}), cancelSchedule() {} }, { transport });
	t.after(() => service.stop());
	try {
		const agent = await service.createAgent({ agentId: 'step-start', model: 'fixture', reasoningEffort: 'high', serviceTier: 'fast' }, { controlProtocol: 'native_tools' });
		await agent.setGoalRevision(1);
		return { transport, agent };
	} finally {
		if (saved === undefined) delete process.env[SWITCH]; else process.env[SWITCH] = saved;
	}
}

async function act(h, executeTool) {
	const promise = h.agent.act('wake', { goalRevision: 1, executeTool });
	void promise.catch(() => {});
	await flush();
	return { promise };
}

test('the switch is off by default and reads on from the coordinator environment', () => {
	assert.equal(endTurnAtStepStart({}), false);
	assert.equal(endTurnAtStepStart({ [SWITCH]: 'on' }), true);
});

test('only a plain started-step result with nothing else in flight ends the turn', () => {
	const plain = { result: STARTED, steered: null, otherToolsUnfinished: 0, steerQueued: false };
	assert.equal(shouldEndTurnAtStepStart(plain), true);
	assert.equal(shouldEndTurnAtStepStart({ ...plain, result: { state: 'SUCCEEDED' } }), false);
	assert.equal(shouldEndTurnAtStepStart({ ...plain, result: { ...STARTED, step: { verb: 'travel_to' } } }), false);
	assert.equal(shouldEndTurnAtStepStart({ ...plain, steered: { text: 'a zombie is close' } }), false);
	assert.equal(shouldEndTurnAtStepStart({ ...plain, otherToolsUnfinished: 1 }), false);
	assert.equal(shouldEndTurnAtStepStart({ ...plain, steerQueued: true }), false);
	assert.equal(shouldEndTurnAtStepStart({ ...plain, result: null }), false);
});

test('switch on: the turn is interrupted right after the started step result is sent, and settles as a normal turn', async (t) => {
	const h = await harness(t, true);
	const { promise } = await act(h, async () => STARTED);
	h.transport.call('step', 'do_step', STEP_ARGS);
	await flush(); await flush();
	assert.ok(h.transport.responses.some((row) => row.id === 'step'), 'the result still reaches Codex');
	assert.deepEqual(h.transport.interrupts(), [{ threadId: 'thread', turnId: 'turn-1' }]);
	h.transport.complete('interrupted');
	const outcome = await promise;
	assert.equal(outcome.status, 'completed');
	assert.equal(outcome.toolCalls, 1);
	assert.equal(outcome.emptyReply, undefined);
});

test('switch off: a started step result leaves the turn to the model', async (t) => {
	const h = await harness(t, false);
	const { promise } = await act(h, async () => STARTED);
	h.transport.call('step', 'do_step', STEP_ARGS);
	await flush(); await flush();
	assert.deepEqual(h.transport.interrupts(), []);
	h.transport.complete();
	assert.equal((await promise).status, 'completed');
});

test('switch on: a finished step does not end the turn', async (t) => {
	const h = await harness(t, true);
	const { promise } = await act(h, async () => ({ state: 'SUCCEEDED' }));
	h.transport.call('done', 'do_step', STEP_ARGS);
	await flush(); await flush();
	assert.ok(h.transport.responses.some((row) => row.id === 'done'));
	assert.deepEqual(h.transport.interrupts(), []);
	h.transport.complete();
	assert.equal((await promise).toolCalls, 1);
});

test('switch on: a step that starts while another tool is still running does not end the turn', async (t) => {
	const h = await harness(t, true);
	const step = gate();
	const cancel = gate();
	t.after(() => { step.resolve(); cancel.resolve(); });
	const { promise } = await act(h, async (request) => {
		if (request.callId === 'cancel') { await cancel.promise; return { state: 'SUCCEEDED' }; }
		await step.promise;
		return STARTED;
	});
	h.transport.call('step', 'do_step', STEP_ARGS);
	await flush();
	// A control call runs at once, beside the step.
	h.transport.call('cancel', 'cancelAction', { actionId: 'other', goalRevision: 1 });
	await flush();
	step.resolve();
	await flush(); await flush();
	assert.ok(h.transport.responses.some((row) => row.id === 'step'));
	assert.deepEqual(h.transport.interrupts(), []);
	cancel.resolve();
	await flush(); await flush();
	h.transport.complete();
	assert.equal((await promise).toolCalls, 2);
});
