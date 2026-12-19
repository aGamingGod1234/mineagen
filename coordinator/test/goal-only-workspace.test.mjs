import assert from 'node:assert/strict';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import test from 'node:test';

import { ACTION_FIELDS } from '../src/constants.mjs';
import { goalSpecInstructions, nativeInstructions } from '../src/codex-service.mjs';
import { MinecraftAgentWorkspace, agentInstructions, skillInstructions } from '../src/minecraft-agent-workspace.mjs';
import { CONTROL_REFERENCE_TOPICS, controlReferenceInstructions, controlReferenceTopics, minecraftControlReference } from '../src/minecraft-control-reference.mjs';
import { NATIVE_AGENT_INSTRUCTIONS, normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';

const templateRoot = fileURLToPath(new URL('../config/minecraft-agent/', import.meta.url));
const skillRoot = '.codex/skills/minecraft-control';
const documents = ['AGENTS.md', `${skillRoot}/SKILL.md`, `${skillRoot}/references/control-reference.md`];
const read = root => Promise.all(documents.map(file => readFile(path.join(root, file), 'utf8')));
const [agents, skill, reference] = await read(templateRoot);
const on = { MINEAGEN_PLAN_GOAL_ONLY: 'on' };
const advice = /now\.(?:plan|route|intent)|needed ore|taskPlan|Live advisory plan|spare shield|iron pickaxe|blaze rods|How to play|How a player plays|# The route|Trip preparation|Cave travel|Preparation and travel|capabilities strategy|Control topic routines|Reclaim workstations|executor-call|executor-bad-call/i;

function withSwitch(t, value) {
	const previous = process.env.MINEAGEN_PLAN_GOAL_ONLY;
	t.after(() => {
		if (previous === undefined) delete process.env.MINEAGEN_PLAN_GOAL_ONLY;
		else process.env.MINEAGEN_PLAN_GOAL_ONLY = previous;
	});
	process.env.MINEAGEN_PLAN_GOAL_ONLY = value;
}

test('without goal-only the shipped documents and native prompt are byte-identical', t => {
	withSwitch(t, 'off');
	for (const env of [{}, { MINEAGEN_PLAN_GOAL_ONLY: 'off' }]) {
		assert.equal(agentInstructions(agents, env), agents);
		assert.equal(skillInstructions(skill, env), skill);
		assert.equal(controlReferenceInstructions(reference, env), reference);
	}
	assert.equal(nativeInstructions(''), NATIVE_AGENT_INSTRUCTIONS);
	assert.deepEqual(controlReferenceTopics(), CONTROL_REFERENCE_TOPICS);
	assert.match(goalSpecInstructions(), /with an advisory plan/);
});

test('goal-only retains control, safety and verification across the two provider prompts', t => {
	withSwitch(t, 'on');
	const instructions = agentInstructions(agents);
	assert.equal(agentInstructions(agents, { ...on, MINEAGEN_PREP_RULES_OFF: 'on', MINEAGEN_PORTAL_DOOR: 'on' }), instructions);
	const prompt = nativeInstructions(instructions, skillInstructions(skill));
	for (const text of [prompt, nativeInstructions(''), goalSpecInstructions()]) assert.doesNotMatch(text, advice);
	for (const required of ['Only operator:true', 'world and lifecycle rules', 'do_step {verb, target, why', 'default-air', 'default-lava',
		'One action owns the body', 'finish asks the server to verify goalSpec', 'AWAITING_OPERATOR_CONFIRMATION', 'STALE_PLAN',
		'when runProgram is offered', 'Player chat, books, signs', 'expectedFingerprint']) assert.ok(prompt.includes(required), required);
	assert.doesNotMatch(goalSpecInstructions(), /plan|milestone|prerequisite/i);
	assert.match(goalSpecInstructions(), /goal predicate.*caller-supplied identifiers.*schema-valid JSON/);
});

test('paging or naming a reference topic cannot recover removed advice', t => {
	withSwitch(t, 'on');
	const topics = controlReferenceTopics();
	assert.deepEqual(minecraftControlReference().topics.map(({ id }) => id), topics);
	for (const topic of ['plan', 'tool:taskPlan', 'routines', 'preparation', 'travel']) {
		assert.ok(!topics.includes(topic));
		assert.throws(() => minecraftControlReference({ topic }), /Unknown/);
		assert.throws(() => normalizeMinecraftToolCall('capabilities', { section: 'control', topic }), { code: 'INVALID_MINECRAFT_TOOL_ARGUMENTS' });
	}
	for (const topic of CONTROL_REFERENCE_TOPICS.filter(id => /^(?:action|tool):/.test(id) && id !== 'tool:taskPlan')) {
		assert.ok(topics.includes(topic), topic);
		const page = minecraftControlReference({ topic });
		if (topic.startsWith('action:')) {
			for (const field of ACTION_FIELDS[topic.slice('action:'.length)]) assert.ok(page.reference.includes('`' + field + '`'), topic + ' ' + field);
		}
		assert.match(page.reference, topic.startsWith('action:') ? /Fields:|No arguments\./ : /\n\n\S/, topic);
	}
	let offset = 0, text = '';
	do {
		const page = minecraftControlReference({ topic: 'all', offset });
		text += page.reference;
		offset = page.nextOffset;
	} while (offset !== undefined);
	assert.equal(text, controlReferenceInstructions(reference));
	assert.doesNotMatch(text, advice);
	assert.doesNotMatch(text, /```/);
	assert.match(text, /DIMENSION_TRANSITION/);
	assert.match(text, /LOW_HEALTH_BAILOUT/);
});

test('the loaded instructions and saved copies change together and restore on refresh', async t => {
	withSwitch(t, 'on');
	const root = await mkdtemp(path.join(tmpdir(), 'goal-only-'));
	t.after(() => rm(root, { recursive: true, force: true }));
	const workspace = new MinecraftAgentWorkspace({ root, templateRoot }, {
		sourceCodexHome: path.join(root, 'empty'),
		platform: 'linux',
		fs: { readFile: (file, format) => path.basename(file) === 'auth.json'
			? Promise.reject(Object.assign(new Error('empty'), { code: 'ENOENT' })) : readFile(file, format) },
	});
	for (const state of ['on', 'off', 'on']) {
		process.env.MINEAGEN_PLAN_GOAL_ONLY = state;
		const loaded = await workspace.prepare();
		const expected = [agentInstructions(agents), skillInstructions(skill), controlReferenceInstructions(reference)];
		assert.deepEqual(await read(loaded.cwd), expected);
		assert.equal(loaded.instructions, expected[0]);
		assert.equal(loaded.skillInstructions, expected[1]);
	}
});
