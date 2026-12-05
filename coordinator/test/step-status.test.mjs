import assert from 'node:assert/strict';
import test from 'node:test';
import { createProtocolV2Envelope } from '../src/protocol-v2.mjs';
import { STEP_STATUS_MIN_INTERVAL_MS, StepStatusPublisher, stepStatusLine } from '../src/step-status.mjs';

test('stepStatusLine drops the Doing prefix and the last-result part and keeps the route', () => {
	assert.equal(stepStatusLine('Doing: mine iron: need 3 raw iron; via strip mine; last: mine SUCCEEDED'), 'mine iron: need 3 raw iron; via strip mine');
	assert.equal(stepStatusLine('Doing: craft table'), 'craft table');
	assert.equal(stepStatusLine(null), '');
	assert.equal(stepStatusLine(''), '');
});

test('stepStatusLine shortens a long objective so the heading still shows, within 80 characters', () => {
	const why = 'need enough cobblestone and iron to finish the furnace and pickaxe before nightfall arrives here';
	const line = stepStatusLine(`Doing: mine iron: ${why}; heading @12,40,-7; last: travel PATH_BLOCKED`);
	assert.ok(line.length <= 80, line);
	assert.ok(line.endsWith('…; heading @12,40,-7'), line);
	assert.ok(line.startsWith('mine iron: need'), line);
	// A tail that leaves no room for the objective is dropped, never the objective.
	const longVia = 'x'.repeat(70);
	assert.equal(stepStatusLine(`Doing: mine iron: ${why}; via ${longVia}`), `mine iron: ${why}`.slice(0, 80).trimEnd());
});

test('every line the publisher sends passes the outbound planning_state check', () => {
	for (const doing of ['Doing: a\u0000b§c; via d e', `Doing: ${'😀'.repeat(60)}`, `Doing: ${'word '.repeat(40)}; heading north to y12`]) {
		const stepStatus = stepStatusLine(doing);
		assert.equal(createProtocolV2Envelope({ serverInstanceId: 'server-instance', agentId: 'agent-a', type: 'planning_state', messageId: 'step', payload: { goalRevision: 1, state: 'PLANNING', stepStatus } }).payload.stepStatus, stepStatus);
	}
});

function publisher(lines) {
	const sent = [];
	let now = 0;
	const record = { agentId: 'a1', goalRevision: 3, state: 'ACTING', currentGoal: 'beat' };
	const status = new StepStatusPublisher({ send: (epoch, agentId, payload) => { sent.push({ epoch, agentId, ...payload }); return Promise.resolve(); }, line: () => lines.shift() ?? lines.last, now: () => now });
	return { sent, record, status, advance: (ms) => { now += ms; } };
}

test('nothing is sent before the coordinator armed the epoch and revision', () => {
	const { sent, record, status } = publisher(['Doing: mine iron']);
	assert.equal(status.update(record, 1), false);
	assert.deepEqual(sent, []);
});

test('the publisher sends once on arm, drops repeats, rate-limits changes and resends after a new epoch', () => {
	const lines = ['Doing: mine iron', 'Doing: mine iron', 'Doing: smelt iron', 'Doing: smelt iron', 'Doing: smelt iron'];
	const { sent, record, status, advance } = publisher(lines);
	status.arm(record, 1);
	assert.deepEqual(sent, [{ epoch: 1, agentId: 'a1', goalRevision: 3, state: 'PLANNING', stepStatus: 'mine iron' }]);
	assert.equal(status.update(record, 1), false, 'same text is not resent');
	advance(STEP_STATUS_MIN_INTERVAL_MS - 1);
	assert.equal(status.update(record, 1), false, 'a change inside the rate window waits');
	advance(1);
	assert.equal(status.update(record, 1), true);
	assert.equal(sent.at(-1).stepStatus, 'smelt iron');
	assert.equal(status.update(record, 2), false, 'an epoch that was not armed sends nothing');
	status.arm(record, 2);
	assert.equal(sent.at(-1).epoch, 2, 'the same text is sent again for a new epoch');
	assert.equal(sent.length, 3);
});

test('a cleared line is sent as empty text, and a send failure never throws', () => {
	const sent = [];
	let line = 'Doing: mine iron';
	const record = { agentId: 'a1', goalRevision: 1, state: 'PLANNING' };
	const status = new StepStatusPublisher({ send: (epoch, agentId, payload) => { sent.push(payload); return Promise.reject(Object.assign(new Error('full'), { code: 'AGENT_BACKPRESSURE' })); }, line: () => line, now: () => sent.length * 5_000 });
	status.arm(record, 1);
	line = null;
	assert.equal(status.update(record, 1), true);
	assert.equal(sent.at(-1).stepStatus, '');
	const throwing = new StepStatusPublisher({ send: () => { throw new Error('closed'); }, line: () => 'Doing: x' });
	assert.doesNotThrow(() => throwing.arm(record, 1));
});

test('a record back in STARTING disarms the publisher until the next own planning_state', () => {
	const { sent, record, status, advance } = publisher(['Doing: mine iron', 'Doing: respawned', 'Doing: respawned']);
	status.arm(record, 1);
	advance(5_000);
	const respawned = { ...record, state: 'STARTING' };
	assert.equal(status.update(respawned, 1), false);
	assert.equal(status.update({ ...record, state: 'PLANNING' }, 1), false, 'leaving STARTING does not re-arm by itself');
	status.arm(respawned, 1);
	assert.deepEqual(sent.map(entry => entry.stepStatus), ['mine iron', 'respawned']);
});

test('a lost send is retried on a later update once the rate window passes', async () => {
	const sent = [];
	let now = 0, fail = true;
	const record = { agentId: 'a1', goalRevision: 1, state: 'ACTING' };
	const status = new StepStatusPublisher({ send: (epoch, agentId, payload) => { sent.push(payload.stepStatus); return fail ? Promise.reject(Object.assign(new Error('full'), { code: 'AGENT_BACKPRESSURE' })) : Promise.resolve(); }, line: () => 'Doing: mine iron', now: () => now });
	status.arm(record, 1);
	await new Promise(resolve => setImmediate(resolve));
	fail = false;
	assert.equal(status.update(record, 1), false, 'the retry still waits for the rate window');
	now = STEP_STATUS_MIN_INTERVAL_MS;
	assert.equal(status.update(record, 1), true);
	await new Promise(resolve => setImmediate(resolve));
	assert.equal(status.update(record, 1), false, 'a delivered line is not resent');
	assert.deepEqual(sent, ['mine iron', 'mine iron']);
});

test('waiting rides with the step line: sent while set, once more to clear, and even when the line is empty', () => {
	const sent = [];
	let now = 0, waiting = '';
	const record = { agentId: 'a1', goalRevision: 3, state: 'PLANNING', currentGoal: 'beat' };
	const status = new StepStatusPublisher({ send: (epoch, agentId, payload) => { sent.push(payload); return Promise.resolve(); }, line: () => '', waiting: () => waiting, now: () => now });
	status.arm(record, 1);
	assert.deepEqual(sent, [], 'no line and no wait: nothing to show');
	waiting = 'operator_confirmation';
	assert.equal(status.update(record, 1, { force: true }), true);
	assert.deepEqual(sent.at(-1), { goalRevision: 3, state: 'PLANNING', stepStatus: '', waiting: 'operator_confirmation' });
	assert.equal(status.update(record, 1, { force: true }), false, 'the same wait is not resent');
	waiting = '';
	assert.equal(status.update(record, 1, { force: true }), true);
	assert.deepEqual(sent.at(-1), { goalRevision: 3, state: 'PLANNING', stepStatus: '', waiting: '' }, 'the clear is sent explicitly');
	now += STEP_STATUS_MIN_INTERVAL_MS;
	waiting = 'not_a_value';
	assert.equal(status.update(record, 1), false, 'an unknown value reads as not waiting');
});

test('a lost clearing send is retried with the waiting field', async () => {
	const sent = [];
	let waiting = 'operator_confirmation', fail = false;
	const record = { agentId: 'a1', goalRevision: 3, state: 'PLANNING', currentGoal: 'beat' };
	const status = new StepStatusPublisher({ send: (epoch, agentId, payload) => { sent.push(payload); return fail ? Promise.reject(new Error('lost')) : Promise.resolve(); }, line: () => 'Doing: mine iron', waiting: () => waiting });
	status.arm(record, 1);
	waiting = '';
	fail = true;
	status.update(record, 1, { force: true });
	await new Promise((resolve) => setImmediate(resolve));
	fail = false;
	assert.equal(status.update(record, 1, { force: true }), true);
	assert.equal(sent.at(-1).waiting, '', 'the retry still clears the wait in Minecraft');
});
