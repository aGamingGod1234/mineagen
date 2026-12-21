import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, mkdir, writeFile, rm, readFile, truncate } from 'node:fs/promises';
import { gzipSync } from 'node:zlib';
import os from 'node:os';
import path from 'node:path';
import { readBatch, stepMinutes, stepTable, tableText } from '../../scripts/quality/step-table.mjs';

const at = minute => minute === null ? null : { at: 1_797_000_000_000 + minute * 60_000, minute };
function stage({ iron = 10, bucket = 20, flint = 30, nether = null, fortress = null, blaze = null, pearl = null, receipt = null, world = null, calls = 600 } = {}) {
	return { measurementStatus: 'OBSERVED', game: { milestones: { iron_pickaxe: at(iron), bucket: at(bucket), flint_and_steel: at(flint), nether: at(nether), fortress: at(fortress), blaze_rod: at(blaze), ender_pearl: at(pearl) },
		portalLit: { receipt: at(receipt), world: at(world) }, modelUse: { calls } } };
}

/** A checkpoint-batch folder: state.json plus each game's report/stage-score.json. */
async function batch(root, name, games, { fresh = true } = {}) {
	const dir = path.join(root, name, 'run');
	await mkdir(dir, { recursive: true });
	const state = { plan: { savepoints: { fresh: fresh ? { fresh: true, repeats: games.length } : { file: '/sp.json' } } }, games: [] };
	for (const [i, game] of games.entries()) {
		const id = `fresh-r${i + 1}-main`;
		state.games.push({ id, savepoint: 'fresh', commit: 'abc', score: game.score });
		if (game.stage) {
			await mkdir(path.join(dir, 'games', id, 'report'), { recursive: true });
			await writeFile(path.join(dir, 'games', id, 'report', 'stage-score.json'), JSON.stringify(game.stage));
		}
	}
	await writeFile(path.join(dir, 'state.json'), JSON.stringify(state));
	return dir;
}

test('portal lit is the earliest of the receipt and the world, else the Nether entry', () => {
	assert.equal(stepMinutes(stage({ receipt: 50, world: 45 })).portal_lit, 45);
	assert.equal(stepMinutes(stage({ world: 60 })).portal_lit, 60);
	assert.equal(stepMinutes(stage({ nether: 70 })).portal_lit, 70);
	// A Nether entry bounds a late sighting of the portal from above.
	assert.equal(stepMinutes(stage({ world: 90, nether: 80 })).portal_lit, 80);
	assert.equal(stepMinutes(stage()).portal_lit, null);
});

test('counts valid fresh games only; invalid games are listed apart but their calls still count', async () => {
	const root = await mkdtemp(path.join(os.tmpdir(), 'step-table-'));
	try {
		const dir = await batch(root, 'night-1', [
			{ score: { known: true, deaths: 1, stopReason: 'WALL_CLOCK_BUDGET' }, stage: stage({ world: 60, nether: 100, fortress: 120, calls: 700 }) },
			{ score: { known: true, deaths: 2, stopReason: 'WALL_CLOCK_BUDGET' }, stage: stage({ calls: 650 }) },
			{ score: { known: true, deaths: 0, stopReason: 'spend cap reached' }, stage: stage({ flint: null, calls: 500 }) },
			{ score: { known: false, why: 'model invalid: slow model' }, stage: stage({ world: 40, nether: 50, calls: 400 }) },
		]);
		const games = readBatch(dir);
		assert.equal(games[0].night, 'night-1');
		const table = stepTable(games);
		assert.equal(table.valid, 3);
		const row = id => table.rows.find(r => r.id === id);
		assert.deepEqual([row('iron_pickaxe').reached, row('iron_pickaxe').passed], [3, 3]);
		assert.deepEqual([row('flint_and_steel').reached, row('flint_and_steel').passed], [2, 1]);
		assert.equal(row('flint_and_steel').conversion, 0.5);
		assert.deepEqual([row('portal_lit').reached, row('portal_lit').passed, row('portal_lit').medianMinute], [1, 1, 60]);
		assert.deepEqual([row('fortress').reached, row('fortress').passed], [1, 0]);
		assert.equal(row('dragon').passed, null);
		// 2 of the 3 games with a bucket got flint and steel: 67%, the first step under 80%.
		assert.equal(table.firstWeakStep, 'Bucket');
		assert.equal(table.calls.total, 2250);
		assert.equal(table.deaths, 3);
		assert.equal(table.cutByCap, 1);
		assert.equal(table.invalid.length, 1);
		const text = tableText(table);
		assert.match(text, /\| Flint and steel \| 2 \| 1 \| 50% \|/);
		assert.match(text, /Not counted: night-1\/fresh-r4-main: model invalid/);
	} finally { await rm(root, { recursive: true, force: true }); }
});

test('a game without a stage score is not counted, and save-point games are left out', async () => {
	const root = await mkdtemp(path.join(os.tmpdir(), 'step-table-'));
	try {
		const fresh = await batch(root, 'a', [{ score: { known: true, deaths: 0 } }]);
		assert.deepEqual(readBatch(fresh).map(g => [g.valid, g.why]), [[false, 'no stage score']]);
		const silent = await batch(root, 'c', [{ score: { known: true, deaths: 0, health: { verdict: 'valid', answers: { count: 0 } } }, stage: stage() }]);
		assert.deepEqual(readBatch(silent).map(g => [g.valid, g.why]), [[false, 'the model never answered']]);
		const saved = await batch(root, 'b', [{ score: { known: true, deaths: 0 }, stage: stage() }], { fresh: false });
		assert.equal(readBatch(saved).length, 0);
	} finally { await rm(root, { recursive: true, force: true }); }
});

test('a failed or unobserved stage score is not counted as a miss', async () => {
	const root = await mkdtemp(path.join(os.tmpdir(), 'step-table-'));
	try {
		const known = { known: true, deaths: 0, stopReason: 'WALL_CLOCK_BUDGET' };
		const dir = await batch(root, 'broken', [
			{ score: known, stage: stage() },
			{ score: known, stage: { error: 'scorer crashed' } },
			{ score: known, stage: { ...stage(), measurementStatus: 'INVALID' } },
			{ score: known, stage: { measurementStatus: 'OBSERVED', game: {} } },
		]);
		const games = readBatch(dir);
		assert.deepEqual(games.map(g => g.valid), [true, false, false, false]);
		assert.match(games[1].why, /stage score failed: scorer crashed/);
		assert.equal(games[2].why, 'stage score INVALID');
		assert.equal(games[3].why, 'stage score without milestones');
		const table = stepTable(games);
		assert.deepEqual([table.valid, table.rows[0].reached], [1, 1]);
	} finally { await rm(root, { recursive: true, force: true }); }
});

test("run-long's own SPEND_CAP code counts as cut by the cap", async () => {
	const root = await mkdtemp(path.join(os.tmpdir(), 'step-table-'));
	try {
		const dir = await batch(root, 'cap', [
			{ score: { known: true, deaths: 0, stopReason: 'SPEND_CAP' }, stage: stage() },
			{ score: { known: true, deaths: 0, stopReason: 'ENDED_EARLY:SPEND_CAP' }, stage: stage() },
			{ score: { known: true, deaths: 0, stopReason: 'WALL_CLOCK_BUDGET' }, stage: stage() },
		]);
		assert.equal(stepTable(readBatch(dir)).cutByCap, 2);
	} finally { await rm(root, { recursive: true, force: true }); }
});

test('exactly 80% is not weak, and an even count takes the mean of the middle two minutes', () => {
	const game = minutes => ({ valid: true, night: 'n', id: 'g', calls: 0, deaths: 0, cut: false, minutes });
	const reach = (iron, bucket) => ({ ...stepMinutes(stage({ iron, bucket, flint: null })) });
	const games = [reach(10, 20), reach(20, 30), reach(30, 40), reach(40, 50), reach(50, null)].map(game);
	const table = stepTable(games);
	const iron = table.rows.find(r => r.id === 'iron_pickaxe');
	assert.deepEqual([iron.reached, iron.passed, iron.conversion], [5, 4, 0.8]);
	assert.equal(table.firstWeakStep, 'Bucket');
	const bucket = table.rows.find(r => r.id === 'bucket');
	assert.equal(bucket.medianMinute, 35);
});

test('a game stopped once its question was answered is left out of "got past" from its last step', async () => {
	const root = await mkdtemp(path.join(os.tmpdir(), 'step-table-'));
	try {
		const dir = await batch(root, 'answered', [
			{ score: { known: true, deaths: 0, stopReason: 'QUESTION_ANSWERED: nether/obtain_blaze_rod' }, stage: stage({ world: 60, nether: 70, fortress: 90, blaze: 100 }) },
			{ score: { known: true, deaths: 0, stopReason: 'STALL' }, stage: stage({ flint: null }) },
		]);
		const table = stepTable(readBatch(dir));
		const row = id => table.rows.find(r => r.id === id);
		assert.deepEqual([row('blaze_rod').reached, row('blaze_rod').passed, row('blaze_rod').conversion, row('blaze_rod').answeredHere], [1, 0, null, 1]);
		assert.deepEqual([row('fortress').reached, row('fortress').passed, row('fortress').conversion], [1, 1, 1]);
		// The stalled game is a miss at the bucket; the answered one is not a miss at blaze rods.
		assert.equal(table.firstWeakStep, 'Bucket');
		assert.deepEqual([table.stoppedAnswered, table.stoppedForStall], [1, 1]);
		const text = tableText(table);
		assert.match(text, /Stopped for a stall: 1 valid games/);
		assert.match(text, /Stopped by their goal \(question answered or game won\): 1 valid games; left out of "got past" where they had not reached the next step \(Blaze rods 1\)/);
	} finally { await rm(root, { recursive: true, force: true }); }
});

test('calls of attempts set aside by a stalled start are counted', async () => {
	const root = await mkdtemp(path.join(os.tmpdir(), 'step-table-'));
	try {
		const dir = await batch(root, 'stalled', [{ score: { known: true, deaths: 0, stopReason: 'WALL_CLOCK_BUDGET' }, stage: stage({ calls: 600 }) }]);
		const first = path.join(dir, 'games', 'fresh-r1-main.stalled-1', 'report');
		await mkdir(first, { recursive: true });
		await writeFile(path.join(first, 'stage-score.json'), JSON.stringify({ game: { modelUse: { calls: 7 } } }));
		const second = path.join(dir, 'games', 'fresh-r1-main.stalled-2', 'raw');
		await mkdir(second, { recursive: true });
		const row = JSON.stringify({ event: 'native_model_call' });
		// Two loose rows, one call written twice (reconciled usage), and a row from before the goal started.
		const call = id => JSON.stringify({ event: 'native_model_call', goalRevision: 1, modelCallId: id });
		await writeFile(path.join(second, 'quality-usage.jsonl.gz'), gzipSync(`${row}\n${row}\n${call('c1')}\n${call('c1')}\n{"event":"native_model_call","goalRevision":0}\n{"event":"other"}\n`));
		await writeFile(path.join(second, 'quality-usage.jsonl.1'), `${row}\n`);
		await mkdir(path.join(dir, 'games', 'fresh-r1-main.stalled-3'), { recursive: true });
		const [game] = readBatch(dir);
		assert.deepEqual([game.calls, game.lastAttemptCalls, game.stalledAttempts, game.stalledWithoutCalls], [611, 600, 3, 1]);
		const table = stepTable([game]);
		assert.equal(table.calls.total, 611);
		assert.match(tableText(table), /with 3 stalled-start attempts \(1 without readable usage records, not counted: the total is a lower bound\)/);
	} finally { await rm(root, { recursive: true, force: true }); }
});

test('a goal stop counts at a step only when the game reached the next one, whatever its prefix', async () => {
	const root = await mkdtemp(path.join(os.tmpdir(), 'step-table-'));
	try {
		const dir = await batch(root, 'goal', [
			// Pearls early from an enderman, then stopped on entering the Nether: not a miss at the Nether.
			{ score: { known: true, deaths: 0, stopReason: 'QUESTION_ANSWERED: story/enter_the_nether' }, stage: stage({ world: 50, nether: 60, pearl: 40 }) },
			{ score: { known: true, deaths: 0, stopReason: 'ENDED_EARLY:QUESTION_ANSWERED: story/enter_the_nether' }, stage: stage({ world: 50, nether: 60 }) },
			{ score: { known: true, deaths: 0, stopReason: 'WALL_CLOCK_BUDGET' }, stage: stage({ world: 50, nether: 60, fortress: 80 }) },
		]);
		const table = stepTable(readBatch(dir));
		const nether = table.rows.find(r => r.id === 'nether');
		assert.deepEqual([nether.reached, nether.passed, nether.conversion, nether.answeredHere], [3, 1, 1, 2]);
		// The answered games reached the portal and the Nether, so they count as getting past the portal.
		assert.deepEqual(table.rows.find(r => r.id === 'portal_lit').conversion, 1);
		assert.equal(table.stoppedAnswered, 2);
		// The played-out game reached a fortress with no blaze rods: that is the first miss.
		assert.equal(table.firstWeakStep, 'Fortress found');
	} finally { await rm(root, { recursive: true, force: true }); }
});

test('deaths come from valid games only', async () => {
	const root = await mkdtemp(path.join(os.tmpdir(), 'step-table-'));
	try {
		const dir = await batch(root, 'deaths', [
			{ score: { known: true, deaths: 2, stopReason: 'WALL_CLOCK_BUDGET' }, stage: stage() },
			{ score: { known: true, deaths: 5, stopReason: 'WALL_CLOCK_BUDGET' }, stage: { ...stage(), measurementStatus: 'INVALID' } },
		]);
		assert.equal(stepTable(readBatch(dir)).deaths, 2);
	} finally { await rm(root, { recursive: true, force: true }); }
});

test('each stop the scorer can keep valid has its place in the table', async () => {
	const root = await mkdtemp(path.join(os.tmpdir(), 'step-table-'));
	try {
		const reasons = ['DRAGON_KILLED', 'verified goal completion', 'STALL: no progress for 20 min', 'spend cap reached: nightly cap 2900 model calls', 'WALL_CLOCK_BUDGET', null];
		const dir = await batch(root, 'kinds', reasons.map(stopReason => ({ score: { known: true, deaths: 0, stopReason }, stage: stage() })));
		const games = readBatch(dir);
		assert.deepEqual(games.map(g => [g.answered, g.stall, g.cut]), [[true, false, false], [true, false, false], [false, true, false], [false, false, true], [false, false, false], [false, false, false]]);
		const table = stepTable(games);
		assert.deepEqual([table.stoppedAnswered, table.stoppedForStall, table.cutByCap], [2, 1, 1]);
		// No game lit a portal: the 4 played-out games miss at flint and steel, the 2 won ones are left out there.
		const flint = table.rows.find(r => r.id === 'flint_and_steel');
		assert.deepEqual([flint.reached, flint.passed, flint.answeredHere, flint.conversion], [6, 0, 2, 0]);
	} finally { await rm(root, { recursive: true, force: true }); }
});

test("a last attempt without a stage-score count is read from its journals, else its calls are unknown", async () => {
	const root = await mkdtemp(path.join(os.tmpdir(), 'step-table-'));
	try {
		const unknown = { known: false, why: 'STALLED_START: no progress' };
		const dir = await batch(root, 'last', [{ score: unknown, stage: { error: 'boom' } }, { score: unknown, stage: { error: 'boom' } }]);
		for (const id of ['fresh-r1-main', 'fresh-r2-main']) {
			const stalled = path.join(dir, 'games', `${id}.stalled-1`, 'report');
			await mkdir(stalled, { recursive: true });
			await writeFile(path.join(stalled, 'stage-score.json'), JSON.stringify({ game: { modelUse: { calls: 7 } } }));
		}
		// The first game's last attempt kept 3 calls in its journal (a plain and a .gz copy of one generation: read once).
		const raw = path.join(dir, 'games', 'fresh-r1-main', 'raw');
		await mkdir(raw, { recursive: true });
		const rows = ['a', 'b', 'c'].map(id => JSON.stringify({ event: 'native_model_call', goalRevision: 1, modelCallId: id })).join('\n') + '\n';
		await writeFile(path.join(raw, 'quality-usage.jsonl'), rows);
		await writeFile(path.join(raw, 'quality-usage.jsonl.gz'), gzipSync(rows + JSON.stringify({ event: 'native_model_call' }) + '\n'));
		const games = readBatch(dir);
		assert.deepEqual(games.map(g => [g.calls, g.lastAttemptCalls, g.callsMissing]), [[10, 3, false], [null, null, true]]);
		const table = stepTable(games);
		assert.deepEqual([table.calls.total, table.calls.games, table.calls.missing], [10, 1, 1]);
		assert.match(tableText(table), /Calls unknown \(last attempt without readable usage records, left out of the total\): last\/fresh-r2-main\./);
	} finally { await rm(root, { recursive: true, force: true }); }
});

test('each file the table reads, cut short in turn, is unknown evidence: never a crash, never a zero', async () => {
	const root = await mkdtemp(path.join(os.tmpdir(), 'step-table-'));
	try {
		const known = { known: true, deaths: 1, stopReason: 'WALL_CLOCK_BUDGET' };
		const journal = ['x', 'y'].map(id => JSON.stringify({ event: 'native_model_call', goalRevision: 1, modelCallId: id })).join('\n') + '\n';
		// One batch per input file: a good game whose last attempt scored, a game whose stage score failed (its calls come
		// from its journals), and a stalled attempt with a stage score and one with a journal.
		async function make(name) {
			const dir = await batch(root, name, [{ score: known, stage: stage({ calls: 600 }) }, { score: known, stage: { error: 'boom' } }]);
			const raw = path.join(dir, 'games', 'fresh-r2-main', 'raw');
			await mkdir(raw, { recursive: true });
			await writeFile(path.join(raw, 'quality-usage.jsonl'), journal);
			await writeFile(path.join(raw, 'quality-usage.jsonl.1.gz'), gzipSync(journal.replaceAll('"x"', '"z"')));
			const scored = path.join(dir, 'games', 'fresh-r1-main.stalled-1', 'report');
			await mkdir(scored, { recursive: true });
			await writeFile(path.join(scored, 'stage-score.json'), JSON.stringify({ game: { modelUse: { calls: 7 } } }));
			const logged = path.join(dir, 'games', 'fresh-r1-main.stalled-2', 'raw');
			await mkdir(logged, { recursive: true });
			await writeFile(path.join(logged, 'quality-usage.jsonl'), journal);
			return dir;
		}
		const whole = readBatch(await make('whole'));
		assert.deepEqual(whole.map(g => [g.valid, g.calls]), [[true, 609], [false, 3]]);
		const cases = {
			'state.json': dir => readBatch(dir),
			'games/fresh-r1-main/report/stage-score.json': dir => readBatch(dir),
			'games/fresh-r2-main/raw/quality-usage.jsonl': dir => readBatch(dir),
			'games/fresh-r2-main/raw/quality-usage.jsonl.1.gz': dir => readBatch(dir),
			'games/fresh-r1-main.stalled-1/report/stage-score.json': dir => readBatch(dir),
			'games/fresh-r1-main.stalled-2/raw/quality-usage.jsonl': dir => readBatch(dir),
		};
		const seen = {};
		for (const [i, file] of Object.keys(cases).entries()) {
			const dir = await make(`cut-${i}`);
			const full = path.join(dir, file);
			// Cut off its last bytes, as a copy or a write stopped partway would.
			await truncate(full, (await readFile(full)).length - 3);
			const games = cases[file](dir);
			const table = stepTable(games);
			seen[file] = { games: games.map(g => g.batch ? ['batch', g.why] : [g.valid, g.why, g.calls]), total: table.calls.total, missing: table.calls.missing, unread: table.unreadBatches.length };
			seen[file].text = tableText(table);
		}
		assert.match(seen['state.json'].text, /Batch not read: cut-0: state\.json unreadable: its games and calls are unknown\./);
		assert.match(seen['games/fresh-r2-main/raw/quality-usage.jsonl'].text, /Calls unknown .*: cut-2\/fresh-r2-main\./);
		for (const value of Object.values(seen)) delete value.text;
		assert.deepEqual(seen, {
			// The batch is listed apart, with no games and no calls read from it.
			'state.json': { games: [['batch', 'state.json unreadable: its games and calls are unknown']], total: 0, missing: 0, unread: 1 },
			// The game is not counted, and with no journal its calls are unknown (its stalled attempts' calls do not stand in).
			'games/fresh-r1-main/report/stage-score.json': { games: [[false, 'stage score unreadable', null], [false, 'stage score failed: boom', 3]], total: 3, missing: 1, unread: 0 },
			// A cut journal makes that attempt's calls unknown, not a partial count.
			'games/fresh-r2-main/raw/quality-usage.jsonl': { games: [[true, null, 609], [false, 'stage score failed: boom', null]], total: 609, missing: 1, unread: 0 },
			'games/fresh-r2-main/raw/quality-usage.jsonl.1.gz': { games: [[true, null, 609], [false, 'stage score failed: boom', null]], total: 609, missing: 1, unread: 0 },
			// A stalled attempt's cut stage score falls back to nothing (it has no journal): not counted, said in the note.
			'games/fresh-r1-main.stalled-1/report/stage-score.json': { games: [[true, null, 602], [false, 'stage score failed: boom', 3]], total: 605, missing: 0, unread: 0 },
			'games/fresh-r1-main.stalled-2/raw/quality-usage.jsonl': { games: [[true, null, 607], [false, 'stage score failed: boom', 3]], total: 610, missing: 0, unread: 0 },
		});
	} finally { await rm(root, { recursive: true, force: true }); }
});
