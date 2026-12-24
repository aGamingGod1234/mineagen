import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { normalizeHeadlessScenario, runHeadlessScenario } from '../src/headless-matrix.mjs';
import { Observer } from '../../scripts/quality/run-scenarios.mjs';
import { crystalTargets, fightLifecycle } from '../../scripts/quality/lib/fight-lifecycle.mjs';

// The runner sees the status change before the observer gets another turn.
// Use the actual setup, protocol tail, sample writer and runner cleanup.
async function finish(t, { end = 'complete', observer = 'live', receipts = 'delayed', managed = true } = {}) {
	const dir = await mkdtemp(path.join(tmpdir(), 'quality-finish-'));
	const file = name => path.join(dir, name);
	const profile = { provider: 'codex', model: 'm', reasoningEffort: 'low', serviceTier: 'default' };
	const scenario = normalizeHeadlessScenario({ id: 'finish', ...profile,
		task: 'Collect iron', timeoutMs: 1000, qualitySetup: { dimension: 'minecraft:overworld', position: [0, 201, 0], commands: [] },
		assert: [{ type: 'rcon', command: 'data get entity {agent} Pos', match: 'OK' }] });
	const events = [], agentId = randomUUID();
	const manifest = { providerWorkspace: dir, scenarioId: scenario.id, ports: { rcon: 1 }, protocolAudit: file('protocol.jsonl'), providerTurns: file('turns.jsonl') };
	let now = 100, started = false, removed = false, settled = false, polls = 0;
	const sample = new Observer(dir, manifest, { id: scenario.id, setup: scenario.qualitySetup, sampledAdvancements: [] }, profile, {
		rconFactory: () => ({ connect() {}, close() {}, command: async command => {
			if (command.startsWith('data get entity ')) {
				events.push('inventory');
				if (removed || observer === 'missing') return { text: 'No entity was found' };
				return { text: 'Player has the following entity data: {Health:20f, Pos:[0d,201d,0d], Inventory:[{id:"minecraft:raw_iron", count:2}]}' };
			}
			if (command === 'time query gametime') return { text: 'The time is 42' };
			if (command.endsWith('qo_death') && observer === 'error') throw new Error('counter read failed');
			return { text: 'Player has 0 [counter]' };
		} }),
	});
	t.after(async () => {
		await Promise.all([sample.protocol.finish(), sample.provider.finish(), sample.trace.finish()]);
		await rm(dir, { recursive: true, force: true });
	});
	await writeFile(file('rcon-password.txt'), 'fixture');
	const report = await runHeadlessScenario({ scenario, runDirectory: dir, now: () => now, qualityObserver: managed,
		poll: async ({ phase }) => {
			if (phase !== 'quality-finish') throw new Error('unexpected poll ' + phase);
			polls++;
			if (observer !== 'absent') await sample.poll();
			if (observer === 'stale') {
				const marker = file('quality-sampling-ended.json');
				await writeFile(marker, JSON.stringify({ ...JSON.parse(await readFile(marker, 'utf8')), scenarioId: 'earlier' }));
			}
		},
		rcon: { close() { events.push('close'); }, async command(text) {
			if (text.includes('summon-configured')) return { text: 'Created player. It is ready for a task.' };
			if (text.startsWith('mineagen start ')) {
				started = true;
				const operationAtEnd = end.startsWith('complete') ? 'complete' : end === 'dead-timeout' ? 'dead' : 'stop';
				const rows = ['start', operationAtEnd].map((operation, i) => JSON.stringify({
					direction: 'server_to_coordinator', envelope: { type: 'goal_control', agentId,
						payload: { operation, goalRevision: i + 1, updatedAtEpochMs: now + i } } }));
				rows.unshift(JSON.stringify({ envelope: { type: 'agent_registered', agentId,
					payload: { agentId, name: text.split(' ')[2], ...profile } } }));
				await writeFile(manifest.protocolAudit, rows.join('\n') + '\n');
				if (end.startsWith('evaluator')) await writeFile(file('quality-stop.json'), '{}');
			}
			if (text.startsWith('mineagen status ')) {
				const state = !started ? 'Ready' : end === 'death' || end === 'dead-timeout' ? 'Dead - ready to respawn'
					: end.endsWith('-then-dead') && polls ? 'Dead - ready to respawn'
					: end === 'timeout' || end.startsWith('evaluator') ? 'Paused' : 'Task complete';
				const line = `Player | ${state}. Current task: Collect iron. Queued tasks: 0.`;
				const status = (value, id = agentId) => ({ text: line + ` Receipts: ${id} ${value}.` });
				if (!started) return receipts === 'unsupported' ? { text: line } : status('settled');
				if (end.endsWith('timeout') && now < 1100) { now += scenario.timeoutMs; return { text: 'RUNNING' }; }
				if (!polls && end !== 'dead-timeout') return status('pending');
				if (receipts === 'wrong') return status('settled', randomUUID());
				if (receipts === 'unknown') return { text: 'Unknown command' };
				if (receipts === 'echo') return { text: line + ` Receipts: ${agentId} settled. Queued tasks: 0.` };
				if (!events.includes('pending') || receipts === 'stuck') {
					events.push('pending');
					return status('pending');
				}
				settled = true;
				events.push('settled');
				return status('settled');
			}
			if (text.startsWith('mineagen stop ')) return { text: 'Stopped ' + text.split(' ').at(-1) + '.' };
			if (text.startsWith('mineagen remove ')) {
				removed = true;
				events.push('remove');
				if (managed && end !== 'death' && end !== 'dead-timeout' && observer === 'live' && receipts === 'delayed' && settled) {
					const row = JSON.parse(await readFile(file('quality-samples.jsonl'), 'utf8'));
					assert.match(row.inventoryNbt, /raw_iron/);
					assert.deepEqual([row.gameTime, row.deathCounter, row.damageTakenCounter], [42, 0, 0]);
				}
			}
			return { text: 'OK' };
		} },
	});
	if (started && managed && observer !== 'absent' && end !== 'death') await sample.poll();
	assert.deepEqual(events.slice(-2), ['remove', 'close'], 'cleanup must follow the final read');
	// The launcher replaces the cleanup object with its own process cleanup status.
	await writeFile(file('report.json'), JSON.stringify({ ...report, cleanup: { status: 'CLEAN' } }));
	const run = await sample.finish({ compressJournals: false });
	return { report, events, sample, polls, run, started };
}

for (const [end, classification] of [['complete', 'PASSED'], ['evaluator', 'EVALUATOR_STOP'], ['timeout', 'TIMEOUT']]) {
	test(end + ' waits for both the final sample and the server acknowledgement', async t => {
		const { report, events, sample } = await finish(t, { end });
		assert.equal(report.classification, classification, report.diagnostics);
		assert.deepEqual(events, ['inventory', 'pending', 'settled', 'remove', 'close']);
		assert.equal(sample.samples.length, 1);
		assert.deepEqual(sample.errors, []);
	});
}

test('a missing player and a failed counter read remain observer errors', async t => {
	const { sample, run } = await finish(t, { observer: 'missing' });
	assert.match(run.observerErrors[0], /Final sample: Quality player disappeared/);
	assert.match(sample.finalSampleMissed.error, /disappeared/);
	assert.equal(sample.samples.length, 0);
	const failed = await finish(t, { observer: 'error' });
	assert.deepEqual(failed.sample.errors, ['Final sample: counter read failed']);
	assert.equal(failed.sample.samples.length, 0);
});

test('missing observer, stuck or mismatched receipts fail closed with bounded cleanup', async t => {
	for (const options of [{ observer: 'absent' }, { observer: 'stale' }, { receipts: 'stuck' }, { receipts: 'wrong' }, { receipts: 'unknown' }, { receipts: 'echo' }]) {
		const { report, polls, run } = await finish(t, options);
		assert.equal(report.classification, 'CLEANUP_FAILURE');
		assert.match(report.cleanup.diagnostics, /quality finish/i);
		assert.ok(polls <= 200);
		assert.equal(run.measurementStatus, 'INCOMPLETE');
		assert.match(run.observerErrors[0], /quality finish/i);
	}
});

test('standalone and dead players need no live observer', async t => {
	for (const options of [{ managed: false }, { end: 'death' }]) {
		const { report, events } = await finish(t, options);
		assert.equal(report.cleanup.status, 'CLEAN');
		assert.deepEqual(events, ['remove', 'close']);
	}
});

test('an incompatible mod is detected before starting the goal', async t => {
	const { report, started } = await finish(t, { receipts: 'unsupported' });
	assert.equal(started, false);
	assert.equal(report.classification, 'ERROR');
	assert.match(report.diagnostics, /mod reporting settled action receipts/);
});

test('a timeout while dead drains receipts without requesting an impossible sample', async t => {
	const { report, events, sample } = await finish(t, { end: 'dead-timeout' });
	assert.equal(report.classification, 'TIMEOUT');
	assert.deepEqual(events, ['pending', 'settled', 'remove', 'close']);
	assert.equal(sample.samples.length, 0);
});

test('a player that dies just after passing drains receipts without a last sample', async t => {
	for (const [end, classification] of [['complete-then-dead', 'PASSED'], ['evaluator-then-dead', 'EVALUATOR_STOP']]) {
		const { report, events } = await finish(t, { end, observer: 'absent' });
		assert.equal(report.classification, classification, report.diagnostics);
		assert.deepEqual(events, ['pending', 'settled', 'remove', 'close']);
	}
});

test('a blocked cage waits for new idle steps before another shot, even on a retry pass', () => {
	for (const wait of [10, 30]) {
		const available = crystalTargets(wait);
		const broken = { gone: true, gaveUp: true, tries: 1 };
		const cage = { gone: false, gaveUp: true, tries: 2, spot: 3, cageTries: 4 };
		const seen = [broken, cage];
		const start = wait - 1;
		for (let i = 0; i < wait; i++) assert.deepEqual(available(seen.values(), start + i), []);
		const retry = start + wait;
		assert.deepEqual(available(seen.values(), retry), [cage]);
		assert.deepEqual(cage, { gone: false, gaveUp: false, tries: 0, spot: 0, cageTries: 0 });
		cage.gaveUp = true;
		for (let i = 0; i < 500; i++) assert.deepEqual(available(seen.values(), retry), []);
		assert.deepEqual(available(seen.values(), retry + wait - 1), []);
		assert.deepEqual(available(seen.values(), retry + wait), [cage]);
		assert.equal(broken.tries, 1);
		cage.gaveUp = true;
		assert.deepEqual(available(seen.values(), retry + wait), []);
		const fresh = { gone: false, gaveUp: false };
		assert.deepEqual(available([...seen, fresh], retry + wait), [fresh]);
		assert.deepEqual(available([], retry + wait), []);
	}
});

test('the End script stops a chain of orders only for a proven death in this fight', async () => {
	for (const result of [{ state: 'CANCELLED' }, { state: 'FAILED', reasonCode: 'STALE_PLAN' }]) {
		for (const before of [null, 0, 3]) for (const after of [null, 0, 3, 4, 'lost']) {
			const life = fightLifecycle(before, async () => {
				if (after === 'lost') throw new Error('counter unavailable');
				return after;
			});
			const orders = ['walk'];
			try {
				await life.afterAction(result);
				orders.push('refill', 'shoot');
			} catch (error) {
				assert.ok(life.isDeath(error));
				assert.ok(!fightLifecycle(before, async () => after).isDeath(error));
			}
			const died = before !== null && Number.isInteger(after) && after > before;
			assert.deepEqual(orders, died ? ['walk'] : ['walk', 'refill', 'shoot']);
		}
	}
	let reads = 0;
	const life = fightLifecycle(0, async () => ++reads);
	await life.afterAction({ state: 'SUCCEEDED' });
	await life.afterAction({ state: 'FAILED', reasonCode: 'NO_PATH' });
	assert.equal(reads, 0);
	assert.equal(life.isDeath(new Error('fixture failed')), false);
});
