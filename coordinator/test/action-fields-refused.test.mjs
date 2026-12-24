import assert from 'node:assert/strict';
import test from 'node:test';
import { ACTION_FIELDS, OWN_ACTION_FIELDS } from '../src/constants.mjs';
import { validateAction } from '../src/schema.mjs';

const ID = '00000000-0000-0000-0000-000000000001', STONE = 'minecraft:stone', MS = { timeoutMs: 5_000 }, CELL = { x: 1, y: 64, z: 2 };
const EDGE = { boundaryX: 0, boundaryZ: 0, boundaryRadius: 50 }, MENU = { menuId: 'minecraft:anvil', containerId: 2, stateId: 3 };
const DIG = { throughCaves: true, discard: [STONE], sealFluids: true, stopWhenSeen: STONE, keep: [STONE] };
const FRAME = { forward: 1, strafe: -0.5, jump: true, sneak: false, sprint: true, attack: false, use: true, yaw: 90, pitch: -15, selectedSlot: 2, hand: 'off', ticks: 20, instantLook: true };
const AIM = { aimX: 1.5, aimY: 65, aimZ: 2.5 }, HIT = { hitX: 0.5, hitY: 0.5, hitZ: 0.5 };

// One or more good orders per action, together using every field the action has.
const ORDERS = {
	move_to: [{ ...CELL, tolerance: 0.5, sprint: true }],
	control: [FRAME],
	control_sequence: [{ frames: [FRAME], maxTicks: 40 }],
	look_at: [CELL],
	attack: [{ targetId: ID, ...MS }],
	fight_target: [{ targetId: ID, desiredRange: 3, fleeAtHealth: 6, continueWithAttackers: true, targetPolicy: 'named', includePlayers: false, pursue: true, sneak: false, shield: true, collect: true, ...MS },
		{ targetId: ID, untilItem: 'minecraft:bone', untilCount: 3, roof: true, ...MS }, { targetId: ID, single: true, ...MS }],
	fight_until: [{ mob: 'minecraft:blaze', untilItem: 'minecraft:blaze_rod', untilCount: 6, weapon: 'bow', collect: true, fleeAtHealth: 6, pursue: true, sneak: false, ...CELL, radius: 12, roof: true, ...MS }],
	flee_from: [{ targetId: ID, distance: 12, ...MS }],
	select_item: [{ itemId: STONE }],
	use_item: [{ durationMs: 250, hand: 'main', expectedItemId: STONE, mode: 'once', ...AIM, acceptLavaRisk: false }],
	break_block: [{ ...CELL, expectedBlockId: STONE, ...MS, acceptLavaRisk: false }],
	pick_up_item: [{ targetSelector: ID, ...MS, keep: [STONE] }],
	place_block: [{ ...CELL, face: 'up', itemId: STONE, desiredState: 'axis=y', faceMode: 'strict' }],
	chat: [{ message: 'Ready.', audience: 'direct', recipientId: ID }],
	wait: [{ durationMs: 50 }],
	set_door: [{ ...CELL, open: true }],
	drop_item: [{ slot: 0, count: 1 }],
	navigate_to: [{ ...CELL, tolerance: 1.25, sprint: true, ...MS }],
	build_shelter: [{ ...CELL, opening: 'north', itemId: STONE, roof: true, ...MS }],
	dig_to: [{ pattern: 'tunnel', ...CELL, heading: 'north', maxBlocks: 64, maxShaftY: 40, ...DIG, ...EDGE, ...MS }],
	mine_vein: [{ ...CELL, maxBlocks: 8, keep: [STONE], ...MS }],
	cast_obsidian: [{ ...CELL, axis: 'x', frame: true, resume: true, count: 10, ...MS }],
	barter_until: [{ itemId: STONE, count: 3, ...MS }],
	rest: [MS],
	escape: [MS],
	build: [{ structure: 'pillar', ...CELL, itemId: STONE, size: 5, ...MS }],
	travel_to: [{ ...CELL, tolerance: 2, build: true, retrace: true, dimension: 'minecraft:the_nether', minHealth: 8, ...DIG, ...EDGE, ...MS }, { yaw: 90, distance: 100, fightThrough: true, ...MS }],
	transfer_container: [{ ...CELL, sourceKind: 'player', sourceSlot: 0, destinationKind: 'container', destinationSlot: 4, count: 3, expectedItemId: STONE, ...MS }],
	craft_inventory: [{ recipeId: 'minecraft:oak_planks', count: 4, ...MS }],
	craft_table: [{ recipeId: 'minecraft:oak_door', ...CELL, count: 1, ...MS }],
	furnace_transaction: [{ ...CELL, operation: 'load', inventorySlot: 5, count: 1, expectedItemId: 'minecraft:raw_iron', fuelSlot: 6, fuelCount: 1, expectedFuelItemId: 'minecraft:coal', ...MS }],
	equip_item: [{ sourceSlot: 5, targetSlot: 'chest', expectedItemId: STONE }],
	select_tool: [{ sourceSlot: 5, hotbarSlot: 1, expectedItemId: STONE, minRemainingDurability: 32 }],
	block_with_shield: [{ durationMs: 750 }],
	use_ranged: [{ targetId: ID, drawDurationMs: 1_000, ...AIM, trackTarget: false, untilDead: true, fleeAtHealth: 6, collect: true, ...MS },
		{ targetId: ID, drawDurationMs: 1_000, untilItem: 'minecraft:bone', untilCount: 3, ...MS }, { targetId: ID, drawDurationMs: 1_000, single: true, ...MS }],
	interact_block: [{ ...CELL, face: 'north', hand: 'main', expectedItemId: STONE, ...HIT, acceptLavaRisk: false }],
	interact_entity: [{ targetId: ID, hand: 'off', expectedItemId: STONE, ...HIT }],
	dismount: [{}],
	start_fall_flying: [{}],
	wake_up: [{}],
	set_flight: [{ enabled: true }],
	write_sign: [{ ...CELL, front: true, lines: ['a', 'b', 'c', 'd'], expectedLines: ['', '', '', ''] }],
	edit_book: [{ slot: 0, pages: ['one'], title: 'Log', expectedFingerprint: 'f' }],
	menu_click: [{ ...MENU, slot: 3, button: 0, clickType: 'PICKUP', expectedItemId: STONE, expectedCount: 1, expectedFingerprint: 'f' }],
	menu_close: [MENU],
	beacon_effects: [{ ...MENU, primaryEffectId: 'minecraft:haste', secondaryEffectId: 'minecraft:regeneration' }],
	menu_transfer: [{ ...MENU, sourceSlot: 3, destinationSlot: 4, count: 1, expectedItemId: STONE, ...MS }],
	menu_button: [{ ...MENU, buttonId: 1, ...MS }],
	anvil_rename: [{ ...MENU, name: 'Explorer', ...MS }],
	respawn: [{}],
};

// Never good, whatever the field: the wrong kind, no number, nothing, endless.
const WRONG = {
	number: [NaN, Infinity, '1', true, null, {}],
	boolean: ['true', 1, null, {}],
	string: [5, true, {}, '', 'x'.repeat(40_000)],
	object: [5, 'x', {}, [5]],
};
// Points a body looks at or walks to take any finite number; every other number has limits.
const ANY_NUMBER = new Set(['move_to', 'look_at', 'navigate_to', 'fight_until'].flatMap((type) => ['x', 'y', 'z'].map((field) => `${type}.${field}`)));

// An empty slot has an empty fingerprint.
const GOOD_ANYWAY = new Set(['menu_click.expectedFingerprint=""']);

test('the good orders use every field of every action', () => {
	assert.deepEqual(Object.keys(ORDERS).sort(), Object.keys(ACTION_FIELDS).sort());
	for (const [type, fields] of Object.entries(ACTION_FIELDS)) {
		const used = new Set(ORDERS[type].flatMap(Object.keys));
		assert.deepEqual([...fields, ...(OWN_ACTION_FIELDS[type] ?? [])].filter((field) => !used.has(field)), [], type);
	}
});

test('an order with one wrong value in any field is refused', () => {
	const accepted = [];
	let tried = 0;
	for (const [type, orders] of Object.entries(ORDERS)) for (const order of orders) {
		assert.doesNotThrow(() => validateAction({ type, ...order }), type);
		for (const [field, value] of Object.entries(order)) {
			const wrong = [...WRONG[typeof value]];
			if (typeof value === 'number' && !ANY_NUMBER.has(`${type}.${field}`)) wrong.push(1e12, -1e12);
			for (const bad of wrong) {
				tried++;
				try { validateAction({ type, ...order, [field]: bad }); } catch (error) { assert.equal(error.name, 'ValidationError', `${type}.${field}: ${error.stack}`); continue; }
				const name = `${type}.${field}=${String(JSON.stringify(bad)).slice(0, 20)}`;
				if (!GOOD_ANYWAY.has(name)) accepted.push(name);
			}
		}
	}
	assert.ok(tried > 1_000, `${tried} wrong orders tried`);
	assert.deepEqual(accepted, []);
});
