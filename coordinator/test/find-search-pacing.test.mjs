// The search over land, played in made-up country cut up by lakes: a walk the ground cut short must not be walked again.
import assert from 'node:assert/strict';
import test from 'node:test';

import { ExplorationOccupancy } from '../src/explore-frontier.mjs';
import { searchFor } from './helpers/checked-body.mjs';

const CELL = 4;
const flat = (a, b) => Math.hypot(a.x - b.x, a.z - b.z);

function dice(seed) {
	let state = seed >>> 0;
	const next = () => {
		state = (state + 0x6D2B79F5) >>> 0;
		let t = Math.imul(state ^ (state >>> 15), state | 1);
		t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
		return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
	};
	return (low, high) => low + next() * (high - low);
}

/** Long lakes thrown over a square of 1000 blocks; the ground under the bot's feet at the start is dry. */
function country(seed, lakes) {
	const roll = dice(seed);
	const water = Array.from({ length: lakes }, () => ({ x: roll(-500, 500), z: roll(-500, 500), long: roll(15, 90), wide: roll(8, 30), turn: roll(0, Math.PI) }));
	const asked = new Map();
	const wet = ({ x, z }) => Math.hypot(x, z) > 12 && water.some((lake) => {
		const dx = x - lake.x, dz = z - lake.z;
		const along = dx * Math.cos(lake.turn) + dz * Math.sin(lake.turn), across = dz * Math.cos(lake.turn) - dx * Math.sin(lake.turn);
		return (along / lake.long) ** 2 + (across / lake.wide) ** 2 < 1;
	});
	return (spot) => {
		const key = `${spot.x},${spot.z}`;
		if (!asked.has(key)) asked.set(key, wet(spot));
		return asked.get(key);
	};
}

/** Where a walk really gets: the nearest dry cell to the goal that can be reached on foot, or straight over water when it may build. */
function walk(from, goal, reach, wet, build) {
	const middle = ([i, j]) => ({ x: i * CELL + CELL / 2, z: j * CELL + CELL / 2 });
	const start = [Math.floor(from.x / CELL), Math.floor(from.z / CELL)];
	const queue = [start], known = new Set([String(start)]);
	let best = from, left = flat(from, goal);
	for (const cell of queue) {
		const here = middle(cell);
		if (flat(here, goal) < left) { best = here; left = flat(here, goal); }
		if (left <= 3) break;
		for (const [i, j] of [[1, 0], [-1, 0], [0, 1], [0, -1]]) {
			const next = [cell[0] + i, cell[1] + j], spot = middle(next);
			if (known.has(String(next)) || flat(spot, from) > reach || (!build && wet(spot))) continue;
			known.add(String(next));
			queue.push(next);
		}
	}
	return { to: best, arrived: left <= 3 };
}

async function search(seed, lakes) {
	const wet = country(seed, lakes), occupancy = new ExplorationOccupancy(), walks = [];
	const player = { x: 0.5, y: 70, z: 0.5, yaw: 0, health: 20, onGround: true, skyOpen: true };
	let clock = 0;
	const seen = () => ({ player: { ...player }, observedAtEpochMs: clock, inventory: { items: [] }, entities: [], blocks: [], landmarks: [],
		world: { dimension: 'minecraft:overworld', worldId: 'made-up', gameTime: Math.round(clock / 50), biome: 'minecraft:plains' } });
	occupancy.ingest('bot', seen());
	const result = await searchFor({ structure: 'village' }, {
		now: () => clock, progress: () => {}, observe: async () => seen(), known: () => null, places: async () => [],
		frontier: () => ({ coverage: occupancy.coverage('bot', seen()) }),
		look: async () => { clock += 2500; return { state: 'SUCCEEDED', survey: {}, samples: [], ground: [] }; },
		act: async (type, args) => {
			assert.equal(type, 'travel_to');
			assert.ok(Number.isFinite(args.yaw), 'every walk of this search goes by heading');
			const from = { x: player.x, z: player.z }, turn = args.yaw * Math.PI / 180;
			const { to, arrived } = walk(from, { x: from.x - Math.sin(turn) * args.distance, z: from.z + Math.cos(turn) * args.distance }, args.distance * 1.6, wet, args.build);
			clock += 1500 + flat(from, to) / 4.3 * 1000;
			player.x = to.x;
			player.z = to.z;
			occupancy.ingest('bot', seen());
			walks.push({ from, to, yaw: args.yaw, build: args.build, arrived });
			return arrived ? { state: 'SUCCEEDED', reasonCode: 'ARRIVED' } : { state: 'FAILED', reasonCode: 'NO_ROUTE', message: 'no way on foot' };
		},
	}, { within: 512 });
	const repeats = walks.filter((row, index) => walks.slice(0, index).some((old) =>
		!old.arrived && old.yaw === row.yaw && old.build === row.build && flat(old.from, row.from) < 6));
	return { result, walks, repeats };
}

test('a search over land cut up by lakes never sets out again on a walk the water already cut short', async () => {
	const count = { walks: 0, short: 0, half: 0, back: 0, built: 0, repeats: 0 };
	for (const lakes of [150, 220]) {
		for (let world = 1; world <= 10; world += 1) {
			const { walks, repeats } = await search(world * 101, lakes);
			count.repeats += repeats.length;
			count.walks += walks.length;
			count.short += walks.filter((row) => !row.arrived).length;
			count.half += walks.filter((row) => !row.arrived && flat(row.from, row.to) >= 40).length;
			count.back += walks.filter((row, index) => walks.slice(0, index).some((old) => !old.arrived && flat(old.from, row.from) < 6 && old.yaw !== row.yaw)).length;
			count.built += walks.filter((row) => row.build).length;
		}
	}
	assert.equal(count.repeats, 0, JSON.stringify(count));
	// The worlds must hold what the check is about: walks cut short late, returns to a spot already tried, and building as the last way.
	assert.ok(count.half > 40 && count.back > 40 && count.built > 0, JSON.stringify(count));
});

test('open country is searched on foot without a single walk cut short', async () => {
	const { result, walks } = await search(7, 0);
	assert.equal(result.reasonCode, 'FIND_BUDGET');
	assert.ok(walks.length > 10 && walks.every((row) => row.arrived && !row.build));
});
