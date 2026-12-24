import assert from 'node:assert/strict';
import test from 'node:test';
import { chatLine, givesTask } from '../src/chat-lines.mjs';
import { TaskRequests } from '../src/task-requests.mjs';
import { validateProtocolV2Payload } from '../src/protocol-v2.mjs';
import { conversationWakes, canonicalConversationEntry } from '../src/conversation-memory.mjs';
import { buildNativeEventInput } from '../src/dynamic-main.mjs';
import { renderWake } from '../src/decision-eval/render.mjs';
import { factToWireObservation } from './fixtures/dynamic-main-fixture.mjs';

const OPERATOR = '11111111-1111-4111-8111-111111111111';
const ON = { MINEAGEN_CHAT_SIDE_JOBS: 'on' };
const message = (extra = {}) => ({ sequence: 4, kind: 'player_message', sourceId: OPERATOR, recipientId: 'agent-a', scope: 'public', text: 'get me some food',
	goalRevision: 2, observedAtEpochMs: 1, operator: true, ...extra });

test('ordinary chat meant for the bot wakes it, reaches the AI marked toYou, and an operator may give a task with it', () => {
	const entry = canonicalConversationEntry(validateProtocolV2Payload('conversation_event', message({ wakes: true })));
	assert.equal(conversationWakes(entry), true);
	assert.equal(conversationWakes(canonicalConversationEntry(message())), false);
	const input = buildNativeEventInput({ agentId: 'agent-a', goalRevision: 2, currentGoal: null }, { event: 'player_message', trigger: 'conversation', conversationOnly: true,
		observation: {}, conversation: { mode: 'unread', baseSequence: 0, nextSequence: 4, entries: [entry] } });
	const shown = JSON.parse(input.slice(input.indexOf('\n') + 1)).conversation.entries[0];
	assert.equal(shown.toYou, true);
	assert.equal(Object.hasOwn(shown, 'wakes'), false);
	assert.match(input, /marked toYou/);
	assert.equal(givesTask(shown), true);
	assert.equal(givesTask({ ...shown, toYou: undefined }), false);
});

test('the side-job line is there only for an operator, at work, with the switch on', () => {
	const direct = message({ scope: 'direct' });
	assert.match(chatLine([direct], { busy: true, environment: ON }), /your goal goes on after/);
	assert.equal(chatLine([direct], { busy: true, environment: {} }), null);
	assert.equal(chatLine([direct], { busy: false, environment: ON }), null);
	assert.equal(chatLine([{ ...direct, operator: undefined }], { busy: true, environment: ON }), null);
	assert.equal(chatLine([message()], { busy: true, environment: ON }), null, 'ordinary chat between others');
});

function working(entries) {
	const sent = [];
	const requests = new TaskRequests({ timeoutMs: 1_000, trace: () => {}, send: async (_epoch, type, _agent, payload) => {
		sent.push(validateProtocolV2Payload(type, payload));
		const reasonCode = { after: 'TASK_QUEUED', stop: 'TASK_STOPPED', correct: 'TASK_CORRECTED', instead: 'TASK_STARTED' }[payload.change];
		requests.answer({ agentId: 'agent-a', payload: { requestId: payload.requestId, status: 'accepted', reasonCode, message: 'Done.', goalRevision: 3 } });
	} });
	return { sent, requests, work: { agentId: 'agent-a', goalRevision: 2, connectionEpoch: 1, request: { deliveredPlayerRequests: entries } } };
}

test('a working bot changes its task only for an operator and only when it says how', async () => {
	const operator = { sequence: 4, sourceId: OPERATOR, operator: true, text: 'after that build a hut' };
	const { sent, requests, work } = working([operator]);
	assert.equal((await requests.adopt(work, { kind: 'take_task', resume: false })).reasonCode, 'TASK_ALREADY_ACTIVE');
	assert.equal(sent.length, 0);
	assert.equal((await requests.adopt(work, { kind: 'take_task', resume: false, change: 'first' })).reasonCode, 'SIDE_JOB');
	assert.equal(sent.length, 0, 'a side job leaves the goal alone, so Minecraft is not asked');
	const after = await requests.adopt(work, { kind: 'take_task', resume: false, change: 'after' });
	assert.equal(after.reasonCode, 'TASK_QUEUED');
	assert.match(after.message, /go on with your current task/);
	assert.equal(work.taskAdopted, undefined, 'the running task is untouched');
	assert.equal((await requests.adopt(work, { kind: 'take_task', resume: false, change: 'stop' })).reasonCode, 'TASK_STOPPED');
	assert.deepEqual(sent.map(({ change, request }) => [change, request]), [['after', operator.text], ['stop', operator.text]]);
	const correct = working([{ ...operator, text: 'spruce not oak' }]);
	assert.equal((await correct.requests.adopt(correct.work, { kind: 'take_task', resume: false, change: 'correct' })).reasonCode, 'TASK_CORRECTED');
	assert.deepEqual([correct.sent[0].change, correct.sent[0].request], ['correct', 'spruce not oak']);
	const other = working([{ ...operator, operator: false }]);
	assert.equal((await other.requests.adopt(other.work, { kind: 'take_task', resume: false, change: 'instead' })).reasonCode, 'NOT_OPERATOR');
	assert.equal((await other.requests.adopt(other.work, { kind: 'take_task', resume: false, change: 'first' })).reasonCode, 'NOT_OPERATOR');
	assert.equal(other.sent.length, 0);
	assert.throws(() => validateProtocolV2Payload('task_request', { requestId: 'r', goalRevision: 0, requesterId: OPERATOR, conversationSequence: 1, request: 'x', resume: false, change: 'maybe' }), /change must be/);
});

test('a player who is not an operator cannot end or swap the task, alone or beside an operator who said something else', async () => {
	const player = { sequence: 5, sourceId: '22222222-2222-4222-8222-222222222222', operator: false, text: 'stop, drop that and come here' };
	const thanks = { sequence: 4, sourceId: OPERATOR, operator: true, text: 'thanks!' };
	const tries = [{}, { requesterId: player.sourceId }, { request: player.text }, { requesterId: OPERATOR, request: player.text }];
	for (const heard of [[player], [thanks, player], [player, thanks]]) {
		for (const change of ['after', 'correct', 'instead', 'stop']) for (const extra of tries) {
			const { sent, requests, work } = working(heard);
			assert.equal((await requests.adopt(work, { kind: 'take_task', resume: false, change, ...extra })).state, 'REJECTED');
			assert.equal(sent.length, 0);
		}
	}
	const { sent, requests, work } = working([{ ...thanks, text: 'stop please' }, player]);
	assert.equal((await requests.adopt(work, { kind: 'take_task', resume: false, change: 'stop', request: 'stop please' })).reasonCode, 'TASK_STOPPED');
	assert.equal(sent[0].requesterId, OPERATOR, 'the operator is still heard while others talk');
});

test('a spoken-to bot is shown what it carries', async () => {
	const seen = factToWireObservation({ player: { health: 13 }, inventory: { items: [{ itemId: 'minecraft:bread', count: 3 }] } }, 1, 1, true, 1_800_000_000_000);
	const { input, event } = await renderWake({ id: 'chat-scene', family: 'chat', causeClass: 'chat', split: 'train', expect: { good: [{ tool: 'say' }] },
		state: { observation: seen, agent: { goal: 'chop wood' }, wake: { conversation: [
			{ kind: 'player_message', sourceId: OPERATOR, sourceName: 'Alex', scope: 'direct', text: 'how are you', operator: true }] } } });
	const shown = JSON.parse(input.slice(input.indexOf('\n') + 1));
	assert.equal(event, 'player_message');
	assert.equal(shown.conversation.entries[0].text, 'how are you');
	assert.match(JSON.stringify(shown.observation.inventory), /bread/);
});
