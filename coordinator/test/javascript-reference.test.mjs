import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import test from 'node:test';

import { JAVASCRIPT_API } from '../src/javascript-api.mjs';
import { agentInstructions, skillInstructions } from '../src/minecraft-agent-workspace.mjs';
import { CONTROL_REFERENCE_TOPICS, controlReferenceInstructions, controlReferenceTopics, minecraftControlReference } from '../src/minecraft-control-reference.mjs';

const read = file => readFileSync(new URL('../config/minecraft-agent/' + file, import.meta.url), 'utf8');
const agents = read('AGENTS.md');
const skill = read('.codex/skills/minecraft-control/SKILL.md');
const reference = read('.codex/skills/minecraft-control/references/control-reference.md');
const arenaOnly = /ArenaScript|queueProgram|cancelQueuedProgram|respondProgram|programVersion|pendingSuccessor|noteKey|watcher|standing (?:order|guard)|(?:player|world)\.\w+\(|program\.\w+\(|pause_and_notify|continue_and_notify|program_planning_due|runProgram\(\{reflexes|checkpoint/i;

function readTopic(topic) {
	let offset = 0, text = '';
	do {
		const page = minecraftControlReference({ topic, offset });
		text += page.reference;
		offset = page.nextOffset;
	} while (offset !== undefined);
	return text;
}

test('default workspace documents are byte-identical with JavaScript absent or off', () => {
	for (const env of [{}, { MINEAGEN_PROGRAM_JAVASCRIPT: 'off' }]) {
		assert.equal(agentInstructions(agents, env), agents);
		assert.equal(skillInstructions(skill, env), skill);
		assert.equal(controlReferenceInstructions(reference, env), reference);
	}
});

test('JavaScript workspace and paged topics offer only the current program contract in either plan mode', t => {
	const previous = process.env;
	process.env = { ...previous, MINEAGEN_PROGRAM_JAVASCRIPT: 'on' };
	t.after(() => { process.env = previous; });
	for (const mode of ['off', 'on']) {
		process.env.MINEAGEN_PLAN_GOAL_ONLY = mode;
		const topics = controlReferenceTopics();
		assert.deepEqual(minecraftControlReference().topics.map(({ id }) => id), topics);
		assert.doesNotMatch(JSON.stringify(minecraftControlReference()), arenaOnly);
		for (const topic of ['tool:queueProgram', 'tool:cancelQueuedProgram', 'tool:respondProgram']) {
			assert.ok(!topics.includes(topic));
			assert.throws(() => readTopic(topic), /Unknown/);
		}
		const all = readTopic('all');
		assert.equal(all, controlReferenceInstructions(reference));
		for (const text of [agentInstructions(agents), skillInstructions(skill), all]) assert.doesNotMatch(text, arenaOnly);
		assert.equal(readTopic('programs'), readTopic('tool:runProgram'));
		assert.equal(readTopic('programs').trim(), '### runProgram\n\n' + JAVASCRIPT_API);
		assert.match(readTopic('tool:programStatus'), /running program/);
		assert.match(readTopic('tool:cancelProgram'), /Cancel the exact program/);
		assert.match(readTopic('tool:reflexes'), /default-lava/);
		assert.match(readTopic('survival'), /healing\.canEat/);
		assert.match(readTopic('portals'), /DIMENSION_TRANSITION/);
		if (mode === 'on') {
			assert.ok(!topics.includes('routines'));
			assert.doesNotMatch(all, /taskPlan|Trip preparation|Cave travel|```/);
		} else {
			assert.doesNotMatch(readTopic('routines'), arenaOnly);
			assert.match(readTopic('routines'), /Bucket casting/);
		}
	}
	process.env.MINEAGEN_PROGRAM_JAVASCRIPT = 'off';
	assert.match(readTopic('programs'), /ArenaScript/);
	assert.ok(!controlReferenceTopics().includes('routines'));
	process.env.MINEAGEN_PLAN_GOAL_ONLY = 'off';
	assert.deepEqual(controlReferenceTopics(), CONTROL_REFERENCE_TOPICS);
	assert.equal(readTopic('all'), reference);
});
