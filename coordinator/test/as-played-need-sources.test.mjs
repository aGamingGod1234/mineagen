import test from 'node:test';
import assert from 'node:assert/strict';
import { knownLine, needOptions, obsidianOptions, pearlOptions, pearlSourceInView } from '../src/need-sources.mjs';

// The lines that tell the AI where to get things, on made-up maps: every place a line names is looked up on the map again,
// and its count, distance, direction and order worked out from there.
function dice(seed) {
	let state = seed >>> 0;
	const next = () => { state = (state + 0x6D2B79F5) >>> 0; let t = state; t = Math.imul(t ^ (t >>> 15), t | 1); t ^= t + Math.imul(t ^ (t >>> 7), t | 61); return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
	return { next, int: (low, high) => low + Math.floor(next() * (high - low + 1)), pick: (list) => list[Math.floor(next() * list.length)] };
}
const some = (roll, most, make) => Array.from({ length: roll.int(0, most) }, make);
const wide = (a, b) => Math.sqrt((a.x - b.x) ** 2 + (a.z - b.z) ** 2);
const apart = (a, b) => Math.sqrt((a.x - b.x) ** 2 + (a.y - b.y) ** 2 + (a.z - b.z) ** 2);
/** The compass word for a way: north is -z, east is +x. */
function compass(from, to) {
	const words = ['north', 'northeast', 'east', 'southeast', 'south', 'southwest', 'west', 'northwest'], short = ['N', 'NE', 'E', 'SE', 'S', 'SW', 'W', 'NW'];
	const turn = (Math.atan2(to.x - from.x, from.z - to.z) * 180 / Math.PI + 360) % 360, i = Math.round(turn / 45) % 8;
	return [words[i], short[i]];
}
const somewhere = (roll, from, far, up = 12) => ({ x: Math.round(from.x) + roll.int(-far, far), y: Math.round(from.y) + roll.int(-up, up), z: Math.round(from.z) + roll.int(-far, far) });
const standing = (roll, y) => ({ x: roll.int(-3000, 3000) + 0.5, y, z: roll.int(-3000, 3000) + 0.5 });
const PLACE = /(\d+)m(?: ([a-zA-Z]+))?(?: dy([+-]\d+))?/;
/** The way a line gives to a place is the way on the map. */
function rightWay(text, from, to, why) {
	const [, metres, word, rise] = PLACE.exec(text);
	assert.equal(Number(metres), Math.round(wide(from, to)), why);
	if (Number(metres) > 0) assert.ok(compass(from, to).includes(word), `${why}: ${word}, the map says ${compass(from, to)[0]}`);
	const up = Math.round(to.y - from.y);
	assert.equal(rise === undefined ? 0 : Number(rise), Math.abs(up) >= 4 ? up : 0, why);
}

test('pearls: gold, piglins, forests, bastions and endermen are counted and placed as they are on the map', () => {
	const met = { night: 0, day: 0, piglin: 0, bastion: 0, forest: 0, stale: 0, nuggets: 0 };
	for (let seed = 1; seed <= 600; seed++) {
		const roll = dice(seed), position = standing(roll, roll.int(40, 90)), nether = roll.next() < 0.6, tick = 100_000, why = `map ${seed}`;
		const bag = { gold_ingot: roll.int(0, 20), gold_nugget: roll.pick([0, 0, 8, 9, 17, 40]), gold_block: roll.pick([0, 0, 1, 3]), ender_pearl: roll.int(0, 5), ender_eye: roll.int(0, 3) };
		const items = Object.entries(bag).filter(([, n]) => n > 0).map(([id, count]) => ({ itemId: `minecraft:${id}`, count }));
		const entities = some(roll, 7, () => ({ type: roll.pick(['minecraft:piglin', 'minecraft:piglin', 'minecraft:piglin', 'minecraft:enderman', 'minecraft:zombie']), distance: roll.int(2, 90), baby: roll.next() < 0.2, targetingAgent: roll.next() < 0.2, alive: roll.next() > 0.15 }));
		const seen = (what, kind, most, far) => some(roll, most, () => ({ kind, what, ...somewhere(roll, position, far), tick: tick - roll.int(0, 12_000) }));
		const bastions = seen('bastion remnant', 'structure', 2, 400), forests = seen('minecraft:warped_forest', 'biome', 2, 300), endermen = seen('minecraft:enderman', 'mob', 2, 120);
		// Other things of the same names' kinds must not be taken for them.
		const others = [...seen('nether fortress', 'structure', 1, 60), ...seen('minecraft:crimson_forest', 'biome', 1, 60), ...seen('minecraft:blaze', 'mob', 1, 60)];
		const dayTime = roll.int(0, 90_000);
		const observation = { world: { dimension: nether ? 'minecraft:the_nether' : 'minecraft:overworld', dayTime, biome: 'minecraft:plains' }, inventory: { items }, entities };
		const text = pearlOptions({ observation, position, items, known: { tick, sightings: [...others, ...bastions, ...forests, ...endermen], blocks: [] }, needed: 12 });

		const gold = bag.gold_ingot + Math.trunc(bag.gold_nugget / 9) + 9 * bag.gold_block, have = bag.ender_pearl + bag.ender_eye;
		assert.match(text, new RegExp(`^ender_pearl: ${12 - have} more needed`), why);
		assert.match(text, new RegExp(` ${gold} gold`), why);
		const living = entities.filter((e) => e.alive), calm = living.filter((e) => e.type.endsWith(':piglin') && !e.baby && !e.targetingAgent && e.distance <= 48).length;
		assert.equal(Number(/with the (\d+) calm piglin/.exec(text)?.[1] ?? 0), gold > 0 ? calm : 0, `${why}: ${text}`);
		assert.equal(pearlSourceInView(observation), living.some((e) => e.type.endsWith(':enderman')) || gold > 0 && calm > 0, why);
		if (gold > 0) {
			// Each ingot gives pearls 10 times in 469, two to four of them.
			let none = 1;
			for (let i = 0; i < gold; i++) none *= 459 / 469;
			assert.match(text, new RegExp(`~${(gold * 30 / 469).toFixed(1).replace('.', '\\.')} pearls expected, ${Math.round(100 * none)}% chance of none`), why);
		} else assert.match(text, /10 gold gives none 81% of the time/, why);
		const closest = (rows) => rows.reduce((best, row) => best === null || wide(row, position) < wide(best, position) ? row : best, null);
		const bastion = /bastion (\d+m[^@]*)@(-?\d+),(-?\d+),(-?\d+)/.exec(text);
		assert.equal(bastion === null, bastions.length === 0, `${why}: ${text}`);
		if (bastion) {
			const place = { x: +bastion[2], y: +bastion[3], z: +bastion[4] };
			assert.ok(bastions.some((b) => apart(b, place) === 0) && wide(place, position) === wide(closest(bastions), position), `${why}: the nearest bastion`);
			rightWay(bastion[1], position, place, why); met.bastion++;
		}
		assert.equal(/bastion not seen yet/.test(text), nether && bastions.length === 0 && (forests.length > 0 || living.some((e) => e.type.endsWith(':enderman')) || endermen.some((e) => tick - e.tick <= 6000)), `${why}: ${text}`);
		const forest = /warped forest (\d+m[^(]*)\(/.exec(text);
		assert.equal(forest === null, forests.length === 0, why);
		if (forest) { rightWay(forest[1], position, closest(forests), why); met.forest++; }
		const inView = living.filter((e) => e.type.endsWith(':enderman')).length, last = closest(endermen.filter((e) => tick - e.tick <= 6000));
		if (inView) assert.match(text, new RegExp(`\\b${inView} enderm[ae]n in view`), why);
		else assert.equal(/enderman seen/.test(text), last !== null, `${why}: only one seen in the last five minutes`);
		if (!inView && last) rightWay(/enderman seen (.*?)@/.exec(text)[1], position, last, why);
		met.stale += !inView && endermen.length > 0 && last === null;
		const hour = dayTime % 24_000, dark = hour >= 13_000 && hour < 23_000;
		assert.equal(/night now/.test(text), !nether && dark, `${why}: ${dayTime}`);
		if (!nether && !dark) {
			let wait = 0;
			while ((hour + wait) % 24_000 !== 13_000) wait++;
			const minutes = wait / 1200;
			assert.match(text, new RegExp(`endermen spawn at night \\(in ~${minutes < 1 ? '<1' : Math.round(minutes)} min\\)`), why);
			met.day++;
		}
		met.night += !nether && dark; met.piglin += calm > 0; met.nuggets += bag.gold_nugget >= 9;
	}
	for (const [kind, n] of Object.entries(met)) assert.ok(n >= 40, `only ${n} maps with ${kind}`);
});

const AT = / @(-?\d+),(-?\d+),(-?\d+)/;
const named = (text) => { const m = AT.exec(text); return m && { x: +m[1], y: +m[2], z: +m[3] }; };
const lavaBlock = (at, still) => ({ blockId: 'minecraft:lava', ...at, blockState: `{"level":"${still ? 0 : 3}"}` });

test('obsidian: lava beside a ruined portal, pools farther off and obsidian lying about are counted from the map, cheapest first', () => {
	const met = { still: 0, flowing: 0, beside: 0, justOut: 0, obsidian: 0, own: 0 };
	for (let seed = 1; seed <= 500; seed++) {
		const roll = dice(seed), position = standing(roll, roll.int(-10, 75)), why = `map ${seed}`, sightings = [], blocks = [], placed = [];
		const portal = roll.next() < 0.7 ? { kind: 'structure', what: 'ruined portal', ...somewhere(roll, position, 150, 20) } : null;
		if (portal) {
			sightings.push(portal);
			for (let n = roll.int(0, 6); n > 0; n--) blocks.push(lavaBlock(somewhere(roll, portal, 26, 18), roll.next() < 0.7));
		}
		const near = (p, across, up) => portal !== null && wide(p, portal) <= across && Math.abs(p.y - portal.y) <= up;
		const pools = some(roll, 3, () => ({ kind: 'lava', what: 'minecraft:lava', ...somewhere(roll, position, 220, 30) })).filter((p) => !near(p, 60, 60));
		for (const pool of pools) {
			sightings.push(pool);
			const still = roll.next() < 0.6;
			for (let n = roll.pick([0, 3, 11, 14]); n > 0; n--) blocks.push(lavaBlock(somewhere(roll, pool, 5, 3), still));
		}
		const one = pools.every((p) => pools.every((q) => p === q || wide(p, q) > 30));
		const pick = roll.next() < 0.5, stones = some(roll, 6, () => ({ blockId: 'minecraft:obsidian', ...somewhere(roll, position, 40, 6) }));
		blocks.push(...stones);
		for (const s of stones) if (roll.next() < 0.3) placed.push({ x: s.x, y: s.y, z: s.z });
		const text = obsidianOptions({ position, known: { sightings, blocks }, placed, items: pick ? [{ itemId: 'minecraft:diamond_pickaxe', count: 1 }] : [], needed: 10, cap: 20_000 });
		const options = text.slice(text.indexOf('cheapest first: ') + 16).split('; ').filter((o) => /^(ruined portal|lava \d|obsidian x\d+ .*~|dig to|lava-floor|cave|unseen)/.test(o));
		const prices = options.map((o) => /~(<1|\d+)/.exec(o)[1]).map((n) => n === '<1' ? 0 : Number(n));
		assert.deepEqual(prices, [...prices].sort((a, b) => a - b), `${why}: ${text}`);

		if (portal) {
			const line = options.find((o) => o.startsWith('ruined portal')), beside = blocks.filter((b) => /lava/.test(b.blockId) && near(b, 24, 16)), still = beside.filter((b) => /"0"/.test(b.blockState));
			rightWay(line.slice(0, line.indexOf('~')), position, portal, why);
			assert.match(line, new RegExp(`\\b${still.length} lava sources? beside`), `${why}: ${line}`);
			met.beside += still.length > 0; met.justOut += blocks.some((b) => /lava/.test(b.blockId) && near(b, 32, 24) && !near(b, 24, 16));
		}
		for (const pool of one ? pools : []) {
			const line = options.find((o) => o.startsWith('lava ') && o.includes(` y${pool.y} `) && Number(PLACE.exec(o)[1]) === Math.round(wide(pool, position)) && compass(position, pool).includes(PLACE.exec(o)[2]));
			assert.ok(line, `${why}: no line for the pool ${JSON.stringify(pool)} in ${text}`);
			rightWay(line.slice(0, line.indexOf(' y')), position, pool, why);
			const own = blocks.filter((b) => /lava/.test(b.blockId) && wide(b, pool) <= 8 && Math.abs(b.y - pool.y) <= 8), still = own.filter((b) => /"0"/.test(b.blockState)).length;
			assert.equal(/(\d+) still sources seen/.exec(text.slice(text.indexOf(line)).split('; ')[1])?.[1] ?? null, still >= 10 ? String(still) : null, `${why}: ${text}`);
			met.still += still >= 10; met.flowing += still === 0 && own.length > 0;
			// On the level it is a plain walk.
			if (Math.abs(pool.y - position.y) < 1 && wide(pool, position) > 260) assert.match(line, new RegExp(`walk ${Math.round(wide(pool, position) / 258)}`), why);
		}
		// Cells can be drawn twice: each row counts, as a remembered block would.
		const free = stones.filter((s) => !near(s, 16, 16) && !placed.some((p) => apart(p, s) === 0));
		const told = [...text.matchAll(/obsidian x(\d+) /g)].reduce((sum, m) => sum + Number(m[1]), 0);
		assert.equal(told, free.length, `${why}: ${text}`);
		assert.equal(/mining needs a diamond pick/.test(text), free.length > 0 && !pick, why);
		met.obsidian += free.length > 0; met.own += placed.length > 0;
	}
	for (const [kind, n] of Object.entries(met)) assert.ok(n >= 40, `only ${n} maps with ${kind}`);
});

test('remembered ore, caves and villages: every row is on the map, nearest first, and near ones are told once', () => {
	const met = { bunched: 0, village: 0, ownBed: 0, both: 0, ready: 0 };
	for (let seed = 1; seed <= 500; seed++) {
		const roll = dice(seed), position = standing(roll, roll.int(10, 70)), why = `map ${seed}`;
		const veins = some(roll, 3, () => ({ kind: 'vein', what: roll.pick(['minecraft:iron_ore', 'minecraft:deepslate_iron_ore']), visible: roll.int(1, 6), ...somewhere(roll, position, 70, 20) }));
		const caves = some(roll, 4, () => ({ kind: 'cave', what: 'cave', ...somewhere(roll, position, 60, 20) }));
		for (const c of [...caves]) if (roll.next() < 0.5) caves.push({ ...c, ...somewhere(roll, c, 7, 5) });
		const ore = (at) => ({ blockId: 'minecraft:iron_ore', ...at });
		// Single blocks: some beside a vein already told, some by themselves.
		const blocks = [...veins.filter((v) => v.what === 'minecraft:iron_ore').map((v) => ore(somewhere(roll, v, 9, 6))), ...some(roll, 2, () => ore(somewhere(roll, position, 70, 20)))];
		const line = knownLine({ known: { sightings: [...veins, ...caves], blocks }, position, cap: 20_000 }) ?? '';
		const rows = (label) => (new RegExp(`${label}: ([^;]*)`).exec(line)?.[1] ?? '').split(', ').filter(Boolean);
		const lone = blocks.filter((b) => !veins.some((v) => v.what === b.blockId && apart(v, b) <= 8));
		const ores = rows('ores'), openings = rows('caves');
		const oneCube = (a, b) => ['x', 'y', 'z'].every((k) => Math.floor(a[k] / 8) === Math.floor(b[k] / 8));
		// Blocks of one eight-block cube are one row; the first block of a cube speaks for it.
		const cubes = blocks.filter((b, i) => !blocks.slice(0, i).some((a) => oneCube(a, b)));
		const spoken = cubes.filter((b) => lone.includes(b));
		assert.equal(ores.length, veins.length + spoken.length, `${why}: ${line}`);
		for (const row of ores) {
			const at = named(row), vein = veins.find((v) => apart(v, at) === 0 && row.includes(`x${v.visible} seen`));
			rightWay(row, position, at, why);
			if (vein) continue;
			const cube = blocks.filter((b) => oneCube(b, at)).length;
			assert.equal(Number(/_ore x(\d+)/.exec(row)?.[1] ?? 1), cube, `${why}: ${row}`);
		}
		const far = (list) => list.map((row) => apart(named(row), position));
		assert.deepEqual(far(ores), far(ores).toSorted((a, b) => a - b), `${why}: ${line}`);
		assert.deepEqual(far(openings), far(openings).toSorted((a, b) => a - b), `${why}: ${line}`);
		for (const row of openings) rightWay(row, position, named(row), why);
		const told = openings.map(named);
		assert.ok(told.every((a, i) => told.slice(0, i).every((b) => apart(a, b) >= 8)), `${why}: two rows for one cave: ${line}`);
		assert.ok(caves.every((c) => told.some((t) => apart(t, c) < 8)), `${why}: a cave is missing: ${line}`);
		met.bunched += told.length < caves.length; met.both += lone.length < blocks.length;

		// A village is two kinds of village things, or a bell, in one stretch of land; the bot's own bed is no village.
		const corner = { x: Math.floor(roll.int(-20, 20)) * 64, z: Math.floor(roll.int(-20, 20)) * 64 }, inside = (block) => ({ kind: 'poi', what: block, x: corner.x + roll.int(1, 62), y: 64, z: corner.z + roll.int(1, 62) });
		const bed = inside('minecraft:white_bed'), others = some(roll, 2, () => inside(roll.pick(['minecraft:bell', 'minecraft:lectern', 'minecraft:red_bed'])));
		const mine = roll.next() < 0.5, step = roll.pick([[1, 0], [-1, 0], [0, 1], [0, -1]]);
		const own = mine ? [{ blockId: 'minecraft:white_bed', x: bed.x + step[0], y: 64, z: bed.z + step[1] }] : [];
		const left = [...(mine ? [] : [bed]), ...others].filter((p) => !own.some((o) => p.what.endsWith('_bed') && Math.abs(o.x - p.x) + Math.abs(o.z - p.z) <= 1));
		const bell = left.find((p) => p.what.endsWith('bell')), kinds = new Set(left.map((p) => p.what.replace(/\w+_bed/, 'bed')));
		const here = knownLine({ known: { sightings: [bed, ...others], blocks: [] }, position, placed: own, cap: 20_000 }) ?? '';
		assert.equal(/village/.test(here), bell !== undefined || kinds.size >= 2, `${why}: ${here}`);
		if (bell) rightWay(here, position, bell, why);
		met.village += bell !== undefined || kinds.size >= 2; met.ownBed += mine;

		// The next step offered is to the nearest ore the pickaxe takes, or a cave close enough to walk into.
		const options = needOptions({ resources: ['iron'], position, known: { sightings: [...veins, ...caves], blocks: [] }, items: [{ itemId: 'minecraft:stone_pickaxe', count: 1 }], cap: 20_000 });
		const ready = /ready: (.*?); ways/.exec(options)?.[1] ?? '', goal = veins.toSorted((a, b) => apart(a, position) - apart(b, position))[0];
		assert.equal(/do_step mine/.test(ready), goal !== undefined, `${why}: ${options}`);
		if (goal) {
			assert.equal(apart(named(/do_step mine( @\S+)/.exec(ready)[1]), goal), 0, why);
			assert.equal(/travel_to @/.test(ready), apart(goal, position) > 4, `${why}: ${ready}`);
			met.ready++;
		}
		const cave = /travel_to cave( @\S+)/.exec(ready);
		if (cave) assert.ok(apart(named(cave[1]), position) <= 48, `${why}: ${ready}`);
		else if (goal === undefined) assert.ok(caves.every((c) => apart(c, position) > 40), `${why}: ${options}`);
	}
	for (const [kind, n] of Object.entries(met)) assert.ok(n >= 40, `only ${n} maps with ${kind}`);
});
