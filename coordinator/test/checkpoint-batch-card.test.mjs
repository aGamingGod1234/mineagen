import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { readFileSync, rmSync, writeFileSync } from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { gameCardProblems } from '../../scripts/quality/lib/game-card.mjs';
import { leftSignIns, posixOnly, runAsync, setup } from './checkpoint-batch-fixture.mjs';

// A checkpoint batch played under a test card (scripts/quality/lib/game-card.mjs), against the fake boat CLI.
const card = (extra = {}) => ({ question: 'Does the other arm reach the fortress?', stage: 'nether entry', pairing: 'save point repeat', metric: { kind: 'pass', target: 'fortress' },
	base: 0.2, bar: 0.5, maxPairs: 12, minPairs: 6, wave: 3, perRun: { minutes: 90, calls: 0 }, ...extra });
const verdictCli = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..', '..', 'scripts', 'quality', 'verdict.mjs');

test('a checkpoint card names two plan arms and a milestone every shared save point scores, and plans its most pairs', () => {
	const plan = { arms: { main: {}, other: {} }, savepoints: { nether: { repeats: 12, targets: ['fortress'] }, end: { repeats: 4, targets: ['dragon'], arms: ['main'] } } };
	assert.deepEqual(gameCardProblems(card(), plan, { newArm: 'other', oldArm: 'main' }), []);
	const problems = gameCardProblems(card({ metric: { kind: 'pass' }, maxPairs: 20 }), plan, { newArm: 'othr', oldArm: 'othr' });
	assert.ok(problems.some(p => /othr is not one of the plan's arms/.test(p)));
	assert.ok(problems.some(p => /same arm/.test(p)));
	assert.ok(problems.some(p => /metric.target/.test(p)));
	assert.ok(gameCardProblems(card({ metric: { kind: 'pass', target: 'blaze_rod' } }), plan, { newArm: 'other', oldArm: 'main' }).some(p => /nether does not score blaze_rod/.test(p)));
	assert.ok(gameCardProblems(card({ maxPairs: 20 }), plan, { newArm: 'other', oldArm: 'main' }).some(p => /12 pairs, fewer than the card's maxPairs 20/.test(p)));
});

test('a checkpoint batch under a card stops starting games at its verdict, and verdict.mjs judge on the folder agrees', posixOnly, async () => {
	const root = setup();
	const cardFile = path.join(root, 'card.json');
	writeFileSync(cardFile, JSON.stringify(card()));
	const plan = JSON.parse(readFileSync(path.join(root, 'plan.json'), 'utf8'));
	plan.savepoints.nether.repeats = 12;
	plan.card = { file: cardFile, new: 'other', old: 'main' };
	writeFileSync(path.join(root, 'plan.json'), JSON.stringify(plan));
	writeFileSync(path.join(root, 'MISS-main'), '');
	try {
		const stdout = await runAsync(root);
		assert.match(stdout, /^Card [0-9a-f]{16}/m, 'the card\'s plan is printed before the batch starts');
		const verdict = JSON.parse(readFileSync(path.join(root, 'out/verdict.json'), 'utf8'));
		assert.deepEqual([verdict.verdict, verdict.stoppedEarly, verdict.pairs, verdict.wins], ['PASS', true, 6, 6]);
		const state = JSON.parse(readFileSync(path.join(root, 'out/state.json'), 'utf8'));
		const notStarted = state.games.filter(g => g.state === 'not started').length;
		assert.ok(notStarted >= 8, `only ${notStarted} of 24 games were left unplayed`);
		assert.equal(verdict.gamesNotStarted, notStarted);
		assert.match(readFileSync(path.join(root, 'out/summary.txt'), 'utf8'), /PASS on other v main after 6 pairs \(6 won, 0 lost, 0 tied\); stopped early/);
		const judged = await new Promise(resolve => execFile(process.execPath, [verdictCli, 'judge', cardFile, path.join(root, 'out'), '--new', 'other', '--old', 'main'], { timeout: 60_000 }, (error, out) => resolve({ code: error?.code ?? 0, out })));
		assert.deepEqual([judged.code, judged.out.split(':')[0], /locked when first given/.test(judged.out)], [0, 'PASS', true]);
		assert.equal(leftSignIns(root), '0');
	} finally { rmSync(root, { recursive: true, force: true }); }
});

test('a checkpoint batch with a bad card stops before it makes or prepares any machine', posixOnly, async () => {
	const root = setup();
	const cardFile = path.join(root, 'card.json');
	writeFileSync(cardFile, JSON.stringify(card({ metric: { kind: 'pass', target: 'blaze_rod' } })));
	const plan = JSON.parse(readFileSync(path.join(root, 'plan.json'), 'utf8'));
	plan.savepoints.nether.repeats = 12;
	plan.card = { file: cardFile, new: 'other', old: 'main' };
	writeFileSync(path.join(root, 'plan.json'), JSON.stringify(plan));
	try {
		await assert.rejects(runAsync(root), error => /plan.card:\n\s+save point nether does not score blaze_rod/.test(error.stderr));
		assert.throws(() => readFileSync(path.join(root, 'launches.log')));
	} finally { rmSync(root, { recursive: true, force: true }); }
});
