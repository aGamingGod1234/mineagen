import assert from 'node:assert/strict';
import test from 'node:test';
import { DAMAGES, runCases } from './fixtures/rough-saves.mjs';

// Every kind of saved file with every kind of damage, once. More cases: node test/fixtures/rough-saves.mjs --cases 2000
test('one damaged saved file never leaves the bot unable to think, act or look around', { timeout: 300_000 }, async () => {
	const { files, results } = await runCases({ cases: 11 * Object.keys(DAMAGES).length, seed: 1, parallel: 8, again: true, waitMs: 60_000 });
	const control = results.find(({ kind }) => kind === 'control');
	assert.deepEqual([control.thinks, control.acts, control.looks, control.reports, control.delivered], [true, true, true, [], [1, 2, 3, 4, 5]], 'an undamaged folder is the control');
	assert.equal(new Set(files.map(({ kind }) => kind)).size, 11, 'the folder holds every kind of saved file');
	for (const row of results) {
		const label = JSON.stringify(row), missing = [1, 2, 3, 4, 5].filter((n) => !row.delivered.includes(n));
		assert.ok(row.thinks && row.acts && row.looks, label);
		assert.equal(new Set(row.delivered).size, row.delivered.length, `no message twice: ${label}`);
		assert.ok(missing.length <= (row.kind === 'mailbox-page' ? 1 : 0), `only a message whose own page is damaged is lost: ${label}`);
		if (missing.length > 0) assert.ok(row.reports.length > 0, `a lost message is reported: ${label}`);
		assert.ok(row.again.thinks && row.again.acts && row.again.looks && row.again.reports.length === 0, `the second restart is clean: ${label}`);
	}
});
