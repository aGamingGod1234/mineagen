#!/usr/bin/env node
// Shelters where nobody picked the place, each ordered once with build.shelterHere on and once with it off:
//   test-shelter-lots-live.mjs OUT_DIR --jar MOD.jar --seeds a,b,c [--ground natural|platform|both] [--lots 24] [--switch mineagen.build.shelterHere]
// Runs as test-place-spots-live.mjs does: two servers make the same world side by side, both bodies get the same build_shelter. The
// seed draws the place, where in its block the body stands, the opening, and the asked cell: half the time the one the body is in,
// else one a step beside, above or below it. natural: the ground as generated. platform: a floor high in the air with holes in it.
// A lot is done when solid blocks stand on every side of the body, over it and under its feet, with only the window open, within
// three blocks of the asked cell, read from the world. No model call is made.
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { drawLot, judged, lotRandom, order, round, stand } from './test-place-spots-live.mjs';
import { unshownTickRate } from './watch-replay.mjs';

const BLOCKS = 32, PLAN = 9, NEAR = 3, WAYS = { north: [0, -1], south: [0, 1], west: [-1, 0], east: [1, 0] };
const USAGE = 'test-shelter-lots-live.mjs OUT_DIR --jar MOD.jar --seeds a,b with SLOT_PORT_BASE, ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME';

export function drawShelter(seed, ground, index) {
	const lot = drawLot(`${seed}/shelter`, ground, index), random = lotRandom(`${lot.id}/ask`), whole = (from, to) => from + Math.floor(random() * (to - from + 1));
	return { ...lot, seed, item: 'cobblestone', count: BLOCKS, off: [random() * 0.9 - 0.45, random() * 0.9 - 0.45], opening: Object.keys(WAYS)[whole(0, 3)],
		ask: random() < 0.5 ? [0, 0, 0] : [whole(-1, 1), whole(-1, 1), whole(-1, 1)] };
}

/** The cells that must be solid round a body in `cell`, and the window that must be open. */
export function shell([x, y, z], opening) {
	const solid = [[x, y - 1, z], [x, y + 2, z]];
	for (const [way, [dx, dz]] of Object.entries(WAYS)) for (const high of way === opening ? [0] : [0, 1]) solid.push([x + dx, y + high, z + dz]);
	return { solid, open: [x + WAYS[opening][0], y + 1, z + WAYS[opening][1]] };
}

async function stands(s, at, asked, opening) {
	if (!at) return false;
	const cell = [Math.floor(at[0]), Math.floor(at[1] + 0.2), Math.floor(at[2])], { solid, open } = shell(cell, opening);
	if (Math.hypot(...cell.map((v, i) => v - asked[i])) > NEAR) return false;
	const tests = solid.map(c => `unless block ${c.join(' ')} #minecraft:replaceable unless block ${c.join(' ')} #minecraft:flowers`);
	return s.passes(`execute ${tests.join(' ')} if block ${open.join(' ')} #minecraft:replaceable`);
}

async function play(sides, lot) {
	const stood = await Promise.all(sides.map(s => stand(s, lot))), row = { id: lot.id, ground: lot.ground, ask: lot.ask, opening: lot.opening, off: null, on: null, valid: false };
	const why = stood.find(at => at.why)?.why;
	if (why) return { ...row, why };
	if (stood[0].feet !== stood[1].feet || !stood.every(at => at.at) || Math.hypot(...stood[0].at.map((v, i) => v - stood[1].at[i])) > 0.3) return { ...row, why: 'the bodies stand differently' };
	const [x, y, z] = [Math.floor(stood[0].at[0]) + lot.ask[0], stood[0].feet + lot.ask[1], Math.floor(stood[0].at[2]) + lot.ask[2]];
	const [off, on] = await Promise.all(sides.map(async (s, i) => {
		const { left, ...side } = await order(s, lot.item, 'build_shelter', { x, y, z, opening: lot.opening, itemId: `minecraft:${lot.item}`, roof: true, timeoutMs: 45_000 }, stood[i].at,
			at => stands(s, at, [x, y, z], lot.opening));
		// Blocks past the plan's own nine: floor laid out under a wall, or waste.
		return { ...side, used: BLOCKS - left - PLAN };
	}));
	return judged({ ...row, asked: [x, y, z] }, off, on);
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) await round(process.argv.slice(2),
	{ usage: USAGE, grounds: ['natural', 'platform'], draw: drawShelter, play, property: 'mineagen.build.shelterHere', lost: 'closed off, not on', tickRate: unshownTickRate('no round of it was played at both rates') });
