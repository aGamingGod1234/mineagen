import assert from 'node:assert/strict';
import test from 'node:test';

import { MINECRAFT_DYNAMIC_TOOLS, NATIVE_AGENT_INSTRUCTIONS, normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';

test('native guidance gives repeat work to one background step', () => {
	const startActionDescription = MINECRAFT_DYNAMIC_TOOLS.find(({ name }) => name === 'startAction').description;
	assert.ok(NATIVE_AGENT_INSTRUCTIONS.length <= 1_500);
	assert.match(NATIVE_AGENT_INSTRUCTIONS, /Give repeat work to one background do_step; chain known next steps with after:<actionId>\./);
	assert.match(startActionDescription, /Return an action handle immediately/);
	assert.match(startActionDescription, /Return an action handle immediately/);
	assert.match(startActionDescription, /Dependent actions still need fresh facts/);
});

test('sequence finish stays an optional exact model-authored verification request', () => {
	const actions = [
		{ actionType: 'wait', arguments: { durationMs: 1 } },
		{ actionType: 'wait', arguments: { durationMs: 2 } },
	];
	assert.deepEqual(normalizeMinecraftToolCall('sequence', { actions }), { kind: 'sequence', actions });
	assert.deepEqual(normalizeMinecraftToolCall('sequence', { actions, finish: { summary: 'goal facts are satisfied' } }), {
		kind: 'sequence', actions, finish: { summary: 'goal facts are satisfied' },
	});
	for (const finish of [{}, { summary: '' }, { summary: 'done', planner: 'another-model' }]) {
		assert.throws(() => normalizeMinecraftToolCall('sequence', { actions, finish }), { code: 'INVALID_MINECRAFT_TOOL_ARGUMENTS' });
	}
	assert.deepEqual(MINECRAFT_DYNAMIC_TOOLS.find(({ name }) => name === 'sequence').inputSchema.properties.finish.required, ['summary']);
});
