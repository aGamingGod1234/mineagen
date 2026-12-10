import test from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { existsSync, mkdirSync, writeFileSync } from 'node:fs';
import { mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { gzipSync } from 'node:zlib';

import {
	compressJsonlFile,
	compressRunJournals,
	forEachJsonlLineSync,
	openJsonlStream,
	readJsonl,
	readJsonlText,
	readJsonlTextSync,
	resolveJsonlPath,
	rotatedJsonlFiles,
} from '../src/benchmark/jsonl-stream.mjs';
import { readLongArtifacts } from '../src/benchmark/long-run-artifacts.mjs';
import { Observer } from '../../scripts/quality/run-scenarios.mjs';
import { scoreStageRun } from '../../scripts/quality/stage-score.mjs';
import { decisionFiles, logMilestones, readRun as readGateRun } from '../../scripts/quality/gate-report.mjs';
import { readDeathEvidence } from '../../scripts/quality/lib/death-causes.mjs';
import { gameFolderHealth, readModelHealth } from '../../scripts/quality/lib/model-health.mjs';
import { check as stopWhenCheck, parseStopWhen, readFrom as stopWhenReadFrom } from '../../scripts/quality/lib/stop-when.mjs';
import { replay as progressReplay } from '../../scripts/quality/progress-replay.mjs';
import { collectRun, findArtifactDirs } from '../../scripts/quality/watch-time.mjs';
import { readSpans } from '../../scripts/quality/watch-pace.mjs';
import { buildIncidents, headlessRunDir, reflexCalls } from '../../scripts/quality/watch-incidents.mjs';
import { readWatchDir } from '../../scripts/quality/watch-files.mjs';
import { readDangerRows } from '../../scripts/quality/lib/danger-rows.mjs';
import { evaluateArtifacts } from '../../scripts/quality/ladder-evaluator.mjs';
import { loadRun as loadReflexRun } from '../../scripts/quality/reflex-round-report.mjs';
import { loadPortalCorpus } from '../../scripts/quality/portal-route-replay.mjs';
import { loadDangerCorpus } from '../../scripts/quality/search-danger-replay.mjs';
import { captureTrace, findTraceDirs } from '../../scripts/decision-eval/capture.mjs';
import { verifyProvenance } from '../../scripts/decision-eval/verify-provenance.mjs';
import { observationSha256, rawObservation } from '../src/decision-eval/capture.mjs';
import { scoreGame } from '../../scripts/quality/lib/checkpoint-batch-core.mjs';
import { evidenceIntegrity, verifySmokeReport } from '../../scripts/quality/strict-smoke.mjs';

const ROOT = path.resolve(import.meta.dirname, '../..');
const jsonl = rows => rows.map(r => JSON.stringify(r)).join('\n') + '\n';
const T0 = 1_795_000_000_000;
const MIN = 60_000;

test('jsonl-stream compresses atomically and reads plain, gzipped, and rotated JSONL transparently', async t => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'trace-comp-stream-'));
	t.after(() => rm(dir, { recursive: true, force: true }));

	const rows = [{ seq: 1, msg: 'alpha' }, { seq: 2, msg: 'beta\u2603' }, { seq: 3, msg: 'gamma' }];
	const p = path.join(dir, 'protocol.jsonl');
	await writeFile(p, jsonl(rows));
	await writeFile(path.join(dir, 'protocol.jsonl.1'), jsonl([{ seq: 0, msg: 'older' }]));
	await writeFile(path.join(dir, 'manifest.json'), JSON.stringify({ ok: true }));

	const compressed = await compressRunJournals(dir);
	assert.equal(compressed.filter(r => r.compressed).length, 2);
	assert.equal(existsSync(p), false, 'uncompressed protocol.jsonl removed after gzip');
	assert.equal(existsSync(`${p}.gz`), true, 'protocol.jsonl.gz created');
	assert.equal(existsSync(path.join(dir, 'protocol.jsonl.1.gz')), true, 'rotated protocol.jsonl.1.gz created');
	assert.equal(existsSync(path.join(dir, 'manifest.json')), true, 'non-journal files untouched');

	assert.equal(resolveJsonlPath(p), `${p}.gz`);
	assert.equal(await readJsonlText(p), jsonl(rows));
	assert.equal(readJsonlTextSync(p), jsonl(rows));

	const viaStream = [];
	const res = await readJsonl(p, row => viaStream.push(row));
	assert.equal(res.rows, 3);
	assert.deepEqual(viaStream, rows);

	const viaSync = [];
	assert.equal(forEachJsonlLineSync(p, line => { if (line) viaSync.push(JSON.parse(line)); }), true);
	assert.deepEqual(viaSync, rows);

	const stream = openJsonlStream(p);
	stream.close();

	const rotated = await rotatedJsonlFiles(p);
	assert.deepEqual(rotated.map(f => path.basename(f)), ['protocol.jsonl.1.gz', 'protocol.jsonl.gz']);

	// Compressing an already-.gz or missing file is a no-op.
	const noop = await compressJsonlFile(`${p}.gz`);
	assert.equal(noop.compressed, false);
	const missing = await compressJsonlFile(path.join(dir, 'nope.jsonl'));
	assert.equal(missing.compressed, false);
});

test('Observer.finish compresses new run journals to .jsonl.gz while keeping quality-run.json readable', async t => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'trace-comp-observer-'));
	t.after(() => rm(dir, { recursive: true, force: true }));

	const protoSrc = path.join(dir, 'protocol.jsonl');
	const turnsSrc = path.join(dir, 'provider-turns.private.jsonl');
	const traceSrc = path.join(dir, 'coordinator.jsonl');
	await writeFile(protoSrc, jsonl([
		{ direction: 'server_to_coordinator', envelope: { type: 'goal_control', agentId: 'a1', payload: { operation: 'start', goal: 'Beat the game', updatedAtEpochMs: T0 } }, observedAtMs: T0 },
		{ direction: 'server_to_coordinator', envelope: { type: 'goal_control', agentId: 'a1', payload: { operation: 'stop', updatedAtEpochMs: T0 + 5000 } }, observedAtMs: T0 + 5000 },
	]));
	await writeFile(turnsSrc, jsonl([{ agentId: 'a1', goalRevision: 1, observedAtMs: T0 + 1000, outcome: 'success' }]));
	await writeFile(traceSrc, jsonl([{ event: 'native_model_call', agentId: 'a1', goalRevision: 1, totalMs: 1200, at: T0 + 1000, endedAt: T0 + 2200, partialMessagesAccepted: true }]));
	await writeFile(path.join(dir, 'quality-samples.jsonl'), jsonl([{ at: T0 + 1000, health: 20, dimension: 'minecraft:overworld', position: { x: 0, y: 64, z: 0 }, inventoryNbt: '[]', deathCounter: 0 }]));

	const observer = new Observer(dir, { protocolAudit: protoSrc, providerTurns: turnsSrc, providerWorkspace: dir }, { id: 'LONG', name: 'long', durationBudgetMs: 60_000 }, { provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', serviceTier: 'default' });
	observer.capturePlan = async () => {};
	await observer.finish();

	assert.equal(existsSync(path.join(dir, 'quality-run.json')), true);
	for (const name of ['quality-protocol.jsonl', 'quality-samples.jsonl', 'quality-usage.jsonl', 'quality-provider-usage.jsonl', 'protocol.jsonl', 'coordinator.jsonl', 'provider-turns.private.jsonl']) {
		assert.equal(existsSync(path.join(dir, name)), false, `${name} should be replaced by .gz`);
		assert.equal(existsSync(path.join(dir, `${name}.gz`)), true, `${name}.gz should exist`);
	}

	// strict-smoke evidenceIntegrity and offline verifySmokeReport must validate compressed .jsonl.gz files.
	const integrity = await evidenceIntegrity(observer, { scanErrors: [], sourceChangedDuringRun: false, runs: [{ measurementStatus: 'MEASURED' }] });
	assert.equal(integrity.files.length, 3);
	assert.equal(integrity.files.every(f => f.ok && f.path.endsWith('.jsonl.gz')), true, JSON.stringify(integrity));
	const reportFile = path.join(dir, 'strict-smoke.json');
	const auditFile = path.join(dir, 'provider-audit.json');
	await writeFile(auditFile, JSON.stringify({ schemaVersion: 1, source: 'provider', generatedAt: T0 + 10_000, complete: true, scope: { runId: 'r', startedAt: T0, endedAt: T0 + 5000 }, calls: [] }));
	await writeFile(reportFile, JSON.stringify({ evidence: { scope: { runId: 'r', startedAt: T0, endedAt: T0 + 5000 }, calls: [], outbound: [], gameplay: [], auxiliary: [], gate: { chargeUsd: 0, committedUsd: 0, pendingUsd: 0, overruns: [] }, sentinel: {}, errors: [], integrity } }));
	const okVerify = await verifySmokeReport(reportFile, auditFile);
	assert.equal(okVerify.evidence.errors.length, 0, JSON.stringify(okVerify.evidence.errors));
	await writeFile(integrity.files[0].path, '{changed evidence}\n');
	const badVerify = await verifySmokeReport(reportFile, auditFile);
	assert.equal(badVerify.evidence.errors.some(e => e.startsWith('Evidence changed after capture:')), true);
});

test('scorers, checkpoint tools, replay tools, model-health, stop-when, and decision-eval read .jsonl.gz with no flag', async t => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'trace-comp-readers-'));
	t.after(() => rm(dir, { recursive: true, force: true }));

	const raw = path.join(dir, 'raw');
	const watch = path.join(raw, 'arena-watch');
	mkdirSync(watch, { recursive: true });

	const obsPayload = {
		ready: true,
		observedAtEpochMs: T0 + 10_000,
		player: { health: 20, foodLevel: 18, dead: false, position: { x: 10.5, y: 64, z: -4.5 } },
		position: { x: 10.5, y: 64, z: -4.5 },
		view: { yaw: 0, pitch: 0 },
		entities: [],
		blocks: [],
		world: { dimension: 'minecraft:overworld', worldId: 'w1', gameTime: 200, dayTime: 1000, raining: false, thundering: false },
		dimension: 'minecraft:overworld',
		inventory: { items: [{ itemId: 'minecraft:water_bucket', count: 1, slot: 'hotbar_0' }, { itemId: 'minecraft:flint_and_steel', count: 1, slot: 'hotbar_1' }] },
	};
	const protocolRows = [
		{ direction: 'server_to_coordinator', envelope: { type: 'goal_control', agentId: 'a1', payload: { operation: 'start', goal: 'Beat the game', updatedAtEpochMs: T0 } }, observedAtMs: T0 },
		{ direction: 'server_to_coordinator', envelope: { type: 'observation', agentId: 'a1', payload: obsPayload }, observedAtMs: T0 + 10_000 },
		{ direction: 'coordinator_to_server', envelope: { type: 'action_command', agentId: 'a1', payload: { actionId: 'act-1', actionType: 'move_to', arguments: { x: 12, y: 64, z: -4 } } }, observedAtMs: T0 + 12_000 },
		{ direction: 'server_to_coordinator', envelope: { type: 'action_result', agentId: 'a1', payload: { actionId: 'act-1', state: 'SUCCEEDED', reasonCode: 'PORTAL_LIT', observedAtEpochMs: T0 + 15_000 } }, observedAtMs: T0 + 15_000 },
		{ direction: 'server_to_coordinator', envelope: { type: 'goal_control', agentId: 'a1', payload: { operation: 'dead', updatedAtEpochMs: T0 + 30_000, death: { diedAtEpochMs: T0 + 30_000, cause: 'a1 tried to swim in lava', damageType: 'minecraft:lava', x: 10, y: 64, z: -4, dimensionId: 'minecraft:overworld' } } }, observedAtMs: T0 + 30_000 },
		{ direction: 'server_to_coordinator', envelope: { type: 'goal_control', agentId: 'a1', payload: { operation: 'stop', updatedAtEpochMs: T0 + 60_000 } }, observedAtMs: T0 + 60_000 },
	];
	const sampleRows = [
		{ at: T0 + 5_000, health: 20, dimension: 'minecraft:overworld', position: { x: 10, y: 64, z: -4 }, gameTime: 100, deathCounter: 0, damageTakenCounter: 0, inventoryNbt: '[{count: 1, Slot: 0b, id: "minecraft:water_bucket"}, {count: 1, Slot: 1b, id: "minecraft:flint_and_steel"}]', equipmentNbt: '[]', entityNbt: '{foodLevel: 18, SelectedItemSlot: 0}', advancements: [] },
		{ at: T0 + 25_000, health: 20, dimension: 'minecraft:the_nether', position: { x: 2, y: 70, z: 2 }, gameTime: 500, deathCounter: 0, damageTakenCounter: 0, inventoryNbt: '[{count: 1, Slot: 0b, id: "minecraft:water_bucket"}, {count: 1, Slot: 1b, id: "minecraft:flint_and_steel"}]', equipmentNbt: '[]', entityNbt: '{foodLevel: 18, SelectedItemSlot: 0}', advancements: ['story/enter_the_nether'] },
		{ at: T0 + 35_000, health: 0, dimension: 'minecraft:overworld', position: { x: 10, y: 64, z: -4 }, gameTime: 700, deathCounter: 1, damageTakenCounter: 200, inventoryNbt: '[]', equipmentNbt: '[]', entityNbt: '{foodLevel: 20, SelectedItemSlot: 0}', advancements: ['story/enter_the_nether'] },
	];
	const usageRows = Array.from({ length: 5 }, (_, i) => ({
		event: 'native_model_call', agentId: 'a1', goalRevision: 1, modelCallId: `c${i}`,
		at: T0 + (i + 1) * 5_000, endedAt: T0 + (i + 1) * 5_000 + 2_000, totalMs: 2_000,
		inputTokens: 1000, cachedInputTokens: 500, outputTokens: 100, partialMessagesAccepted: true,
	}));
	const coordRows = [
		...usageRows,
		{ event: 'native_decision_timing', agentId: 'a1', goalRevision: 1, at: T0 + 15_000, segmentDurationMs: 1_500 },
		{ event: 'native_tool_dispatch_started', agentId: 'a1', actionId: 'act-1', actionType: 'move_to', at: T0 + 12_000 },
		{ event: 'native_tool_action_completed', agentId: 'a1', actionId: 'act-1', state: 'SUCCEEDED', reasonCode: 'ARRIVED', at: T0 + 15_000, durationMs: 3_000 },
	];
	const providerRows = [
		{ agentId: 'a1', goalRevision: 1, observedAtMs: T0 + 8_000, timestamp: T0 + 8_000, outcome: 'success', capture: { calls: [{ toolCalls: [{ at: T0 + 8_000, name: 'observe', arguments: JSON.stringify({ reflexes: [{ id: 'shield', on: 'hostile_near', do: 'equip_shield' }] }) }] }] } },
	];
	const decisionRows = [
		{ type: 'decision', time: T0 + 6_000, inputs: [{ text: '{"route":"usual next step: find block minecraft:lava (lava pools seen 1)"}' }], toolCalls: [{ name: 'observe', arguments: {} }] },
		{ type: 'action_result', time: T0 + 15_000, result: { reasonCode: 'PORTAL_LIT' } },
	];

	await writeFile(path.join(raw, 'manifest.json'), JSON.stringify({ runId: 'r1', scenarioId: 'LONG', provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', serviceTier: 'default', world: { seed: '42' } }));
	await writeFile(path.join(raw, 'quality-protocol.jsonl'), jsonl(protocolRows));
	await writeFile(path.join(raw, 'quality-samples.jsonl'), jsonl(sampleRows));
	await writeFile(path.join(raw, 'quality-samples.json'), JSON.stringify({ samples: sampleRows, targets: [] }));
	await writeFile(path.join(raw, 'quality-usage.jsonl'), jsonl(usageRows));
	await writeFile(path.join(raw, 'quality-provider-usage.jsonl'), jsonl(providerRows));
	await writeFile(path.join(raw, 'coordinator.jsonl'), jsonl(coordRows));
	await writeFile(path.join(raw, 'provider-turns.private.jsonl'), jsonl(providerRows));
	await writeFile(path.join(raw, 'decision-1--a1-0001.jsonl'), jsonl(decisionRows));
	await writeFile(path.join(watch, 'a1-danger.jsonl.gz'), gzipSync(jsonl([{ schema: 2, type: 'damage', agentId: 'a1', atMs: T0 + 29_500, gameTime: 690, attackerId: null, damageType: 'minecraft:lava', amount: 10, lethal: true }])));
	await writeFile(path.join(watch, 'a1-episodes.jsonl.gz'), gzipSync(jsonl([{ type: 'episode', id: 'ep1', agentId: 'a1', kind: 'lava', outcome: 'death', diagnosis: 'burned', openedAt: { epochMs: T0 + 28_000 }, closedAt: { epochMs: T0 + 30_000 } }])));
	await writeFile(path.join(watch, 'a1-progress.jsonl.gz'), gzipSync(jsonl([{ type: 'progress', agentId: 'a1', atMs: T0 + 10_000, dim: 'minecraft:overworld', pos: { x: 10, y: 64, z: -4 }, targets: {} }])));

	// Score baseline BEFORE compressing run journals.
	const baselineLong = await readLongArtifacts(raw, { windowMs: 10 * MIN });
	const baselineStage = await scoreStageRun(dir, { rawDirectory: raw });

	// Now compress all run journals inside raw/ (as Observer.finish() does on new runs).
	await compressRunJournals(raw);
	assert.equal(existsSync(path.join(raw, 'quality-protocol.jsonl')), false);
	assert.equal(existsSync(path.join(raw, 'quality-protocol.jsonl.gz')), true);
	assert.equal(existsSync(path.join(raw, 'quality-samples.jsonl.gz')), true);
	assert.equal(existsSync(path.join(raw, 'decision-1--a1-0001.jsonl.gz')), true);

	// 1. long-run-artifacts & stage-score match uncompressed results identically.
	const gzLong = await readLongArtifacts(raw, { windowMs: 10 * MIN });
	assert.equal(gzLong.errors.length, baselineLong.errors.length);
	assert.equal(gzLong.timeline.furthestMilestone, baselineLong.timeline.furthestMilestone);
	assert.equal(gzLong.metrics.deaths, baselineLong.metrics.deaths);
	assert.equal(gzLong.metrics.modelCalls, baselineLong.metrics.modelCalls);

	const gzStage = await scoreStageRun(dir, { rawDirectory: raw });
	assert.equal(gzStage.measurementStatus, baselineStage.measurementStatus);
	assert.deepEqual(gzStage.deathCauses, baselineStage.deathCauses);
	assert.equal(gzStage.firstLife.samples, baselineStage.firstLife.samples);
	assert.equal(gzStage.game.portalLit?.at, baselineStage.game.portalLit?.at);

	// 2. gate-report (decisionFiles, logMilestones, readRun on a round game) & death-causes.
	assert.equal(decisionFiles(raw).length, 1);
	const lm = logMilestones(raw, { agentId: 'a1' });
	assert.equal(lm.portalLit, T0 + 15_000);
	const deaths = readDeathEvidence([path.join(raw, 'quality-protocol.jsonl'), path.join(watch, 'a1-danger.jsonl.gz')], { agentId: 'a1' });
	assert.equal(deaths.length, 1);
	assert.equal(deaths[0].damageType, 'minecraft:lava');

	await writeFile(path.join(dir, 'timeline.json'), JSON.stringify({ startedAt: T0, stoppedAt: T0 + 60_000, minute: 1, agentId: 'a1', startKind: 'fresh', stageOrder: ['portal lit'], stages: [{ stage: 'portal lit', at: T0 + 15_000 }], deaths: [] }));
	const [gateRow] = readGateRun(dir);
	assert.equal(gateRow.deathCauses.lava, 1);
	assert.ok(gateRow.nether, 'gate-report read Nether metrics from quality-samples.jsonl.gz');

	// 3. model-health (direct + unpacked from game.tgz).
	const health = await readModelHealth(raw, { agentId: 'a1', startedAt: T0, endedAt: T0 + 60_000, provider: 'codex', effort: 'low' });
	assert.equal(health.verdict, 'valid');
	assert.equal(health.answers.count, 5);

	const tgzGame = path.join(dir, 'tgz-game');
	mkdirSync(path.join(tgzGame, 'report'), { recursive: true });
	await writeFile(path.join(tgzGame, 'report', 'long-run.json'), JSON.stringify({ timeline: { startedAt: T0, endedAt: T0 + 60_000 }, profile: { provider: 'codex', reasoningEffort: 'low' }, stageScore: gzStage }));
	execFileSync('tar', ['-czf', 'tgz-game/game.tgz', './raw/quality-usage.jsonl.gz', './raw/quality-provider-usage.jsonl.gz'], { cwd: dir });
	const tgzHealth = await gameFolderHealth(tgzGame, { provider: 'codex', effort: 'low' });
	assert.equal(tgzHealth.verdict, 'valid');
	assert.equal(tgzHealth.answers.count, 5);

	// 4. stop-when (reads compressed journals if run already finished).
	const swRead = stopWhenReadFrom(path.join(raw, 'quality-protocol.jsonl'), 0);
	assert.equal(swRead.rows.length, protocolRows.length);
	const swDir = path.join(dir, 'sw-game');
	mkdirSync(path.join(swDir, 'report'), { recursive: true });
	writeFileSync(path.join(swDir, 'run.log'), `Running LONG: ${raw}\n`);
	const swVerdict = stopWhenCheck(swDir, parseStopWhen({ items: { 'minecraft:flint_and_steel': 1 } }), T0 + 60_000);
	assert.equal(swVerdict.stop, false); // held at start, not newly gained

	// 5. checkpoint tools (make-checkpoint, stall-report, nether-travel-metrics, recovery-metrics).
	const cpOut = path.join(dir, 'cp.json');
	execFileSync(process.execPath, [path.join(ROOT, 'scripts/quality/make-checkpoint.mjs'), '--run', raw, '--at', 'minute:0', '--out', cpOut], { encoding: 'utf8' });
	assert.equal(JSON.parse(await readFile(cpOut, 'utf8')).seed, '42');
	const stallOut = execFileSync(process.execPath, [path.join(ROOT, 'scripts/quality/stall-report.mjs'), raw], { encoding: 'utf8' });
	assert.match(stallOut, /Game length/);
	const netherOut = path.join(dir, 'nether.json');
	execFileSync(process.execPath, [path.join(ROOT, 'scripts/quality/nether-travel-metrics.mjs'), path.join(raw, 'quality-samples.jsonl.gz'), netherOut], { encoding: 'utf8' });
	assert.equal(JSON.parse(await readFile(netherOut, 'utf8')).deaths, 1);
	const recOut = path.join(dir, 'recovery.json');
	execFileSync(process.execPath, [path.join(ROOT, 'scripts/quality/recovery-metrics.mjs'), recOut, path.join(raw, 'quality-protocol.jsonl.gz')], { encoding: 'utf8' });
	assert.equal(JSON.parse(await readFile(recOut, 'utf8')).results[0].deaths.length, 1);

	// 6. watch-time, watch-pace, progress-replay, watch-incidents, watch-files, danger-rows (room-batch/watch-replay).
	assert.deepEqual(await findArtifactDirs(dir), [raw]);
	const pr = await progressReplay(raw);
	assert.equal(pr.observations, 1);
	const wt = await collectRun(raw);
	assert.equal(wt.progress.length, 1);
	const spans = await readSpans(raw);
	assert.equal(spans.actions.length, 1);
	assert.equal(await headlessRunDir(raw), raw);
	assert.equal((await reflexCalls(path.join(raw, 'provider-turns.private.jsonl'))).length, 1);
	const incOut = path.join(dir, 'incidents');
	const incidents = await buildIncidents(raw, { out: incOut });
	assert.equal(incidents.length, 1);
	const wd = await readWatchDir(watch);
	assert.equal(wd.dangerFiles, 1);
	assert.equal(wd.episodes.length, 1);
	const dr = await readDangerRows(raw);
	assert.equal(dr.files, 1);
	assert.equal(dr.rows.length, 1);

	// 7. ladder-evaluator, reflex-round-report, portal-route-replay, search-danger-replay.
	const evalRes = await evaluateArtifacts(raw, { successCheck: 'advancement: story/enter_the_nether', durationBudgetMs: 60_000 });
	assert.equal(evalRes.pass, true);
	const reflexRes = await loadReflexRun({ scenario: 'R1', artifacts: raw, definition: { id: 'R1', durationBudgetMs: 60_000 } });
	assert.equal(reflexRes.scenario, 'R1');
	const portalCorpus = await loadPortalCorpus([dir]);
	assert.equal(portalCorpus[0].wakes.length, 1);
	const dangerCorpus = loadDangerCorpus([dir]);
	assert.equal(dangerCorpus[0].lines.length, 2);

	// 8. decision-eval capture & provenance verification on compressed traces.
	const traces = findTraceDirs(dir);
	assert.equal(traces.length, 1);
	const captured = await captureTrace(traces[0], { root: dir, pinned: [{ atMs: T0 + 10_000, label: 'p1' }] });
	assert.equal(captured.moments.length, 1);
	assert.equal(captured.moments[0].source.protocolFile, 'quality-protocol.jsonl');
	const obsHash = observationSha256(rawObservation(obsPayload));
	const prov = await verifyProvenance([{
		file: 'inline.json',
		testCase: {
			id: 'c1',
			source: { trace: 'raw', protocolFile: 'quality-protocol.jsonl', line: 2, observationSha256: obsHash },
			state: { observation: rawObservation(obsPayload) },
		},
	}], dir);
	assert.deepEqual(prov.failures, []);

	// 9. checkpoint-batch-core recognizes .jsonl.gz error diagnostics as lost evidence.
	const lost = scoreGame({ observerErrors: ['quality-protocol.jsonl.gz: 2 malformed records'], timeline: { milestones: [] } }, ['blaze_rod']);
	assert.equal(lost.known, false);
});
