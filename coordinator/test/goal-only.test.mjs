import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, rm } from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { recoveryPreparation } from '../src/respawn-recovery.mjs';
import { combatFacts } from '../src/combat-facts.mjs';
import { ModelObservationViews } from '../src/model-fact-encoding.mjs';
import { LiveTaskViews } from '../src/live-task-view.mjs';
import { buildNativeEventInput } from '../src/wake-input.mjs';
import { isNewContextEventInput } from '../src/native-event-instructions.mjs';
import { minecraftCapabilities, normalizeMinecraftToolCall, offeredMinecraftTools } from '../src/native-minecraft-tools.mjs';
import { controlReferenceTopics } from '../src/minecraft-control-reference.mjs';

const record = { agentId: 'player', currentGoal: 'Beat the game', goalRevision: 1 };
const observation = {
	ready: true, observedAtEpochMs: 1000, player: { dead: false, health: 20, foodLevel: 19 },
	world: { worldId: 'world', dimension: 'minecraft:the_nether' },
	inventory: { items: [{ itemId: 'minecraft:iron_sword', count: 1, slot: 0 }] },
	entities: [{ type: 'minecraft:blaze', alive: true, distance: 8 }],
};

function setMode(t, value) {
	const saved = process.env.MINEAGEN_PLAN_GOAL_ONLY;
	if (value === undefined) delete process.env.MINEAGEN_PLAN_GOAL_ONLY;
	else process.env.MINEAGEN_PLAN_GOAL_ONLY = value;
	t.after(() => {
		if (saved === undefined) delete process.env.MINEAGEN_PLAN_GOAL_ONLY;
		else process.env.MINEAGEN_PLAN_GOAL_ONLY = saved;
	});
}

test('even a queued wake loses the suggested pearl hunt but keeps the goal, danger and visible game state', t => {
	setMode(t, undefined);
	const advice = 'hunt here first: fight_until minecraft:enderman';
	const options = {
		observation, newContext: true, event: 'observation', dangerSummary: 'lava ahead',
		continuity: { route: advice, plan: 'next: pearls', options: advice, strategy: advice, intent: advice,
			known: 'portal seen', guard: 'lava', frame: 'lit' },
		goalNow: advice, doing: advice, skillFits: advice, strategy: advice,
	};
	const before = structuredClone(options);
	const defaultWake = buildNativeEventInput(record, options);
	process.env.MINEAGEN_PLAN_GOAL_ONLY = 'off';
	assert.equal(buildNativeEventInput(record, options), defaultWake);
	assert.match(defaultWake, /hunt here first/);
	assert.match(defaultWake, /next: pearls/);
	process.env.MINEAGEN_PLAN_GOAL_ONLY = 'on';
	const enabled = buildNativeEventInput(record, options);
	assert.ok(isNewContextEventInput(enabled));
	assert.doesNotMatch(enabled, /hunt here first|next: pearls|build_shelter|Rod counts/);
	const [base, on] = [defaultWake, enabled].map(input => JSON.parse(input.split('\n')[1]));
	assert.equal(on.goal, record.currentGoal);
	assert.match(on.combat, /3 fireballs/);
	assert.equal(on.dangerSinceLastUpdate, 'lava ahead');
	assert.deepEqual(on.observation, base.observation);
	assert.deepEqual(on.now, { known: 'portal seen', guard: 'lava', frame: 'lit' });
	for (const key of ['goalNow', 'doing', 'skillFits', 'strategy', 'goalSpec']) assert.ok(!(key in on), key);
	assert.deepEqual(options, before);
});

test('a restart keeps the player’s own plan separate from the normal suggested route', async t => {
	setMode(t, 'off');
	const directory = await mkdtemp(path.join(os.tmpdir(), 'player-plan-'));
	t.after(() => rm(directory, { recursive: true, force: true }));
	const plan = label => ({ steps: [{ id: 'choice', kind: 'manual', status: 'pending', label, dependsOn: [], detail: '', evidence: null }] });
	const load = async suggest => {
		const views = new LiveTaskViews({ directory });
		if (suggest) views.suggest(record.agentId, record.currentGoal, plan('Suggested route'));
		await views.observe(record, observation);
		await views.flush();
		return views;
	};
	assert.equal((await load(true)).snapshot(record).plan.steps[0].label, 'Suggested route');
	process.env.MINEAGEN_PLAN_GOAL_ONLY = 'on';
	const views = await load(true);
	assert.equal((await views.operate(record, { operation: 'read' })).plan, null);
	await views.operate(record, { operation: 'replace', plan: plan('My choice') });
	await views.flush();
	const read = await (await load(false)).operate(record, { operation: 'read' });
	assert.equal(read.plan.steps[0].label, 'My choice');
	assert.doesNotMatch(JSON.stringify(read), /Suggested route|usual next step|howto/);
	process.env.MINEAGEN_PLAN_GOAL_ONLY = 'off';
	assert.equal((await load(false)).snapshot(record).plan.steps[0].label, 'Suggested route');
});

test('strategy is absent from the advertised and callable tool surface while controls stay available', t => {
	setMode(t, 'off');
	const schema = () => offeredMinecraftTools().find(tool => tool.name === 'capabilities').inputSchema.properties.section.enum;
	const original = schema();
	assert.ok(original.includes('strategy'));
	process.env.MINEAGEN_PLAN_GOAL_ONLY = 'on';
	assert.doesNotMatch(JSON.stringify(offeredMinecraftTools()), /refused Overworld portal|light the completed frame|conserve 12|now\.plan/);
	assert.deepEqual(schema(), original.filter(section => section !== 'strategy'));
	assert.ok(!('strategyReference' in minecraftCapabilities()));
	assert.throws(() => normalizeMinecraftToolCall('capabilities', { section: 'strategy' }));
	assert.throws(() => minecraftCapabilities({ section: 'strategy' }));
	assert.ok(controlReferenceTopics().includes('survival'));
	assert.throws(() => normalizeMinecraftToolCall('capabilities', { section: 'control', topic: 'preparation' }));
	assert.equal(normalizeMinecraftToolCall('taskPlan', { operation: 'read' }).operation, 'read');
	assert.ok(original.includes('strategy'));
});

test('a stopped dig reports the lava in fresh replies and wakes without choosing a new move', t => {
	setMode(t, 'on');
	const receipt = { actionType: 'dig_to', state: 'FAILED', reasonCode: 'LAVA_AHEAD', message: 'lava at 2,64,1' };
	const sample = { ...observation, player: { x: 1, y: 64, z: 1 }, lastResult: receipt, currentAction: { active: false } };
	const views = new ModelObservationViews();
	const postAction = { freshness: { fresh: true }, observation: sample };
	const input = buildNativeEventInput(record, { observation: sample });
	assert.match(input, /Action failed: dig_to LAVA_AHEAD/);
	assert.doesNotMatch(input, /next unmet step|batch known setup|Options: place_block/);
	const wake = JSON.parse(input.split('\n')[1]);
	assert.deepEqual(wake.notice, ['Dig stopped at lava @2,64,1.']);
	assert.deepEqual(views.prepare({ ...receipt, postAction }, { kind: 'action', actionType: 'dig_to' }).value.notice, wake.notice);
	assert.deepEqual(views.prepare({ results: [receipt], postAction }, { kind: 'sequence' }).value.notice, wake.notice);
});

test('crystal locations, blast risk and falls stay visible without the suggested pillar and descent', t => {
	setMode(t, 'on');
	const end = { ...observation, world: { dimension: 'minecraft:the_end' }, player: { x: 0, y: 80, z: 0 },
		entities: [{ type: 'minecraft:ender_dragon', alive: true }],
		endCrystals: { standing: [{ x: 1, y: 76, z: 1, caged: true }], broken: 0 } };
	const { combat } = JSON.parse(buildNativeEventInput(record, { observation: end }).split('\n')[1]);
	assert.match(combat, /1,76,1 caged/);
	assert.match(combat, /crystal blast/);
	assert.match(combat, /fall catch/);
	assert.doesNotMatch(combat, /CAGE ACCESS|dig_to|Wait on open ground|player waiting/);
});

test('both combat formats keep the observed potion and piglin risks without recommending tactics', () => {
	const scene = { ...observation, entities: [{ type: 'minecraft:piglin_brute', alive: true }],
		inventory: { items: [{ itemId: 'minecraft:potion', count: 1, displayName: 'Potion of Fire Resistance' }] } };
	for (const lean of [true, false]) {
		assert.match(combatFacts(scene, { lean }), /Drink it before/);
		const facts = combatFacts(scene, { lean, goalOnly: true });
		assert.match(facts, /Fire resistance held .*3:00/);
		assert.match(facts, /Piglin brutes .*attack on sight/);
		assert.doesNotMatch(facts, /Drink it before|select a held axe|Players loot|break gold only/);
	}
});

test('respawn retains the remembered tunnel and piglin danger without a rebuilding plan', t => {
	setMode(t, 'off');
	const death = { x: 12, y: 61, z: 20, dimensionId: 'minecraft:the_nether' };
	const scene = { inventory: { items: [] }, routeMemory: { connected: true, length: 42, waypoints: 3, hazards: ['lava'] } };
	assert.match(recoveryPreparation(death, scene), /Basic tools:.*Recovery plan checks/);
	process.env.MINEAGEN_PLAN_GOAL_ONLY = 'on';
	const facts = recoveryPreparation(death, scene);
	assert.match(facts, /42 blocks.*lava.*No pickaxe held.*Ordinary piglins attack/);
	assert.doesNotMatch(facts, /Basic tools|travelTo|Recovery plan checks|wooden pick/);
});
