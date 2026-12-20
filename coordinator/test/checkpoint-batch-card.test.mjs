import assert from 'node:assert/strict';
import { execFile, execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { gameCardProblems, gameCardWatch } from '../../scripts/quality/lib/game-card.mjs';
import { writeLock } from '../../scripts/quality/verdict.mjs';
import { leftSignIns, posixOnly, runAsync, script, setup } from './checkpoint-batch-fixture.mjs';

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

test('a checkpoint card refuses a plan that stops games once a question is answered, since that leaves its milestone unknown', () => {
	const ok = { newArm: 'other', oldArm: 'main' };
	const plan = stopWhen => ({ arms: { main: {}, other: {} }, savepoints: { nether: { repeats: 12, targets: ['fortress', 'blaze_rod'], ...stopWhen } } });
	const refused = problems => problems.some(p => /save point nether stops a game once its stopWhen .* question is answered, which leaves fortress unknown/.test(p));
	assert.ok(refused(gameCardProblems(card(), plan({ stopWhen: { advancement: 'nether/obtain_blaze_rod' } }), ok)));
	assert.ok(refused(gameCardProblems(card(), plan({ stopWhen: { items: { 'minecraft:blaze_rod': 6 } } }), ok)));
	assert.ok(refused(gameCardProblems(card(), plan({ stopWhen: { carried: { dimension: 'minecraft:overworld', items: { 'minecraft:blaze_rod': 7 } } } }), ok)));
	assert.ok(refused(gameCardProblems(card(), { ...plan({}), stopWhen: { advancement: 'nether/obtain_blaze_rod' } }, ok)), 'a plan-wide question counts too');
	// A stall stop never scores as answered, and a save point's own stopWhen replaces the plan's.
	assert.deepEqual(gameCardProblems(card(), plan({ stopWhen: { stallMinutes: 30 } }), ok), []);
	assert.deepEqual(gameCardProblems(card(), { ...plan({ stopWhen: { stallMinutes: 30 } }), stopWhen: { advancement: 'nether/obtain_blaze_rod' }, startStall: { minutes: 12, actions: 15 } }, ok), []);
});

test('a verdict that verdict.mjs judge locked on the live folder first stops the batch, and the stop is logged', async () => {
	const out = mkdtempSync(path.join(tmpdir(), 'game-card-lock-'));
	try {
		const result = { verdict: 'FAIL', pairs: 6, wins: 0, losses: 6, consumed: 6 };
		await writeLock({ source: out, newArm: 'other', oldArm: 'main' }, card(), result, Array.from({ length: 6 }, (_, i) => ({ key: `nether-r${i + 1}`, outcome: -1 })));
		const lines = [];
		const watch = gameCardWatch({ card: card(), newArm: 'other', oldArm: 'main', out, log: line => { lines.push(line); } });
		await watch.update();
		assert.equal(watch.reached(), true);
		assert.equal(watch.report({ notStarted: 12 }).verdict, 'FAIL');
		assert.deepEqual(lines.map(line => /FAIL after 6 pairs .*locked by verdict.mjs judge; starting no new game/.test(line)), [true]);
	} finally { rmSync(out, { recursive: true, force: true }); }
});

test('a count card names a count every game scores', () => {
	const plan = { arms: { main: {}, other: {} }, savepoints: { nether: { repeats: 12, targets: ['fortress'] } } };
	const count = field => card({ metric: { kind: 'count', better: 'lower', ...(field ? { field } : {}) } });
	for (const field of [undefined, 'deaths', 'playedMinutes', 'calls', 'decisionP50Ms']) assert.deepEqual(gameCardProblems(count(field), plan, { newArm: 'other', oldArm: 'main' }), [], String(field));
	for (const field of ['death', 'tokens']) assert.ok(gameCardProblems(count(field), plan, { newArm: 'other', oldArm: 'main' }).some(p => new RegExp(`metric.field "${field}" is not a count a game scores`).test(p)), field);
});

// Every pair of the card's plan wins (main never reaches the fortress), so the card says PASS after minPairs 6 pairs.
// The WAVE file brings each pass's games home together, as games that play their whole window do: with 2 machines one
// pair a pass, with 12 the first 6 pairs at once. Stopping at the verdict leaves exactly the 12 games past pair 6
// unplayed in both; judging after the starts of the pass that brought pair 6 home played 2 or 12 of them.
for (const machines of [2, 12]) test(`a checkpoint batch under a card on ${machines} machines starts no game once the pair that decides it comes home, and verdict.mjs judge agrees`, posixOnly, async () => {
	const root = setup({ plan: machines > 2 ? { create: machines - 2 } : {} });
	const cardFile = path.join(root, 'card.json');
	writeFileSync(cardFile, JSON.stringify(card()));
	const plan = JSON.parse(readFileSync(path.join(root, 'plan.json'), 'utf8'));
	plan.savepoints.nether.repeats = 12;
	plan.card = { file: cardFile, new: 'other', old: 'main' };
	writeFileSync(path.join(root, 'plan.json'), JSON.stringify(plan));
	writeFileSync(path.join(root, 'MISS-main'), '');
	writeFileSync(path.join(root, 'WAVE'), '');
	try {
		const stdout = await runAsync(root);
		assert.match(stdout, /^Card [0-9a-f]{16}/m, 'the card\'s plan is printed before the batch starts');
		const verdict = JSON.parse(readFileSync(path.join(root, 'out/verdict.json'), 'utf8'));
		assert.deepEqual([verdict.verdict, verdict.stoppedEarly, verdict.pairs, verdict.wins], ['PASS', true, 6, 6]);
		const state = JSON.parse(readFileSync(path.join(root, 'out/state.json'), 'utf8'));
		assert.equal(state.machines.filter(m => m.id !== 'none').length, machines);
		const notStarted = state.games.filter(g => g.state === 'not started').map(g => g.id);
		assert.deepEqual(notStarted.sort(), state.games.filter(g => g.repeat > 6).map(g => g.id).sort(), 'every game past pair 6, and only those, is left unplayed');
		assert.equal(verdict.gamesNotStarted, 12);
		const launches = readFileSync(path.join(root, 'launches.log'), 'utf8').trim().split('\n');
		assert.equal(launches.length, 12, 'no game was launched after the verdict');
		const summary = readFileSync(path.join(root, 'out/summary.txt'), 'utf8');
		assert.match(summary, /PASS on other v main after 6 pairs \(6 won, 0 lost, 0 tied\); stopped early, 12 planned games not started/);
		const judged = await new Promise(resolve => execFile(process.execPath, [verdictCli, 'judge', cardFile, path.join(root, 'out'), '--new', 'other', '--old', 'main'], { timeout: 60_000 }, (error, out) => resolve({ code: error?.code ?? 0, out })));
		assert.deepEqual([judged.code, judged.out.split(':')[0], /locked when first given/.test(judged.out)], [0, 'PASS', true]);
		assert.equal(leftSignIns(root), '0');
		// Rescoring the folder writes summary.txt again and keeps the card's line.
		execFileSync(process.execPath, [script, '--score', path.join(root, 'out')], { encoding: 'utf8', timeout: 60_000 });
		assert.match(readFileSync(path.join(root, 'out/summary.txt'), 'utf8'), /^card [0-9a-f]{16} .*PASS on other v main after 6 pairs .*stopped early, 12 planned games not started$/m);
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
