import test from 'node:test';
import assert from 'node:assert/strict';
import { executeJavascriptCall, javascriptFacts } from '../src/javascript-actions.mjs';
import { validateAction, ValidationError } from '../src/schema.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';

const success = { state: 'SUCCEEDED', reasonCode: 'DONE', message: 'Done' };
const failed = { state: 'FAILED', reasonCode: 'PROTECTION_DENIED', message: 'Protected terrain' };
const ore = { x: 2, y: 65, z: 0, blockId: 'minecraft:iron_ore', placeableFaces: ['east'] };
const bread = { slot: 14, itemId: 'minecraft:bread', count: 3, tags: ['#c:foods'] };
const mob = { uuid: 'aaaaaaaa-1111-2222-3333-bbbbbbbbbbbb', type: 'minecraft:zombie', alive: true, health: 18,
	perceivedBy: 'sight', distance: 2.5, position: { x: 3, y: 64, z: 0.5 } };

function game() {
	const o = structuredClone({
		ready: true, position: { x: 0.5, y: 64, z: 0.5 }, player: { foodLevel: 12, health: 19.5, saturation: 3 },
		entities: [mob, { ...mob, uuid: 'heard', perceivedBy: 'sound' }], heard: [{ sound: 'zombie' }],
		blocks: [ore], sighted: { blocks: [ore, { ...ore, x: 10 }] },
		inventory: { selectedSlot: 2, selectedItem: 'minecraft:shield', items: [
			{ slot: 'mainhand', itemId: 'minecraft:shield', count: 1 }, bread,
			{ slot: 0, itemId: 'minecraft:dirt', count: 10 }, { slot: 8, itemId: 'minecraft:dirt', count: 5 },
			{ slot: 35, itemId: 'minecraft:iron_helmet', count: 1 },
		] },
	});
	const actions = [], reads = [], coverage = [];
	const host = {
		observe: () => o,
		action: async action => {
			assert.equal(validateAction(action), action, 'host receives the schema-validated object');
			actions.push(action);
			return host.onAction ? host.onAction(action) : success;
		},
		inspect: async query => {
			assert.equal(normalizeMinecraftToolCall('inspect', query).kind, 'inspect');
			reads.push(query);
			if (!host.page && query.section === 'block') return { state: 'FAILED', reasonCode: 'TARGET_NOT_VISIBLE' };
			return host.page(query);
		},
		coverage: meta => coverage.push(meta),
	};
	const call = (name, ...args) => executeJavascriptCall({ name, args }, host);
	return { o, host, actions, reads, coverage, call };
}

test('facts are detached HUD facts and keep heard sounds separate from visible mobs and blocks', () => {
	const { o } = game();
	o.blocks.push({ ...ore, x: 3, visible: false });
	o.sighted.blocks.push({ ...ore, x: 4, remembered: true });
	const facts = javascriptFacts(o);
	assert.deepEqual(facts.position, o.position);
	assert.deepEqual(facts.player.position, o.position);
	assert.equal(facts.player.health, 20);
	assert.equal(facts.player.saturation, undefined);
	assert.deepEqual(facts.entities.map(e => e.uuid), [mob.uuid]);
	assert.equal(facts.entities[0].health, undefined);
	assert.deepEqual(facts.sounds, o.heard);
	assert.deepEqual(facts.blocks.map(b => b.x), [2, 10]);
	assert.deepEqual(facts.survey.blocks.map(b => b.x), [2, 10]);
	facts.inventory[0].count = 99;
	assert.equal(o.inventory.items[0].count, 1);
	o.continuity = { rememberedSections: ['inventory', 'entities', 'blocks', 'sighted'] };
	const hidden = javascriptFacts(o);
	for (const key of ['inventory', 'entities', 'blocks']) assert.deepEqual(hidden[key], []);
});

test('walk and look use native coordinates, fractional tolerance and sprint without accepting extra actions', async () => {
	const { o, call, actions } = game();
	assert.deepEqual(await call('walkTo', mob, { sprint: false, tolerance: 0.125 }), success);
	assert.deepEqual(await call('lookAt', ore), success);
	assert.deepEqual(actions, [
		{ type: 'navigate_to', ...mob.position, tolerance: 0.125, sprint: false, timeoutMs: 30_000 },
		{ type: 'look_at', x: 2, y: 65, z: 0 },
	]);
	o.blocks[0].blockId = 'minecraft:lava';
	for (const args of [[ore], [mob, { type: 'use_item' }], [mob, { tolerance: 0 }], [mob, { sprint: 1 }], [mob, null], [{ ...ore, x: Infinity }]]) {
		assert.equal((await call('walkTo', ...args)).state, 'FAILED');
	}
	assert.equal((await call('lookAt', { ...o.position, y: 65.62 })).state, 'FAILED');
	assert.equal((await call('constructor')).state, 'FAILED');
	o.ready = false;
	assert.equal((await call('lookAt', ore)).state, 'FAILED');
	assert.equal(actions.length, 2);
});

test('dig aims at a single cell, then pins the observed id even for a coordinates-only argument', async () => {
	const { call, o, actions } = game();
	o.blocks[0].x = 5; // nearest face exactly 4.5 away
	assert.deepEqual(await call('dig', { x: 5, y: 65, z: 0 }), success);
	assert.deepEqual(actions, [
		{ type: 'look_at', x: 5.5, y: 65.5, z: 0.5 },
		{ type: 'break_block', x: 5, y: 65, z: 0, expectedBlockId: ore.blockId, timeoutMs: 15_000 },
	]);
	o.position.x -= 0.01;
	assert.equal((await call('dig', o.blocks[0])).reasonCode, 'TARGET_OUT_OF_RANGE');
	assert.equal((await call('dig', ore)).reasonCode, 'TARGET_NOT_VISIBLE');
	assert.equal(actions.length, 2);
});

test('dig refuses a failed look, replaced block, lost sight or changed reach before breaking', async () => {
	for (const change of [
		o => { o.blocks[0].blockId = 'minecraft:dirt'; },
		o => { o.blocks = []; },
		o => { o.position.z += 6; },
		o => { o.continuity = { rememberedSections: ['blocks'] }; },
		() => failed,
	]) {
		const { call, host, o, actions } = game();
		host.onAction = () => change(o) ?? success;
		assert.equal((await call('dig', { x: 2, y: 65, z: 0 })).state, 'FAILED');
		assert.deepEqual(actions.map(a => a.type), ['look_at']);
	}
});

test('place clicks a confirmed support face in strict mode and refuses stale, occupied or impossible placements', async () => {
	const { call, o, actions } = game();
	assert.deepEqual(await call('place', ore, 'east', 'dirt'), success);
	assert.deepEqual(actions, [{ type: 'place_block', x: 3, y: 65, z: 0, itemId: 'minecraft:dirt', face: 'east', faceMode: 'strict' }]);
	for (const args of [[ore, 'north', 0], [ore, 'east', 'shield'], [ore, 'east', 'sand'], [{ ...ore, blockId: 'gold_ore' }, 'east', 8]]) {
		assert.equal((await call('place', ...args)).state, 'FAILED');
	}
	o.blocks.push({ ...ore, x: 3, replaceable: false });
	assert.equal((await call('place', ore, 'east', 0)).state, 'FAILED');
	assert.equal(actions.length, 1);
});

test('attack dispatches once by the live UUID and ignores guest claims of sight, life or reach', async () => {
	const { call, o, actions } = game();
	assert.deepEqual(await call('attack', mob), success);
	assert.deepEqual(actions, [{ type: 'attack', targetId: mob.uuid, timeoutMs: 3_000 }]);
	for (const patch of [{ alive: false }, { perceivedBy: 'sound' }, { visible: false }, { distance: 3.01 }, { distance: null }, { pickable: false }]) {
		o.entities = [{ ...mob, ...patch }];
		assert.equal((await call('attack', mob)).state, 'FAILED');
	}
	o.entities = [{ ...mob, uuid: 'unknown' }];
	assert.equal((await call('attack', 'unknown')).state, 'FAILED');
	assert.equal(actions.length, 1);
});

test('melee reach uses the visible hitbox when available, including vertical distance from the eyes', async () => {
	const { call, o, actions } = game();
	const target = o.entities[0];
	target.bounds = { minX: 2, minY: 61, minZ: 0, maxX: 3, maxY: 62, maxZ: 1 };
	assert.equal((await call('attack', mob)).reasonCode, 'TARGET_TOO_FAR');
	target.distance = 3.25;
	target.bounds = { minX: 3.45, minY: 64, minZ: 0, maxX: 4.05, maxY: 66, maxZ: 1 };
	assert.deepEqual(await call('attack', mob.uuid), success);
	assert.equal(actions.length, 1);
});

test('equip resolves mainhand, explicit duplicate hotbar slot and bag slot with the expected id', async () => {
	const { call, o, actions } = game();
	await call('equip', o.inventory.items[0], 'offhand');
	await call('equip', 35, 'head');
	await call('equip', { slot: 8, itemId: 'dirt' }, 'mainhand');
	await call('equip', 'bread', 'mainhand');
	assert.deepEqual(actions, [
		{ type: 'equip_item', sourceSlot: 2, targetSlot: 'offhand', expectedItemId: 'minecraft:shield' },
		{ type: 'equip_item', sourceSlot: 35, targetSlot: 'head', expectedItemId: 'minecraft:iron_helmet' },
		{ type: 'select_tool', sourceSlot: 8, hotbarSlot: 8, expectedItemId: 'minecraft:dirt', minRemainingDurability: 0 },
		{ type: 'select_tool', sourceSlot: 14, hotbarSlot: 2, expectedItemId: bread.itemId, minRemainingDurability: 0 },
	]);
	for (const args of [[35, 'feet'], ['shield', 'helmet'], [{ slot: 8, itemId: 'shield' }, 'offhand'], [36, 'mainhand']]) {
		assert.equal((await call('equip', ...args)).state, 'FAILED');
	}
	assert.equal(actions.length, 4);
});

function holdBread(o) {
	o.inventory.selectedItem = bread.itemId;
	o.inventory.items = [{ ...bread, slot: 'mainhand' }];
}

test('eat selects food from the bag, verifies the new hand and confirms a count or hunger change', async () => {
	for (const inHand of [false, true]) {
		const { call, host, o, actions } = game();
		if (inHand) holdBread(o);
		host.onAction = action => {
			if (action.type === 'select_tool') holdBread(o);
			else if (inHand) o.player.foodLevel++;
			else o.inventory.items[0].count--;
			return success;
		};
		assert.deepEqual(await call('eat', 'bread'), success);
		assert.deepEqual(actions.map(a => a.type), inHand ? ['use_item'] : ['select_tool', 'use_item']);
		assert.deepEqual(actions.at(-1), { type: 'use_item', hand: 'main', durationMs: 2_000, expectedItemId: bread.itemId });
	}
});

test('eat stops on stale selection, a failed select, newly full hunger or missing evidence after use', async () => {
	const { call, host, o, actions } = game();
	assert.equal((await call('eat', 'shield')).state, 'FAILED');
	assert.equal(actions.length, 0);
	host.onAction = () => failed;
	assert.deepEqual(await call('eat', bread), failed);
	host.onAction = () => success;
	assert.equal((await call('eat', bread)).reasonCode, 'SELECTION_NOT_CONFIRMED');
	host.onAction = () => { holdBread(o); o.player.foodLevel = 20; return success; };
	assert.equal((await call('eat', bread)).state, 'FAILED');
	assert.deepEqual(actions.map(a => a.type), ['select_tool', 'select_tool', 'select_tool']);
	o.player.foodLevel = 10;
	host.onAction = () => success;
	assert.equal((await call('eat', 2)).reasonCode, 'CONSUMPTION_NOT_CONFIRMED');
	host.onAction = () => { delete o.inventory; return success; };
	assert.equal((await call('eat', 2)).reasonCode, 'CONSUMPTION_NOT_CONFIRMED');
});

test('findBlocks merges paginated visible cells and targeted survey, filters and orders positions, and reports coverage separately', async () => {
	const { call, host, reads, coverage, actions } = game();
	host.page = q => {
		if (q.section === 'survey') return { survey: { blocks: [{ ...ore, x: 5 }, { ...ore, x: 11 }, { ...ore, x: 12, visible: false }] }, coverage: { complete: false } };
		if (q.offset === 0) return { entries: [ore, { ...ore, x: 3, blockId: 'minecraft:gold_ore' }], coverage: { hasMore: true, nextOffset: 2 } };
		return { entries: { $rows: { columns: ['x', 'y', 'z', 'blockId'], rows: [[5, 65, 0, ore.blockId], [6, 65, 0, ore.blockId]] } }, coverage: { hasMore: false } };
	};
	const hits = await call('findBlocks', 'iron_ore', 8, 3);
	assert.deepEqual(hits.map(b => b.x), [2, 5, 6]);
	assert.equal(hits[0].distance, Math.hypot(1.5, 1, 0.5));
	assert.deepEqual(hits[0].placeableFaces, ['east']);
	assert.deepEqual(reads, [
		{ section: 'blocks', offset: 0, limit: 32 }, { section: 'blocks', offset: 2, limit: 32 },
		{ section: 'survey', include: ['blocks:minecraft:iron_ore'], limit: 8 },
	]);
	assert.equal(coverage[0].limited, true);
	assert.equal(actions.length, 0);
});

test('findBlocks skips unsurveyable bulk terrain and rejects invalid or failed reads', async () => {
	const { call, host, reads, coverage } = game();
	for (const args of [['stone', 25], ['stone', 10, 65], ['stone', 0], [''], ['blocks:iron:ore'], ['stone', 12, 0]]) {
		assert.equal((await call('findBlocks', ...args)).state, 'FAILED');
	}
	assert.equal(reads.length, 0);
	host.page = () => ({ entries: [], coverage: { hasMore: false } });
	assert.deepEqual(await call('findBlocks', 'stone'), []);
	assert.equal(coverage[0].surveyed, false);
	assert.equal(reads.length, 1);
	host.page = () => failed;
	assert.deepEqual(await call('findBlocks', 'iron_ore'), failed);
	assert.equal(coverage.length, 1);
});

test('findBlocks caps page count and marks skipped cells and grouped survey results as limited', async () => {
	const { call, host, reads, coverage } = game();
	host.page = q => q.section === 'blocks'
		? { entries: [], coverage: { hasMore: true, omittedEntry: {}, nextOffset: q.offset + 1 } }
		: { survey: { blocks: [{ ...ore, x: 7, count: 5 }] }, coverage: { complete: true } };
	const hits = await call('findBlocks', 'iron_ore', 12, 1);
	assert.equal(reads.length, 6);
	assert.equal(hits.length, 1);
	assert.equal(coverage[0].limited, true);
	assert.equal(coverage[0].localHasMore, true);
});

test('host authority errors escape unchanged, ordinary failures preserve their reason and drop internal data', async () => {
	const { call, host } = game();
	const stopped = new ValidationError('NATIVE_ACTION_CANCELLED', 'authority changed');
	host.onAction = () => ({ ...failed, privateDetails: 'omit', message: 'x'.repeat(900) });
	assert.deepEqual(await call('dig', ore), { ...failed, message: 'x'.repeat(512) });
	host.page = host.onAction = () => { throw stopped; };
	await assert.rejects(call('dig', ore), e => e === stopped);
	await assert.rejects(call('findBlocks', 'iron_ore'), e => e === stopped);
	host.observe = () => { throw stopped; };
	await assert.rejects(call('eat', bread), e => e === stopped);
});


test('a visible pickable End crystal can be struck without a living-entity health flag', async () => {
	const { call, o, actions } = game();
	o.entities = [{ ...mob, type: 'minecraft:end_crystal', pickable: true, alive: undefined }];
	assert.deepEqual(await call('attack', mob.uuid), success);
	o.entities[0].alive = false;
	assert.equal((await call('attack', mob.uuid)).state, 'FAILED');
	assert.equal(actions.length, 1);
});
