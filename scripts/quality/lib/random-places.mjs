// The draw behind test-random-places-live.mjs: walk and dig orders recorded in full games, each given again somewhere new.
// A pool row is one recorded order: { game, id, type, args, start: { at, dim, sky, water, hp, food, day, mobs, bag, sel }, state, code, ms }.
// Everything here is a pure function of the batch name and the pool, so a batch can be drawn again exactly, and a batch
// under another name shares no world with it.
import { createHash } from 'node:crypto';

/** A repeatable random number generator (sfc32) seeded by text. */
export function randomFrom(text) {
	const digest = createHash('sha256').update(String(text)).digest();
	let [a, b, c, d] = [0, 4, 8, 12].map(offset => digest.readUInt32LE(offset));
	return () => {
		const t = (a + b | 0) + d | 0;
		d = d + 1 | 0; a = b ^ b >>> 9; b = c + (c << 3) | 0; c = c << 21 | c >>> 11; c = c + t | 0;
		return (t >>> 0) / 4294967296;
	};
}

const OVERWORLD = 'minecraft:overworld';
/** Below this a covered start is underground; above it, it is under trees or a roof and starts on the surface. */
export const UNDERGROUND_BELOW = 60;
/** Of the recorded covered starts below y 62, 2,285 of 3,072 were within 4 blocks of where the bot had dug before. */
export const OWN_TUNNEL_SHARE = 0.74;

/**
 * An order that can be given in a new world. Left out: one into another dimension (it needs that game's own portal) and a
 * walk back over the bot's own trail (retrace), as a body put down somewhere new has no trail.
 */
export const playable = row => Boolean(!row.args?.retrace && row.state && row.start?.at && row.start.dim && (row.type === 'travel_to' || row.type === 'dig_to')
	&& (row.args.dimension === undefined || row.args.dimension === row.start.dim) && row.start.dim !== 'minecraft:the_end' && (row.start.hp ?? 20) > 0);

export function startKind(start, random) {
	if (start.dim !== OVERWORLD) return 'cave';
	if (start.sky === false && start.at[1] < UNDERGROUND_BELOW) return random() < OWN_TUNNEL_SHARE ? 'tunnel' : 'cave';
	return start.water && start.at[1] >= UNDERGROUND_BELOW ? 'water' : 'surface';
}

/** Draws worlds of `perWorld` places each. Orders are drawn evenly from the pool, so the batch copies the games' own mix. */
export function drawPlaces({ pool, batch, places, perWorld = 8 }) {
	const rows = pool.filter(playable);
	if (!rows.length) throw new Error('the pool holds no playable order');
	const worlds = [];
	for (let n = 0; n < places; n++) {
		const w = Math.floor(n / perWorld), random = randomFrom(`${batch}/place/${n}`);
		worlds[w] ??= { world: `w${String(w).padStart(3, '0')}`, seed: String(Math.floor(randomFrom(`${batch}/world/${w}`)() * 2 ** 47)), places: [] };
		const row = rows[Math.floor(random() * rows.length)];
		// Places of one world lie on a grid 1,500 blocks apart, so none sees another's ground.
		const slot = n % perWorld;
		const center = [Math.round((slot % 4 - 1.5) * 1500 + (random() - 0.5) * 600), Math.round((Math.floor(slot / 4) - 0.5) * 1500 + (random() - 0.5) * 600)];
		worlds[w].places.push({ id: `${batch}-${String(n).padStart(4, '0')}`, center, turn: Math.floor(random() * 4), stairs: Math.floor(random() * 4), kind: startKind(row.start, random), from: row });
	}
	return worlds;
}

/** An x/z offset turned by `turn` quarter turns, the way a yaw turns: south to west to north to east. */
export function turned([dx, dz], turn) {
	for (let i = 0; i < turn % 4; i++) [dx, dz] = [-dz, dx];
	return [dx, dz];
}
const HEADINGS = ['south', 'west', 'north', 'east'];
export const turnedHeading = (heading, turn) => HEADINGS.includes(heading) ? HEADINGS[(HEADINGS.indexOf(heading) + turn) % 4] : heading;
export const turnedYaw = (yaw, turn) => ((yaw + 90 * turn + 180) % 360 + 360) % 360 - 180;

/** Where the recorded order aimed, from its start, turned for this place. dx/dz or dy is null when it named none. */
export function aim(place) {
	const { args, start } = place.from, at = start.at;
	const flat = Number.isFinite(args.x) && Number.isFinite(args.z) ? turned([args.x - at[0], args.z - at[2]], place.turn) : null;
	return { dx: flat?.[0] ?? null, dz: flat?.[1] ?? null, dy: Number.isFinite(args.y) ? args.y - at[1] : null };
}

/** A far or steep target was not something in view, so it is placed by its offset instead of on a seen block. */
export const aimsAtSeen = ({ dx, dz, dy }) => dx !== null && dy !== null && Math.hypot(dx, dz) <= 48 && Math.abs(dy) <= 12;

/**
 * Seen blocks ranked by how like the recorded target they are in distance and height, as a player picks a thing to walk
 * to. Height is judged by the top of the block, where a body would stand.
 */
export function rankSeen(seen, start, { dx, dz, dy }) {
	const want = Math.hypot(dx, dz), unique = new Map();
	for (const block of seen) {
		if (![block.x, block.y, block.z].every(Number.isFinite) || /lava|fire|magma/.test(block.blockId ?? '')) continue;
		const flat = Math.hypot(block.x + 0.5 - start[0], block.z + 0.5 - start[2]), rise = block.y + 1 - start[1];
		const miss = Math.abs(flat - want) / Math.max(4, want) + Math.abs(rise - dy) / 4;
		unique.set(`${block.x},${block.y},${block.z}`, { x: block.x, y: block.y, z: block.z, blockId: block.blockId, miss: Math.round(miss * 100) / 100 });
	}
	return [...unique.values()].sort((a, b) => a.miss - b.miss);
}

const round = value => Math.round(value * 100) / 100;

/** The order given in the new place: the recorded one, moved and turned. `target` replaces its x/y/z when given. */
export function placedOrder(place, start, target = null) {
	const { args, start: from } = place.from, out = { ...args }, { dx, dz, dy } = aim(place);
	if (dx !== null) { out.x = round(target ? target.x + 0.5 : start[0] + dx); out.z = round(target ? target.z + 0.5 : start[2] + dz); }
	// dig_to names whole blocks.
	if (place.from.type === 'dig_to' && dx !== null) { out.x = Math.floor(out.x); out.z = Math.floor(out.z); }
	if (dy !== null) out.y = Math.max(place.from.start.dim === OVERWORLD ? -59 : 5, Math.round(target?.y ?? start[1] + dy));
	if (Number.isFinite(args.yaw)) out.yaw = turnedYaw(args.yaw, place.turn);
	if (args.heading !== undefined) out.heading = turnedHeading(args.heading, place.turn);
	if (Number.isFinite(args.boundaryX) && Number.isFinite(args.boundaryZ)) {
		const [bx, bz] = turned([args.boundaryX - from.at[0], args.boundaryZ - from.at[2]], place.turn);
		out.boundaryX = Math.round(start[0] + bx); out.boundaryZ = Math.round(start[2] + bz);
	}
	return out;
}

/** The same order asked again from wherever the body stands: a walk by heading and distance keeps its first end point. */
export function askedAgain(order, start) {
	if (!Number.isFinite(order.yaw) || !Number.isFinite(order.distance)) return order;
	const { yaw, distance, ...rest } = order, angle = yaw * Math.PI / 180;
	return { ...rest, x: round(start[0] - Math.sin(angle) * distance), z: round(start[2] + Math.cos(angle) * distance), tolerance: order.tolerance ?? 3 };
}

/** The cells of a dug staircase that ends at the feet cell: eight steps up and away from it, on a floor that holds. */
export function stairCommands([x, y, z], turn, steps = 8) {
	const [sx, sz] = turned([0, 1], turn), commands = [];
	for (let i = 0; i <= steps; i++) {
		const cx = x + sx * i, cz = z + sz * i, cy = y + i;
		commands.push(`fill ${cx} ${cy} ${cz} ${cx} ${cy + 2} ${cz} minecraft:air`, `fill ${cx} ${cy - 1} ${cz} ${cx} ${cy - 1} ${cz} minecraft:cobblestone replace #minecraft:replaceable`);
	}
	return commands;
}

/** Puts the recorded bag back slot by slot, with the wear on its tools. */
export function bagCommands(agent, { bag = [], sel = 0 }) {
	const place = slot => slot === 'mainhand' ? `hotbar.${sel}` : slot === 'offhand' ? 'weapon.offhand' : ['head', 'chest', 'legs', 'feet'].includes(slot) ? `armor.${slot}`
		: Number(slot) < 9 ? `hotbar.${slot}` : `inventory.${Number(slot) - 9}`;
	return bag.filter(([, item, count]) => item && item !== 'air' && count > 0)
		.map(([slot, item, count, damage]) => `item replace entity ${agent} ${place(slot)} with minecraft:${item}${damage > 0 ? `[minecraft:damage=${damage}]` : ''} ${count}`);
}

/** Two-sided exact McNemar test on the places where only one side finished. */
export function mcnemar(onlyA, onlyB) {
	const n = onlyA + onlyB;
	if (n === 0) return 1;
	let term = 0.5 ** Math.min(n, 1000), tail = 0;
	if (n > 1000) { const z = (Math.abs(onlyA - onlyB) - 1) / Math.sqrt(n); return Math.min(1, 2 * Math.exp(-z * z / 2) / (z * Math.sqrt(2 * Math.PI))); }
	for (let k = 0; k <= Math.min(onlyA, onlyB); k++) { tail += term; term = term * (n - k) / (k + 1); }
	return Math.min(1, 2 * tail);
}
