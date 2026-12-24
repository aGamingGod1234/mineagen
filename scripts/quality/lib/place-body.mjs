// Puts a body on the ground for a live check, in the middle of one block column.
//
// Vanilla already centres a whole-number `positioned X 0 Z` on its block (X.5, Z.5), so the old `tp ~0.5 ~ ~0.5` after it
// landed the body on the corner of four columns at the height of only one of them. A taller neighbour then held its head:
// a counted trade game lost its body that way ("suffocated in a wall") before its first step, and three villages with it.
// In the middle of a column a body (0.6 wide) touches no other one.
import { checkStart, readStart } from './start-check.mjs';

/** The command that stands NAME on the surface of the column holding x, z. Leaves do not count as surface. */
export function surfaceTp(name, x, z, { dimension = 'minecraft:overworld' } = {}) {
	return `execute in ${dimension} positioned ${Math.floor(x) + 0.5} 0 ${Math.floor(z) + 0.5} positioned over motion_blocking_no_leaves run tp ${name} ~ ~ ~`;
}

// What the land itself is made of. A roof, a farm, a wall, water and a tree top are none of these.
const LAND = ['#minecraft:dirt', '#minecraft:sand', '#minecraft:base_stone_overworld', '#minecraft:terracotta', 'minecraft:grass_block', 'minecraft:podzol', 'minecraft:mycelium',
	'minecraft:coarse_dirt', 'minecraft:gravel', 'minecraft:clay', 'minecraft:snow_block', 'minecraft:sandstone', 'minecraft:red_sandstone', 'minecraft:dirt_path'];
const RINGS = [0, 4, 8, 12, 16], ROUND = [[1, 0], [0, 1], [-1, 0], [0, -1], [1, 1], [-1, 1], [-1, -1], [1, -1]];

/** Every column tried, nearest ring first: the wanted one, then eight round it at 4, 8, 12 and 16 blocks. */
export function* columnsRound(x, z) {
	const cx = Math.floor(x), cz = Math.floor(z);
	for (const ring of RINGS) for (const [dx, dz] of ring === 0 ? [[0, 0]] : ROUND) yield [cx + dx * ring, cz + dz * ring];
}

/** The nearest of those columns whose surface is open land, or null. `command` sends one server command and gives its reply. */
export async function openLand(command, x, z, { dimension = 'minecraft:overworld' } = {}) {
	for (const [cx, cz] of columnsRound(x, z)) for (const land of LAND) {
		const reply = await command(`execute in ${dimension} positioned ${cx + 0.5} 0 ${cz + 0.5} positioned over motion_blocking_no_leaves if block ~ ~-1 ~ ${land}`);
		if (/test passed/i.test(String(reply))) return [cx, cz];
	}
	return null;
}

const START = { footing: { notIn: ['leaves', 'fluid'], solidBelow: true }, health: { min: 20 } };

/**
 * Stands NAME on open land at or near x, z, heals it, lets `settle` pass and checks the start: on the ground, nothing in
 * its feet or head cell, not hurt. Throws when no such place is there, so a bad start is never counted as the bot's.
 */
export async function placeBody(command, name, x, z, { dimension = 'minecraft:overworld', settle = async () => {} } = {}) {
	const spot = await openLand(command, x, z, { dimension });
	if (spot === null) throw new Error(`no open land within 16 blocks of ${x}, ${z}`);
	await command(surfaceTp(name, ...spot, { dimension }));
	await command(`effect give ${name} minecraft:instant_health 1 20 true`);
	await command(`effect give ${name} minecraft:saturation 2 20 true`);
	await settle();
	const start = await readStart(command, name, START);
	const { ok, failures } = checkStart(START, start);
	if (!ok) throw new Error(`bad start at ${spot}: ${failures.map((failure) => failure.reason).join('; ')}`);
	return { spot, start };
}
