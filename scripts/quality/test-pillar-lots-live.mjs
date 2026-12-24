#!/usr/bin/env node
// Pillars where nobody picked the place, each ordered once with build.pillarThrough on and once with it off:
//   test-pillar-lots-live.mjs OUT_DIR --jar MOD.jar --seeds a,b,c [--ground surface|gallery|both] [--lots 24] [--switch mineagen.build.pillarThrough]
// Runs as test-place-spots-live.mjs does: two servers make the same world side by side, both bodies get the same order. The seed
// draws the place, where in its block the body stands, the height and the tools in the bag. surface: the ground as generated, under
// trees or open sky. gallery: a small room dug at a drawn depth, so the pillar meets the rock, ore, gravel, water and lava that lie there.
// A lot is done when the body stands the asked number of blocks higher, read from the world. No model call is made.
import path from 'node:path';
import { pathToFileURL } from 'node:url';
import { judged, lookAbout, lotRandom, order, ready, round } from './test-place-spots-live.mjs';
import { unshownTickRate } from './watch-replay.mjs';

const AGENT = 'Placer', BLOCKS = 32, TOOLS = { iron: 'iron_pickaxe', stone: 'stone_pickaxe', none: null };
const USAGE = 'test-pillar-lots-live.mjs OUT_DIR --jar MOD.jar --seeds a,b with SLOT_PORT_BASE, ARENA_HEADLESS_SERVER_TEMPLATE and JAVA_HOME';

export function drawPillar(seed, ground, index) {
	const random = lotRandom(`${seed}/pillar/${ground}/${index}`), whole = (from, to) => from + Math.floor(random() * (to - from + 1)), roll = random();
	return { id: `${seed}/${ground}/${index}`, seed, ground, index, column: [index % 6 * 64 + whole(-20, 20), Math.floor(index / 6) * 64 + whole(-20, 20)],
		off: [random() * 0.9 - 0.45, random() * 0.9 - 0.45], yaw: Math.round(random() * 360 - 180), size: whole(2, 8), tool: roll < 0.6 ? 'iron' : roll < 0.85 ? 'stone' : 'none',
		depth: whole(-50, 45), half: whole(0, 1), high: whole(2, 4) };
}

/** Why a pillar ended, in one word for the count. */
export function pillarCause({ reasonCode, message }) {
	return /over the head/.test(message ?? '') ? 'OVER_HEAD' : /Could not pillar up/.test(message ?? '') ? 'STUCK' : reasonCode ?? 'none';
}

async function stand(s, lot) {
	const [x, z] = lot.column;
	await ready(s, lot.column);
	let y = lot.depth;
	if (lot.ground === 'gallery') {
		// Water and lava right at the room are closed off; what lies past its walls and roof stays as it is.
		for (const fluid of ['water', 'lava']) await s.command(`fill ${x - 2} ${y - 1} ${z - 2} ${x + 2} ${y + lot.high} ${z + 2} minecraft:stone replace minecraft:${fluid}`);
		await s.command(`fill ${x - 1} ${y - 1} ${z - 1} ${x + 1} ${y - 1} ${z + 1} minecraft:stone`);
		await s.command(`fill ${x - lot.half} ${y} ${z - lot.half} ${x + lot.half} ${y + lot.high - 1} ${z + lot.half} minecraft:air`);
	} else {
		const there = `execute positioned ${x} 0 ${z} positioned over motion_blocking_no_leaves`;
		for (const [cell, tag] of [['~ ~-1 ~', 'minecraft:water'], ['~ ~-1 ~', 'minecraft:lava'], ['~ ~ ~', '#minecraft:leaves'], ['~ ~1 ~', '#minecraft:leaves']]) if (await s.passes(`${there} if block ${cell} ${tag}`)) return { why: 'no dry open ground' };
		await s.command(`${there} run tp ${AGENT} ~ ~ ~ ${lot.yaw} 20`);
		y = (await s.vector('Pos'))?.[1];
		if (y === undefined) return { why: 'no body' };
	}
	// In a room one block wide the walls leave the body 0.2 to either side.
	const room = lot.ground === 'gallery' && !lot.half ? 0.19 / 0.45 : 1;
	await s.command(`tp ${AGENT} ${x + 0.5 + lot.off[0] * room} ${y} ${z + 0.5 + lot.off[1] * room} ${lot.yaw} 20`);
	await s.command(`give ${AGENT} minecraft:cobblestone ${BLOCKS}`);
	if (TOOLS[lot.tool]) await s.command(`give ${AGENT} minecraft:${TOOLS[lot.tool]}`);
	await s.idleSleep(600);
	await lookAbout(s, x, Math.floor(y + 0.01), z);
	return { at: await s.vector('Pos') };
}

async function play(sides, lot) {
	const stood = await Promise.all(sides.map(s => stand(s, lot))), row = { id: lot.id, ground: lot.ground, size: lot.size, tool: lot.tool, depth: lot.ground === 'gallery' ? lot.depth : null, valid: false };
	const why = stood.find(at => at.why)?.why;
	if (why) return { ...row, why };
	if (!stood.every(at => at.at) || Math.hypot(...stood[0].at.map((v, i) => v - stood[1].at[i])) > 0.3) return { ...row, why: 'the bodies stand differently' };
	const [off, on] = await Promise.all(sides.map(async (s, i) => {
		const { left, ...side } = await order(s, 'cobblestone', 'build', { structure: 'pillar', size: lot.size, itemId: 'minecraft:cobblestone', timeoutMs: 60_000 }, stood[i].at,
			async at => at !== null && at[1] - stood[i].at[1] > lot.size - 0.6);
		const rose = side.sank === null ? null : Math.round(-side.sank);
		// One block over the height may have closed an opening again; more than that is waste.
		return { ...side, cause: pillarCause(side), rose, used: BLOCKS - left - Math.max(0, rose ?? 0) };
	}));
	return judged(row, off, on);
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) await round(process.argv.slice(2),
	{ usage: USAGE, grounds: ['surface', 'gallery'], draw: drawPillar, play, property: 'mineagen.build.pillarThrough', lost: 'stood up off, not on', tickRate: unshownTickRate('no round of it was played at both rates') });
