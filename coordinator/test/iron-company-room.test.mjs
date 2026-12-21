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
		// Card b plays the open room in 56 s (old arm 4 of 8 by then); the fenced room keeps 120 s for a later card.
		assert.equal(room.durationBudgetMs, room.name === 'ai-iron-company-open' ? 56000 : 120000);
		const inventoryNbt = JSON.stringify(room.setup.inventory.map(({ item, count }) => ({ id: item, count })));
		const evaluator = new LadderEvaluator(parseSuccessCheck(room.successCheck), { goalStartAt: 0, goalStartTick: 0, budgetMs: room.durationBudgetMs });
		assert.equal(evaluator.push({ at: 0, gameTime: 0, deathCounter: 0, health: 20, inventoryNbt }), null, room.name);
		assert.ok(evaluator.push({ at: 40000, gameTime: 800, deathCounter: 0, health: 20, inventoryNbt: '[{id:"minecraft:raw_iron",count:3}]' })?.pass, room.name);
		// A death before the iron: the run ends there (continueAfterDeath false) and the check never held.
		const dying = new LadderEvaluator(parseSuccessCheck(room.successCheck), { goalStartAt: 0, goalStartTick: 0, budgetMs: room.durationBudgetMs });
		dying.push({ at: 0, gameTime: 0, deathCounter: 0, health: 20, inventoryNbt });
		assert.equal(dying.push({ at: 20000, gameTime: 400, deathCounter: 1, health: 20, inventoryNbt }), null, room.name);
		// The iron after the window is no pass.
		const late = new LadderEvaluator(parseSuccessCheck(room.successCheck), { goalStartAt: 0, goalStartTick: 0, budgetMs: room.durationBudgetMs });
		late.push({ at: 0, gameTime: 0, deathCounter: 0, health: 20, inventoryNbt });
		assert.ok(!late.push({ at: room.durationBudgetMs + 1000, gameTime: (room.durationBudgetMs + 1000) / 50, deathCounter: 0, health: 20, inventoryNbt: '[{id:"minecraft:raw_iron",count:3}]' })?.pass, room.name);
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
		// The stand-in asks for exactly what the room's check counts. obtain refuses a timeoutMs under 60 s and the runner
		// re-asks after a danger stop only with 60 s of budget left; the stand-in plays the room's whole window.
		assert.equal(spot.budgetMs, room.durationBudgetMs, room.name);
		const [call] = spot.calls;
		assert.deepEqual([call.arguments.verb, call.arguments.target.item, call.arguments.target.count, call.arguments.target.timeoutMs], ['obtain', 'raw_iron', 3, 60_000], room.name);
		assert.equal(room.successCheck, 'all: inventory raw_iron >=3', room.name);
		assert.ok(spot.setup.includes(`tp Probe ${room.setup.position.join(' ')} -90 0`), room.name);
	}
});

test('the open zombies walk the tunnel; the fenced ones see the body from a gallery behind two fence rows and cannot reach it', () => {
	const [open, fenced] = rooms.map(r => summonAt(r.setup.afterStart));
	assert.equal(open.length, 3);
	assert.equal(fenced.length, 3);
	const inTunnel = ([x, y, z]) => x >= 291 && x <= 317 && y === 36 && z >= -305 && z <= -303;
	const inGallery = ([x, y, z]) => x >= 291 && x <= 317 && y === 36 && z >= -300 && z <= -298;
	for (const at of open) assert.ok(inTunnel(at) && !inGallery(at), String(at));
	for (const at of fenced) assert.ok(inGallery(at) && !inTunnel(at), String(at));
	// One zombie is on its way within seconds of the start: obtain alone holds 3 raw iron about 15 s after it starts.
	// Each step's delay counts from the step before (runAfterStart): zombies at 3, 20 and 40 s, inside the 120 s window.
	for (const room of rooms) assert.deepEqual(room.setup.afterStart.map(step => step.delayMs), [3000, 17000, 20000], room.name);
	// Both rooms have the same tunnel; only where the zombies appear differs.
	assert.deepEqual(rooms[0].setup.commands, rooms[1].setup.commands);
	const commands = rooms[1].setup.commands;
	const air = commands.indexOf('fill 291 36 -305 316 38 -299 minecraft:air');
	const fence = commands.indexOf('fill 291 36 -302 316 36 -301 minecraft:oak_fence');
	// Two one-high fence rows along the tunnel's whole length (one row leaves the bot inside a zombie's reach), the
	// space above them open so the zombie sees over, and the gallery as long as the tunnel, so nothing walks around.
	assert.ok(air >= 0 && fence > air, 'tunnel, fence space and gallery opened first, then the two fence rows at floor level');
	// No ore in the fence or gallery side: mining one cannot open a way through. Each sits in the north wall (z -306) or the
	// floor of the body's side (y 35, z -305..-303), 12 blocks or less from the start, where obtain sees it face-on.
	const ores = commands.filter(c => c.endsWith('minecraft:iron_ore')).map(c => c.split(' ').slice(1, 4).map(Number));
	assert.equal(ores.length, 4);
	for (const [x, y, z] of ores) {
		assert.ok(z === -306 || (y === 35 && z >= -305 && z <= -303), `${x} ${y} ${z}`);
		assert.ok(x - 292.5 <= 12, `${x} ${y} ${z}`);
	}
});
