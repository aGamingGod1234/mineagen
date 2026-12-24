import assert from 'node:assert/strict';
import test from 'node:test';
import { isTidy, itemsIn, judge } from '../../scripts/quality/lib/chest-scenes.mjs';

const reply = (...rows) => `2, 64, 0 has the following block data: [${rows.map(([slot, id, count]) => `{count: ${count}, Slot: ${slot}b, id: "minecraft:${id}"}`).join(', ')}]`;

test('reads what a chest holds, stacks with extra data and all', () => {
	assert.deepEqual(itemsIn(reply([0, 'dirt', 64], [5, 'dirt', 3], [6, 'coal', 1])), { dirt: 67, coal: 1 });
	assert.deepEqual(itemsIn('Bot has the following entity data: [{count: 1, Slot: 0b, components: {"minecraft:damage": 4}, id: "minecraft:stone_pickaxe"}, {count: 7, Slot: 1b, id: "minecraft:stick"}]'), { stone_pickaxe: 1, stick: 7 });
	assert.deepEqual(itemsIn('Found no elements matching Items'), {});
});

test('an order passes only with the asked number in the chest and nothing lost', () => {
	const base = { want: { dirt: 64 }, chestsBefore: {}, bagBefore: { dirt: 70 } };
	assert.equal(judge({ ...base, chestsAfter: { dirt: 64 }, bagAfter: { dirt: 6 } }).pass, true);
	assert.deepEqual(judge({ ...base, chestsAfter: { dirt: 70 }, bagAfter: {} }), { pass: false, why: 'in the chests: dirt 70, wanted 64', lost: false });
	assert.equal(judge({ ...base, chestsAfter: { dirt: 64 }, bagAfter: {} }).lost, true);
});

test('tidy means joined, together and without a gap', () => {
	assert.equal(isTidy(reply([0, 'dirt', 64], [1, 'dirt', 3], [2, 'coal', 9])), true);
	assert.equal(isTidy(reply([0, 'dirt', 60], [1, 'dirt', 3])), false);
	assert.equal(isTidy(reply([0, 'dirt', 64], [1, 'coal', 3], [2, 'dirt', 5])), false);
	assert.equal(isTidy(reply([0, 'dirt', 64], [2, 'coal', 3])), false);
});
