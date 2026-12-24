import test from 'node:test';
import assert from 'node:assert/strict';
import { STAIRS_IN, addLine, eyeLine, eyeSpots, knownSpot, nextThrowAt, spotsLine, throwTells } from '../src/eye-lines.mjs';
import { eyePickupLine } from '../src/eye-pickup.mjs';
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
	const world = eyeWorld({ corner: { x: 700, z: 300 } }), { result } = await searchOn(world);
	assert.equal(result.reasonCode, 'FIND_SEEN', result.message);
}));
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
