import test from 'node:test';
import assert from 'node:assert/strict';
import { advanceTravel, contradictSightings, contradictSurface, createSearch, finishTravel, footings, observeSearch, recordLook, recordPlacement, recordSightings, restoreSearch, serializeSearch, startTravel, summarizeSearch } from '../src/search-coverage.mjs';

// What the bot remembers of where it has been and what it saw, kept beside a plain diary of the same made-up journey.
// The diary is a flat list of everything that happened; every answer is worked out from it afresh.
function dice(seed) {
	let state = seed >>> 0;
	const next = () => { state = (state + 0x6D2B79F5) >>> 0; let t = state; t = Math.imul(t ^ (t >>> 15), t | 1); t ^= t + Math.imul(t ^ (t >>> 7), t | 61); return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
	return { next, within: (low, high) => low + next() * (high - low), int: (low, high) => low + Math.floor(next() * (high - low + 1)), pick: (list) => list[Math.floor(next() * list.length)], chance: (part) => next() < part };
}
const long = (a, b) => Math.sqrt((a.x - b.x) ** 2 + (a.z - b.z) ** 2);
const square = (at) => `${Math.floor(at.x / 16)}/${Math.floor(at.z / 16)}`;
/** The eighth of the compass a place lies in, by which of the eight arrows points nearest to it. North is -Z, east is +X. */
const ARROWS = { N: [0, -1], NE: [1, -1], E: [1, 0], SE: [1, 1], S: [0, 1], SW: [-1, 1], W: [-1, 0], NW: [-1, -1] };
const compass = (from, to) => Object.entries(ARROWS).map(([name, [x, z]]) => [name, ((to.x - from.x) * x + (to.z - from.z) * z) / Math.hypot(x, z)]).sort((a, b) => b[1] - a[1]);
/** One step of a journey: not a part of eight, so no rounding decides where a breadcrumb falls. */
const STEP = 4.13;
const TOPS = ['minecraft:grass_block', 'minecraft:stone', 'minecraft:sand'], cell = (x, y, z) => `${x},${y},${z}`;

/** Hills of solid ground; some columns carry a plant or a roof. */
class Land {
	constructor(roll) { Object.assign(this, { bumps: Array.from({ length: 6 }, () => [roll.within(0.02, 0.06), roll.within(0.02, 0.06), roll.within(0, 6)]), known: new Map(), changed: new Map() }); }
	top(x, z) { return 70 + Math.round(this.bumps.reduce((h, [a, b, c]) => h + 1.6 * Math.sin(a * x + b * z + c), 0)); }
	at(x, y, z) {
		const now = this.changed.get(cell(x, y, z));
		if (now) return now;
		const top = this.top(x, z), kind = Math.abs(x * 7 + z * 13) % 11;
		if (y <= top) return TOPS[Math.abs(x + z) % 3];
		if (kind === 0 && y === top + 1) return 'minecraft:soul_torch';
		return kind === 1 && y === top + 2 ? 'minecraft:oak_planks' : 'minecraft:air';
	}
	/** The body looks at a cell and remembers it. */
	look(x, y, z, tick) { const blockId = this.at(x, y, z); this.known.set(cell(x, y, z), { blockId, tick, lastSeenTick: tick }); return blockId; }
}
function journey(seed, steps = 160) {
	const roll = dice(seed), land = new Land(roll), search = createSearch(), diary = [], blockAt = (x, y, z) => land.known.get(cell(x, y, z));
	let x = roll.within(-400, 400), z = roll.within(-400, 400), tick = 100, way = roll.within(0, 7), mark;
	for (let i = 0; i < steps; i++) {
		let jumped = false;
		if (i > 0) {
			tick += 20; way += roll.within(-0.5, 0.5);
			if (roll.chance(0.02)) { x += roll.int(200, 300) * roll.pick([-1, 1]); mark = tick; jumped = true; } else { x += Math.cos(way) * STEP; z += Math.sin(way) * STEP; }
		}
		const ground = land.top(Math.floor(x), Math.floor(z)) + 1, air = roll.chance(0.15), at = { x, y: ground + (air ? 0.6 : 0), z };
		const landmarks = [];
		for (let n = 0; n < 12; n++) {
			const bx = Math.floor(x + roll.within(-22, 22)), bz = Math.floor(z + roll.within(-22, 22)), up = roll.pick([0, 0, 0, 1, 2, -1]), by = land.top(bx, bz) + up, blockId = land.look(bx, by, bz, tick);
			for (const over of [1, 2]) if (roll.chance(0.8)) land.look(bx, by + over, bz, tick);
			if (blockId !== 'minecraft:air') landmarks.push({ blockId, x: bx, y: by, z: bz });
		}
		observeSearch(search, { player: { ...at, onGround: !air, ...(mark ? { teleportTick: mark } : {}) }, landmarks }, at, tick, blockAt);
		diary.push({ ...at, tick, ground: air ? null : ground, jumped, landmarks });
	}
	return { roll, land, search, diary, blockAt, at: { x: diary.at(-1).x, y: diary.at(-1).y, z: diary.at(-1).z }, tick };
}

test('blocks walked, climbed and gone down are those of the journey, and being moved by the game counts for nothing', () => {
	let jumps = 0;
	for (let seed = 1; seed <= 40; seed++) {
		const { search, diary, at } = journey(seed);
		let walked = 0, up = 0, down = 0, ground = null, crumbs = [];
		for (const [i, now] of diary.entries()) {
			if (now.jumped) { jumps++; ground = null; crumbs = []; } else if (i > 0) { walked += STEP; if (crumbs.length === 0 || walked - crumbs.at(-1).at > 8) crumbs.push({ ...now, at: walked }); }
			if (now.ground === null) continue;
			if (ground !== null) { up += Math.max(0, now.ground - ground); down += Math.max(0, ground - now.ground); }
			ground = now.ground;
		}
		const said = summarizeSearch(search, at), first = diary[0];
		assert.deepEqual([said.travelled, said.climbed, said.descended], [Math.round(walked), up, down], `journey ${seed}`);
		assert.deepEqual(said.start, { x: Math.round(first.x), y: Math.round(first.y), z: Math.round(first.z) });
		crumbs = crumbs.slice(-32);
		const far = crumbs.length > 1 ? walked - crumbs[0].at : 0;
		if (far > 32) {
			assert.equal(said.recent.walked, Math.round(far), `journey ${seed}: recent walk`);
			assert.equal(said.recent.net, Math.round(Math.hypot(at.x - crumbs[0].x, at.y - crumbs[0].y, at.z - crumbs[0].z)), `journey ${seed}: how far that got it`);
		} else assert.equal(said.recent, undefined);
	}
	assert.ok(jumps > 40, `${jumps} jumps`);
});
test('for each side of the compass it names the farthest square stood in and seen', () => {
	for (let seed = 1; seed <= 40; seed++) {
		const { search, diary, at } = journey(seed), stood = new Map(), seen = new Map();
		for (const now of diary) {
			if (now.ground !== null) stood.set(square(now), { x: Math.floor(now.x) + 0.5, z: Math.floor(now.z) + 0.5 });
			for (const mark of now.landmarks) seen.set(square(mark), { x: Math.floor(mark.x / 16) * 16 + 8, z: Math.floor(mark.z / 16) * 16 + 8 });
		}
		const said = summarizeSearch(search, at).headings;
		assert.ok(stood.size < 128 && seen.size < 256, 'a journey the memory can hold');
		for (const side of Object.keys(ARROWS)) {
			const far = (places) => [...places.values()].filter(place => long(place, at) >= 8 && compass(at, place)[0][0] === side).reduce((most, place) => Math.max(most, long(place, at)), 0);
			assert.deepEqual(said[side] ?? [0, 0], [Math.round(far(stood)), Math.round(far(seen))], `journey ${seed} ${side}`);
		}
	}
});
/** Places to stand that the diary knows: the highest bare top seen in each square at its latest sighting. */
function floors({ land, diary, search, blockAt }, seed) {
	const stood = new Map(), offered = footings(search, blockAt);
	for (const now of diary) if (now.ground !== null) stood.set(square(now), { x: Math.floor(now.x), y: now.ground, z: Math.floor(now.z), tick: now.tick });
	const walked = offered.filter(f => f.footing === 'stood');
	assert.deepEqual(walked.map(({ x, y, z, tick }) => cell(x, y, z) + '@' + tick).sort(), [...stood.values()].map(({ x, y, z, tick }) => cell(x, y, z) + '@' + tick).sort(), `journey ${seed}: places stood`);
	const tops = offered.filter(f => f.footing === 'seen_surface');
	for (const f of tops) {
		const under = land.known.get(cell(f.x, f.y - 1, f.z));
		assert.ok(TOPS.includes(under?.blockId) || under?.blockId === 'minecraft:oak_planks', `journey ${seed}: ${under?.blockId} is no floor`);
		for (const over of [0, 1]) { const above = land.known.get(cell(f.x, f.y + over, f.z)); assert.ok(!above || above.blockId === 'minecraft:air', `journey ${seed}: ${above?.blockId} stands on the floor offered`); }
		assert.ok(f.tick <= under.tick && diary.some(now => now.tick === f.tick && now.landmarks.some(m => m.x === f.x && m.y === f.y - 1 && m.z === f.z)), `journey ${seed}: not seen at ${f.tick}`);
		assert.equal(f.visited, stood.has(square(f)));
		if (f.visited) assert.ok(Math.abs(stood.get(square(f)).y - f.y) >= 4, 'a floor beside one it stood on says nothing new');
	}
	return tops;
}
test('every floor it offers was seen, is bare to stand on, and stays offered until something covers or changes it', () => {
	let tops = 0, dropped = 0;
	for (let seed = 1; seed <= 40; seed++) {
		const trip = journey(seed), { search, land, roll, blockAt, tick } = trip, offered = floors(trip, seed);
		tops += offered.length;
		// Squares never stood in, with a bare top seen from well above it, have a floor to offer.
		const known = new Set(offered.map(square)), stood = new Set([...search.trail.values()].map(square));
		const last = trip.diary.at(-1), clear = last.landmarks.filter(m => TOPS.includes(m.blockId) && m.y + 1 < last.y + 1.3 && long(m, last) > 2.1 && !stood.has(square(m))
			&& last.landmarks.every(o => square(o) !== square(m) || o === m) && [1, 2].every(up => (blockAt(m.x, m.y + up, m.z)?.blockId ?? 'minecraft:air') === 'minecraft:air'));
		for (const m of clear) assert.ok(known.has(square(m)), `journey ${seed}: the bare top at ${m.x},${m.z} is not offered`);
		for (const f of offered) {
			const how = roll.int(0, 3), y = f.y - 1 + (how === 3 ? roll.int(1, 2) : how), blockId = how === 3 ? 'minecraft:air' : 'minecraft:cobblestone';
			land.changed.set(cell(f.x, y, f.z), blockId); land.look(f.x, y, f.z, tick + 1);
			contradictSurface(search, cell(f.x, y, f.z), blockId);
			const still = [...search.seen.values()].some(e => e.surface?.x === f.x && e.surface.y === f.y - 1 && e.surface.z === f.z);
			assert.equal(still, how === 3, `journey ${seed}: ${blockId} at ${y - f.y + 1} over the floor`);
			dropped += !still;
		}
	}
	assert.ok(tops > 200 && dropped > 100, `${tops} floors, ${dropped} covered`);
});
test('what it remembers is the same after a restart, and one spoiled row costs only itself', () => {
	for (let seed = 1; seed <= 20; seed++) {
		const { search, at, blockAt, tick } = journey(seed);
		recordLook(search, { x: at.x, y: at.y + 1.6, z: at.z, yaw: 90, pitch: 0, range: 40, tick });
		recordSightings(search, { structures: [{ structure: 'minecraft:village', x: 5, y: 70, z: 5 }], poi: [{ blockId: 'minecraft:nether_portal', x: 90, y: 70, z: 5 }], veins: [{ blockId: 'minecraft:iron_ore', visible: 3, x: 1, y: 20, z: 1 }] }, tick);
		recordPlacement(search, { x: 1, y: 2, z: 3, blockId: 'minecraft:torch' });
		search.withdrawn.set('4,5,6', tick);
		const saved = JSON.parse(JSON.stringify(serializeSearch(search)));
		const tell = (s) => JSON.stringify([summarizeSearch(s, at, { tick }), footings(s, blockAt), [...s.sightings], [...s.placed], [...s.withdrawn], s.looks, s.tick, [...s.surfaceCells.keys()].sort()]).replace(/"recent":\{[^}]*\},/, '');
		assert.equal(tell(restoreSearch(saved)), tell(search), `journey ${seed}`);
		const good = tell(search), row = { x: 1, y: 2, z: 3, tick: 4 };
		const spoiled = [null, 7, 'x', [], [1, row], ['0,0', null], ['0,0', { ...row, tick: 'now' }]];
		saved.trail.unshift(...spoiled, ['0,0', { ...row, y: null }]);
		saved.seen.unshift(...spoiled);
		saved.sightings.unshift(...spoiled, ['a', row], ['b', { ...row, what: 'x', x: null }], ['c', { ...row, what: 'x', tick: null }]);
		saved.withdrawn.unshift(null, 7, ['here', 5], ['1,2,3', 'now'], [null, 5]);
		saved.placed.unshift(null, 7, { x: 1.5, y: 2, z: 3, blockId: 'minecraft:torch' }, { x: 1, y: 2, z: 9 }, { x: 1, y: 2, z: 9, blockId: 'x'.repeat(300) });
		saved.looks.unshift(null, 7, { ...row }, { ...row, yaw: 1, pitch: 1 }, { ...row, yaw: 1, pitch: 1, range: 9, tick: 'now' }, { x: 1, yaw: 1, pitch: 1, range: 9, tick: 4 });
		assert.equal(tell(restoreSearch(saved)), good, `journey ${seed} with spoiled rows`);
		// A square whose floor is spoiled stays a seen square with no floor.
		const at0 = saved.seen.findIndex(entry => entry?.[1]?.surface);
		for (const harm of [{ blockId: 5 }, { tick: null }, { y: 'low' }]) {
			const copy = structuredClone(saved); Object.assign(copy.seen[at0][1].surface, harm);
			const back = restoreSearch(copy), entry = back.seen.get(copy.seen[at0][0]);
			assert.deepEqual(entry, { tick: saved.seen[at0][1].tick });
		}
	}
});
test('places seen are named nearest first with their side of the compass, and never those the bot built', () => {
	const roll = dice(5);
	let own = 0, more = 0;
	for (let round = 0; round < 300; round++) {
		const search = createSearch(), at = { x: roll.within(-300, 300), y: 64, z: roll.within(-300, 300) }, truth = [], limit = roll.int(1, 8);
		const spots = [];
		while (spots.length < roll.int(0, 9)) { const spot = { x: roll.int(-600, 600), y: roll.int(40, 90), z: roll.int(-600, 600) }; if (spots.every(s => long(s, spot) > 60)) spots.push(spot); }
		for (const spot of spots) {
			const kind = roll.int(0, 5), size = roll.int(4, 9);
			if (kind === 0) { recordSightings(search, { structures: [{ structure: 'minecraft:village', ...spot }] }, 5); truth.push({ what: 'minecraft:village', ...spot }); }
			if (kind === 1) { recordSightings(search, { poi: [{ blockId: 'minecraft:nether_portal', ...spot }] }, 5); truth.push({ what: 'minecraft:nether_portal', ...spot }); }
			if (kind === 2) { recordSightings(search, { blocks: [{ blockId: 'minecraft:spawner', ...spot }] }, 5); truth.push({ what: 'minecraft:spawner', ...spot }); }
			if (kind === 3) recordSightings(search, { poi: [{ blockId: 'minecraft:red_bed', ...spot }], veins: [{ blockId: 'minecraft:iron_ore', visible: 2, ...spot }], caves: [{ air: 90, ...spot }] }, 5);
			if (kind >= 4) {
				// A little house of its own planks and torches, or the same house built by somebody else.
				const mine = kind === 5;
				for (let i = 0; i < size; i++) if (mine) recordPlacement(search, { x: spot.x + i, y: spot.y, z: spot.z, blockId: i === 1 ? 'minecraft:torch' : 'minecraft:oak_planks' });
				recordSightings(search, { built: [{ blocks: ['minecraft:oak_planks', 'minecraft:torch'], size, ...spot }] }, 5);
				if (mine) own++; else if (size >= 6) truth.push({ what: 'built:minecraft:oak_planks+minecraft:torch', ...spot, size });
			}
		}
		const said = summarizeSearch(search, at, { sightingLimit: limit });
		truth.sort((a, b) => long(a, at) - long(b, at));
		assert.equal(said.sightings.length, Math.min(limit, truth.length));
		assert.equal(said.moreSightings, truth.length > limit ? truth.length - limit : undefined);
		more += truth.length > limit;
		for (const [i, row] of said.sightings.entries()) {
			const { distance, heading, ...place } = row;
			assert.equal(distance, Math.round(long(truth[i], at)));
			const real = truth.find(t => t.x === row.x && t.z === row.z);
			assert.deepEqual(place, real);
			const [first, second] = compass(at, real);
			if (first[1] - second[1] > 0.01 * distance) assert.equal(heading, first[0]);
		}
	}
	assert.ok(own > 50 && more > 20, `${own} own houses, ${more} long lists`);
});
test('an ore dug out is forgotten and an old row about it does not bring it back; one seen there again does', () => {
	const kinds = [['veins', 'minecraft:deepslate_iron_ore', { visible: 2 }], ['blocks', 'minecraft:lava', { count: 4 }], ['blocks', 'minecraft:spawner', {}], ['poi', 'minecraft:nether_portal', {}], ['poi', 'minecraft:bell', {}]];
	for (const [section, blockId, extra] of kinds) {
		const search = createSearch(), spot = { x: 10, y: 20, z: -30 }, row = { [section]: [{ blockId, ...extra, ...spot }] }, now = { blockId, tick: 10, lastSeenTick: 10 }, blockAt = (x, y, z) => x === 10 && y === 20 && z === -30 ? now : undefined;
		const holds = () => [...search.sightings.values()].some(s => s.what === blockId);
		recordSightings(search, row, 10, blockAt); contradictSightings(search, blockAt);
		assert.equal(holds(), true, `${blockId} stays while it is there`);
		Object.assign(now, { blockId: 'minecraft:air', tick: 20, lastSeenTick: 20 });
		contradictSightings(search, blockAt);
		assert.equal(holds(), false, `${blockId} dug out`);
		recordSightings(search, row, 25, blockAt);
		assert.equal(holds(), false, `${blockId}: an old row`);
		Object.assign(now, { blockId, tick: 20, lastSeenTick: 20 });
		recordSightings(search, row, 26, blockAt);
		assert.equal(holds(), false, `${blockId}: seen no later than it was found gone`);
		Object.assign(now, { tick: 30, lastSeenTick: 30 });
		recordSightings(search, row, 30, blockAt);
		assert.equal(holds(), true, `${blockId}: there again`);
		assert.equal(search.withdrawn.size, 0);
	}
	// Seen before it was remembered: older knowledge says nothing against it.
	const search = createSearch();
	recordSightings(search, { veins: [{ blockId: 'minecraft:iron_ore', visible: 1, x: 1, y: 2, z: 3 }] }, 10);
	contradictSightings(search, () => ({ blockId: 'minecraft:air', tick: 9 }));
	assert.equal(search.sightings.size, 1);
});
test('the look round that counts for a side is the newest, widest one near enough that faced it', () => {
	const roll = dice(9);
	let sides = 0;
	for (let round = 0; round < 400; round++) {
		const search = createSearch(), at = { x: roll.within(-50, 50), y: 64, z: roll.within(-50, 50) }, looks = [];
		for (let i = 0; i < roll.int(1, 7); i++) {
			// Each from a square of its own, so none stands in for another.
			const look = { x: Math.round(at.x) + i * 17 - 34, y: 66 + roll.pick([0, 0, 20]), z: Math.round(at.z) + roll.int(-12, 12), yaw: roll.int(-180, 180), pitch: roll.int(-60, 60), range: roll.int(10, 90), tick: roll.int(1, 3) * 20 };
			looks.push(look); recordLook(search, look);
		}
		const said = summarizeSearch(search, at, { tick: 200 }).headings;
		for (const [side, [x, z]] of Object.entries(ARROWS)) {
			let near = false;
			const facing = looks.filter(look => {
				const away = Math.hypot(look.x - at.x, look.y - at.y - 1.62, look.z - at.z), yaw = look.yaw / 180 * Math.PI, level = Math.cos(look.pitch / 180 * Math.PI), dot = (-Math.sin(yaw) * x + Math.cos(yaw) * z) / Math.hypot(x, z) * level;
				if (Math.abs(dot - 0.25) < 1e-6) near = true;
				return away <= 32 && dot >= 0.25;
			}).sort((a, b) => b.tick - a.tick || b.range - a.range);
			if (near) continue;
			sides += facing.length > 1;
			assert.deepEqual(said[side]?.slice(2) ?? [], facing.length ? [facing[0].range, (200 - facing[0].tick) / 20] : [], `round ${round} ${side}`);
		}
	}
	assert.ok(sides > 300, `${sides} sides with a choice`);
	// A second look from the same square the same way takes the place of the first; one well turned away does not.
	for (const [turned, count] of [[0, 1], [20, 1], [21, 2], [340, 1], [339, 2]]) {
		const search = createSearch();
		for (const [yaw, tick] of [[-170, 1], [-170 + turned, 2]]) recordLook(search, { x: 5, y: 66, z: 5, yaw, pitch: 0, range: 20, tick });
		assert.equal(search.looks.length, count, `turned ${turned}`);
		assert.equal(search.looks.at(-1).tick, 2);
	}
});
test('one move reports how far its feet went up or down and the ground between, also when the game sends its end twice', () => {
	const roll = dice(11);
	let twice = 0, airborne = 0;
	for (let round = 0; round < 1500; round++) {
		const search = createSearch(), steps = [];
		let y = 64, x = 0;
		for (let i = 0; i < roll.int(2, 9); i++) { x += 1; if (roll.chance(0.6)) y += roll.pick([-3, -2, -1, 1]); const up = roll.chance(0.25); steps.push({ x, y: y + (up ? 0.5 : 0), z: 0, ground: up ? null : y, tick: 10 * (i + 1) }); }
		const tell = (s) => ({ player: { x: s.x, y: s.y, z: s.z, onGround: s.ground !== null } });
		observeSearch(search, tell(steps[0]), steps[0], steps[0].tick);
		const travel = startTravel(search), last = steps.at(-1), way = roll.int(0, 2);
		for (const s of steps.slice(1, way === 1 ? -1 : undefined)) advanceTravel(travel, observeSearch(search, tell(s), s, s.tick));
		// The end of the move comes as a last look, as its own report, or as both.
		const terminal = way === 0 ? null : { position: { x: last.x, y: last.y, z: last.z }, tick: last.tick, observation: { onGround: last.ground !== null } };
		twice += way === 2; airborne += last.ground === null;
		const said = finishTravel(travel, search, terminal);
		let up = 0, down = 0, ground = steps[0].ground;
		for (const s of steps.slice(1)) if (s.ground !== null) { if (ground !== null) { up += Math.max(0, s.ground - ground); down += Math.max(0, ground - s.ground); } ground = s.ground; }
		const floors = steps.map(s => s.ground).filter(g => g !== null);
		assert.deepEqual(said, { feetDy: Math.round((last.y - steps[0].y) * 10) / 10, ...(down && { descendedAtLeast: down }), ...(up && { climbedAtLeast: up }), ...(floors.length && { lowestGroundY: Math.min(...floors) }),
			...(steps[0].ground === null && { startOnGround: false }), ...(last.ground === null && { endOnGround: false }) }, `round ${round}, way ${way}: ${JSON.stringify(steps)}`);
	}
	assert.ok(twice > 300 && airborne > 200);
	assert.equal(finishTravel(null, createSearch()), null);
	assert.equal(startTravel(createSearch()), null);
});
