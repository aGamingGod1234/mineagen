import test from 'node:test';
import assert from 'node:assert/strict';
import { runObtain } from './helpers/checked-body.mjs';

// The menu can keep spare logs in their slot during a craft. Test the coordinator's
// choice of actions here. AdvancedInteractionRollbackVerification drives real slots.
async function craft({ logs = 19, reject = false, junk = true } = {}) {
	const items = Array.from({ length: 36 }, (_, slot) => ({
		slot: slot === 0 ? 'mainhand' : slot, itemId: 'minecraft:diamond', count: 64, maxStackSize: 64,
	}));
	Object.assign(items[0], { itemId: 'minecraft:birch_log', count: logs });
	Object.assign(items[1], { itemId: 'minecraft:birch_planks', count: reject ? 64 : 3 });
	if (junk) Object.assign(items[3], { itemId: 'minecraft:granite', count: 7 });
	const actions = [];
	const result = await runObtain({ item: 'birch_planks', count: items[1].count + 4, timeoutMs: 30_000 }, {
		observe: async () => ({
			player: { x: 0.5, y: 12, z: 0.5, health: 20 },
			inventory: { selectedSlot: 0, items: structuredClone(items) },
		}),
		interrupted: () => false, stopped: () => false, note: () => {},
		act: async (type, args) => {
			actions.push(type);
			if (type === 'drop_item') {
				assert.deepEqual(args, { slot: 3, count: 7 });
				items.splice(3, 1);
			} else {
				assert.equal(type, 'craft_inventory');
				assert.equal(args.recipeId, 'minecraft:birch_planks');
				assert.equal(args.count, 4);
				if (reject && items.length === 36) return { state: 'FAILED', reasonCode: 'DESTINATION_FULL' };
				items[0].count--;
				if (reject) items.push({ ...items[1], slot: 3, count: 4 });
				else items[1].count += 4;
			}
			return { state: 'SUCCEEDED' };
		},
	});
	return { actions, result, left: items[0].count };
}

test('a crowded bag keeps its building blocks when the planks fit', async () => {
	for (const options of [{}, { logs: 1 }, { junk: false }]) {
		const { actions, result, left } = await craft(options);
		assert.equal(result.reasonCode, 'OBTAINED');
		assert.equal(left, (options.logs ?? 19) - 1);
		assert.deepEqual(actions, ['craft_inventory']);
	}
});

test('an actual full destination still makes room and retries the same recipe once', async () => {
	const { actions, result, left } = await craft({ reject: true });
	assert.equal(result.reasonCode, 'OBTAINED');
	assert.equal(left, 18);
	assert.deepEqual(actions, ['craft_inventory', 'drop_item', 'craft_inventory']);
});
