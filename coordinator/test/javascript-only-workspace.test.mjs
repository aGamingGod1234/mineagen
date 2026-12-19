import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

import { JAVASCRIPT_API, JAVASCRIPT_ONLY_TOOL_NAMES } from '../src/javascript-api.mjs';
import { agentInstructions, skillInstructions } from '../src/minecraft-agent-workspace.mjs';
import { CONTROL_REFERENCE_TOPICS, controlReferenceInstructions, controlReferenceTopics, minecraftControlReference } from '../src/minecraft-control-reference.mjs';

const read = file => readFileSync(new URL('../config/minecraft-agent/' + file, import.meta.url), 'utf8');
const agents = read('AGENTS.md');
const skill = read('.codex/skills/minecraft-control/SKILL.md');
const reference = read('.codex/skills/minecraft-control/references/control-reference.md');
const hidden = /do_step|ArenaScript|taskPlan|taskMemory|notebook|moveTo|travelTo|lookAround|startAction|replaceAction|cancelAction|queueProgram|respondProgram|\bsequence\b|action:<|equip_item|fight_until|fight_target|use_ranged|flee_from|use say|with say|use .finish.|finish asks|capabilities strategy|body call|call carries|standing guard|watcher|```/i;

function readTopic(topic) {
	let offset = 0, text = '';
	do {
		const page = minecraftControlReference({ topic, offset });
		text += page.reference;
		offset = page.nextOffset;
	} while (offset !== undefined);
	return text;
}

test('JavaScript-only exposes the same facts, reflexes and program contract in the workspace and paged topics', t => {
	const previous = process.env;
	t.after(() => { process.env = previous; });
	for (const mode of ['off', 'on']) {
		process.env = { ...previous, MINEAGEN_PROGRAM_JAVASCRIPT_ONLY: 'on', MINEAGEN_PROGRAM_JAVASCRIPT: mode, MINEAGEN_PLAN_GOAL_ONLY: mode };
		const topics = controlReferenceTopics();
		assert.deepEqual(minecraftControlReference().topics.map(({ id }) => id), topics);
		assert.deepEqual(topics.filter(id => id.startsWith('tool:')).sort(), JAVASCRIPT_ONLY_TOOL_NAMES.map(name => 'tool:' + name).sort());
		for (const id of CONTROL_REFERENCE_TOPICS.filter(id => /^(?:action|tool):/.test(id) && !topics.includes(id))) {
			assert.throws(() => minecraftControlReference({ topic: id }), /Unknown/);
		}
		for (const id of ['actions', 'validation', 'interaction', 'precision', 'plan', 'routines']) assert.ok(!topics.includes(id));
		assert.equal(readTopic('all'), controlReferenceInstructions(reference));
		assert.equal(readTopic('programs'), readTopic('tool:runProgram'));
		assert.equal(readTopic('programs').trim(), '### runProgram\n\n' + JAVASCRIPT_API);
		assert.match(readTopic('tool:reflexes'), /default-lava/);
		assert.match(readTopic('survival'), /healing\.canEat/);
		assert.match(readTopic('observations'), /freshness\.fresh/);
		assert.match(readTopic('portals'), /DIMENSION_TRANSITION/);
		assert.match(skillInstructions(skill), /control topic programs/);
		assert.match(agentInstructions(agents), /default-air/);
		for (const text of [agentInstructions(agents), skillInstructions(skill), ...topics.map(readTopic)]) assert.doesNotMatch(text, hidden);
	}
});

test('changing the menu restores the previous reference without reusing JavaScript-only topics', t => {
	const previous = process.env;
	t.after(() => { process.env = previous; });
	for (const mode of ['off', 'on']) {
		process.env = { ...previous, MINEAGEN_PROGRAM_JAVASCRIPT: mode, MINEAGEN_PLAN_GOAL_ONLY: 'off' };
		delete process.env.MINEAGEN_PROGRAM_JAVASCRIPT_ONLY;
		const documents = () => [agentInstructions(agents), skillInstructions(skill), readTopic('all')];
		const before = documents();
		process.env.MINEAGEN_PROGRAM_JAVASCRIPT_ONLY = 'on';
		assert.ok(!controlReferenceTopics().includes('tool:do_step'));
		process.env.MINEAGEN_PROGRAM_JAVASCRIPT_ONLY = 'off';
		assert.deepEqual(documents(), before);
		assert.ok(controlReferenceTopics().includes('tool:do_step'));
	}
});
