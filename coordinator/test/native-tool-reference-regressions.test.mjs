import assert from 'node:assert/strict';
import test from 'node:test';
import { readFileSync } from 'node:fs';
import { MINECRAFT_DYNAMIC_TOOLS, minecraftCapabilities, normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { validateAction } from '../src/schema.mjs';

const reference = readFileSync(new URL('../config/minecraft-agent/.codex/skills/minecraft-control/references/control-reference.md', import.meta.url), 'utf8');

test('every advertised native reference example passes the normalization boundary', () => {
	const examples = [...reference.matchAll(/```json executor-call\r?\n([\s\S]*?)```/g)].map(match => JSON.parse(match[1]));
	assert.ok(examples.length > 40);
	for (const example of examples) {
		const result = normalizeMinecraftToolCall(example.tool, example.arguments);
		if (result.kind === 'action') validateAction({ type: result.actionType, ...result.arguments });
		if (result.kind === 'sequence') for (const action of result.actions) validateAction({ type: action.actionType, ...action.arguments });
	}
});

test('focused sequence reference advertises finish with an accepted executable call', () => {
	const { reference: topic } = minecraftCapabilities({ section: 'control', topic: 'tool:sequence' });
	assert.match(topic, /after every step succeeds and fresh final facts are available/);
	assert.match(topic, /failed step skips finish/);
	assert.match(topic, /AWAITING_OPERATOR_CONFIRMATION/);
	const example = [...topic.matchAll(/```json executor-call\s*([\s\S]*?)```/g)].map(match => JSON.parse(match[1])).find(call => call.arguments.finish);
	assert.ok(example);
	const result = normalizeMinecraftToolCall(example.tool, example.arguments);
	assert.deepEqual(result.finish, example.arguments.finish);
	assert.equal(result.kind, 'sequence');
});

test('postAction tools point to one complete observation-view contract without changing schemas', () => {
	const observe = MINECRAFT_DYNAMIC_TOOLS.find(tool => tool.name === 'observe');
	for (const phrase of ['observationView.id', 'afterObservationId', 'exact delivered ID', 'observationView.replace/remove', 'stale or other-world', 'view:"full"', 'without view sends changed whole sections']) assert.ok(observe.description.includes(phrase), phrase);
	for (const name of ['moveTo', 'mine', 'act', 'sequence']) {
		const tool = MINECRAFT_DYNAMIC_TOOLS.find(tool => tool.name === name);
		assert.ok(tool.inputSchema.properties.view && tool.inputSchema.properties.afterObservationId);
		assert.doesNotMatch(tool.description, /unknown baselines return full/);
		assert.deepEqual(tool.inputSchema.properties.view, observe.inputSchema.properties.view);
		assert.deepEqual(tool.inputSchema.properties.afterObservationId, observe.inputSchema.properties.afterObservationId);
	}
});
