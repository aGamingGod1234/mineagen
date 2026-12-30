import test from 'node:test';
import assert from 'node:assert/strict';
import os from 'node:os';
import path from 'node:path';
import { mkdtemp, mkdir, readdir, writeFile, rm } from 'node:fs/promises';
import { modelHealth, readModelHealth, gameFolderHealth, healthText } from '../../scripts/quality/lib/model-health.mjs';
import { scoreGame, summarize, healthSplits } from '../../scripts/quality/lib/checkpoint-batch-core.mjs';
import { scoreStageRun } from '../../scripts/quality/stage-score.mjs';

const T0 = 1_000_000, MIN = 60_000;
// n answers of ms each, spread evenly over the minutes [from, to).
const answers = (n, ms, from = 0, to = 60) => Array.from({ length: n }, (_, i) => ({ at: T0 + (from + (to - from) * i / n) * MIN, ms }));
const turns = (n, code = null, from = 0, to = 60) => Array.from({ length: n }, (_, i) => ({ at: T0 + (from + (to - from) * i / n) * MIN, code }));

test('model health: a healthy Codex game is valid; one on a slow sign-in is invalid by its median, failed turns and windows', () => {
	const healthy = modelHealth({ answers: answers(120, 2600), turns: [...turns(60), ...turns(8, 'STALE_PLAN')], startedAt: T0, endedAt: T0 + 60 * MIN, effort: 'low' });
	assert.equal(healthy.verdict, 'valid');
	assert.deepEqual(healthy.reasons, []);
	assert.equal(healthy.turns.failed, 0, 'a replaced plan (STALE_PLAN) is not a failed turn');
	assert.deepEqual({ count: healthy.answers.count, p50Ms: healthy.answers.p50Ms }, { count: 120, p50Ms: 2600 });
	assert.equal(healthy.activeWindows, 6);
	assert.match(healthText(healthy), /^model ok \(median answer 2\.6 s, 0 failed turns\)$/);

	const slow = modelHealth({ answers: answers(60, 10_000), turns: [...turns(40), ...turns(20, 'PLANNING_TIMEOUT'), ...turns(5, 'PROVIDER_CIRCUIT_OPEN')], startedAt: T0, endedAt: T0 + 60 * MIN, effort: 'low' });
	assert.equal(slow.verdict, 'invalid');
	assert.deepEqual(slow.reasons, ['slow model: median answer 10.0 s (over 6 s)', 'failed turns: 25 of 65 timed out or hit an open circuit', 'slow stretch: 6 of 6 ten-minute windows slow']);
	assert.deepEqual(slow.slowAfterMinute12, [20, 30, 40, 50]);
});

test('model health: each leg alone, the few-answers stalled start, and nothing to judge', () => {
	// Slow but no failed turns (a sign-in that answers late but answers).
	const late = modelHealth({ answers: answers(40, 8500), turns: turns(17), startedAt: T0, endedAt: T0 + 60 * MIN });
	assert.equal(late.verdict, 'invalid');
	assert.match(late.reasons[0], /^slow model/);
	// Two answers, four timeouts: too few answers for a median, the failed turns decide.
	const stalled = modelHealth({ answers: answers(2, 11_000, 0, 10), turns: turns(4, 'PLANNING_TIMEOUT', 0, 13), startedAt: T0, endedAt: T0 + 13 * MIN });
	assert.equal(stalled.verdict, 'invalid');
	assert.deepEqual(stalled.reasons.map(r => r.split(':')[0]), ['failed turns', 'slow stretch']);
	// Two failed turns in a long healthy game: under the floor of three, and under a tenth of the turns.
	const blip = modelHealth({ answers: answers(200, 2500, 0, 180), turns: [...turns(100, null, 0, 180), ...turns(2, 'PLANNING_TIMEOUT', 100, 101)], startedAt: T0, endedAt: T0 + 180 * MIN });
	assert.equal(blip.verdict, 'valid');
	assert.deepEqual(blip.slowAfterMinute12, [100], 'the slow window after minute 12 is still listed');
	// A slowdown for the last third of a game: the policy share (a quarter of the active windows) invalidates it.
	const turned = modelHealth({ answers: [...answers(120, 2500, 0, 120), ...answers(30, 3000, 120, 180).map(a => ({ ...a, ms: 9000 }))], turns: turns(80, null, 0, 180), startedAt: T0, endedAt: T0 + 180 * MIN });
	assert.equal(turned.answers.p50Ms, 2500, 'the whole-game median stays healthy');
	assert.deepEqual(turned.reasons, ['slow stretch: 6 of 18 ten-minute windows slow']);
	const none = modelHealth({ startedAt: T0, endedAt: T0 + 60 * MIN });
	assert.equal(none.verdict, 'unknown');
});

test('model health v2: a usage-capped sign-in (refused turns, then a silent model) is invalid; v1 keeps its meaning', () => {
	// The model answered until minute 20 of a 90-min game, one turn was refused (RATE_LIMITED), then nothing.
	const capped = { answers: answers(40, 2600, 0, 20), turns: [...turns(25, null, 0, 20), { at: T0 + 20.5 * MIN, code: 'RATE_LIMITED' }], startedAt: T0, endedAt: T0 + 90 * MIN, effort: 'low' };
	const v2 = modelHealth(capped);
	assert.equal(v2.rule, 'model-health-v2');
	assert.equal(v2.verdict, 'invalid');
	assert.equal(v2.turns.failed, 1, 'a refused turn counts as failed');
	assert.equal(v2.longestSilenceMinutes, 69.5);
	assert.ok(v2.reasons.includes('model silent: no model turn or answer for 69.5 min from minute 20.5'));
	const v1 = modelHealth({ ...capped, rule: 'model-health-v1' });
	assert.deepEqual({ rule: v1.rule, verdict: v1.verdict, failed: v1.turns.failed }, { rule: 'model-health-v1', verdict: 'valid', failed: 0 }, 'v1 misses it, as frozen');
	// usage_limit_reached in lower case is a failed turn too; three of them in twenty turns invalidate a game on their own.
	const refused = modelHealth({ answers: answers(60, 2500, 0, 60), turns: [...turns(17, null, 0, 60), ...turns(3, 'usage_limit_reached', 30, 33)], startedAt: T0, endedAt: T0 + 60 * MIN });
	assert.match(refused.reasons[0], /^failed turns: 3 of 20/);
	// A healthy game's long action (14 min with no model turn) stays valid.
	const longAction = modelHealth({ answers: [...answers(100, 2500, 0, 100), ...answers(100, 2500, 114, 355)], turns: [...turns(60, null, 0, 100), ...turns(60, null, 114, 355)], startedAt: T0, endedAt: T0 + 355 * MIN });
	assert.equal(longAction.verdict, 'valid');
	assert.throws(() => modelHealth({ ...capped, rule: 'model-health-v9' }), /unknown model health rule/);
});

test('model health: the latency cut applies to Codex at low and medium effort only; failed turns apply to every provider', () => {
	const slowAnswers = answers(60, 20_000);
	assert.equal(modelHealth({ answers: slowAnswers, turns: turns(30), startedAt: T0, provider: 'claude', effort: 'low' }).verdict, 'valid');
	assert.equal(modelHealth({ answers: slowAnswers, turns: turns(30), startedAt: T0, provider: 'claude' }).latencyRuleApplies, false);
	assert.equal(modelHealth({ answers: slowAnswers, turns: turns(30), startedAt: T0, provider: 'codex', effort: 'high' }).verdict, 'valid');
	assert.equal(modelHealth({ answers: slowAnswers, turns: turns(30), startedAt: T0, provider: 'codex', effort: 'medium' }).verdict, 'invalid');
	assert.equal(modelHealth({ answers: answers(60, 2000), turns: [...turns(30), ...turns(10, 'PLANNING_TIMEOUT')], startedAt: T0, provider: 'claude' }).verdict, 'invalid');
});

test('model health reads the play agent\'s answers and turns inside the window, as game.modelLatency counts them', async () => {
	const raw = await mkdtemp(path.join(os.tmpdir(), 'model-health-'));
	try {
		const call = (extra) => JSON.stringify({ event: 'native_model_call', agentId: 'a', goalRevision: 1, totalMs: 2000, at: T0 + MIN, ...extra });
		await writeFile(path.join(raw, 'quality-usage.jsonl'), [
			call({}), call({ endedAt: T0 + 2 * MIN }), call({ totalMs: 9000, interrupted: true }), call({ goalRevision: 0 }), call({ agentId: 'goal-spec-x' }),
			call({ at: T0 - MIN }), call({ at: T0 + 90 * MIN }), JSON.stringify({ event: 'native_model_call', agentId: 'a', goalRevision: 1, at: T0 + MIN }),
			JSON.stringify({ event: 'native_token_usage', agentId: 'a' }),
		].join('\n') + '\n');
		// The rotated older piece is read too.
		await writeFile(path.join(raw, 'quality-usage.jsonl.1'), call({ totalMs: 3000 }) + '\n');
		await writeFile(path.join(raw, 'quality-provider-usage.jsonl'), [
			{ agentId: 'goal-spec-x', outcome: 'success', observedAtMs: T0 }, { agentId: 'a', outcome: 'success', observedAtMs: T0 + MIN },
			{ agentId: 'a', outcome: 'error', error: { code: 'PLANNING_TIMEOUT' }, observedAtMs: T0 + 2 * MIN }, { agentId: 'b', outcome: 'success', observedAtMs: T0 + MIN },
		].map(r => JSON.stringify(r)).join('\n') + '\n');
		const h = await readModelHealth(raw, { agentId: 'a', startedAt: T0, endedAt: T0 + 60 * MIN });
		assert.equal(h.answers.count, 3, 'interrupted, goal-spec, revision 0, out-of-window and untimed calls are left out');
		assert.deepEqual({ count: h.turns.count, failed: h.turns.failed }, { count: 2, failed: 1 });
	} finally { await rm(raw, { recursive: true, force: true }); }
});

test('a copied game folder is judged from its report and the journals in game.tgz; no report or no journals is null', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'model-health-game-'));
	try {
		assert.equal(await gameFolderHealth(dir), null);
		await mkdir(path.join(dir, 'report'));
		await writeFile(path.join(dir, 'report', 'long-run.json'), JSON.stringify({ timeline: { startedAt: T0, playedMs: 30 * MIN }, profile: { provider: 'codex', reasoningEffort: 'low' } }));
		assert.equal(await gameFolderHealth(dir), null, 'no journals');
		const pack = path.join(dir, 'pack');
		await mkdir(path.join(pack, 'raw'), { recursive: true });
		await writeFile(path.join(pack, 'raw', 'quality-usage.jsonl'), answers(10, 12_000, 0, 20).map(a => JSON.stringify({ event: 'native_model_call', agentId: 'a', goalRevision: 1, totalMs: a.ms, at: a.at })).join('\n') + '\n');
		const { execFileSync } = await import('node:child_process');
		execFileSync('tar', ['-czf', path.join('..', 'game.tgz'), '.'], { cwd: pack });
		const h = await gameFolderHealth(dir);
		assert.equal(h.verdict, 'invalid');
		assert.equal(h.answers.count, 10);
		await assert.rejects(readdir(path.join(dir, 'raw')), { code: 'ENOENT' });
		await mkdir(path.join(dir, 'raw'));
		const turn = 'quality-provider-usage.jsonl';
		await writeFile(path.join(dir, 'raw', turn), JSON.stringify({ agentId: 'a', observedAtMs: T0 + MIN }));
		const mixed = await gameFolderHealth(dir);
		assert.equal(mixed.answers.count, 10);
		assert.equal(mixed.turns.count, 1);
		assert.deepEqual(await readdir(path.join(dir, 'raw')), [turn]);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('the stage score carries the model health block', async () => {
	const dir = await mkdtemp(path.join(os.tmpdir(), 'model-health-stage-'));
	try {
		await writeFile(path.join(dir, 'quality-samples.jsonl'), [{ at: T0, health: 20, deathCounter: 0, inventoryNbt: '[]' }, { at: T0 + 30 * MIN, health: 20, deathCounter: 0, inventoryNbt: '[]' }].map(s => JSON.stringify(s)).join('\n') + '\n');
		await writeFile(path.join(dir, 'quality-usage.jsonl'), answers(20, 2500, 0, 30).map(a => JSON.stringify({ event: 'native_model_call', agentId: 'a', goalRevision: 1, totalMs: a.ms, at: a.at })).join('\n') + '\n');
		const score = await scoreStageRun(dir);
		assert.equal(score.health.verdict, 'valid');
		assert.equal(score.health.answers.count, 20);
	} finally { await rm(dir, { recursive: true, force: true }); }
});

test('a game on an invalid model scores unknown and counts apart; a pair with one invalid arm is listed', () => {
	const report = { timeline: { startedAt: T0, playedMs: 60 * MIN, stopReason: 'WALL_CLOCK_BUDGET', milestones: [{ id: 'fortress', reached: true, elapsedMs: 120_000 }], deaths: [] } };
	const valid = modelHealth({ answers: answers(60, 2500), turns: turns(30), startedAt: T0 });
	const invalid = modelHealth({ answers: answers(60, 10_000), turns: turns(30), startedAt: T0 });
	assert.equal(scoreGame(report, ['fortress']).known, true, 'not judged: scored as before');
	const ok = scoreGame(report, ['fortress'], { health: valid });
	assert.equal(ok.known, true); assert.equal(ok.health.verdict, 'valid');
	const bad = scoreGame(report, ['fortress'], { health: invalid });
	assert.deepEqual({ known: bad.known, invalidModel: bad.invalidModel, fortress: bad.targets.fortress }, { known: false, invalidModel: true, fortress: null });
	assert.match(bad.why, /^model invalid: slow model: median answer 10\.0 s/);
	const missing = scoreGame(report, ['fortress'], { health: null });
	assert.deepEqual({ known: missing.known, why: missing.why }, { known: false, why: 'model health unknown' });

	const games = [
		{ id: 'n-r1-main', savepoint: 'n', repeat: 1, arm: 'main', state: 'done', score: ok },
		{ id: 'n-r1-new', savepoint: 'n', repeat: 1, arm: 'new', state: 'done', score: bad },
		{ id: 'n-r2-main', savepoint: 'n', repeat: 2, arm: 'main', state: 'done', score: missing },
		{ id: 'n-r2-new', savepoint: 'n', repeat: 2, arm: 'new', state: 'done', score: ok },
	];
	const rows = summarize(games, { arms: { main: {}, new: {} }, savepoints: { n: { targets: ['fortress'] } } });
	assert.deepEqual(rows.map(r => [r.arm, r.known, r.invalidModel, r.healthUnknown]), [['main', 1, 0, 1], ['new', 1, 1, 0]]);
	assert.deepEqual(healthSplits(games), [{ savepoint: 'n', repeat: 1, verdicts: { main: 'valid', new: 'invalid' } }]);
});
