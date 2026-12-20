import test from 'node:test';
import assert from 'node:assert/strict';
import { manualTableDrop, recoveredBreak, recoverTable, spareStack } from '../src/table-recovery.mjs';
import { getSwitch } from '../src/switches.mjs';

const uuid = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa';
const message = `Broken with hand; drops seen: 1x minecraft:crafting_table uuid=${uuid}; no inventory room for crafting_table`;
const receipt = { state: 'SUCCEEDED', reasonCode: 'BLOCK_BROKEN', message };
const mine = { kind: 'action', actionType: 'break_block' };
const travel = { actionType: 'travel_to' };
const full = () => ({
	player: { health: 20 }, world: { dimension: 'minecraft:the_nether' },
	inventory: { selectedSlot: 0, items: Array.from({ length: 36 }, (_, i) => ({
		itemId: i === 1 || i === 10 ? 'minecraft:netherrack' : 'minecraft:cobblestone',
		slot: i === 0 ? 'mainhand' : i, count: i === 10 ? 17 : 64,
	})) },
});

test('manual recovery is on unless switched off and requires a successful break with an identified table drop and no room', () => {
	assert.equal(getSwitch('nether.tableRecovery', {}).value, true);
	assert.equal(getSwitch('nether.tableRecovery', { MINEAGEN_NETHER_TABLE_RECOVERY: 'off' }).value, false);
	assert.equal(getSwitch('nether.tableRecovery', { MINEAGEN_NETHER_TABLE_RECOVERY: 'on' }).value, true);
	assert.equal(manualTableDrop(mine, null, receipt), uuid);
	assert.equal(manualTableDrop({ kind: 'sequence', actions: [mine, travel] }, 0, receipt), uuid);
	assert.equal(manualTableDrop({ kind: 'sequence', actions: [travel, mine] }, 1, receipt), uuid);
	for (const kind of ['obtain', 'gather', 'start_action']) assert.equal(manualTableDrop({ kind }, null, receipt), null);
	assert.equal(manualTableDrop({ kind: 'sequence', actions: [mine, mine] }, 0, receipt), null);
	assert.equal(manualTableDrop({ kind: 'sequence', actions: [mine, travel], finish: {} }, 0, receipt), null);
	for (const change of [{ state: 'FAILED' }, { message: message + '; lava nearby' }, { message: message.split('; no inventory')[0] },
		{ message: message.replace(uuid, 'missing') }, { message: message.replace('minecraft:crafting_table', 'minecraft:dirt') }]) {
		assert.equal(manualTableDrop(mine, null, { ...receipt, ...change }), null);
	}
});

test('only surplus netherrack in the backpack is expendable, with fresh evidence of safe full bags', () => {
	assert.deepEqual(spareStack(full()), { slot: 10, count: 17 });
	for (const change of [
		o => { o.inventory.items[1].count--; }, o => { o.inventory.items.pop(); }, o => { o.inventory.items[10].slot = 9; },
		o => { o.inventory.items[10].itemId = 'minecraft:blaze_rod'; }, o => { o.inventory.items[2].itemId = 'minecraft:crafting_table'; },
		o => { o.continuity = { rememberedSections: ['inventory'] }; }, o => { o.world.dimension = 'minecraft:overworld'; },
		o => { o.player.onFire = true; }, o => { o.player.health = 6; },
		o => { o.player.threats = [{ type: 'minecraft:blaze', distance: 3 }]; },
	]) {
		const o = full();
		change(o);
		assert.equal(spareStack(o), null, String(change));
	}
});

test('one Q-drop then the exact bench, with no retry when the space refills or danger arrives', async () => {
	for (const mode of ['ok', 'refill', 'danger', 'failed', 'interrupted', 'stale', 'picked']) {
		const actions = [];
		await recoverTable(uuid, {
			stopped: () => mode === 'interrupted' && actions.length > 0,
			observe: async () => {
				const o = full();
				if (!actions.length || mode === 'refill') return o;
				if (mode === 'stale') return null;
				o.inventory.items.splice(10, 1);
				if (mode === 'danger') o.player.inLava = true;
				if (mode === 'picked') o.inventory.items.push({ slot: 12, itemId: 'minecraft:crafting_table', count: 1 });
				return o;
			},
			act: async (type, args) => {
				actions.push([type, args]);
				return { state: mode === 'failed' ? 'FAILED' : 'SUCCEEDED' };
			},
		});
		const expected = [['drop_item', { slot: 10, count: 17 }]];
		if (mode === 'ok') expected.push(['pick_up_item', { targetSelector: uuid, timeoutMs: 5000 }]);
		assert.deepEqual(actions, expected, mode);
	}
});

test('an interruption during recovery keeps the break succeeded and marks only the recovery', () => {
	const broke = { state: 'SUCCEEDED', reasonCode: 'BLOCK_BROKEN', message: 'broken' };
	assert.deepEqual(recoveredBreak(broke, null, null), broke);
	assert.deepEqual(recoveredBreak(broke, { state: 'SUCCEEDED', reasonCode: 'ITEM_PICKED_UP' }, null),
		{ ...broke, tableRecovery: 'ITEM_PICKED_UP' });
	assert.deepEqual(recoveredBreak(broke, null, 'danger'), { ...broke, tableRecovery: 'INTERRUPTED', interruptedBy: 'danger' });
	const dropped = { state: 'SUCCEEDED', reasonCode: 'ITEM_DROPPED' };
	assert.deepEqual(recoveredBreak(broke, dropped, 'fork'),
		{ ...broke, tableRecovery: 'INTERRUPTED', interruptedBy: 'fork', tableRecoveryStep: dropped });
	const running = { state: 'RUNNING', actionId: 'a-7', interruptedBy: 'danger', recoveryHint: 'cancelAction a-7' };
	const result = recoveredBreak(broke, running, null);
	assert.equal(result.state, 'SUCCEEDED');
	assert.equal(result.reasonCode, 'BLOCK_BROKEN');
	assert.equal(result.tableRecovery, 'INTERRUPTED');
	assert.equal(result.interruptedBy, 'danger');
	assert.equal(result.tableRecoveryStep, running);
});
