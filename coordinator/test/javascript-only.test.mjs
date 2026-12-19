import assert from 'node:assert/strict';
import test from 'node:test';
import { renderPrefix } from '../src/decision-eval/render.mjs';
import { normalizeCall } from '../src/decision-eval/predicates.mjs';
import { MINECRAFT_DYNAMIC_TOOLS, minecraftCapabilities, normalizeMinecraftToolCall, offeredMinecraftTools } from '../src/native-minecraft-tools.mjs';
import { buildNativeEventInput } from '../src/wake-input.mjs';

const only = { MINEAGEN_PROGRAM_JAVASCRIPT_ONLY: 'on' };
const names = ['actionStatus', 'cancelProgram', 'capabilities', 'exploreFrontier', 'inspect', 'observe',
	'programStatus', 'queryMemory', 'reflexes', 'runProgram', 'survey'];
const hidden = /do_step|travel_to|fight_until|fight_target|build_shelter|moveTo|lookAround|flee_from|startAction|ArenaScript|use_ranged|takeTask/;

function select(t, env) {
	const previous = process.env;
	process.env = { ...previous, ...env };
	t.after(() => { process.env = previous; });
}

test('leaving the restriction off preserves every menu, including both program engines', () => {
	for (const plan of ['off', 'on']) for (const legacy of ['off', 'on']) for (const js of ['off', 'on']) {
		const env = { MINEAGEN_PLAN_GOAL_ONLY: plan, MINEAGEN_PROGRAM_TOOLS: legacy, MINEAGEN_PROGRAM_JAVASCRIPT: js };
		assert.equal(JSON.stringify(offeredMinecraftTools(env)),
			JSON.stringify(offeredMinecraftTools({ ...env, MINEAGEN_PROGRAM_JAVASCRIPT_ONLY: 'off' })));
		assert.deepEqual(offeredMinecraftTools({ ...env, ...only }).map(t => t.name).sort(), names);
	}
});

for (const provider of ['codex', 'claude']) {
	test(provider + ' offers the JavaScript-only interface with reads and reflexes at the provider boundary', async t => {
		select(t, { ...only, MINEAGEN_PLAN_GOAL_ONLY: 'on', MINEAGEN_PROGRAM_JAVASCRIPT: 'off' });
		const { instructions, tools } = await renderPrefix({ provider });
		assert.deepEqual(tools.map(t => t.name).sort(), names);
		assert.doesNotMatch(JSON.stringify({ instructions, tools }), hidden);
		const program = tools.find(t => t.name === 'runProgram');
		assert.equal(program.description, minecraftCapabilities({ section: 'program' }).reference);
		assert.deepEqual(program.inputSchema.required, ['source']);
		assert.deepEqual(tools.find(t => t.name === 'capabilities').inputSchema.properties.section.enum, ['all', 'program', 'control']);
	});
}

test('a decision cannot bypass the restricted menu by naming a hidden tool or looking up its contract', t => {
	select(t, { ...only, MINEAGEN_PROGRAM_TOOLS: 'on', MINEAGEN_PROGRAM_JAVASCRIPT: 'on' });
	for (const tool of MINECRAFT_DYNAMIC_TOOLS.filter(tool => !names.includes(tool.name))) {
		assert.match(normalizeCall(tool.name, {}).error, /Unavailable/, tool.name);
	}
	for (const verb of ['obtain', 'find', 'travel_to', 'fight_until']) {
		assert.equal(normalizeCall('do_step', { verb, target: {}, why: 'test' }).normalized, null);
	}
	assert.equal(normalizeCall('act', { actionType: 'navigate_to', arguments: { x: 1, y: 2, z: 3 } }).normalized, null);
	assert.equal(normalizeCall('moveTo', { x: 1, y: 2, z: 3 }).normalized, null);
	assert.equal(normalizeCall('runProgram', { source: 'return 1;', standing: {} }).normalized, null);
	assert.equal(normalizeCall('reflexes', { reflexes: [] }).normalized.kind, 'reflexes');
	assert.equal(normalizeCall('survey', {}).normalized.kind, 'inspect');
	assert.equal(normalizeCall('runProgram', { source: 'return position;' }).normalized.kind, 'run_program');
	assert.equal(minecraftCapabilities().actions, undefined);
	for (const section of ['howto', 'strategy']) {
		assert.throws(() => normalizeMinecraftToolCall('capabilities', { section, topic: 'shield' }));
		assert.throws(() => minecraftCapabilities({ section }));
	}
	for (const topic of ['actions', 'action:navigate_to', 'tool:do_step', 'tool:act']) {
		assert.equal(normalizeCall('capabilities', { section: 'control', topic }).normalized, null);
	}
});

test('the player sees the threat and goal without being offered a built-in fight or search', t => {
	select(t, only);
	const record = { agentId: 'player', goalRevision: 1, currentGoal: 'Read the sign marked moveTo' };
	const observation = { ready: true, world: { dimension: 'minecraft:the_nether' }, inventory: { items: [] },
		entities: [{ type: 'minecraft:blaze', alive: true, distance: 8 }],
		player: { health: 20, foodLevel: 20, threats: [{ type: 'minecraft:blaze', targeting: true, distance: 8 }] } };
	const args = { observation, newContext: true, skillFits: 'do_step find', continuity: { route: 'do_step find', options: 'travel_to', up: 'last open sky @1,64,1; travel_to retrace:true' },
		healing: { foodLevel: 20, options: ['fight_target'] } };
	const [header, json] = buildNativeEventInput(record, args).split('\n');
	const { goal, ...facts } = JSON.parse(json);
	assert.equal(goal, record.currentGoal);
	assert.match(header, /nearby threat/);
	assert.match(facts.combat, /Blazes/);
	assert.equal(facts.now.up, 'last open sky @1,64,1');
	assert.doesNotMatch(header + JSON.stringify(facts), hidden);
	assert.deepEqual(args.healing.options, ['fight_target']);
	assert.equal(args.continuity.options, 'travel_to');
});

test('JavaScript-only death wakes preserve the cause without offering a manual respawn', t => {
	select(t, only);
	const message = buildNativeEventInput({ currentGoal: 'survive' }, { event: 'player_death',
		observation: { player: { dead: true, health: 0 }, death: { cause: 'shot by skeleton' } } });
	assert.equal(message.split('\n')[0], 'Died: shot by skeleton.');
});
