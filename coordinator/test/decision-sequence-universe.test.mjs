import assert from 'node:assert/strict';
import test from 'node:test';

import { ACTION_FIELDS } from '../src/constants.mjs';
import { canonicalCall } from '../src/decision-eval/predicates.mjs';
import { STEP_ONLY_ACTIONS, SWITCHED_OFF_ACTIONS, minecraftCapabilities } from '../src/native-minecraft-tools.mjs';
import { candidateActions, concreteCounterexample } from './helpers/decision-sequence-universe.mjs';
import { synthCase } from './fixtures/decision-eval-synth.mjs';

// The fixture validator runs this search only with the private archive, so CI never saw it break.
// This public case keeps the candidate universe and the search under CI.
const RECIPES = { flint_and_steel: { grid: 2, inputs: [[/^minecraft:iron_ingot$/, 1], [/^minecraft:flint$/, 1]] } };

function publicCase(good, bad = []) {
	const c = synthCase({ id: 'universe-public-01' });
	// The search reads position, inventory and entities straight from state.observation, the payload a recorded case stores.
	const observation = structuredClone(c.state.observation.envelope.payload);
	observation.inventory.items.push({ itemId: 'minecraft:iron_ingot', count: 1, slot: 'hotbar.3' }, { itemId: 'minecraft:flint', count: 1, slot: 'hotbar.4' });
	return { ...c, state: { ...c.state, observation }, expect: { good, bad, threshold: 0.5 } };
}

test('the candidate universe has a tool-valid act candidate for every action type except step-only ones', () => {
	const actions = candidateActions(publicCase([]), RECIPES);
	const types = new Set(actions.map(a => a.actionType));
	assert.deepEqual([...types].sort(), Object.keys(ACTION_FIELDS).filter(type => !STEP_ONLY_ACTIONS.has(type) && !SWITCHED_OFF_ACTIONS.has(type)).sort());
	for (const type of STEP_ONLY_ACTIONS) assert.ok(!types.has(type), `${type} runs only as do_step`);
	for (const action of actions) assert.equal(canonicalCall({ tool: 'act', args: action }).normalizeError, null, JSON.stringify(action));
});

test('the concrete search reaches graded candidates and reports a good one the feasibility check refuses', () => {
	const c = publicCase([{ normalized: { actionType: 'craft_inventory', 'arguments.recipeId': 'minecraft:flint_and_steel' } }]);
	const refused = concreteCounterexample(c, RECIPES, () => ['no materials']);
	assert.ok(refused.stats.accepted > 0, 'a matching candidate must be graded good');
	assert.ok(refused.problems.length > 0);
	assert.deepEqual(concreteCounterexample(c, RECIPES, () => []).problems, []);
});

test('the concrete search skips a candidate the case grades bad, since bad rules win over good ones', () => {
	const craft = { normalized: { actionType: 'craft_inventory', 'arguments.recipeId': 'minecraft:flint_and_steel' } };
	const result = concreteCounterexample(publicCase([craft], [craft]), RECIPES, () => ['no materials']);
	assert.equal(result.stats.accepted, 0);
	assert.deepEqual(result.problems, []);
});

test('the concrete search tries multi-step sequences, not only single actions', () => {
	const c = publicCase([{ normalized: { kind: 'sequence', 'actions.length': 2, 'actions.0.actionType': 'craft_inventory' } }]);
	const result = concreteCounterexample(c, RECIPES, () => ['no materials']);
	assert.ok(result.stats.accepted > 0, 'a two-step sequence must be searched and graded good');
	assert.ok(result.problems.length > 0);
});

// Each sequence shape the generator builds: a shape it stopped building would no longer be searched.
const SHAPES = {
	'two different actions in a row': { 'actions.length': 2, 'actions.0.actionType': 'select_item', 'actions.1.actionType': 'use_item' },
	'the longest sequence the tool allows': { 'actions.length': minecraftCapabilities().limits.sequenceActions },
	'the same non-craft action twice': { 'actions.length': 2, 'actions.0.actionType': 'wait', 'actions.1.actionType': 'wait' },
};
for (const [name, shape] of Object.entries(SHAPES)) test(`the concrete search tries ${name}`, () => {
	const result = concreteCounterexample(publicCase([{ normalized: { kind: 'sequence', ...shape } }]), RECIPES, () => ['refused']);
	assert.ok(result.stats.accepted > 0, name);
});
