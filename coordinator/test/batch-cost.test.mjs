import test from 'node:test';
import assert from 'node:assert/strict';
import { memoryKillsLine } from '../../scripts/quality/lib/room-batch-run.mjs';
import { batchCost, billedShare, costText } from '../../scripts/quality/lib/batch-cost.mjs';

const at = seconds => new Date(1_790_000_000_000 + seconds * 1000).toISOString();
const usage = (until, more = {}) => ({ seconds: until, dollars: until / 100_000, since: at(0), until: at(until), ...more });
const row = (room, more = {}) => ({ room, name: room, startedAt: 1, finishedAt: 2, pass: true, deaths: 0, damageTaken: 0, ...more });

test('a batch is billed its own lease of a machine, at the machine\'s own rate', () => {
	assert.deepEqual(billedShare(usage(6000), Date.parse(at(5790))), { seconds: 210, dollars: 0.0021 });
	// A small machine bills half its running time: 600 s of running is 300 billed.
	assert.deepEqual(billedShare({ ...usage(600), seconds: 300, dollars: 0.003 }, Date.parse(at(400))), { seconds: 100, dollars: 0.001 });
	// The lease was asked for before the machine started: the whole bill is this batch's.
	assert.deepEqual(billedShare(usage(600), Date.parse(at(-30))), { seconds: 600, dollars: 0.006 });
	for (const unread of [null, { error: 'timed out' }, { seconds: 10 }, { ...usage(600), until: at(0) }]) assert.equal(billedShare(unread, 0), null);
});

test('the cost counts valid copies and prices the copies an early stop left out at their room\'s mean', () => {
	const merged = { new: { rows: ['a.c1', 'a.c2', 'b.c1'].map(room => row(room)) }, old: { rows: [row('a.c1', { pass: false }), row('a.c2', { integrity: ['x'] }), row('b.c1')] } };
	const outcomes = [{ room: 'a.c1', seconds: 40 }, { room: 'a.c2', seconds: 60 }, { room: 'b.c1', seconds: 10 }, { room: 'b.c2', lost: true, reason: 'machine gone' },
		{ room: 'a.c3', skipped: true, attempts: 0 }, { room: 'b.c3', skipped: true, attempts: 0 }, { room: 'b.c4', skipped: true, attempts: 1 }];
	const cost = batchCost({ machines: [{ billed: { seconds: 90, dollars: 0.0009 } }, { billed: { seconds: 30, dollars: 0.0003 } }], outcomes, merged });
	assert.equal(cost.seconds, 120);
	assert.deepEqual([cost.playedCopies, cost.playSeconds, cost.validCopies], [3, 110, 2], 'a copy invalid on one arm is no valid pair');
	assert.deepEqual([cost.leftOutCopies, cost.leftOutSeconds], [2, 60], 'a copy lost and never played again is no saving');
	assert.match(costText(cost), /^cost: billed 2\.0 min \(\$0\.0012\); 1\.8 min of play over 3 copies, 2 of them valid on every arm; 2 copies left out, about 1\.0 min of play$/);
});

test('a bill with one machine unread is unknown, and a pool that bills nothing has no cost', () => {
	const merged = { new: { rows: [row('a.c1')] } }, outcomes = [{ room: 'a.c1', seconds: 5 }];
	const partial = batchCost({ machines: [{ billed: { seconds: 90, dollars: 0.0009 } }, { usage: { error: 'timed out' }, billed: null }], outcomes, merged });
	assert.deepEqual([partial.seconds, partial.dollars], [null, null]);
	assert.match(costText(partial), /billed unknown/);
	assert.equal(batchCost({ machines: [{ usage: { host: 'pc', slot: 1 }, billed: null }], outcomes, merged }), null);
});

test('the summary names the rooms during which the system killed a program for memory', () => {
	assert.equal(memoryKillsLine([{ room: 'a.c1', machine: { memoryKills: 0 } }, { room: 'a.c2', machine: { memoryKills: null } }, { room: 'a.c3', skipped: true }]), null);
	assert.equal(memoryKillsLine([{ room: 'a.c1', machine: { memoryKills: 2 } }, { room: 'b.c1', machine: { memoryKills: 1 } }]), 'out of memory: the system killed 3 programs, during a.c1, b.c1');
});
