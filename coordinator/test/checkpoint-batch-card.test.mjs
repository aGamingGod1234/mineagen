import assert from 'node:assert/strict';
import { execFile, execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { gameCardLine, gameCardProblems, gameCardWatch } from '../../scripts/quality/lib/game-card.mjs';
import { cardHash } from '../../scripts/quality/lib/sequential.mjs';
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

test('a count card refuses a plan that stops games once a question is answered, since the arm that answers sooner plays a shorter game', () => {
	const ok = { newArm: 'other', oldArm: 'main' };
	const plan = stopWhen => ({ arms: { main: {}, other: {} }, savepoints: { nether: { repeats: 12, targets: ['fortress'], ...stopWhen } } });
	const count = field => card({ metric: { kind: 'count', better: 'lower', ...(field ? { field } : {}) } });
	for (const field of [undefined, 'deaths', 'playedMinutes', 'calls', 'decisionP50Ms']) {
		const problems = gameCardProblems(count(field), plan({ stopWhen: { advancement: 'nether/obtain_blaze_rod' } }), ok);
		assert.ok(problems.some(p => new RegExp(`save point nether stops a game once its stopWhen advancement question is answered, so the arm that answers sooner plays fewer minutes and its ${field ?? 'deaths'} count is read from a shorter game`).test(p)), String(field));
		assert.ok(gameCardProblems(count(field), { ...plan({}), stopWhen: { items: { 'minecraft:blaze_rod': 6 } } }, ok).some(p => /stopWhen items question is answered/.test(p)), `${field}: a plan-wide question counts too`);
		// A stall stop cuts a stuck arm's game short with fewer deaths, so a count card refuses it too.
		assert.ok(gameCardProblems(count(field), plan({ stopWhen: { stallMinutes: 30 } }), ok).some(p => new RegExp(`save point nether stops a game after stallMinutes 30 with no progress, so an arm stuck in a loop has its ${field ?? 'deaths'} count read from a shorter game`).test(p)), String(field));
	}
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

// verdict.mjs keys the lock by the two arms only, so a judge run under another card on the live folder locks for both.
const blazeCard = () => card({ question: 'Does the other arm get blaze rods?', metric: { kind: 'pass', target: 'blaze_rod' } });
const lockPass = (source, lockCard) => writeLock({ source, newArm: 'other', oldArm: 'main' }, lockCard, { verdict: 'PASS', pairs: 6, wins: 6, losses: 0, consumed: 6 },
	Array.from({ length: 6 }, (_, i) => ({ key: `nether-r${i + 1}`, outcome: 1 })));
const escaped = text => text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

test('a verdict another card locked on the live folder is refused, and never written up as this card\'s', async () => {
	const out = mkdtempSync(path.join(tmpdir(), 'game-card-other-lock-'));
	try {
		await lockPass(out, blazeCard());
		const lines = [];
		const watch = gameCardWatch({ card: card(), newArm: 'other', oldArm: 'main', out, log: line => { lines.push(line); } });
		await watch.update();
		assert.equal(watch.reached(), true, 'no new game starts');
		const report = watch.report({ notStarted: 20 });
		assert.equal(report.verdict, 'REFUSED');
		assert.equal(report.cardHash, cardHash(card()));
		assert.deepEqual([report.lockedUnder.card, report.lockedUnder.question, report.lockedUnder.verdict], [cardHash(blazeCard()), 'Does the other arm get blaze rods?', 'PASS']);
		assert.equal(report.pairs, undefined, 'the other card\'s counts are not reported as this card\'s');
		const line = gameCardLine(report, card());
		for (const text of [line, lines[0]]) {
			assert.match(text, new RegExp(escaped(`locked under card ${cardHash(blazeCard())} ("Does the other arm get blaze rods?")`)));
			assert.doesNotMatch(text, /PASS on other v main/);
		}
		assert.match(line, new RegExp(`^${escaped(`card ${cardHash(card())} (`)}.*${escaped('Does the other arm reach the fortress?): REFUSED')}`));
		// A second read and the end read keep the refusal.
		await watch.update(); await watch.finish();
		assert.equal(watch.report().verdict, 'REFUSED');
	} finally { rmSync(out, { recursive: true, force: true }); }
});

// A batch folder's summary.json as checkpoint-batch writes it: 12 nether pairs, in which the other arm reaches the
// fortress and main does not. states names a game's state where it is not done.
function writeGames(out, states) {
	const games = [];
	for (let repeat = 1; repeat <= 12; repeat++) for (const arm of ['other', 'main']) {
		const id = `nether-r${repeat}-${arm}`, state = states[id] ?? 'done';
		games.push({ id, savepoint: 'nether', repeat, arm, state, score: state === 'done' ? { known: true, targets: { fortress: arm === 'other' ? 1.5 : false } } : null });
	}
	writeFileSync(path.join(out, 'summary.json'), JSON.stringify({ games }));
}
const notStarted = (from, to) => Object.fromEntries(Array.from({ length: to - from + 1 }, (_, i) => ['other', 'main'].map(arm => [`nether-r${from + i}-${arm}`, 'not started'])).flat());

test('a verdict that only the read after the batch ended reaches is reported as reached at the end, not as an early stop', async () => {
	const out = mkdtempSync(path.join(tmpdir(), 'game-card-end-'));
	try {
		// r1's main game is still running and r2 to r7 are done: the reading in the loop ends at r1.
		writeGames(out, { 'nether-r1-main': 'running', ...notStarted(8, 12) });
		const watch = gameCardWatch({ card: card(), newArm: 'other', oldArm: 'main', out });
		await watch.update();
		assert.deepEqual([watch.reached(), watch.report().verdict, watch.report().pairs], [false, 'RUNNING', 0]);
		// The batch ended (a signal, STOP): r1's game is relabelled not finished, which reads as unknown, not as the end.
		writeGames(out, { 'nether-r1-main': 'not finished', ...notStarted(8, 12) });
		await watch.finish();
		const report = watch.report({ notStarted: 10 });
		assert.deepEqual([report.verdict, report.stoppedEarly, report.reachedAtEnd, report.pairs, report.wins], ['PASS', false, true, 6, 6]);
		const line = gameCardLine(report, card());
		assert.match(line, /: PASS on other v main after 6 pairs \(6 won, 0 lost, 0 tied\); reached when the batch ended, not early: the games it left unplayed \(10 not started\) read as unknown/);
		assert.doesNotMatch(line, /stopped early/);
		// It is locked, as verdict.mjs judge on the folder would lock it, so the two agree.
		const locks = JSON.parse(readFileSync(path.join(out, 'verdict-lock.json'), 'utf8'));
		assert.deepEqual([locks['other main'].card, locks['other main'].result.verdict], [cardHash(card()), 'PASS']);
	} finally { rmSync(out, { recursive: true, force: true }); }
});

test('a batch that ends before the card stops says plainly that it gave no verdict and that a new batch starts the count again', async () => {
	const out = mkdtempSync(path.join(tmpdir(), 'game-card-none-'));
	try {
		writeGames(out, notStarted(4, 12));
		const watch = gameCardWatch({ card: card(), newArm: 'other', oldArm: 'main', out });
		await watch.finish();
		const report = watch.report({ notStarted: 18 });
		assert.deepEqual([report.verdict, report.stoppedEarly, report.reachedAtEnd], ['RUNNING', false, false]);
		assert.match(gameCardLine(report, card()), new RegExp(escaped('): no verdict: the batch ended before the card\'s next look (invalid, unknown or not-started games use up repeats: deadline, spend meter, sign-in health or STOP); a new batch under the same card starts its count again, so plan more repeats beyond maxPairs (other v main: ')));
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
	// Without drain "delete", only a card stop deletes a machine this batch created before the batch ends.
	const root = setup({ plan: machines > 2 ? { create: machines - 2, drain: undefined } : {} });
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
		if (machines > 2) {
			// The stop frees every machine at once: the 10 the batch created are deleted then, the 2 listed ones kept.
			const log = readFileSync(path.join(root, 'out/batch.log'), 'utf8');
			const created = state.machines.filter(m => m.created).map(m => m.id).sort();
			assert.equal(created.length, machines - 2);
			assert.deepEqual([...log.matchAll(/deleted (bx_\w+) \(no further game for it\)/g)].map(m => m[1]).sort(), created);
			assert.deepEqual(state.machines.filter(m => !m.created && m.id !== 'none').map(m => m.deleted ?? false), [false, false]);
		}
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

test('a checkpoint batch whose folder another card locked while it played starts no new game and fails, naming both cards', posixOnly, async () => {
	const root = setup();
	const cardFile = path.join(root, 'card.json');
	writeFileSync(cardFile, JSON.stringify(card()));
	const plan = JSON.parse(readFileSync(path.join(root, 'plan.json'), 'utf8'));
	plan.savepoints.nether.repeats = 12;
	plan.card = { file: cardFile, new: 'other', old: 'main' };
	writeFileSync(path.join(root, 'plan.json'), JSON.stringify(plan));
	// The first game to start moves a PASS locked under the blaze-rod card into the batch folder (the fixture's LOCK file).
	const scratch = mkdtempSync(path.join(tmpdir(), 'game-card-lock-src-'));
	try {
		await lockPass(scratch, blazeCard());
		writeFileSync(path.join(root, 'LOCK'), readFileSync(path.join(scratch, 'verdict-lock.json')));
		const failed = await runAsync(root).then(() => null, error => error);
		assert.equal(failed?.code, 1, 'the batch exits non-zero');
		const verdict = JSON.parse(readFileSync(path.join(root, 'out/verdict.json'), 'utf8'));
		assert.deepEqual([verdict.verdict, verdict.cardHash, verdict.lockedUnder.card, verdict.lockedUnder.question], ['REFUSED', cardHash(card()), cardHash(blazeCard()), 'Does the other arm get blaze rods?']);
		const launches = readFileSync(path.join(root, 'launches.log'), 'utf8').trim().split('\n');
		assert.equal(launches.length, 2, 'only the games the first pass started were played');
		assert.equal(verdict.gamesNotStarted, 22);
		const both = new RegExp(`^${escaped(`card ${cardHash(card())} (`)}.*${escaped(`): REFUSED: verdict-lock.json already holds PASS for other v main locked under card ${cardHash(blazeCard())} ("Does the other arm get blaze rods?")`)}`, 'm');
		const summary = readFileSync(path.join(root, 'out/summary.txt'), 'utf8');
		assert.match(summary, both);
		assert.doesNotMatch(summary, /PASS on other v main/);
		assert.equal(leftSignIns(root), '0');
		// Rescoring the folder keeps the refusal.
		execFileSync(process.execPath, [script, '--score', path.join(root, 'out')], { encoding: 'utf8', timeout: 60_000 });
		assert.match(readFileSync(path.join(root, 'out/summary.txt'), 'utf8'), both);
	} finally { rmSync(root, { recursive: true, force: true }); rmSync(scratch, { recursive: true, force: true }); }
});
