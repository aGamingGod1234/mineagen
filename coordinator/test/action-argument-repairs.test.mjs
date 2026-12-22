import assert from 'node:assert/strict';
import test from 'node:test';

import { repairActionArguments } from '../src/action-argument-repairs.mjs';
import { normalizeMinecraftToolCall, toolAdjustments } from '../src/native-minecraft-tools.mjs';

test('dig_to reads "staircase" as stairs toward y, "stair_down" as stairs_down and a numeric heading as a yaw, and says so', () => {
	const repaired = repairActionArguments('dig_to', { pattern: 'staircase', y: 16, heading: 180 });
	assert.equal(repaired.arguments.pattern, undefined, 'the body picks up or down from y');
	assert.equal(repairActionArguments('dig_to', { pattern: 'stair_down', y: 16 }).arguments.pattern, 'stairs_down');
	assert.equal(repaired.arguments.heading, 'north');
	assert.match(repaired.adjusted.pattern, /asked staircase/);
	assert.match(repaired.adjusted.heading, /asked 180, read as a yaw/);
	assert.deepEqual([0, 90, -90, 270, -180, 44].map((heading) => repairActionArguments('dig_to', { y: 0, heading }).arguments.heading),
		['south', 'west', 'east', 'east', 'north', 'south']);
	const untouched = { pattern: 'steep_down', y: 0, heading: 'east' };
	assert.equal(repairActionArguments('dig_to', untouched).arguments, untouched, 'valid arguments pass unchanged');
	assert.equal(repairActionArguments('dig_to', { pattern: 'spiral', y: 0 }).arguments.pattern, 'spiral', 'other unknown patterns still fail validation');
});

test('the act path applies the dig_to repair before validation', () => {
	const call = normalizeMinecraftToolCall('act', { actionType: 'dig_to', arguments: { pattern: 'staircase', y: 16, heading: 180, timeoutMs: 60_000 } });
	const args = call.tool?.arguments ?? call.arguments?.arguments ?? call.arguments;
	assert.equal(args.pattern, undefined, JSON.stringify(call).slice(0, 300));
	assert.equal(args.heading, 'north');
});

test('small slips recorded games repeated run as the order they mean, with a note, and nothing else changes', () => {
	const at = { x: 8.5, y: 10, z: -42.5 };
	const step = (verb, target) => normalizeMinecraftToolCall('do_step', { verb, target, why: 'get there' });
	const notes = tool => toolAdjustments(tool);
	const close = step('travel_to', { ...at, tolerance: 0.5 });
	assert.equal(close.arguments.tolerance, 1);
	assert.match(notes(close)['target.tolerance'], /asked 0\.5/);
	assert.equal(step('travel_to', { ...at, tolerance: 2.5 }).arguments.tolerance, 2.5, 'a legal tolerance is left alone');
	for (const tolerance of [-1, 65, '0.5']) assert.throws(() => step('travel_to', { ...at, tolerance }), /tolerance/);

	const back = step('travel_to', { ...at, retrace: true, fightThrough: true });
	assert.equal(back.arguments.fightThrough, undefined);
	assert.match(notes(back)['target.fightThrough'], /a retrace stops/);
	assert.equal(step('travel_to', { ...at, fightThrough: true }).arguments.fightThrough, true, 'a plain trip still fights through');

	const vein = step('mine', { x: 1, y: 20, z: 2 });
	const named = step('mine', { x: 1, y: 20, z: 2, blockId: 'minecraft:iron_ore' });
	assert.deepEqual(named, vein);
	assert.match(notes(named)['target.blockId'], /takes the log or ore at x,y,z/);

	assert.equal(step('obtain', { item: 'flint_and_steel', timeoutMs: 55_000 }).arguments.timeoutMs, 60_000);
	assert.match(notes(step('obtain', { item: 'flint_and_steel', timeoutMs: 55_000 }))['target.timeoutMs'], /min, asked 55000/);
	assert.throws(() => step('obtain', { item: 'flint_and_steel', timeoutMs: 'soon' }), /timeoutMs/);
	for (const timeoutMs of [0, -5]) assert.throws(() => step('obtain', { item: 'flint_and_steel', timeoutMs }), /timeoutMs/, 'a time of zero or less names no time');

	assert.deepEqual(step('find', { blockId: 'minecraft:lava' }), step('find', { block: 'minecraft:lava' }));
	assert.throws(() => step('find', { blockId: 'minecraft:lava', mob: 'pig' }), /blockId/, 'two targets are not guessed between');
});

test('with travel.retraceFightThrough on a retrace keeps fightThrough', () => {
	const before = process.env.MINEAGEN_TRAVEL_RETRACE_FIGHT_THROUGH;
	process.env.MINEAGEN_TRAVEL_RETRACE_FIGHT_THROUGH = 'on';
	try { assert.equal(repairActionArguments('travel_to', { x: 1, y: 2, z: 3, retrace: true, fightThrough: true }).arguments.fightThrough, true); }
	finally { if (before === undefined) delete process.env.MINEAGEN_TRAVEL_RETRACE_FIGHT_THROUGH; else process.env.MINEAGEN_TRAVEL_RETRACE_FIGHT_THROUGH = before; }
});
