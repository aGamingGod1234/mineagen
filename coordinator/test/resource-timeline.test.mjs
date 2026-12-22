import assert from 'node:assert/strict';
import test from 'node:test';
import { classifyObservationTrigger, rememberResources, settleOwnBreak, startOwnBreak } from '../src/dynamic-main.mjs';

const target = { x: 0, y: 64, z: 0 };
const chest = { x: 1, y: 64, z: 0, blockId: 'minecraft:chest' };
const ore = { x: 0, y: 65, z: 0, blockId: 'minecraft:diamond_ore' };
const diamond = { stableId: 'other-player-diamond', itemId: 'minecraft:diamond', count: 1, x: 0.5, y: 64.2, z: 0.5 };
const blockRow = block => ({ stableId: `${block.x},${block.y},${block.z}`, ...block });
const exposure = (blocks) => ({
	observedAtEpochMs: 1_000,
	target: { kind: 'block', position: target, beforeId: 'minecraft:oak_log', afterId: 'minecraft:air', worldChanged: true },
	progress: { value: 1, basis: 'world_mutation', verified: true },
	revealedBlocks: blocks.map(block => ({ position: { x: block.x, y: block.y, z: block.z }, blockId: block.blockId, face: 'down' })),
});

/** One agent's samples in order; `wakes` holds the times a sample asked for a model turn. */
function timeline() {
	const state = { resources: new Set(), brokenBlocks: [] }, wakes = [];
	let latest = { observedAtEpochMs: 0, player: { x: -1, y: 64, z: 0, health: 20 }, blocks: [blockRow({ ...target, blockId: 'minecraft:oak_log' })], items: [], entities: [], inventory: { items: [] } };
	rememberResources(state, latest);
	return { state, wakes,
		start: () => startOwnBreak(state, 'break-1', target),
		settle: (success, at, evidence) => settleOwnBreak(state, 'break-1', success, at, evidence),
		publish: (at, { blocks = [], items = [], changedFacts = [] } = {}) => {
			latest = { ...latest, observedAtEpochMs: at, blocks: blocks.map(blockRow), items };
			const resourceDiscovery = rememberResources(state, latest);
			if (classifyObservationTrigger({ attention: false, changedFacts }, latest, { resourceDiscovery }).attention) wakes.push(at);
			return resourceDiscovery;
		},
	};
}

for (const [name, facts] of [['neighbour placed independently', { blocks: [chest] }], ['nearby item dropped independently', { items: [diamond] }]]) {
	test(`${name} beside a fresh successful break wakes in the same publication`, () => {
		const run = timeline();
		run.start(); run.settle(true, 1_000, exposure([ore]));
		assert.equal(run.publish(1_000, facts), true);
		assert.deepEqual(run.wakes, [1_000]);
		assert.equal(run.publish(60_001, facts), false, 'identity was acknowledged by its discovery, not discarded by proximity');
	});
}

test('a failed in-flight break cannot consume a resource seen before its result', () => {
	const run = timeline();
	run.start();
	assert.equal(run.publish(1_000, { items: [diamond], blocks: [chest] }), true);
	run.settle(false, 1_100, exposure([ore]));
	assert.deepEqual(run.wakes, [1_000]);
	assert.equal(run.publish(60_001, { items: [diamond], blocks: [chest] }), false);
});

test('a late success cannot retroactively suppress an already published discovery', () => {
	const run = timeline();
	run.start();
	assert.equal(run.publish(1_000, { blocks: [ore] }), true);
	assert.deepEqual(run.wakes, [1_000]);
	run.settle(true, 10_000, { ...exposure([ore]), observedAtEpochMs: 10_000 });
	assert.equal(run.publish(10_100, { blocks: [ore] }), false);
	assert.equal(run.wakes.length, 1);
});

test('only confirmed faces are suppressed among simultaneous discoveries', () => {
	for (const [facts, discovered] of [[{ blocks: [ore] }, false], [{ blocks: [ore, chest] }, true], [{ blocks: [ore], items: [diamond] }, true]]) {
		const run = timeline();
		run.start(); run.settle(true, 1_000, exposure([ore]));
		assert.equal(run.publish(1_000, facts), discovered);
		assert.equal(run.wakes.length, discovered ? 1 : 0);
	}
});

test('a directly confirmed exposure is quiet and its association cannot suppress a later arrival', () => {
	const run = timeline();
	run.start(); run.settle(true, 1_000, exposure([ore]));
	assert.equal(run.publish(1_000, { blocks: [ore] }), false);
	assert.equal(run.wakes.length, 0);
	assert.equal(run.state.brokenBlocks.length, 0, 'the successful break evidence belongs to one post-result publication');
	assert.equal(run.publish(2_000, { blocks: [chest] }), true);
	assert.equal(run.wakes.length, 1);
});

test('a discovery keeps its prompt wake when another ordinary trigger wins classification', () => {
	const run = timeline();
	assert.equal(run.publish(1_000, { blocks: [ore], changedFacts: ['sighted'] }), true);
	assert.deepEqual(run.wakes, [1_000]);
});

test('a block tagged as ore is a discovery whatever its name', () => {
	const state = { resources: new Set(), brokenBlocks: [] };
	assert.equal(rememberResources(state, { blocks: [{ x: 0, y: 64, z: 0, blockId: 'example:deposit', tags: ['#minecraft:ores'] }] }), true);
});

test('leaves and bulk terrain discover only when explicitly relevant to the model goal', () => {
	const blocks = [blockRow({ x: 4, y: 64, z: 0, blockId: 'minecraft:oak_leaves', tags: ['#minecraft:leaves'] }),
		blockRow({ x: 5, y: 64, z: 0, blockId: 'minecraft:stone' })];
	const state = { resources: new Set(), brokenBlocks: [] };
	assert.equal(rememberResources(state, { blocks }, { currentGoal: 'Beat the game' }), false);
	assert.equal(rememberResources(state, { blocks }, { currentGoal: 'Collect oak leaves and stone' }), true);
});

test('a proof whose face is absent from its first publication expires conservatively', () => {
	const run = timeline();
	run.start(); run.settle(true, 1000, exposure([ore]));
	assert.equal(run.publish(1000), false);
	assert.equal(run.publish(1500, { blocks: [ore] }), true);
	assert.deepEqual(run.wakes, [1500]);
});
