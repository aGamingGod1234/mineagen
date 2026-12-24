import assert from 'node:assert/strict';
import fsPromises, { mkdtemp, rm } from 'node:fs/promises';
import { syncBuiltinESMExports } from 'node:module';
import { join } from 'node:path';
import test from 'node:test';
import { bulkTempRoot } from './fixtures/bulk-temp-root.mjs';

// The disk of the mailbox stops at the door while `held` is a promise; everything else goes on.
let held = null, slow = 0;
const rename = fsPromises.rename, pause = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
fsPromises.rename = async (from, to) => { if (/[\\/]pending-/.test(String(to))) { await held; if (slow > 0) await pause(slow); } return rename(from, to); };
syncBuiltinESMExports();
const { MessageIntake, lostMessagesLine } = await import('../src/message-intake.mjs');
const { event, fixture, gate, record, until } = await import('./fixtures/runtime-inbox-fixture.mjs');
const SWITCH = 'MINEAGEN_MESSAGES_SAVED_TOGETHER', LONG = { timeout: 120_000 };

async function bot(t, together, handlers = {}) {
	const memoryDirectory = await mkdtemp(join(bulkTempRoot, 'message-intake-')), before = process.env[SWITCH];
	process.env[SWITCH] = together ? 'on' : 'off';
	const run = await fixture({ memoryDirectory, ...handlers });
	if (before === undefined) delete process.env[SWITCH]; else process.env[SWITCH] = before;
	t.after(async () => { await run.coordinator.stop(); await rm(memoryDirectory, { recursive: true, force: true, maxRetries: 10 }); });
	const heard = () => run.calls.filter((call) => call.accepted).flatMap((call) => call.conversation.entries.map((entry) => entry.sequence));
	return { ...run, heard, say: (n, revision = 0) => run.bridge.deliver('conversation_event', event(n, false, revision)) };
}
function stopDisk() {
	let open;
	held = new Promise((resolve) => { open = resolve; });
	return () => { held = null; open(); };
}
const settledSoon = (promise) => Promise.race([promise.then(() => true), new Promise((resolve) => setTimeout(resolve, 400, false))]);

for (const together of [true, false]) test(`messages that wait for the disk ${together ? 'hold up nothing else' : 'hold up everything else (switch off)'}`, LONG, async (t) => {
	const { say, bridge, heard, errors } = await bot(t, together);
	await say(1);
	await until(() => heard().includes(1), 'the first message');
	const open = stopDisk(), saying = [2, 3, 4, 5].map((n) => say(n));
	const started = bridge.deliver('goal_control', { operation: 'start', goalRevision: 1, updatedAtEpochMs: 100, goal: 'Build a fence.' });
	assert.equal(await settledSoon(started), together);
	assert.equal(await settledSoon(Promise.race(saying)), false, 'none is called taken before it is saved');
	assert.deepEqual(heard(), [1]);
	open();
	await Promise.all([started, ...saying]);
	await until(() => heard().length >= 5, 'every message');
	assert.deepEqual(heard(), [1, 2, 3, 4, 5]);
	assert.deepEqual(errors, []);
});

test('a wake between waiting messages keeps its place, and a message behind it waits for it', LONG, async (t) => {
	const { say, bridge, heard, errors } = await bot(t, true);
	const open = stopDisk();
	const wake = bridge.deliver.bind(bridge, 'conversation_wake', { transactionId: 'wake-3', event: event(3, false), control: { operation: 'start', goalRevision: 1, updatedAtEpochMs: 100, goal: 'Build a fence.' } });
	const all = [say(1), say(2), wake(), say(4, 1), say(5, 1)];
	open();
	await Promise.all(all);
	await until(() => heard().length >= 5, 'every message');
	assert.deepEqual(heard(), [1, 2, 3, 4, 5]);
	assert.equal(bridge.sent.filter(({ type }) => type === 'conversation_wake_ack').length, 1);
	assert.deepEqual(errors, []);
});

test('the link closes while messages wait: what was saved is read on the next link, once', LONG, async (t) => {
	const { say, bridge, heard } = await bot(t, true);
	const open = stopDisk(), all = [say(1), say(2)];
	bridge.emit('disconnected', { connectionEpoch: 1 });
	open();
	await Promise.all(all);
	const again = { agentId: 'agent-a', provider: 'codex', model: 'gpt-6-astra', reasoningEffort: 'high', serviceTier: 'priority', state: 'IDLE', goalRevision: 0, queue: [] };
	bridge.emit('ready', { serverInstanceId: 'r17-server', connectionEpoch: 2, registry: [again] });
	await until(() => heard().length >= 2, 'both on the next link');
	assert.deepEqual(heard(), [1, 2]);
	assert.deepEqual(bridge.sent.filter(({ type }) => type === 'agent_notice'), []);
});

test('the game starts anew while messages wait: none is read, all are told', LONG, async (t) => {
	const { say, bridge, heard } = await bot(t, true);
	const open = stopDisk(), all = [say(1), say(2)];
	bridge.emit('disconnected', { connectionEpoch: 1 });
	open();
	await Promise.all(all);
	bridge.emit('ready', { serverInstanceId: 'r18-server', connectionEpoch: 2, registry: [record()] });
	await until(() => bridge.sent.some(({ type }) => type === 'agent_notice'), 'the notice');
	assert.deepEqual(bridge.sent.filter(({ type }) => type === 'agent_notice').map(({ payload }) => payload.message), ['2 messages to me were lost. Please say them again.']);
	assert.deepEqual(heard(), []);
});

for (const looks of [false, true]) test(`the game closes while the bot ${looks ? 'only looks around after a message: it is told as lost' : 'answers a message: nobody is asked to say it again'}`, LONG, async (t) => {
	const ended = gate();
	t.after(() => ended.resolve());
	const { say, bridge, calls } = await bot(t, true, { start: async (_call, _calls, request) => {
		void request.executeTool({ agentId: 'agent-a', goalRevision: 0, turnId: 'turn', callId: 'call', tool: looks ? { kind: 'observe' } : { kind: 'action', actionType: 'chat', arguments: { message: 'Coming!', audience: 'direct', recipientId: '11111111-1111-4111-8111-111111111111' } } }).catch(() => {});
		await ended.promise;
	} });
	await say(1);
	await until(() => bridge.sent.some(({ type }) => type === (looks ? 'inspection_request' : 'action_command')), 'the action');
	assert.equal(calls[0].accepted, false, 'the turn still runs');
	const open = stopDisk(), late = say(2);
	bridge.emit('disconnected', { connectionEpoch: 1 });
	open();
	await late;
	bridge.emit('ready', { serverInstanceId: 'r18-server', connectionEpoch: 2, registry: [record()] });
	await until(() => bridge.sent.some(({ type }) => type === 'agent_notice'), 'the notice');
	assert.deepEqual(bridge.sent.filter(({ type }) => type === 'agent_notice').map(({ payload }) => payload.message), [looks ? '2 messages to me were lost. Please say them again.' : 'A message to me was lost. Please say it again.']);
});

for (const answer of ['accepted', null]) test(`the game closes after the bot asked for a task${answer ? ' and got it: nobody is asked to say it again' : ', without an answer: the task is told as lost'}`, LONG, async (t) => {
	const ended = gate();
	t.after(() => ended.resolve());
	const { bridge, calls } = await bot(t, true, { start: async (_call, _calls, request) => {
		void request.executeTool({ agentId: 'agent-a', goalRevision: 0, turnId: 'turn', callId: 'call', tool: { kind: 'take_task' } }).catch(() => {});
		await ended.promise;
	} });
	const say = (n) => bridge.deliver('conversation_event', { ...event(n, false), operator: true, sourceId: '11111111-1111-4111-8111-111111111111' });
	await say(1);
	const asked = () => bridge.sent.find(({ type }) => type === 'task_request');
	await until(asked, 'the task');
	// The order the game sends them in: the goal starts before the answer.
	if (answer) await bridge.deliver('goal_control', { operation: 'start', goalRevision: 1, updatedAtEpochMs: 100, goal: 'Build a fence.' });
	if (answer) bridge.emit('task_request_result', { agentId: 'agent-a', payload: { requestId: asked().payload.requestId, status: answer, reasonCode: 'TASK_STARTED', message: 'Started.', goalRevision: 1 } });
	await pause(50);
	assert.equal(calls[0].accepted, false, 'the turn still runs');
	const open = stopDisk(), late = say(2);
	bridge.emit('disconnected', { connectionEpoch: 1 });
	open();
	await late;
	bridge.emit('ready', { serverInstanceId: 'r18-server', connectionEpoch: 2, registry: [record()] });
	await until(() => bridge.sent.some(({ type }) => type === 'agent_notice'), 'the notice');
	assert.deepEqual(bridge.sent.filter(({ type }) => type === 'agent_notice').map(({ payload }) => payload.message), [answer ? 'A message to me was lost. Please say it again.' : '2 messages to me were lost. Please say them again.']);
});

test('a crowd that never stops talking is heard while it talks, in a turn that is already running', LONG, async (t) => {
	const ended = gate(), { say, heard, calls } = await bot(t, true, { start: () => ended.promise });
	await say(1);
	await until(() => calls.length === 1, 'the turn');
	const all = [];
	let ticks = 0;
	// A slow disk: a note for the model takes longer to put together than the next message takes to come. The disk itself keeps up.
	slow = 25;
	try {
		for (let n = 2; n <= 200 && !heard().some((heardOne) => heardOne > 1); n++) { all.push(say(n)); ticks = n; await pause(40); }
	} finally { slow = 0; ended.resolve(); }
	await Promise.all(all);
	t.diagnostic(`heard after ${ticks} messages, ${calls.length} calls`);
	assert.ok(ticks < 200, 'heard only once the crowd was quiet');
});

test('a saved message wakes a bot at rest as soon as its full queue has room', LONG, async () => {
	const heard = [], reports = [], timers = [], calls = [];
	let room = false;
	const intake = new MessageIntake({ known: () => true, queues: new Map(), report: (_id, error) => reports.push(error.code), tell: async () => { assert.fail('nothing is lost'); },
		admit: async () => true, heard: ({ n }) => heard.push(n), setTimer: (run, ms) => { calls.push(ms); timers.push(run); return timers.length; }, clearTimer() {},
		enqueue: async (_id, operation) => { if (!room) throw Object.assign(new Error('full'), { code: 'AGENT_EVENT_BACKPRESSURE' }); return operation(); } });
	const tick = async () => { for (const run of timers.splice(0)) await run(); };
	await Promise.all([1, 2, 3].map((n) => intake.take({ agentId: 'a', n }, 1)));
	assert.equal(timers.length, 1, 'one clock for all of them');
	await tick(); await tick();
	assert.deepEqual([heard, calls], [[], [250, 500, 1_000]]);
	room = true;
	await tick();
	assert.deepEqual([heard, timers.length], [[1, 2, 3], 0]);
	await intake.take({ agentId: 'a', n: 4 }, 1);
	assert.deepEqual(heard, [1, 2, 3, 4]);
});

for (const together of [true, false]) test(`a message the bot cannot take is ${together ? 'told to the game' : 'lost in silence (switch off)'}`, LONG, async (t) => {
	const { say, bridge } = await bot(t, together);
	await say(5);
	await say(4).catch((error) => assert.equal(error.code, 'CONVERSATION_OUT_OF_ORDER'));
	bridge.emit('conversationDropped', { agentId: 'agent-a', payload: event(6, false), error: Object.assign(new Error('full'), { code: 'CONVERSATION_BACKPRESSURE' }), connectionEpoch: 1 });
	await new Promise((resolve) => setTimeout(resolve, 20));
	const notices = bridge.sent.filter(({ type }) => type === 'agent_notice');
	// The second loss waits to be told with those after it.
	assert.deepEqual(notices.map(({ agentId, payload }) => [agentId, payload]), together ? [['agent-a', { severity: 'warning', code: 'MESSAGES_NOT_TAKEN', message: 'A message to me was lost. Please say it again.' }]] : []);
});

test('a loss counted before the bot is listed again is told once it is, one of a bot that is gone is dropped, and one only overheard is none', async () => {
	const told = [], known = new Set(), timers = [];
	const intake = new MessageIntake({ known: (id) => known.has(id), setTimer: (run) => { timers.push(run); return timers.length; }, clearTimer() {}, tell: async (agentId, { message: line }) => told.push([agentId, line]) });
	const tick = async () => { for (const run of timers.splice(0)) run(); await new Promise((resolve) => setImmediate(resolve)); };
	intake.missed({ agentId: 'a', payload: { ...event(1, false), scope: 'public' } }, null);
	assert.equal(timers.length, 0, 'nobody said it to the bot');
	intake.lost('a', null, 2);
	await tick();
	intake.missed({ agentId: 'a', payload: { ...event(2, false), wakes: false } }, null);
	assert.deepEqual(told, []);
	known.add('a');
	await tick();
	assert.deepEqual(told.splice(0), [['a', '3 messages to me were lost. Please say them again.']]);
	known.delete('a');
	intake.lost('a', null);
	for (let n = 0; n < 20; n++) await tick();
	known.add('a');
	await tick();
	assert.deepEqual([told, timers.length], [[], 0]);
});

test('every lost message is in exactly one line, also when the link is down for a while', async () => {
	const told = [], timers = [], loss = (code) => Object.assign(new Error(code), { code });
	let linked = true;
	const known = new Set(['a', 'b']);
	const intake = new MessageIntake({ known: (id) => known.has(id), setTimer: (run) => { timers.push(run); return timers.length; }, clearTimer() {},
		tell: async (agentId, { message: line }) => { if (!linked) throw loss('STALE_CONNECTION_EPOCH'); told.push([agentId, line]); } });
	const tick = async () => { await new Promise((resolve) => setImmediate(resolve)); for (const run of timers.splice(0)) run(); await new Promise((resolve) => setImmediate(resolve)); };
	const full = loss('CONVERSATION_BACKPRESSURE'), disk = loss('CONVERSATION_STORAGE_FAILED');
	for (let n = 0; n < 4; n++) intake.lost('a', full);
	intake.lost('b', disk);
	intake.lost('a', loss('STALE_PLAN'));
	await tick();
	const many = ' because too many came at once. Please say';
	assert.deepEqual(told.splice(0), [['a', `A message to me was lost${many} it again.`], ['b', 'A message to me was lost because it could not be saved. Please say it again.'], ['a', `3 messages to me were lost${many} them again.`]]);
	await tick();
	assert.equal(timers.length, 0, 'nothing more to tell, no clock left');
	linked = false;
	intake.lost('a', full);
	await tick(); await tick();
	intake.lost('a', disk);
	linked = true;
	await tick(); await tick();
	assert.deepEqual(told.splice(0), [['a', '2 messages to me were lost. Please say them again.']]);
	known.delete('a');
	intake.lost('a', full);
	intake.close();
	intake.lost('b', full);
	await tick(); await tick();
	assert.deepEqual(told, [], 'a bot that is gone and a closed program tell nothing');
	assert.equal(lostMessagesLine(2, new Set([disk.code])), '2 messages to me were lost because they could not be saved. Please say them again.');
});
