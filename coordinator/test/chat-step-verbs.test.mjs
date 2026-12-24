import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';
import { STEP_VERBS } from '../src/native-minecraft-tools.mjs';

// People's chat drops the verb the coordinator puts in front of a step. A verb the mod doesn't know would show again.
test('the mod knows every step verb it has to leave out of chat', () => {
	const source = readFileSync(new URL('../../src/main/java/dev/agaminggod/mineagen/server/AgentVoice.java', import.meta.url), 'utf8');
	const known = [...source.match(/STEPS = Set\.of\(([\s\S]*?)\);/)[1].matchAll(/"([^"]+)"/g)].map((match) => match[1]);
	assert.deepEqual(known.sort(), Object.keys(STEP_VERBS).map((verb) => verb.replace(/_/g, ' ')).sort());
});
