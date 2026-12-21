import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, mkdir, writeFile, rm } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { readBatch, stepMinutes, stepTable, tableText } from '../../scripts/quality/step-table.mjs';

const at = minute => minute === null ? null : { at: 1_797_000_000_000 + minute * 60_000, minute };
function stage({ iron = 10, bucket = 20, flint = 30, nether = null, fortress = null, receipt = null, world = null, calls = 600 } = {}) {
	return { measurementStatus: 'OBSERVED', game: { milestones: { iron_pickaxe: at(iron), bucket: at(bucket), flint_and_steel: at(flint), nether: at(nether), fortress: at(fortress), blaze_rod: null },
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
