import assert from 'node:assert/strict';
import test from 'node:test';
import { MAX_TOOL_RESULT_BYTES, toolResultContent } from '../src/native-minecraft-tools.mjs';

process.env.MINEAGEN_RESULTS_KEEP_BODY = 'on';

// A full backpack, a death behind it and a crowded cave: more than one result can hold.
const tags = Array.from({ length: 12 }, (_, i) => 'minecraft:enchantable/some_long_tag_name_' + i);
const stack = (slot) => ({ slot, itemId: 'minecraft:iron_chestplate', count: 1, maxDamage: 240, usesLeft: 200, tags, fingerprint: 'f'.repeat(64), displayName: 'Iron Chestplate', maxStackSize: 1 });
const stacks = Array.from({ length: 36 }, (_, slot) => stack(slot));
const place = { x: -12.5, y: 14, z: 88.5 };
const running = { active: true, actionId: 'native:walk', actionType: 'travel_to' };
const observation = {
	player: { ...place, health: 4, maxHealth: 20, foodLevel: 9, air: 300, inLava: false, onGround: true, effects: [] }, position: place, currentAction: running,
	inventory: { selectedSlot: 0, selectedItem: 'minecraft:iron_chestplate', tagCounts: Object.fromEntries(tags.map((tag) => [tag, 36])), items: stacks },
	recovery: { lastDeath: { ...place, cause: 'zombie' }, lastLostInventory: stacks, alreadyHave: tags, alreadyHaveFacts: stacks, facts: 'x'.repeat(2_000) },
	perception: { note: 'p'.repeat(3_000) }, interaction: { note: 'i'.repeat(2_000) },
	entities: [...Array.from({ length: 30 }, (_, i) => ({ uuid: 'cow-' + i, type: 'minecraft:cow', distance: 3 + i, hostile: false, alive: true })),
		{ uuid: 'creeper', type: 'minecraft:creeper', distance: 4, hostile: true, alive: true, position: place }],
	blocks: Array.from({ length: 60 }, (_, i) => ({ x: i, y: 14, z: 0, blockId: 'minecraft:stone', tags })),
};
const executionSettings = { note: 's'.repeat(500) };
const read = (value, reserve = 0) => {
	const { text } = toolResultContent(value, true, reserve).contentItems[0];
	assert.ok(Buffer.byteLength(text) <= MAX_TOOL_RESULT_BYTES - reserve, 'the result fits');
	return JSON.parse(text);
};
const body = (picture) => {
	assert.equal(picture.player.health, 4);
	assert.equal(picture.player.foodLevel, 9);
	assert.deepEqual(picture.position, place);
	assert.equal(picture.currentAction.actionId, running.actionId);
};

test('after an order the AI still reads its health, place, running order, bag and the creeper', () => {
	const result = read({ state: 'SUCCEEDED', reasonCode: 'BLOCK_BROKEN', message: 'Broke stone', postAction: { eventSequence: 7, executionSettings, observation } });
	assert.equal(result.state, 'SUCCEEDED');
	const seen = result.postAction.observation;
	body(seen);
	assert.ok(seen.entities.some((row) => row.uuid === 'creeper'));
	assert.ok(seen.inventory.items.length >= 9 && seen.inventory.items[0].itemId === 'minecraft:iron_chestplate');
});
test('a look round with a full backpack is never an empty page', () => {
	const seen = read({ eventSequence: 7, executionSettings, observation }).observation;
	body(seen);
	assert.ok(seen.entities.some((row) => row.uuid === 'creeper'));
});
test('with little room left the body still comes first', () => {
	const result = read({ state: 'SUCCEEDED', reasonCode: 'BLOCK_BROKEN', postAction: { eventSequence: 7, executionSettings, observation } }, MAX_TOOL_RESULT_BYTES - 3_000);
	body(result.postAction?.observation ?? result);
});

const zombies = Array.from({ length: 10 }, (_, i) => ({ uuid: 'zombie-' + i, type: 'minecraft:zombie', distance: 3 + i, hostile: true, alive: true, health: 20, maxHealth: 20, position: place, velocity: { x: 0, y: 0, z: 0 },
	bounds: { min: place, max: place }, appearance: { note: 'a'.repeat(200) }, capabilities: ['attack', 'look'], perceivedBy: ['sight'] }));
const crowded = { ...observation, world: { dimension: 'minecraft:the_nether', worldId: 'w' }, entities: [...observation.entities.slice(0, 30), ...zombies] };

test('a sequence that failed part way still says where and why, however many notes come with it', () => {
	const results = Array.from({ length: 8 }, (_, i) => ({ actionType: 'mine_block', state: i === 7 ? 'FAILED' : 'SUCCEEDED', reasonCode: i === 7 ? 'OUT_OF_REACH' : 'BLOCK_BROKEN', actionObservation: crowded }));
	const result = read({ state: 'FAILED', completed: 7, failedAt: 7, results, postAction: { eventSequence: 7, executionSettings, observation: crowded } }, 1_200);
	assert.equal(result.failedAt, 7);
	assert.equal(result.results[7].reasonCode, 'OUT_OF_REACH');
	body(result.postAction.observation);
	assert.ok(result.postAction.observation.entities.some((row) => row.hostile));
});
test('the eight nearest zombies come before the first plain block, and nothing shown is called omitted', () => {
	const seen = read({ state: 'SUCCEEDED', reasonCode: 'ARRIVED', postAction: { eventSequence: 7, executionSettings, observation: crowded } }).postAction.observation;
	const shown = seen.entities.filter((row) => row.hostile).length;
	assert.ok(shown >= 8 || seen.blocks.length === 0, shown + ' zombies beside ' + seen.blocks.length + ' blocks');
	assert.equal(seen.world.dimension, 'minecraft:the_nether');
	for (const field of ['hostile', 'distance', 'type', 'uuid']) assert.ok(!seen.resultCoverage.omittedFields.includes('entities[].' + field), field);
});
for (const room of [6_000, 3_000, 1_800, 1_000]) test('with ' + room + ' bytes left the outcome, the body, the dimension and the nearest zombie stay', () => {
	const result = read({ state: 'FAILED', reasonCode: 'NO_ROUTE', message: 'm'.repeat(400), postAction: { eventSequence: 7, executionSettings, observation: crowded } }, MAX_TOOL_RESULT_BYTES - room);
	assert.equal(result.state, 'FAILED');
	assert.equal(result.reasonCode, 'NO_ROUTE');
	const seen = result.postAction?.observation ?? result;
	body(seen);
	assert.equal(seen.world.dimension, 'minecraft:the_nether');
	assert.equal(seen.entities[0].uuid, 'zombie-0');
});
test('an empty bag slot does not break a full result', () => {
	body(read({ state: 'SUCCEEDED', reasonCode: 'OK', postAction: { eventSequence: 7, observation: { ...crowded, inventory: { ...observation.inventory, items: [null, ...stacks] } } } }).postAction.observation);
});
test('one huge part goes alone: the item tags beside it stay', () => {
	const goalSpec = { predicate: { type: 'inventory_contains_any', count: 1, itemIds: Array.from({ length: 64 }, (_, i) => 'minecraft:item_' + i + 'x'.repeat(238)) } };
	const result = read({ state: 'SUCCEEDED', reasonCode: 'OK', postAction: { eventSequence: 7, goalSpec, observation: { player: observation.player, position: place, inventory: { selectedSlot: 0, tagCounts: { [tags[0]]: 1 }, items: [stack(0)] } } } });
	assert.equal(result.postAction.goalSpec, undefined);
	assert.deepEqual(result.postAction.observation.inventory.items[0].tags, tags);
	assert.deepEqual(result.postAction.observation.inventory.tagCounts, { [tags[0]]: 1 });
	body({ ...result.postAction.observation, currentAction: running });
});
test('in a crowd of thirty zombies the AI still sees blocks and what lies on the ground', () => {
	const small = Array.from({ length: 30 }, (_, i) => ({ uuid: 'zombie-' + i, type: 'minecraft:zombie', distance: 30 - i, hostile: true }));
	const seen = read({ eventSequence: 7, observation: { ...crowded, entities: small, blocks: observation.blocks.map(({ tags: _tags, ...row }) => row), items: [{ uuid: 'rod', itemId: 'minecraft:blaze_rod', distance: 3 }] } }).observation;
	assert.ok(seen.entities.length >= 8 && seen.blocks.length > 0 && seen.items.length === 1, JSON.stringify([seen.entities.length, seen.blocks.length, seen.items.length]));
	assert.equal(seen.entities[0].distance, 1);
});
test('under water the breath left stays, however small the answer', () => {
	const wet = { ...crowded, player: { ...observation.player, underWater: true, air: 20 } };
	for (const room of [6_000, 1_800, 1_000]) {
		const result = read({ state: 'FAILED', reasonCode: 'NO_ROUTE', postAction: { eventSequence: 7, executionSettings, observation: wet } }, MAX_TOOL_RESULT_BYTES - room);
		const { player } = result.postAction?.observation ?? result;
		assert.ok(player.airSecondsLeft === 1 || player.air === 20, room + ' bytes: ' + JSON.stringify(player));
	}
});
test('a bag of long names gives way to the creeper beside the body', () => {
	const named = { ...observation, recovery: undefined, perception: undefined, interaction: undefined, inventory: { items: stacks.map((row) => ({ ...row, tags: undefined, displayName: 'n'.repeat(107) })) } };
	const seen = read({ eventSequence: 7, observation: named }, MAX_TOOL_RESULT_BYTES - 4_096).observation;
	body(seen);
	assert.equal(seen.entities[0].uuid, 'creeper');
	assert.ok(seen.inventory.items.length > 0);
	assert.equal(seen.resultCoverage.inventory.retained, seen.inventory.items.length);
});
test('a stopped look-around keeps its steps and why it stopped beside four mobs', () => {
	const results = Array.from({ length: 8 }, (_, i) => ({ actionType: 'look_at', state: i === 7 ? 'FAILED' : 'SUCCEEDED', reasonCode: i === 7 ? 'DANGER' : 'LOOKED' }));
	for (let bytes = 6_000; bytes <= 14_000; bytes += 100) {
		const result = read({ state: 'FAILED', completed: 7, failedAt: 7, results, samples: [{ note: 'n'.repeat(bytes) }], finish: { state: 'FAILED', reasonCode: 'NOT_MET' }, postAction: { eventSequence: 7, observation: crowded } });
		assert.equal(result.results?.[7].reasonCode, 'DANGER', bytes + ' bytes of samples');
		assert.equal(result.finish.reasonCode, 'NOT_MET', bytes + ' bytes of samples');
	}
});

// As the game sends it: the place is in player, a mob goes by its stableId, and every part it has must be named when left out.
const { position: _place, ...unplaced } = crowded;
const real = { ...unplaced, ...Object.fromEntries(['attention', 'changedFacts', 'coverage', 'furnaces', 'heard', 'interaction', 'landmarks', 'nearbyContainers', 'observedAtEpochMs', 'perception', 'reflexes', 'routeMemory', 'sighted', 'survival', 'velocity', 'view'].map((part) => [part, { of: part }])),
	entities: crowded.entities.map(({ uuid, ...row }) => ({ ...row, stableId: uuid })) };
const longList = { ...real, ...Object.fromEntries(Array.from({ length: 16 }, (_, i) => ['part_with_a_long_name_' + i, { a: i }])) };
for (const [name, picture] of [['the health and the place', real], ['why it stopped, even with a long list of what was left out', longList]]) test('a sequence keeps its steps and ' + name + ' at every size of its notes', () => {
	const steps = Array.from({ length: 8 }, (_, i) => ({ actionType: 'control', actionId: 'native:' + 'a'.repeat(70) + i, state: i === 7 ? 'INTERRUPTED' : 'SUCCEEDED', reasonCode: i === 7 ? 'DANGER' : 'ACTION_COMPLETED' }));
	const lost = { steps: 0, finish: 0, health: 0, place: 0 };
	for (let size = 8_000; size <= 16_000; size += 25) {
		const result = read({ state: 'FAILED', completed: 7, failedAt: 7, results: steps, samples: [{ note: 'n'.repeat(size) }], finish: { state: 'SUCCEEDED', reasonCode: 'DONE' }, postAction: { eventSequence: 7, executionSettings, observation: picture } });
		const player = result.postAction?.observation?.player;
		if (result.results?.[7]?.reasonCode !== 'DANGER') lost.steps += 1;
		if (!result.finish) lost.finish += 1;
		if (picture === real && player?.health !== 4) lost.health += 1;
		if (picture === real && player?.x !== place.x) lost.place += 1;
	}
	assert.deepEqual(lost, { steps: 0, finish: 0, health: 0, place: 0 });
});
for (const room of [6_000, 3_000, 1_800]) test('with ' + room + ' bytes left a real picture says where the bot is and which zombie is next to it', () => {
	const result = read({ state: 'FAILED', reasonCode: 'NO_ROUTE', postAction: { eventSequence: 7, executionSettings, observation: real } }, MAX_TOOL_RESULT_BYTES - room);
	const seen = result.postAction?.observation ?? result;
	assert.equal(seen.player.x, place.x);
	assert.equal(seen.entities[0].stableId, 'zombie-0');
});
