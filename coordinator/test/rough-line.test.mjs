import assert from 'node:assert/strict';
import test from 'node:test';
import { FAULTS, lineCase, runLineCases } from './fixtures/rough-line.mjs';

/** The bot hears and acts again, no order stays open, none runs twice. */
const wrong = (row) => !row.back || !row.actedAfter || row.stuckOrders > 0 || row.repeatedOrder > 0 || row.unacknowledged > 0;

test('the bot comes back after every way its line to the game can break', { timeout: 300_000 }, async () => {
	const names = Object.keys(FAULTS).filter((name) => name !== 'killed');
	const rows = await runLineCases({ cases: names.length * 3, seed: 7, kill: false });
	assert.ok(rows.filter(({ fired }) => fired.length > 0).length >= names.length * 2, 'the faults really strike');
	assert.deepEqual(rows.filter(wrong), []);
});

test('a finished order whose result cannot be read is told of once, and the line stays', { timeout: 60_000 }, async () => {
	for (const name of ['unreadable extra', 'unreadable reason']) {
		const row = await lineCase({ faults: [{ name, byte: 6_000 }] });
		assert.deepEqual([row.fired, row.links, wrong(row)], [[name], 1, false], JSON.stringify(row));
	}
});

test('a killed AI side that starts again hears and acts', { timeout: 60_000 }, async () => {
	const row = await lineCase({ faults: [{ name: 'killed', byte: 6_000 }] });
	assert.deepEqual([row.fired, wrong(row)], [['killed'], false], JSON.stringify(row));
});

test('after a game crash the bot comes back in the older save the game starts from', { timeout: 120_000 }, async () => {
	const rows = await runLineCases({ cases: 8, seed: 31, parallel: 3, first: 'game crashed' });
	assert.ok(rows.filter(({ fired }) => fired.includes('game crashed')).length >= 7, 'the crash really happens');
	assert.deepEqual(rows.filter(wrong), []);
});

test('the line breaks, then the game crashes and starts from a save made before both', { timeout: 60_000 }, async () => {
	const faults = [{ name: 'cut to-game', byte: 6_000 }, { name: 'game crashed', byte: 6_000 }];
	const row = await lineCase({ faults });
	assert.deepEqual([row.fired, wrong(row)], [faults.map(({ name }) => name), false], JSON.stringify(row));
});
