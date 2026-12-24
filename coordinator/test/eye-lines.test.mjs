import test from 'node:test';
import assert from 'node:assert/strict';
import { STAIRS_IN, addLine, eyeLine, eyeSpots, knownSpot, nextThrowAt, spotsLine, throwTells } from '../src/eye-lines.mjs';
import { eyePickupLine } from '../src/eye-pickup.mjs';
import { checkedSearchBody } from './helpers/checked-body.mjs';
import { eyeWorld, searchOn } from './helpers/eye-world.mjs';

const tenth = v => Math.round(v * 10) / 10;
const line = (at, corner, id, vertical = 'rose') => eyeLine({ from: { x: tenth(at.x), y: 70, z: tenth(at.z) }, yaw: tenth(Math.atan2(-(corner.x - at.x), corner.z - at.z) * 180 / Math.PI), vertical, flightId: id });
const withSwitch = async (value, run) => {
	const saved = process.env.MINEAGEN_FIND_EYE_SPOT;
	if (value === undefined) delete process.env.MINEAGEN_FIND_EYE_SPOT; else process.env.MINEAGEN_FIND_EYE_SPOT = value;
	try { return await run(); } finally { if (saved === undefined) delete process.env.MINEAGEN_FIND_EYE_SPOT; else process.env.MINEAGEN_FIND_EYE_SPOT = saved; }
};
// Chunk corners in the first ring (1,280 to 2,816 blocks from the middle).
const CORNERS = [{ x: 1408, z: 464 }, { x: -864, z: -1472 }, { x: 256, z: 2544 }, { x: 1056, z: -1184 }, { x: -1600, z: 1200 }];

test('one heading leaves many corners, a second from aside leaves one, and the true one is always among them', () => {
	for (const corner of CORNERS) {
		const first = line({ x: 12.3, z: -7.8 }, corner, 1), one = eyeSpots([first]);
		assert.ok(one.length > 6 && one.some(s => s.x === corner.x && s.z === corner.z), JSON.stringify(corner));
		const at = nextThrowAt({ x: 12.3, z: -7.8 }, one);
		assert.equal(throwTells({ x: 12.3, z: -7.8 }, one), false, 'the same place says nothing new');
		assert.equal(throwTells(at, one), true, JSON.stringify([corner, at]));
		const two = eyeSpots([first, line(at, corner, 2)]);
		assert.ok(two.length < one.length / 3 && two.some(s => s.x === corner.x && s.z === corner.z));
	}
});
test('two eyes thrown along one straight line leave the corners as they were', () => {
	const corner = CORNERS[0], d = Math.hypot(corner.x, corner.z), at = { x: corner.x / d * 200, z: corner.z / d * 200 };
	const one = eyeSpots([line({ x: 0, z: 0 }, corner, 1)]);
	assert.ok(eyeSpots([line({ x: 0, z: 0 }, corner, 1), line(at, corner, 2)]).length > one.length / 3);
});
test('an older eye that flew to another stronghold is left out, and a corner dug in vain too', () => {
	const [a, b] = CORNERS, lines = [line({ x: 0, z: 0 }, a, 1), line({ x: -300, z: 40 }, b, 2), line({ x: -300, z: -260 }, b, 3)];
	const spots = eyeSpots(lines);
	assert.ok(spots.some(s => s.x === b.x && s.z === b.z));
	assert.ok(!eyeSpots(lines, [b]).some(s => s.x === b.x && s.z === b.z));
	assert.deepEqual(eyeSpots([]), []);
	assert.equal(eyeLine({ from: { x: 0, z: 0 }, yaw: null }), null);
});
test('the same eye is one line, and at most eight are kept', () => {
	const lines = [];
	addLine(lines, line({ x: 0, z: 0 }, CORNERS[0], 5)); addLine(lines, line({ x: 0, z: 0 }, CORNERS[0], 5));
	assert.equal(lines.length, 1);
	for (let i = 0; i < 12; i++) addLine(lines, line({ x: i * 40, z: 0 }, CORNERS[0], 10 + i));
	assert.equal(lines.length, 8);
});
test('a sinking eye names the corner it came down on, and the words give the staircase', () => {
	const spots = [{ x: 1408, z: 464 }, { x: 1424, z: 464 }];
	assert.equal(knownSpot(spots), null);
	assert.deepEqual(knownSpot(spots, { vertical: 'sank', to: { x: 1409, z: 463 } }), spots[0]);
	assert.match(spotsLine([spots[0]]), new RegExp(`${1408 + STAIRS_IN},${464 + STAIRS_IN}`));
	assert.match(spotsLine(spots), /fit 2 spots/);
	assert.equal(spotsLine([]), null);
	assert.equal(eyePickupLine({ outcome: 'picked_up', seconds: 3, eyesHeld: 12 }).includes('undefined'), false);
});
test('find.eyeSpot on: the search digs once, at the staircase, on at most four eyes thrown', async () => {
	for (const corner of CORNERS) await withSwitch('on', async () => {
		const world = eyeWorld({ corner }), { result } = await searchOn(world);
		assert.equal(result.reasonCode, 'FIND_SEEN', result.message);
		assert.ok(world.throwsAt.length <= 4, `${world.throwsAt.length} throws`);
		assert.equal(world.digsAt.length, 1);
		assert.ok(Math.hypot(world.digsAt[0].x - corner.x - 4, world.digsAt[0].z - corner.z - 4) <= 4);
	});
});
test('find.eyeSpot on: the eyes the AI threw itself count, so a place already known needs no throw', async () => withSwitch('on', async () => {
	const corner = CORNERS[0], world = eyeWorld({ corner });
	for (const at of [{ x: 0, z: 0 }, { x: 60, z: 250 }, { x: 900, z: 60 }]) { Object.assign(world.o.player, at); world.throwEye(); }
	assert.equal(eyeSpots(world.o.perception.events.map(eyeLine)).length, 1);
	const { result } = await searchOn(world);
	assert.equal(result.reasonCode, 'FIND_SEEN', result.message);
	assert.equal(world.throwsAt.length, 3, 'no throw of its own');
	assert.match(result.message, /no further throw needed/);
}));
test('find.eyeSpot on: with no way to the one side the next eye is thrown on the other', async () => withSwitch('on', async () => {
	const corner = CORNERS[0], first = eyeSpots([line({ x: 0, z: 0 }, corner, 1)]), aside = nextThrowAt({ x: 0, z: 0 }, first);
	const world = eyeWorld({ corner, keep: () => false, blocked: (x, z) => Math.hypot(x - aside.x, z - aside.z) < 40 }), { result } = await searchOn(world);
	assert.equal(result.reasonCode, 'FIND_SEEN', result.message);
	assert.equal(world.digsAt.length, 1);
}));
test('find.eyeSpot on: a stronghold off the usual corners is still found the old way', async () => withSwitch('on', async () => {
	for (const corner of [{ x: 700, z: 300 }, { x: -412.6, z: 505.2 }, { x: 90.4, z: -880.3 }]) {
		const world = eyeWorld({ corner, stride: 300 }), { result } = await searchOn(world, 8);
		assert.equal(result.reasonCode, 'FIND_SEEN', result.message);
	}
}));
test('find.eyeSpot on: over water, under roofs and past the first circle it still gets there', async () => withSwitch('on', async () => {
	const sea = (x, z) => Math.sin(x / 130) + Math.sin(z / 150) > 0 ? 'minecraft:ocean' : 'minecraft:plains', caves = (x, z) => Math.sin(x / 40) + Math.sin(z / 40) > 1.2;
	for (const corner of CORNERS) for (const land of [{ biome: sea }, { biome: () => 'minecraft:ocean' }, { roof: caves }]) {
		const world = eyeWorld({ corner, stride: 300, ...land }), { result, used } = await searchOn(world, 6);
		assert.equal(result.reasonCode, 'FIND_SEEN', `${JSON.stringify(corner)} ${result.message}`);
		assert.ok(used <= 6 && world.calls.length < 300, `${world.calls.length} calls`);
	}
}));
test('find.eyeSpot on: a place the AI walked past, outside the first circle, is walked back to', async () => withSwitch('on', async () => {
	const world = eyeWorld({ corner: CORNERS[0], start: { x: 900, z: 300 } });
	world.o.player.health = 6; await searchOn(world, 1); world.o.player.health = 20;
	for (const at of [{ x: 1560, z: 560 }, { x: 1500, z: 700 }]) { Object.assign(world.o.player, at); world.throwEye(); }
	const { result } = await searchOn(world, 1);
	assert.equal(result.reasonCode, 'FIND_SEEN', result.message);
	assert.equal(world.throwsAt.length, 2);
}));
test('find.eyeSpot on: back to life elsewhere in the middle of the dig, it walks to the staircase again and strikes nothing out', async () => withSwitch('on', async () => {
	const world = eyeWorld({ corner: CORNERS[0], floor: 0 }), act = checkedSearchBody(world.body).act;
	world.body.act = async (type, ...rest) => { const result = await act(type, ...rest); if (type === 'dig_to' && world.o.player.y < 50) world.o.player.health = 6; return result; };
	await searchOn(world, 1);
	assert.equal(world.body.eyeSearchState.phase, 'dig');
	world.body.act = act; Object.assign(world.o.player, { x: 0, y: 70, z: 0, health: 20 });
	const { result } = await searchOn(world, 3);
	assert.equal(result.reasonCode, 'FIND_SEEN', result.message);
	assert.deepEqual(world.body.eyeSearchState.rejected, []);
}));
test('find.eyeSpot on: nothing under the known place strikes it out, and no neighbour is called known for that', async () => withSwitch('on', async () => {
	const world = eyeWorld({ corner: CORNERS[0], floor: -100 });
	let result = null;
	for (let i = 0; i < 8 && result?.reasonCode !== 'FIND_NOT_FOUND'; i++) ({ result } = await searchOn(world, 1));
	assert.equal(result.reasonCode, 'FIND_NOT_FOUND', result.message);
	assert.deepEqual(world.body.eyeSearchState.rejected, [CORNERS[0]]);
	assert.doesNotMatch(result.message, /no further throw/);
}));
test('find.eyeSpot on: a wall round the staircase is dug at from outside it, a wall far off ends the find and in time the walk', async () => withSwitch('on', async () => {
	const corner = CORNERS[0], stairs = { x: corner.x + STAIRS_IN, z: corner.z + STAIRS_IN };
	for (const [beside, digs] of [[11, true], [11.6, false]]) {
		const near = eyeWorld({ corner });
		for (const at of [{ x: 0, z: 0 }, { x: 60, z: 250 }, { x: 900, z: 60 }]) { Object.assign(near.o.player, at); near.throwEye(); }
		Object.assign(near.o.player, { x: stairs.x - beside, z: stairs.z - beside });
		const act = near.body.act; near.body.act = async (type, ...rest) => { const walk = type === 'travel_to'; if (walk) near.calls.push({ type }); return walk ? { state: 'FAILED', reasonCode: 'NO_PATH' } : act(type, ...rest); };
		await searchOn(near, 2);
		assert.equal(near.calls.some(c => c.type === 'dig_to'), digs);
		assert.ok(near.calls.length < 40, `${near.calls.length} calls`);
	}
	const far = eyeWorld({ corner, blocked: (x, z) => Math.hypot(x - stairs.x, z - stairs.z) < 3 }), { used } = await searchOn(far, 8);
	assert.ok(used <= 8 && far.calls.length < 400, `${far.calls.length} calls`);
}));
test('find.eyeSpot on: no walk aside for an eye the portal needs', async () => withSwitch('on', async () => {
	const corner = CORNERS[0], world = eyeWorld({ corner, eyes: 12, keep: () => false }), { result } = await searchOn(world, 2), d = Math.hypot(corner.x, corner.z);
	assert.match(result.message, /Eye reserve reached/);
	const p = world.o.player;
	assert.ok(Math.abs(p.x * corner.z - p.z * corner.x) / d < 3, 'it went straight on toward the stronghold');
}));
test('find.eyeSpot switched off in the middle of a walk: the old way goes on', async () => {
	const world = eyeWorld({ corner: CORNERS[0] }), act = world.body.act;
	await withSwitch('on', async () => {
		world.body.act = async (type, ...rest) => { const result = await act(type, ...rest); if (world.body.eyeSearchState.spotWalk) world.o.player.health = 6; return result; };
		await searchOn(world, 1);
		assert.ok(world.body.eyeSearchState.spotWalk);
	});
	world.body.act = act; world.o.player.health = 20;
	await withSwitch('off', async () => { const { result } = await searchOn(world, 1); assert.doesNotMatch(result.message, /spots/); assert.equal(world.body.eyeSearchState.spotWalk, false); });
});
test('find.eyeSpot off: nothing is kept, told or changed', async () => {
	const runs = [];
	for (const value of [undefined, 'off', 'nonsense']) await withSwitch(value, async () => {
		const world = eyeWorld({ corner: CORNERS[0] }), { result } = await searchOn(world);
		assert.equal('lines' in world.body.eyeSearchState || 'spotWalk' in world.body.eyeSearchState || 'spotReach' in world.body.eyeSearchState, false);
		assert.doesNotMatch(result.message, /spots|no further throw/);
		runs.push(JSON.stringify([world.calls, result]));
	});
	assert.equal(new Set(runs).size, 1);
});
