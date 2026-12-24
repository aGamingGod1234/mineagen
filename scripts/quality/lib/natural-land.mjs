// Places in a natural world drawn by a seeded dice, and a body made fresh between two plays; s comes from watch-replay.mjs
// boot(), the bodies from live-bodies.mjs join().
import { respawnBody } from '../room-body-link.mjs';

const sleep = ms => new Promise(done => setTimeout(done, ms));

/** A small seeded generator (mulberry32), so a play is the same play every time. */
export const dice = (seed) => { let a = seed >>> 0; return () => { a = (a + 0x6D2B79F5) >>> 0; let t = a; t = Math.imul(t ^ (t >>> 15), t | 1); t ^= t + Math.imul(t ^ (t >>> 7), t | 61); return ((t ^ (t >>> 14)) >>> 0) / 4294967296; }; };

/** The dice of one play in one world. */
export const playDice = (seed, play) => dice(Number(BigInt.asIntN(32, BigInt(seed))) ^ Math.imul(play + 1, 0x9E3779B1));

/** Sets the body on the ground at x,z; false, and the body stays, where that is water, lava, ice, powder snow or a tree. */
export async function placeOnLand(s, body, x, z) {
	await s.command(`forceload add ${x} ${z}`);
	for (let wait = 0; wait < 1200 && !/time is/i.test(await s.command(`execute if loaded ${x} 0 ${z} run time query gametime`)); wait++) await sleep(50);
	const at = async (over, cell, block) => /passed/i.test(String(await s.command(`execute positioned ${x} 0 ${z} positioned over ${over} if block ${cell} ${block}`)));
	const top = (block) => at('motion_blocking', '~ ~-1 ~', block);
	// The highest block that is no leaf may be a trunk inside its crown: a body set down there hangs in the tree, where nobody starts a walk.
	const wet = await top('minecraft:water') || await top('minecraft:lava') || await top('#minecraft:ice') || await top('minecraft:powder_snow')
		|| await at('motion_blocking_no_leaves', '~ ~-1 ~', '#minecraft:logs') || await at('motion_blocking_no_leaves', '~ ~ ~', '#minecraft:leaves') || await at('motion_blocking_no_leaves', '~ ~1 ~', '#minecraft:leaves');
	if (!wet) await s.command(`execute in minecraft:overworld positioned ${x} 0 ${z} positioned over motion_blocking_no_leaves run tp ${body.name} ~0.5 ~ ~0.5`);
	await s.command(`forceload remove ${x} ${z}`);
	return !wet;
}

/** Alive, healthy, fed and with an empty bag. */
export async function fresh(s, body) {
	if (!(await body.health() > 0)) await respawnBody({ command: s.command, health: body.health, sleep, send: (...args) => s.bridge.send(...args) }, body.record, body.name);
	for (const text of [`clear ${body.name}`, `effect clear ${body.name}`, `effect give ${body.name} minecraft:instant_health 1 20 true`, `effect give ${body.name} minecraft:saturation 2 20 true`]) await s.command(text);
}
