import assert from 'node:assert/strict';
import test from 'node:test';

import { ARENA_SCRIPT_API_REFERENCE } from '../src/prompts.mjs';

test('planner prompt makes observed stable ids the only combat target authority', () => {
	assert.match(ARENA_SCRIPT_API_REFERENCE, /candidate\.stableId/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /targetId/);
	assert.match(ARENA_SCRIPT_API_REFERENCE, /names, invented UUIDs and nearest_hostile\/nearest_player\/nearest_living are invalid/);
});
