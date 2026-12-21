import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import test from 'node:test';
import { normalizeQualitySetup } from '../src/benchmark/quality-scenarios.mjs';
import { LadderEvaluator, parseSuccessCheck } from '../../scripts/quality/ladder-evaluator.mjs';
import { splitWords } from '../../scripts/quality/lib/room-batch-core.mjs';

const rooms = JSON.parse(await readFile(new URL('../../scripts/quality/iron-company-rooms.json', import.meta.url), 'utf8')).scenarios;
const spots = JSON.parse(await readFile(new URL('../../scripts/quality/iron-company-spots.json', import.meta.url), 'utf8'));
const standInSpot = room => {
	const word = splitWords(room.aiRoom.standIn).find(w => w.startsWith('FIND_ONLY='));
	return spots.find(s => s.name === word?.slice('FIND_ONLY='.length));
};
const summonAt = steps => steps.flatMap(s => s.commands).map(c => c.match(/^summon minecraft:zombie (\S+) (\S+) (\S+)/)).filter(Boolean).map(m => m.slice(1, 4).map(Number));

test('both iron-with-company rooms load, start without the iron and fail on a death', () => {
	assert.deepEqual(rooms.map(r => r.name), ['ai-iron-company-open', 'ai-iron-company-fenced']);
	for (const room of rooms) {
		normalizeQualitySetup(room.setup);
		assert.equal(room.runPolicy.continueAfterDeath, false);
		assert.equal(room.durationBudgetMs, 50000);
		const inventoryNbt = JSON.stringify(room.setup.inventory.map(({ item, count }) => ({ id: item, count })));
		const evaluator = new LadderEvaluator(parseSuccessCheck(room.successCheck), { goalStartAt: 0, goalStartTick: 0, budgetMs: room.durationBudgetMs });
		assert.equal(evaluator.push({ at: 0, gameTime: 0, deathCounter: 0, health: 20, inventoryNbt }), null, room.name);
		assert.ok(evaluator.push({ at: 40000, gameTime: 800, deathCounter: 0, health: 20, inventoryNbt: '[{id:"minecraft:raw_iron",count:3}]' })?.pass, room.name);
	}
});

test('each stand-in plays the same world, kit and zombie as its AI room', () => {
	for (const room of rooms) {
		const spot = standInSpot(room);
		assert.ok(spot, `${room.name} stand-in names a spot in iron-company-spots.json`);
		const world = commands => commands.filter(c => !/^(tp |forceload |gamerule spawn_monsters |difficulty )/.test(c));
		assert.deepEqual(world(spot.setup), world(room.setup.commands), room.name);
		assert.deepEqual(spot.inventory, room.setup.inventory, room.name);
		assert.deepEqual(spot.afterStart, room.setup.afterStart, room.name);
		assert.ok(room.setup.commands.includes('gamerule spawn_monsters false') && spot.monsters === false, room.name);
		assert.ok(room.setup.commands.includes('difficulty normal') && spot.difficulty === 'normal', room.name);
		assert.equal(spot.time, room.setup.time);
		assert.equal(spot.seed, room.seed);
		assert.equal(spot.budgetMs, room.durationBudgetMs, room.name);
		assert.ok(spot.setup.includes(`tp Probe ${room.setup.position.join(' ')} -90 0`), room.name);
	}
});

test('the open zombies appear in the tunnel, the fenced ones behind the fence, the first within seconds', () => {
	const [open, fenced] = rooms.map(r => summonAt(r.setup.afterStart));
	assert.equal(open.length, 3);
	assert.equal(fenced.length, 3);
	const inTunnel = ([x, y, z]) => x >= 291 && x <= 317 && y === 36 && z >= -305 && z <= -302;
	const inAlcove = ([x, y, z]) => x >= 306 && x <= 309 && y === 36 && z >= -301 && z <= -298;
	for (const at of open) assert.ok(inTunnel(at) && !inAlcove(at), String(at));
	for (const at of fenced) assert.ok(inAlcove(at) && !inTunnel(at), String(at));
	// One zombie is on its way within seconds of the start: obtain alone holds 3 raw iron about 15 s after it starts.
	// Each step's delay counts from the step before (runAfterStart): zombies at 3, 20 and 40 s, inside the 50 s window.
	for (const room of rooms) assert.deepEqual(room.setup.afterStart.map(step => step.delayMs), [3000, 17000, 20000], room.name);
	const commands = rooms[1].setup.commands;
	assert.ok(commands.includes('fill 306 36 -302 308 36 -302 minecraft:oak_fence'), 'one-high fence across the whole alcove mouth');
	assert.ok(commands.includes('fill 306 36 -301 308 38 -299 minecraft:air'), 'alcove is three wide, the fence\'s width');
	assert.ok(commands.indexOf('fill 306 37 -302 308 38 -302 minecraft:air') > commands.indexOf('fill 306 36 -302 308 36 -302 minecraft:oak_fence'), 'open above the fence, so the zombie sees over it');
});
