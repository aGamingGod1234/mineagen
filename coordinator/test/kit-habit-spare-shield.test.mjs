import assert from 'node:assert/strict';
import test from 'node:test';
import { nextKitStep } from '../src/kit-habit.mjs';

// The shield after a death, after it breaks, and a spare before the Nether. Decisions only (nextKitStep is
// pure: it reads one observation and names one step).

const body = (items, { dimension = 'minecraft:overworld', health = 20 } = {}) => ({ world: { dimension }, player: { health },
	inventory: { selectedSlot: 0, items: items.map(([id, count, slot]) => ({ itemId: `minecraft:${id}`, count, slot })) } });
const WOOD = [['oak_planks', 12, 11], ['crafting_table', 1, 12]];
const KIT = [['iron_pickaxe', 1, 'mainhand'], ['bucket', 2, 13], ['flint_and_steel', 1, 14], ['shield', 1, 'offhand']];
const WORN = [['iron_chestplate', 1, 'chest'], ['iron_boots', 1, 'feet']];
const SPARE = { kind: 'craft', itemId: 'minecraft:shield', count: 2 };

test('a spare shield is made from iron left once the chestplate and boots are on, in the Overworld only', () => {
	assert.deepEqual(nextKitStep(body([...KIT, ...WORN, ['iron_ingot', 1, 10], ...WOOD])), SPARE);
	// In the Nether the spare waits: the shield in hand is what blocks there, and iron is for the trip home.
	assert.equal(nextKitStep(body([...KIT, ...WORN, ['iron_ingot', 1, 10], ...WOOD], { dimension: 'minecraft:the_nether' })), null);
	assert.equal(nextKitStep(body([...KIT, ['shield', 1, 15], ...WORN, ['iron_ingot', 3, 10], ...WOOD])), null);
	// The route's armour not on yet: its iron is not spent on a spare (the chestplate and boots come first).
	assert.equal(nextKitStep(body([...KIT, ['iron_ingot', 3, 10], ...WOOD])), null);
	assert.equal(nextKitStep(body([...KIT, WORN[0], ['iron_ingot', 3, 10], ...WOOD])), null);
	// No iron beyond the kit's own: no spare (a missing bucket keeps its 3).
	assert.equal(nextKitStep(body([['iron_pickaxe', 1, 'mainhand'], ['bucket', 1, 13], ['flint_and_steel', 1, 14], ['shield', 1, 'offhand'], ...WORN, ['iron_ingot', 3, 10], ...WOOD])), null);
	assert.equal(nextKitStep(body([...KIT, ...WORN, ['iron_ingot', 1, 10], ['crafting_table', 1, 12]])), null);
});

test('a shield that broke in the Nether is replaced from the pack, then from held iron', () => {
	const noShield = KIT.filter(([id]) => id !== 'shield');
	// The spare in the pack goes to the off hand first (free).
	assert.deepEqual(nextKitStep(body([...noShield, ...WORN, ['shield', 1, 15]], { dimension: 'minecraft:the_nether' })),
		{ kind: 'equip', sourceSlot: 15, targetSlot: 'offhand', itemId: 'minecraft:shield' });
	// No spare: a new one from one held ingot, in any dimension.
	assert.deepEqual(nextKitStep(body([...noShield, ...WORN, ['iron_ingot', 1, 10], ...WOOD], { dimension: 'minecraft:the_nether' })),
		{ kind: 'craft', itemId: 'minecraft:shield' });
});

test('after a death the iron pickaxe still comes first: 1 iron and a stone pickaxe make no shield', () => {
	assert.equal(nextKitStep(body([['stone_pickaxe', 1, 'mainhand'], ['iron_ingot', 1, 10], ...WOOD])), null);
	assert.equal(nextKitStep(body([['stone_pickaxe', 1, 'mainhand'], ['iron_ingot', 3, 10], ...WOOD])), null);
	assert.deepEqual(nextKitStep(body([['stone_pickaxe', 1, 'mainhand'], ['iron_ingot', 4, 10], ...WOOD])), { kind: 'craft', itemId: 'minecraft:shield' });
	assert.deepEqual(nextKitStep(body([['iron_pickaxe', 1, 'mainhand'], ['iron_ingot', 1, 10], ...WOOD])), { kind: 'craft', itemId: 'minecraft:shield' });
});

test('a shield about to break counts as none: the spare step asks for one usable shield, one craft, not two', () => {
	const worn = [['iron_pickaxe', 1, 'mainhand'], ['bucket', 1, 13], ['flint_and_steel', 1, 14], ...WORN, ['iron_ingot', 4, 10], ...WOOD];
	const o = body(worn);
	o.inventory.items.push({ itemId: 'minecraft:shield', count: 1, slot: 'offhand', damage: 334, maxDamage: 336 });
	// 4 ingots less the missing bucket's 3: 1 spare, exactly one shield's iron.
	assert.deepEqual(nextKitStep(o), { kind: 'craft', itemId: 'minecraft:shield', count: 1 });
});

test('a spare waits for station recovery and a free slot, a first shield does not', () => {
	const packed = body([...KIT, ...WORN, ['iron_ingot', 1, 10], ...WOOD]);
	const pendingStations = [{ kind: 'furnace', drop: true }, { kind: 'crafting_table' }];
	assert.equal(nextKitStep(packed, { pendingStations }), null);
	assert.deepEqual(nextKitStep(packed, { pendingStations: [] }), SPARE);
	const slots = new Set(packed.inventory.items.map(item => item.slot));
	for (let slot = 1; slot < 36; slot++) {
		if (!slots.has(slot)) packed.inventory.items.push({ slot, itemId: 'minecraft:stone', count: 64 });
	}
	assert.equal(nextKitStep(packed), null);
	packed.inventory.items.pop();
	assert.deepEqual(nextKitStep(packed), SPARE);
	packed.inventory.items = packed.inventory.items.filter(item => item.slot !== 'offhand');
	assert.deepEqual(nextKitStep(packed, { pendingStations }), { kind: 'craft', itemId: 'minecraft:shield' });
});

test('under cover a spare shield leaves a way to replace the pickaxe', () => {
	const miner = body([...KIT, ...WORN, ['iron_ingot', 1, 10], ['oak_planks', 6, 11], ['crafting_table', 1, 12]]);
	miner.player.skyOpen = false;
	assert.equal(nextKitStep(miner), null);
	miner.inventory.items.push({ slot: 5, itemId: 'minecraft:stick', count: 2 });
	assert.deepEqual(nextKitStep(miner), SPARE);
	miner.inventory.items.pop();
	miner.inventory.items.push({ slot: 5, itemId: 'minecraft:stone_pickaxe', count: 1 });
	assert.deepEqual(nextKitStep(miner), SPARE);
	Object.assign(miner.inventory.items.at(-1), { damage: 129, maxDamage: 131 });
	assert.equal(nextKitStep(miner), null);
	miner.inventory.items = miner.inventory.items.filter(item => item.slot !== 'mainhand');
	miner.inventory.items.find(item => item.itemId === 'minecraft:iron_ingot').count = 4;
	assert.equal(nextKitStep(miner), null);
	miner.inventory.items.find(item => item.itemId === 'minecraft:oak_planks').count = 8;
	assert.deepEqual(nextKitStep(miner), SPARE);
});
