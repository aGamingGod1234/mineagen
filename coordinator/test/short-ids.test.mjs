import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import test from 'node:test';

import { CodexService } from '../src/codex-service.mjs';
import { encodeModelFacts } from '../src/model-fact-encoding.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { ShortIds, activeShortIds, shortIdIndex } from '../src/short-ids.mjs';

const SESSION = '0c5b1a52-7d0e-4a51-9f63-2f1f0a7b1c11';
const AGENT = '3e9d2c41-55aa-4b0e-8a1f-77c0de9912ab'.slice(0, 32);
const action = (n, session = SESSION) => `native:${session}:${n}:${AGENT}:3`;
const ZOMBIE = 'c0ffee12-1111-4222-8333-444455556666';

function withSwitch(value, run) {
	const before = process.env.MINEAGEN_CODEX_SHORT_IDS;
	if (value === null) delete process.env.MINEAGEN_CODEX_SHORT_IDS; else process.env.MINEAGEN_CODEX_SHORT_IDS = value;
	try { return run(); } finally { if (before === undefined) delete process.env.MINEAGEN_CODEX_SHORT_IDS; else process.env.MINEAGEN_CODEX_SHORT_IDS = before; }
}

test('the model reads a short handle and the runtime gets the exact id back', () => {
	const ids = new ShortIds();
	const text = ids.shorten(JSON.stringify({ actionId: action(349), target: ZOMBIE, id: `observation-${SESSION}-12` }));
	assert.equal(text, '{"actionId":"a349","target":"c0ffee12","id":"observation-0c5b1a52-12"}');
	assert.equal(ids.shorten(text), text, 'shortening twice changes nothing');
	assert.deepEqual(ids.lengthen({ actionId: 'a349', arguments: { targetId: 'c0ffee12', timeoutMs: 5 }, inspectAfter: { baseId: 'observation-0c5b1a52-12' }, list: ['c0ffee12'] }),
		{ actionId: action(349), arguments: { targetId: ZOMBIE, timeoutMs: 5 }, inspectAfter: { baseId: `observation-${SESSION}-12` }, list: [ZOMBIE] });
});

test('ids in sentences, joined ids and full ids the model still sends all work', () => {
	const ids = new ShortIds();
	assert.equal(ids.shorten(`Body action ${action(7)} is still running; send after:"${action(7)}". Mob ${ZOMBIE}.`), 'Body action a7 is still running; send after:"a7". Mob c0ffee12.');
	assert.equal(ids.lengthen({ after: action(7) }).after, action(7));
});

test('an unknown handle, words and numbers pass through, and an untouched call is the same object', () => {
	const ids = new ShortIds();
	ids.shorten(action(7));
	const call = { actionId: 'a8', why: 'a7', arguments: { message: 'a7', x: 7 } };
	assert.equal(ids.lengthen(call), call);
	assert.equal(ids.lengthen(null), null);
	assert.equal(ids.lengthen(undefined), undefined);
});

test('two ids never share a handle', () => {
	const ids = new ShortIds();
	const twin = 'c0ffee12-9999-4222-8333-444455556666', other = '9c5b1a52-7d0e-4a51-9f63-2f1f0a7b1c11';
	const handles = [ZOMBIE, twin, action(7), action(7, other)].map((id) => ids.shorten(id));
	assert.deepEqual(handles, ['c0ffee12', 'c0ffee129', 'a7', 'a7x1']);
	assert.deepEqual(handles.map((id) => ids.lengthen(id)), [ZOMBIE, twin, action(7), action(7, other)]);
});

test('a handle can never be read back as a number', () => {
	const ids = new ShortIds();
	for (const id of ['12345678-1111-4222-8333-444455556666', '1234e567-1111-4222-8333-444455556666']) {
		const short = ids.shorten(id);
		assert.ok(Number.isNaN(Number(short)), short);
		assert.equal(ids.lengthen(short), id);
	}
});

test('old handles are forgotten at the limit, the newest kept', () => {
	const ids = new ShortIds({ max: 2 });
	for (const n of [1, 2, 3]) ids.shorten(action(n));
	assert.deepEqual(['a1', 'a2', 'a3'].map((id) => ids.lengthen(id)), ['a1', action(2), action(3)]);
});

test('off by default: no handles, and shared ids still go through the values table', () => {
	const value = { rows: Array.from({ length: 6 }, (_, n) => ({ n, a: { id: action(7), other: `x${n}` } })) };
	withSwitch(null, () => {
		assert.equal(activeShortIds(), null);
		assert.match(JSON.stringify(encodeModelFacts(value)), /\$ref/);
	});
	withSwitch('on', () => {
		const text = activeShortIds().shorten(JSON.stringify(encodeModelFacts(value)));
		assert.doesNotMatch(text, /\$ref|native:/);
		assert.equal(text.split('"a7"').length - 1, 6);
	});
});

test('a restored call passes the same checks as one written in full', () => {
	const ids = new ShortIds();
	ids.shorten(`${action(7)} ${ZOMBIE}`);
	const call = (actionId, targetId) => ({ actionId, goalRevision: 3, actionType: 'fight_target', arguments: { targetId, timeoutMs: 15000 } });
	assert.deepEqual(normalizeMinecraftToolCall('replaceAction', ids.lengthen(call('a7', 'c0ffee12'))), normalizeMinecraftToolCall('replaceAction', call(action(7), ZOMBIE)));
});

test('words for people stop before a handle, and only with the switch on', () => {
	withSwitch(null, () => assert.equal(shortIdIndex('Replacing a349 now'), -1));
	withSwitch('on', () => {
		assert.equal(shortIdIndex('Replacing a349 now'), 10);
		assert.equal(shortIdIndex('Fighting c0ffee12'), 9);
		assert.equal(shortIdIndex('Taking a look at 12 facades, then 3 a day'), -1);
	});
});

test('a Codex turn: handles out, exact ids in, full ids again with the switch off', async (t) => {
	const input = `event:\n${JSON.stringify({ event: 'x', running: action(7), mob: ZOMBIE })}`;
	const play = async (value, sent) => {
		const transport = Object.assign(new EventEmitter(), {
			calls: [], replies: [], start() {}, async stop() {}, async notify() {},
			async request(method, params) {
				this.calls.push({ method, params });
				if (method === 'account/read') return { account: { type: 'chatgpt' }, requiresOpenaiAuth: true };
				if (method === 'model/list') return { data: [{ id: 'gpt-6.2-sol', model: 'gpt-6.2-sol', displayName: 'Sol', hidden: false, isDefault: true, supportedReasoningEfforts: [{ reasoningEffort: 'low', description: 'Low' }], defaultReasoningEffort: 'low', serviceTiers: [{ id: 'priority', name: 'Priority' }] }], nextCursor: null };
				if (method === 'thread/start') return { thread: { id: 'thread-1' } };
				if (method === 'turn/start') return { turn: { id: 'turn-1' } };
				return {};
			},
			async respond(id, response) { this.replies.push(response); },
		});
		const seen = [], events = [], recorded = [];
		const before = process.env.MINEAGEN_CODEX_SHORT_IDS;
		if (value === null) delete process.env.MINEAGEN_CODEX_SHORT_IDS; else process.env.MINEAGEN_CODEX_SHORT_IDS = value;
		const service = new CodexService({ cwd: process.cwd() }, { transport });
		try {
			const agent = await service.createAgent({ agentId: 'agent-short', model: 'gpt-6.2-sol', reasoningEffort: 'low', serviceTier: 'priority' }, { controlProtocol: 'native_tools' });
			await agent.setGoalRevision(3);
			const turn = agent.act(input, { goalRevision: 3, captureCalls: { now: () => 0, onEvent: (event) => recorded.push(event) }, onVerbose: (_stage, event) => events.push(event),
				executeTool: async ({ tool }) => { seen.push(tool); return { state: 'RUNNING', actionId: action(8), message: `Replaced ${action(7)}` }; } });
			await new Promise((resolve) => setImmediate(resolve));
			transport.emit('serverRequest', { id: 5, method: 'item/tool/call', params: { threadId: 'thread-1', turnId: 'turn-1', callId: 'c1', tool: 'replaceAction', arguments: sent } });
			await new Promise((resolve) => setImmediate(resolve));
			transport.emit('notification', { method: 'turn/completed', params: { threadId: 'thread-1', turn: { id: 'turn-1', status: 'completed' } } });
			await turn;
		} finally {
			await service.stop();
			if (before === undefined) delete process.env.MINEAGEN_CODEX_SHORT_IDS; else process.env.MINEAGEN_CODEX_SHORT_IDS = before;
		}
		return { seen, record: JSON.stringify(recorded), read: transport.calls.find(({ method }) => method === 'turn/start').params.input[0].text, reply: transport.replies[0].contentItems[0].text, restored: events.filter((event) => event.includes('native_provider_short_ids_restored')).length };
	};
	const call = (actionId, targetId) => ({ actionId, goalRevision: 3, actionType: 'fight_target', arguments: { targetId, timeoutMs: 15000 } });
	const off = await play(null, call(action(7), ZOMBIE));
	const on = await play('on', call('a7', 'c0ffee12'));
	assert.deepEqual(on.seen, off.seen, 'the runtime is asked for exactly the same thing');
	assert.equal(on.seen[0].actionId, action(7));
	assert.match(off.read, /native:/);
	assert.match(on.read, /"running":"a7","mob":"c0ffee12"/);
	assert.match(on.reply, /"a8"/);
	assert.match(on.reply, /Replaced a7/);
	assert.doesNotMatch(on.read + on.reply, /native:/);
	assert.match(off.reply, /native:/);
	assert.match(on.record, /native:/);
	assert.equal(on.record, off.record, 'the recording reads the same on and off');
	assert.deepEqual([off.restored, on.restored], [0, 1]);
});
