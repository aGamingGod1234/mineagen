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
// obtain is a blocking tool: a steer that arrives while it runs is added to its result.
const BLOCKING_ARGS = { verb: 'obtain', target: { item: 'minecraft:stone_pickaxe' }, why: 'Get a pickaxe.' };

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
		if (method === 'turn/steer') return { turnId: params.expectedTurnId };
		throw new Error(method);
	}
	async respond(id, response) { this.responses.push({ id, response }); }
	call(id, tool, args = {}) { this.emit('serverRequest', { id, method: 'item/tool/call', params: { threadId: 'thread', turnId: `turn-${this.sequence}`, callId: id, tool, arguments: args } }); }
	complete(status = 'completed') { this.emit('notification', { method: 'turn/completed', params: { threadId: 'thread', turn: { id: `turn-${this.sequence}`, status } } }); }
	interrupts() { return this.requests.filter((row) => row.method === 'turn/interrupt').map((row) => row.params); }
	steers() { return this.requests.filter((row) => row.method === 'turn/steer'); }
	text(id) { return this.responses.find((row) => row.id === id)?.response.contentItems.map((item) => item.text).join('\n'); }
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

const notActive = (error) => error?.code === 'TURN_NOT_ACTIVE';
const facts = () => ({ freshness: { fresh: true }, observation: { world: { worldId: 'fixture', dimension: 'minecraft:overworld' }, player: { dead: false, health: 20 }, blocks: Array.from({ length: 20 }, (_, x) => ({ x, blockId: 'minecraft:stone' })) } });

// Turn 1 starts a step whose result carries the facts; turn 2 observes the same facts.
async function secondLook(t, switchOn) {
	const h = await harness(t, switchOn);
	const first = await act(h, async () => ({ ...STARTED, postAction: facts() }));
	h.transport.call('step', 'wait', { durationMs: 1 });
	await flush(); await flush();
	h.transport.complete(switchOn ? 'interrupted' : 'completed');
	await first.promise;
	const second = await act(h, async () => ({ state: 'SUCCEEDED', postAction: facts() }));
	h.transport.call('look', 'wait', { durationMs: 1 });
	await flush(); await flush();
	h.transport.complete();
	await second.promise;
	return { lookText: h.transport.text('look') };
}

test('switch on: a steer waiting on the running step rides on its result and the turn is left to the model', async (t) => {
	const h = await harness(t, true);
	const step = gate();
	t.after(() => step.resolve());
	const { promise } = await act(h, async () => { await step.promise; return STARTED; });
	h.transport.call('step', 'do_step', BLOCKING_ARGS);
	await flush();
	const steer = h.agent.steer('urgent event: a zombie is 3 blocks away', { goalRevision: 1 });
	await flush();
	step.resolve();
	await steer;
	await flush(); await flush();
	assert.match(h.transport.text('step'), /a zombie is 3 blocks away/);
	assert.deepEqual(h.transport.interrupts(), []);
	h.transport.complete();
	await promise;
});

test('switch on: a steer sent to the model mid-call keeps the turn open for its reply', async (t) => {
	const h = await harness(t, true);
	const { promise } = await act(h, async () => STARTED);
	await h.agent.steer('urgent event: a zombie is 3 blocks away', { goalRevision: 1 });
	assert.equal(h.transport.steers().length, 1);
	h.transport.call('step', 'do_step', STEP_ARGS);
	await flush(); await flush();
	assert.deepEqual(h.transport.interrupts(), []);
	h.transport.complete();
	await promise;
});

test('switch on: a steer arriving while the ending step result is being sent is refused, not acked', async (t) => {
	const h = await harness(t, true);
	const sending = gate();
	t.after(() => sending.resolve());
	const respond = h.transport.respond.bind(h.transport);
	let entered = false;
	h.transport.respond = async (id, response) => { entered = true; await sending.promise; return respond(id, response); };
	const { promise } = await act(h, async () => STARTED);
	h.transport.call('step', 'do_step', STEP_ARGS);
	await flush(); await flush();
	assert.equal(entered, true);
	await assert.rejects(h.agent.steer('urgent event: a zombie is 3 blocks away', { goalRevision: 1 }), notActive);
	sending.resolve();
	await flush(); await flush();
	assert.equal(h.transport.interrupts().length, 1);
	assert.equal(h.transport.steers().length, 0);
	h.transport.complete('interrupted');
	await promise;
});

test('switch on: a steer whose input was still being built when the turn ended is refused, not sent', async (t) => {
	const h = await harness(t, true);
	const built = gate();
	t.after(() => built.resolve());
	const { promise } = await act(h, async () => STARTED);
	const steer = h.agent.steer(async () => { await built.promise; return 'urgent event: a zombie is 3 blocks away'; }, { goalRevision: 1 });
	void steer.catch(() => {});
	await flush();
	h.transport.call('step', 'do_step', STEP_ARGS);
	await flush(); await flush();
	assert.equal(h.transport.interrupts().length, 1);
	built.resolve();
	await assert.rejects(steer, notActive);
	assert.equal(h.transport.steers().length, 0);
	h.transport.complete('interrupted');
	await promise;
});

test('switch on: facts in a result the model never read are sent again in full next time', async (t) => {
	const off = await secondLook(t, false);
	const on = await secondLook(t, true);
	// Off, the model read turn 1, so turn 2 sends only the changes against it. On, it never read turn 1.
	assert.match(off.lookText, /"mode":"changes"/);
	assert.doesNotMatch(on.lookText, /"mode":"changes"/);
	assert.match(on.lookText, /minecraft:stone/);
});

test('switch on: a turn we end early still has its tokens billed to the next turn', async (t) => {
	const h = await harness(t, true);
	const usage = (inputTokens) => h.transport.emit('notification', { method: 'thread/tokenUsage/updated', params: { threadId: 'thread', tokenUsage: { total: { inputTokens } } } });
	usage(100);
	const first = await act(h, async () => STARTED);
	h.transport.call('step', 'do_step', STEP_ARGS);
	await flush(); await flush();
	assert.equal(h.transport.interrupts().length, 1);
	h.transport.complete('interrupted');
	await first.promise;
	// The ended turn's counter arrives after it settled, as Codex often sends it.
	usage(160);
	const second = await act(h, async () => ({ state: 'SUCCEEDED' }));
	usage(230);
	h.transport.complete();
	const evidence = (await second.promise).nativeTurn;
	assert.equal(evidence.tokens.input, 130, 'the ended turn (60) and this turn (70) are both counted');
	assert.equal(evidence.usage.includesInterruptedTurns, 1);
});

const LOOK_RESULT = { state: 'SUCCEEDED', postAction: facts() };
const modelSamples = (h) => h.transport.emit('notification', { method: 'item/started', params: { threadId: 'thread', turnId: `turn-${h.transport.sequence}`, item: { type: 'reasoning', id: `r-${Math.random()}` } } });

test('switch on: a tool the same cell calls after the turn-ending step is refused, not run', async (t) => {
	const h = await harness(t, true);
	const ran = [];
	const { promise } = await act(h, async (request) => { ran.push(request.callId); return STARTED; });
	h.transport.call('step', 'do_step', STEP_ARGS);
	await flush(); await flush();
	assert.equal(h.transport.interrupts().length, 1);
	// The exec cell goes on before Codex handles our interrupt.
	h.transport.call('late', 'do_step', BLOCKING_ARGS);
	await flush(); await flush();
	assert.deepEqual(ran, ['step'], 'the late step never reaches the game');
	assert.match(h.transport.text('late'), /TURN_NOT_ACTIVE/);
	assert.equal(h.transport.interrupts().length, 1);
	await assert.rejects(h.agent.steer('urgent event: a zombie is 3 blocks away', { goalRevision: 1 }), notActive);
	assert.equal(h.transport.steers().length, 0);
	h.transport.complete('interrupted');
	await promise;
});

test('switch on: a steer the model has not sampled since keeps the turn open, until the model samples again', async (t) => {
	const h = await harness(t, true);
	const { promise } = await act(h, async (request) => (request.callId === 'look' ? LOOK_RESULT : STARTED));
	await h.agent.steer('urgent event: a zombie is 3 blocks away', { goalRevision: 1 });
	// A result published in the same cell goes back to the script, not to the model.
	h.transport.call('look', 'wait', { durationMs: 1 });
	await flush(); await flush();
	h.transport.call('step', 'do_step', STEP_ARGS);
	await flush(); await flush();
	assert.deepEqual(h.transport.interrupts(), [], 'the acked steer is still waiting for the model');
	modelSamples(h);
	h.transport.call('step2', 'do_step', STEP_ARGS);
	await flush(); await flush();
	assert.equal(h.transport.interrupts().length, 1, 'after the model sampled, a started step ends the turn');
	h.transport.complete('interrupted');
	await promise;
});

// Turn 1 reads facts and then starts a step in the same cell; turn 2 looks at the same facts.
async function lookThenStep(t, switchOn) {
	const h = await harness(t, switchOn);
	const first = await act(h, async (request) => (request.callId === 'look' ? LOOK_RESULT : STARTED));
	h.transport.call('look', 'wait', { durationMs: 1 });
	await flush(); await flush();
	h.transport.call('step', 'do_step', STEP_ARGS);
	await flush(); await flush();
	h.transport.complete(switchOn ? 'interrupted' : 'completed');
	await first.promise;
	const second = await act(h, async () => LOOK_RESULT);
	h.transport.call('look2', 'wait', { durationMs: 1 });
	await flush(); await flush();
	h.transport.complete();
	await second.promise;
	return { h, lookText: h.transport.text('look2') };
}

test('switch on: facts read earlier in a cell that ends early are sent again in full', async (t) => {
	const off = await lookThenStep(t, false);
	const on = await lookThenStep(t, true);
	assert.match(off.lookText, /"mode":"changes"/);
	assert.equal(on.h.transport.interrupts().length, 1);
	assert.doesNotMatch(on.lookText, /"mode":"changes"/);
	assert.match(on.lookText, /minecraft:stone/);
});

test('switch on: if the interrupt fails, the turn takes steers again', async (t) => {
	const h = await harness(t, true);
	const request = h.transport.request.bind(h.transport);
	h.transport.request = async (method, params) => {
		if (method === 'turn/interrupt') { h.transport.requests.push({ method, params }); throw new Error('interrupt refused'); }
		return request(method, params);
	};
	const { promise } = await act(h, async () => STARTED);
	h.transport.call('step', 'do_step', STEP_ARGS);
	await flush(); await flush();
	assert.equal(h.transport.interrupts().length, 1);
	await h.agent.steer('urgent event: a zombie is 3 blocks away', { goalRevision: 1 });
	assert.equal(h.transport.steers().length, 1);
	h.transport.complete();
	await promise;
});

test('switch on: a steer built while the turn ended is refused and drops the view baselines its input moved', async (t) => {
	const h = await harness(t, true);
	const first = await act(h, async () => LOOK_RESULT);
	h.transport.call('look', 'wait', { durationMs: 1 });
	await flush(); await flush();
	h.transport.complete();
	await first.promise;
	const built = gate();
	t.after(() => built.resolve());
	const second = await act(h, async () => STARTED);
	const steer = h.agent.steer(async () => { await built.promise; return 'urgent event: a zombie is 3 blocks away'; }, { goalRevision: 1 });
	void steer.catch(() => {});
	await flush();
	h.transport.call('step', 'do_step', STEP_ARGS);
	await flush(); await flush();
	assert.equal(h.transport.interrupts().length, 1);
	built.resolve();
	await assert.rejects(steer, notActive);
	h.transport.complete('interrupted');
	await second.promise;
	const third = await act(h, async () => LOOK_RESULT);
	h.transport.call('look3', 'wait', { durationMs: 1 });
	await flush(); await flush();
	h.transport.complete();
	await third.promise;
	assert.doesNotMatch(h.transport.text('look3'), /"mode":"changes"/);
});

test('switch on: a steer that rode an earlier result in the same cell keeps the turn open', async (t) => {
	const h = await harness(t, true);
	const obtain = gate();
	t.after(() => obtain.resolve());
	const { promise } = await act(h, async (request) => {
		if (request.callId === 'obtain') { await obtain.promise; return { state: 'SUCCEEDED' }; }
		return STARTED;
	});
	h.transport.call('obtain', 'do_step', BLOCKING_ARGS);
	await flush();
	const steer = h.agent.steer('urgent event: a zombie is 3 blocks away', { goalRevision: 1 });
	await flush();
	obtain.resolve();
	await steer;
	await flush(); await flush();
	assert.match(h.transport.text('obtain'), /a zombie is 3 blocks away/);
	// The script read the steer; the model has not. An aborted cell would hide it until the next wake.
	h.transport.call('step', 'do_step', STEP_ARGS);
	await flush(); await flush();
	assert.deepEqual(h.transport.interrupts(), []);
	h.transport.complete();
	await promise;
});
