import assert from 'node:assert/strict';
import test from 'node:test';
import { setImmediate } from 'node:timers/promises';
import { CodexService } from '../src/codex-service.mjs';
import { ModelNotebook } from '../src/model-notebook.mjs';
import { FakeSharedTransport } from './fixtures/codex-service-fixture.mjs';
import { createDynamicCoordinator, DEATH, eventually, factToWireObservation, FakeBridge, record } from './fixtures/dynamic-main-fixture.mjs';

// Real planner, coordinator, native runtime and provider response writer. Only the two transports are simulated.
async function deathTurn(t, { tool = 'act', actionType = 'respawn', holdSend = false, inspectAfter } = {}) {
	const transport = new FakeSharedTransport();
	transport.autoComplete = false;
	const codexService = new CodexService({ cwd: process.cwd() }, { transport });
	const bridge = new FakeBridge();
	const sent = type => bridge.sent.filter(packet => packet.type === type);
	const publication = Promise.withResolvers();
	if (holdSend) {
		const send = bridge.send.bind(bridge);
		bridge.send = async (...args) => {
			await send(...args);
			if (args[0] === 'action_command') await publication.promise;
		};
	}
	const agentId = 'agent-a';
	const coordinator = createDynamicCoordinator({ bridge: { port: 25570, secret: 's'.repeat(32) }, codex: { controlProtocol: 'native_tools' } },
		{ bridge, codexService, minecraftWorkspace: {} });
	const results = [], errors = [], acks = [];
	bridge.acknowledgeActionResult = async (_, payload) => { acks.push(payload); };
	coordinator.on('actionResult', message => results.push(message.payload));
	coordinator.on('runtimeError', error => errors.push(error.code));
	await coordinator.start();
	t.after(async () => { publication.resolve(); await coordinator.stop(); });
	bridge.emit('ready', { serverInstanceId: 'test', registry: [{ ...record(), state: 'STARTING', goalRevision: 1, currentGoal: 'Survive.' }] });
	await eventually(() => sent('agent_ready').length === 1);
	function emit(type, payload, connectionEpoch = bridge.connectionEpoch) {
		let released;
		bridge.emit(type, { agentId, payload, connectionEpoch, waitUntil(promise) { released = promise; } });
		return released;
	}
	await emit('goal_control', { operation: 'dead', goalRevision: 1, death: DEATH, updatedAtEpochMs: 2 });
	await eventually(() => transport.turnSequence === 1);
	const call = (callId, name, args, turnId = 'turn-1') => transport.emit('serverRequest', { id: callId, method: 'item/tool/call',
		params: { threadId: 'thread-1', turnId, callId, tool: name, arguments: args } });
	const replies = (id = 'body') => transport.calls.filter(c => c.method === '$respond' && c.id === id).map(c => JSON.parse(c.result.contentItems[0].text));
	call('body', tool, { actionType, arguments: actionType === 'wait' ? { durationMs: 1000 } : {}, ...(inspectAfter && { inspectAfter }) });
	await eventually(() => sent('action_command').length === 1 || replies().length > 0);
	assert.equal(sent('action_command').length, 1, JSON.stringify(replies()));
	const { actionId, traceId } = sent('action_command')[0].payload;
	const terminal = { goalRevision: 1, actionId, commandId: actionId, traceId, actionType, state: 'SUCCEEDED',
		reasonCode: 'VANILLA_RESPAWNED', message: 'Respawned', elapsedMs: 5, observedAtEpochMs: 4 };
	const receipt = (fields, epoch) => emit('action_result', { ...terminal, ...fields }, epoch);
	const respawn = () => emit('goal_control', { operation: 'respawn', goalRevision: 1, resumeGoal: true, updatedAtEpochMs: 3 });
	const observe = () => emit('observation', factToWireObservation({ player: { x: 5, y: 70, z: 5 } }, 1, 2, true, 5));
	async function reply(id = 'body') {
		await eventually(() => replies(id).length > 0);
		assert.equal(replies(id).length, 1);
		return replies(id)[0];
	}
	return { bridge, transport, emit, sent, results, errors, acks, call, replies, reply, terminal, receipt, respawn, observe, publication };
}

for (const first of ['control', 'receipt']) {
	test(`act returns one confirmed respawn with ${first} first and releases the next body`, async t => {
		const run = await deathTurn(t);
		const ingress = first === 'control' ? [run.respawn(), run.receipt()] : [run.receipt(), run.respawn()];
		await Promise.all([...ingress, run.receipt(), run.observe()]);
		const result = await run.reply();
		assert.equal(result.reasonCode, 'VANILLA_RESPAWNED');
		assert.equal(result.state, 'SUCCEEDED');
		assert.equal(run.results.length, 1);
		assert.equal(run.sent('action_cancel').length, 0);
		run.call('old', 'observe', {});
		assert.equal((await run.reply('old')).reasonCode, 'STALE_PLAN');
		run.transport.complete('thread-1', 'turn-1');
		await eventually(() => run.transport.turnSequence === 2);
		run.call('new', 'observe', {}, 'turn-2');
		assert.equal((await run.reply('new')).observation.player.health, 20);
		run.call('status', 'actionStatus', { actionId: run.terminal.actionId }, 'turn-2');
		assert.equal((await run.reply('status')).state, 'UNKNOWN_ACTION');
		assert.equal(run.replies().length, 1);
		assert.equal(run.sent('action_command').length, 1);
		assert.deepEqual(run.errors, []);
	});
}

for (const [name, fields] of [['reason', { reasonCode: 'RESULT_UNREADABLE' }], ['trace', { traceId: null }]]) {
	test(`a respawn whose ${name} the bridge could not read is still told of and confirmed`, async t => {
		const run = await deathTurn(t), change = 'traceId' in fields ? { traceId: run.terminal.actionId } : fields;
		await Promise.all([run.respawn(), run.receipt(change), run.observe()]);
		assert.equal((await run.reply()).state, 'SUCCEEDED');
		await eventually(() => run.acks.length > 0);
		assert.deepEqual(run.errors, []);
	});
}

test('separate bridge batches with a fresh observation and irrelevant receipts before the match', async t => {
	const run = await deathTurn(t);
	t.mock.timers.enable({ apis: ['setTimeout'] });
	await run.respawn();
	await run.observe();
	t.mock.timers.tick(100);
	run.receipt({}, run.bridge.connectionEpoch + 1);
	run.receipt({ goalRevision: 0 });
	run.receipt({ actionId: 'older', commandId: 'older' });
	run.receipt({ actionType: 'wait' });
	run.receipt({ commandId: 'wrong' });
	run.receipt({ traceId: 'older' });
	run.receipt({ reasonCode: 'OTHER_SUCCESS' });
	await setImmediate();
	assert.deepEqual(run.replies(), []);
	await run.receipt();
	assert.equal((await run.reply()).reasonCode, 'VANILLA_RESPAWNED');
	assert.deepEqual(run.results, [run.terminal]);
	await eventually(() => run.acks.length > 0);
	assert.deepEqual(run.acks, [run.terminal]);
});

test('delayed storage holds the acknowledgement without holding the reply or the new body', async t => {
	const run = await deathTurn(t);
	const gate = Promise.withResolvers();
	const original = ModelNotebook.prototype.recordReceipt;
	const writes = t.mock.method(ModelNotebook.prototype, 'recordReceipt', async function (...args) {
		await gate.promise;
		return original.apply(this, args);
	});
	try {
		await run.respawn();
		await Promise.all([run.receipt(), run.receipt(), run.observe()]);
		assert.equal((await run.reply()).state, 'SUCCEEDED');
		assert.equal(writes.mock.callCount(), 1);
		assert.deepEqual(run.acks, []);
	} finally { gate.resolve(); }
	await eventually(() => run.acks.length > 0);
	assert.deepEqual(run.acks, [run.terminal]);
});

test('respawn cannot carry a follow-up inspection from the old turn into the new body', async t => {
	const run = await deathTurn(t, { inspectAfter: { section: 'hud' } });
	run.bridge.automaticInspections = false;
	await run.respawn();
	await run.receipt();
	await eventually(() => run.replies().length || run.sent('inspection_request').length);
	assert.equal(run.sent('inspection_request').length, 0);
	const result = await run.reply();
	assert.equal(result.reasonCode, 'VANILLA_RESPAWNED');
	assert.equal(result.inspected.reasonCode, 'STALE_NATIVE_TOOL');
});

for (const [state, reasonCode] of [['FAILED', 'RESPAWN_REJECTED'], ['CANCELLED', 'ACTION_CANCELLED'], ['TIMED_OUT', 'ACTION_TIMEOUT']]) {
	for (const first of ['control', 'receipt']) {
		test(`preserves a real ${state} respawn with ${first} first`, async t => {
			const run = await deathTurn(t);
			const fail = () => run.receipt({ state, reasonCode, message: 'Respawn did not complete' });
			await Promise.all(first === 'control' ? [run.respawn(), fail()] : [fail(), run.respawn()]);
			const result = await run.reply();
			assert.equal(result.reasonCode, reasonCode);
			assert.equal(result.state, state);
			assert.equal(run.results.length, 1);
			assert.equal(run.sent('action_cancel').length, 0);
		});
	}
}

test('a missing receipt releases the caller and the next turn without credit, even with a late replay', async t => {
	const run = await deathTurn(t);
	t.mock.timers.enable({ apis: ['setTimeout'] });
	await Promise.all([run.respawn(), run.observe()]);
	t.mock.timers.tick(1499);
	await setImmediate();
	assert.deepEqual(run.replies(), []);
	t.mock.timers.tick(1);
	const reply = await run.reply();
	assert.equal(reply.reasonCode, 'NATIVE_ACTION_CANCELLED');
	assert.equal(reply.failure.changed, 'unknown');
	run.transport.complete('thread-1', 'turn-1');
	await eventually(() => run.transport.turnSequence === 2);
	await run.receipt();
	await eventually(() => run.acks.length === 1);
	assert.equal(run.results.length, 0);
	assert.equal(run.replies().length, 1);
	assert.equal(run.sent('action_command').length, 1);
});

test('a second death with the same goal fences the old receipt', async t => {
	const run = await deathTurn(t);
	await run.respawn();
	await run.emit('goal_control', { operation: 'dead', goalRevision: 1, death: { ...DEATH, diedAtEpochMs: 6 }, updatedAtEpochMs: 6 });
	await eventually(() => run.transport.turnSequence === 2);
	run.call('retry', 'act', { actionType: 'respawn', arguments: {} }, 'turn-2');
	await eventually(() => run.sent('action_command').length === 2);
	const { actionId, traceId } = run.sent('action_command')[1].payload;
	await run.respawn();
	await run.receipt();
	assert.equal(run.results.length, 0);
	assert.deepEqual(run.replies('retry'), []);
	await run.receipt({ actionId, traceId, commandId: actionId });
	assert.equal((await run.reply('retry')).reasonCode, 'VANILLA_RESPAWNED');
	assert.deepEqual(run.results.map(r => r.actionId), [actionId]);
});

test('disconnect retires delivery even if the receipt replays on the new connection', async t => {
	const run = await deathTurn(t);
	await run.respawn();
	run.bridge.emit('disconnected', { connectionEpoch: 1 });
	await setImmediate();
	run.bridge.emit('ready', { connectionEpoch: 2, serverInstanceId: 'test',
		registry: [{ ...record(), state: 'STARTING', goalRevision: 1, currentGoal: 'Survive.' }] });
	await eventually(() => run.sent('agent_ready').some(packet => packet.connectionEpoch === 2));
	run.receipt({}, 1);
	await run.receipt({}, 2);
	assert.equal(run.results.length, 0);
	assert.ok(run.replies().every(result => result.state !== 'SUCCEEDED'));
});

test('a newer goal immediately retires the pending respawn', async t => {
	const run = await deathTurn(t);
	const control = run.respawn();
	const replaced = run.emit('goal_control', { operation: 'replace', goalRevision: 2, goal: 'Wait.', updatedAtEpochMs: 6 });
	await Promise.all([control, replaced, run.receipt()]);
	assert.equal(run.results.length, 0);
	assert.ok(run.replies().every(result => result.state !== 'SUCCEEDED'));
	assert.equal(run.sent('action_command').length, 1);
});

test('respawn does not rescue another action with a matching id', async t => {
	const run = await deathTurn(t, { actionType: 'wait' });
	await Promise.all([run.respawn(), run.receipt({ actionType: 'respawn' })]);
	assert.equal((await run.reply()).reasonCode, 'NATIVE_ACTION_CANCELLED');
	assert.equal(run.results.length, 0);
	assert.equal(run.sent('action_cancel').length, 1);
});

for (const first of ['control', 'receipt']) {
	test(`startAction with ${first} first keeps its single running reply`, async t => {
		const run = await deathTurn(t, { tool: 'startAction' });
		assert.equal((await run.reply()).state, 'RUNNING');
		run.transport.complete('thread-1', 'turn-1');
		await setImmediate();
		await Promise.all(first === 'control' ? [run.respawn(), run.receipt()] : [run.receipt(), run.respawn()]);
		await run.observe();
		await eventually(() => run.transport.turnSequence === 2);
		assert.equal(run.replies().length, 1);
		assert.equal(run.results.length, 1);
		assert.equal(run.sent('action_command').length, 1);
		assert.equal(run.sent('action_cancel').length, 0);
	});

	test(`startAction with ${first} first sees the terminal if the send is still pending`, async t => {
		const run = await deathTurn(t, { tool: 'startAction', holdSend: true });
		await Promise.all(first === 'control' ? [run.respawn(), run.receipt()] : [run.receipt(), run.respawn()]);
		const result = await run.reply();
		assert.equal(result.state, 'SUCCEEDED');
		assert.equal(result.reasonCode, 'VANILLA_RESPAWNED');
		assert.equal(result.actionId, run.terminal.actionId);
		run.publication.reject(new Error('Socket drain failed after receipt'));
		await setImmediate();
		run.transport.complete('thread-1', 'turn-1');
		await run.observe();
		await eventually(() => run.transport.turnSequence === 2);
		run.call('status', 'actionStatus', { actionId: run.terminal.actionId }, 'turn-2');
		assert.equal((await run.reply('status')).state, 'UNKNOWN_ACTION');
		assert.equal(run.replies().length, 1);
		assert.equal(run.sent('action_cancel').length, 0);
	});
}

test('a delayed background receipt cannot take the body from a new action', async t => {
	const run = await deathTurn(t, { tool: 'startAction' });
	assert.equal((await run.reply()).state, 'RUNNING');
	run.transport.complete('thread-1', 'turn-1');
	await run.respawn();
	await run.observe();
	await eventually(() => run.transport.turnSequence === 2);
	run.call('walk', 'startAction', { actionType: 'move_to', arguments: { x: 7, y: 70, z: 5, tolerance: 1 } }, 'turn-2');
	const walk = await run.reply('walk');
	assert.equal(walk.state, 'RUNNING', JSON.stringify(walk));
	await run.receipt();
	run.call('status', 'actionStatus', {}, 'turn-2');
	assert.equal((await run.reply('status')).actionId, walk.actionId);
	assert.equal(run.replies().length, 1);
	assert.equal(run.sent('action_cancel').length, 0);
	assert.deepEqual(run.results, [run.terminal]);
});

test('a rejection without a new body leaves the same death turn free to try again', async t => {
	const run = await deathTurn(t);
	await run.receipt({ state: 'FAILED', reasonCode: 'RESPAWN_REJECTED', message: 'Respawn did not complete' });
	assert.equal((await run.reply()).reasonCode, 'RESPAWN_REJECTED');
	run.call('retry', 'act', { actionType: 'respawn', arguments: {} });
	await eventually(() => run.sent('action_command').length === 2);
	const { actionId, traceId } = run.sent('action_command')[1].payload;
	await run.respawn();
	await run.receipt({ actionId, traceId, commandId: actionId });
	assert.equal((await run.reply('retry')).reasonCode, 'VANILLA_RESPAWNED');
	assert.equal(run.replies().length, 1);
});


test('separate respawn batches can straddle a busy server tick without cancelling the confirmed action', async t => {
	const run = await deathTurn(t);
	t.mock.timers.enable({ apis: ['setTimeout'] });
	await Promise.all([run.respawn(), run.observe()]);
	t.mock.timers.tick(300);
	await setImmediate();
	assert.deepEqual(run.replies(), []);
	await run.receipt();
	assert.equal((await run.reply()).reasonCode, 'VANILLA_RESPAWNED');
	t.mock.timers.tick(1500);
	assert.equal(run.replies().length, 1);
	assert.equal(run.sent('action_cancel').length, 0);
});
