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
