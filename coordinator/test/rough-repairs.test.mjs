import assert from 'node:assert/strict';
import test from 'node:test';
import { runRepairs } from './fixtures/rough-repairs.mjs';

// Every kind of file with every kind of damage, then pairs; four in five interrupted by a crash or a refusing disk.
// More cases: node test/fixtures/rough-repairs.mjs --cases 3000
test('an interrupted repair loses nothing that was not in the damaged file itself', { timeout: 300_000 }, async () => {
	const { before, results } = await runRepairs({ cases: 500, seed: 2 });
	assert.deepEqual([before.notes.length, before.actions.length, before['agent-a'].length, before['agent-b'].length, before.blocks.length, before.messages.length], [3, 6, 3, 3, 1, 4], 'the healthy world is full');
	assert.deepEqual(results.find(({ index }) => index === -1).reports, [], 'an undamaged world is the control');
	assert.ok(results.filter(({ hits }) => hits > 0).length > 200, 'the interruptions really strike');
	assert.deepEqual(results.filter(({ wrong }) => wrong.length > 0), []);
});
