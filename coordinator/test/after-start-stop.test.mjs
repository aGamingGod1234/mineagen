import assert from 'node:assert/strict';
import test from 'node:test';
import { normalizeQualitySetup, runAfterStart } from '../src/benchmark/quality-scenarios.mjs';
import { FINAL_SAMPLE_GRACE_MS, finalSampleError, Observer, SAMPLER_GAP_MS } from '../../scripts/quality/run-scenarios.mjs';

const base = { dimension: 'minecraft:overworld', position: [0, 64, 0], commands: [] };

test('a room schedule stops waiting once play has ended and drops the steps left', async () => {
	const definition = normalizeQualitySetup({ ...base, afterStart: [{ delayMs: 1200, commands: ['summon minecraft:zombie 1 64 0'] }, { delayMs: 60000, commands: ['summon minecraft:zombie 2 64 0'] }] });
	const receipt = { definition, agent: 'Bot' };
	const sent = [], slept = [];
	let checks = 0;
	// Play ends during the second step's wait: the 9th check in all (4 in the first step, 5 in the second).
	await runAfterStart(receipt, async text => { sent.push(text); return { text: 'Summoned new Zombie' }; }, async ms => { slept.push(ms); }, { stopped: async () => ++checks > 8 });
	assert.deepEqual(sent, ['summon minecraft:zombie 1 64 0']);
	assert.deepEqual(slept, [500, 500, 200, 500, 500, 500, 500]);
	assert.ok(receipt.afterStartStoppedAt);
	assert.equal(receipt.afterStartAt, undefined);
	// A stopped schedule is not played again.
	await runAfterStart(receipt, async text => { sent.push(text); return { text: '' }; }, async () => {});
	assert.equal(sent.length, 1);
});

test('a schedule with no stop check waits each delay whole, as before', async () => {
	const definition = normalizeQualitySetup({ ...base, afterStart: [{ delayMs: 3000, commands: ['a'] }, { delayMs: 17000, commands: ['b'] }] });
	const receipt = { definition, agent: 'Bot' }, order = [];
	await runAfterStart(receipt, async text => { order.push(text); return { text: '' }; }, async ms => { order.push(ms); });
	assert.deepEqual(order, [3000, 'a', 17000, 'b']);
	assert.ok(receipt.afterStartAt);
});

test('the headless runner stops cleanly when the evaluator passes during a long room schedule', async () => {
	const { normalizeHeadlessScenario, runHeadlessScenario } = await import('../src/headless-matrix.mjs');
	const commands = [];
	let stopReads = 0;
	const scenario = normalizeHeadlessScenario({ id: 'schedule-stop', provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', task: 'Get iron', timeoutMs: 120000,
		qualitySetup: { ...base, position: [0, 201, 0], afterStart: [{ delayMs: 60000, commands: ['summon minecraft:zombie 0 201 5'] }] }, assert: [{ type: 'rcon', command: 'data get entity {agent} Pos', match: 'OK' }] });
	const started = Date.now();
	const report = await runHeadlessScenario({ scenario, runDirectory: '/tmp/arena-schedule-stop-fixture', now: () => 100,
		// The stop file appears on its third read: the schedule is waiting by then.
		readFile: async file => { if (String(file).endsWith('quality-stop.json')) { if (++stopReads < 3) throw Object.assign(new Error('no stop yet'), { code: 'ENOENT' }); return '{"reason":"EVALUATOR_PASS"}'; } return ''; },
		fileSize: async () => 0, writeFile: async () => {}, poll: async () => {},
		rcon: { close: async () => {}, command: async command => { commands.push(command); return { text: command.includes('summon-configured') ? 'Created schedule-stop-agent. It is ready for a task.' : 'OK' }; } },
	});
	assert.equal(report.classification, 'EVALUATOR_STOP', report.diagnostics);
	assert.ok(!commands.some(command => command.startsWith('summon minecraft:zombie')), 'the zombie step never ran');
	assert.ok(Date.now() - started < 10000, 'stopped without waiting out the 60 s step');
});

test('a final sample that missed the player voids the run only when evidence may be lost', () => {
	const missed = { endedAt: 50000, lastSampleAt: 49200, error: 'Quality player disappeared during sampling' };
	assert.equal(finalSampleError(null, 'TIMEOUT'), null);
	assert.equal(finalSampleError(missed, 'TIMEOUT'), null);
	assert.equal(finalSampleError({ ...missed, lastSampleAt: 50000 - FINAL_SAMPLE_GRACE_MS }, 'TIMEOUT'), null);
	// The run's last seconds unseen (an item or a hit there): unknown, even inside the mid-run gap allowance.
	assert.match(finalSampleError({ ...missed, lastSampleAt: 50000 - FINAL_SAMPLE_GRACE_MS - 1 }, 'TIMEOUT'), /^Final sample: Quality player disappeared/);
	assert.match(finalSampleError({ ...missed, lastSampleAt: 50000 - SAMPLER_GAP_MS }, 'TIMEOUT'), /^Final sample/);
	assert.match(finalSampleError({ ...missed, lastSampleAt: null }, 'TIMEOUT'), /^Final sample/);
	for (const end of ['DEAD', 'EVALUATOR_STOP', 'ERROR', 'NO_REPORT']) assert.match(finalSampleError(missed, end), /^Final sample/, end);
});

test('the observer keeps a missing player at the final sample for finish to judge, and any other failure as an error', () => {
	const o = new Observer('.', { protocolAudit: '', providerTurns: '' }, {}, {}, {});
	o.endedAt = 50000; o.lastSampleAt = 49000;
	o.noteFinalSampleError(Object.assign(new Error('Quality player disappeared during sampling'), { code: 'QUALITY_PLAYER_UNAVAILABLE' }));
	assert.deepEqual(o.errors, []);
	assert.deepEqual([o.finalSampleMissed.endedAt, o.finalSampleMissed.lastSampleAt], [50000, 49000]);
	o.noteFinalSampleError(new Error('RCON socket closed'));
	assert.deepEqual(o.errors, ['Final sample: RCON socket closed']);
});
