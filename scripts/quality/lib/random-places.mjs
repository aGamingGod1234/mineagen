// The draw behind test-random-places-live.mjs: walk and dig orders recorded in full games, each given again somewhere new.
// A pool row is one recorded order: { game, id, type, args, start: { at, dim, sky, water, hp, food, day, mobs, bag, sel }, state, code, ms }.
// Everything here is a pure function of the batch name and the pool, so a batch can be drawn again exactly, and a batch
// under another name shares no world with it.
import { fisher } from './benchmark-score.mjs';
import { createHash } from 'node:crypto';
import { classifyMove } from './breakdowns.mjs';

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
/** Of the recorded underground walks to something within view, the rest (14%) dug their way there through rock. */
export const OPEN_WAY_SHARE = 0.86;

/**
 * An order that can be given in a new world. Left out: one into another dimension (it needs that game's own portal) and a
 * walk back over the bot's own trail (retrace), as a body put down somewhere new has no trail.
 */
export const playable = row => Boolean(!row.args?.retrace && row.state && row.start?.at && row.start.dim && (row.type === 'travel_to' || row.type === 'dig_to')
	// The turn and the shift need both x and z or neither; the few tunnels recorded with one of them are left out.
	&& Number.isFinite(row.args.x) === Number.isFinite(row.args.z)
	&& (row.args.dimension === undefined || row.args.dimension === row.start.dim) && row.start.dim !== 'minecraft:the_end' && (row.start.hp ?? 20) > 0);

export function startKind(start, random) {
	if (start.dim !== OVERWORLD) return 'cave';
	if (start.sky === false && start.at[1] < UNDERGROUND_BELOW) return random() < OWN_TUNNEL_SHARE ? 'tunnel' : 'cave';
	return start.water && start.at[1] >= UNDERGROUND_BELOW ? 'water' : 'surface';
}

const apart = (a, b) => a && b ? Math.hypot(...a.map((v, i) => v - b[i])) : Infinity;
/** Where a recorded order pointed on the map, or null when it named only a heading or a depth. */
const goalOf = ({ args, start: { at } }) => Number.isFinite(args.x) && Number.isFinite(args.z) ? [args.x, args.z]
	: Number.isFinite(args.yaw) && Number.isFinite(args.distance) ? [at[0] - Math.sin(args.yaw * Math.PI / 180) * args.distance, at[2] + Math.cos(args.yaw * Math.PI / 180) * args.distance] : null;
const sameAim = (a, b) => {
	if (a.type !== b.type) return false;
	const [p, q] = [goalOf(a), goalOf(b)];
	return p && q ? Math.hypot(p[0] - q[0], p[1] - q[1]) <= 4 && !(Math.abs(a.args.y - b.args.y) > 4) : !p && !q && ['pattern', 'heading', 'y'].every(key => a.args[key] === b.args[key]);
};
/** Three grounds the next order is matched on: the Nether, below y 60, or above it. */
export const groundOf = ({ dim, at }) => dim !== OVERWORLD ? 'nether' : at[1] < UNDERGROUND_BELOW ? 'under' : 'top';
/** The pickaxe in a recorded bag: 0 none, 1 wood, stone or gold, 2 iron or better. The next order has to suit it. */
export const pickaxeOf = ({ bag = [] }) => Math.max(0, ...(bag ?? []).map(([, item]) => /^(iron|diamond|netherite)_pickaxe$/.test(item) ? 2 : /_pickaxe$/.test(item ?? '') ? 1 : 0));
/** Closer than this to where an order failed, asking again is not a first ask. */
export const NEAR_FAILURE = 8;

/**
 * What the games say about order after order. `first`: orders given where nothing had failed within 8 blocks before.
 * `links`: each order with the one before it, when the bot had not been moved in between (a death, a portal). An order
 * the AI itself cancelled counts on neither side.
 */
export function recordedRuns(pool) {
	const first = [], links = [], games = new Map();
	for (const row of pool) if (row.start?.at && row.start.dim && row.state) games.set(row.game, [...games.get(row.game) ?? [], row]);
	for (const rows of games.values()) {
		const failed = [];
		let last = null;
		for (const row of rows.sort((a, b) => a.min - b.min)) {
			const outcome = classifyMove({ actionType: row.type, state: row.state, reasonCode: row.code, message: row.msg, args: row.args });
			if (outcome === 'superseded') continue;
			const { at, dim } = row.start;
			if (playable(row)) {
				if (!failed.some(old => old.start.dim === dim && Math.min(apart(old.endAt, at), apart(old.start.at, at)) <= NEAR_FAILURE)) first.push(row);
				if (last && last.row.start.dim === dim && apart(last.row.endAt ?? last.row.start.at, at) <= 16) links.push({
					after: { type: last.row.type, code: last.row.code, done: last.outcome === 'done', args: last.row.args, start: { at: last.row.start.at, dim } }, ground: groundOf(row.start), pickaxe: pickaxeOf(row.start),
					next: { game: row.game, id: row.id, type: row.type, args: row.args, state: row.state, code: row.code, done: outcome === 'done', start: { at, dim } },
					again: sameAim(last.row, row), pauseS: Math.round(Math.max(0, Math.min(20, (row.min - last.row.min) * 60 - (last.row.ms ?? 0) / 1000)) * 10) / 10
				});
			}
			if (outcome !== 'done') failed.push(row);
			last = { row, outcome };
		}
	}
	return { first, links };
}

/** The quarter turn (south, west, north, east) an order points, or null when it points nowhere. */
export function quarterOf(args, at) {
	if (HEADINGS.includes(args.heading)) return HEADINGS.indexOf(args.heading);
	const yaw = Number.isFinite(args.yaw) ? args.yaw : Number.isFinite(args.x) && Number.isFinite(args.z) && Math.hypot(args.x - at[0], args.z - at[2]) >= 1
		? Math.atan2(-(args.x - at[0]), args.z - at[2]) * 180 / Math.PI : null;
	return yaw === null ? null : (Math.round(yaw / 90) % 4 + 4) % 4;
}

/**
 * The order that follows: one that a full game gave after an order of the same type that ended with the same code on the
 * same ground with as good a pickaxe, turned so that it lies to the last order as it did there. A side that ends an order the same way draws
 * the same next order. `last` is { type, code, done, order, start }, `body` is { at, dim, pickaxe } now. An order that asked
 * again for the same target in its game (`again`) asks again for ours, unless ours is reached and it was another kind of target.
 * The caller draws another one when this one would be a free finish (freeFinish).
 */
export function nextOrder({ links, id, position, last, body }) {
	const random = randomFrom(`${id}/order/${position}`), pick = random(), spare = Math.floor(random() * 4), ground = groundOf(body);
	const here = links.filter(link => link.ground === ground && link.after.done === last.done), fits = here.filter(link => link.pickaxe === body.pickaxe);
	const steps = rows => { const coded = rows.filter(link => link.after.code === last.code); return [coded.filter(link => link.after.type === last.type), coded, rows]; };
	const bucket = [...steps(fits), ...steps(here), links].find(rows => rows.length >= 8) ?? links;
	const link = bucket[Math.floor(pick * bucket.length)], was = quarterOf(link.after.args, link.after.start.at), is = quarterOf(last.order, last.start);
	const from = { ...link.next, start: { ...link.next.start, dim: body.dim } }, turn = was === null || is === null ? spare : (is - was + 4) % 4;
	return { from, turn, again: link.again && link.next.type === last.type && (!last.done || sameShape(link.after.args, last.order)), pauseS: link.pauseS };
}

const AIM_KEYS = ['x', 'y', 'z', 'yaw', 'distance', 'heading', 'pattern'];
/** Two orders name their target the same way: the same pattern, and the same of these given. */
const sameShape = (a, b) => a.pattern === b.pattern && AIM_KEYS.every(key => (a[key] === undefined) === (b[key] === undefined));

/** The last order's target, asked again with the settings (build, stopWhenSeen, ...) of the order the game gave. */
export function sameTarget(args, last) {
	const aims = ([key]) => AIM_KEYS.includes(key) || key === 'tolerance' || key.startsWith('boundary');
	return Object.fromEntries([...Object.entries(args).filter(entry => !aims(entry)), ...Object.entries(askedAgain(last.order, last.start)).filter(aims)]);
}

/**
 * Draws worlds of `perWorld` places each. A place's first order is a first ask from the games, drawn evenly, so the batch
 * copies their mix; nextOrder() gives the ones after it.
 */
export function drawPlaces({ pool, batch, places, perWorld = 8 }) {
	const rows = recordedRuns(pool).first;
	if (!rows.length) throw new Error('the pool holds no playable order');
	const worlds = [];
	for (let n = 0; n < places; n++) {
		const w = Math.floor(n / perWorld), random = randomFrom(`${batch}/place/${n}`);
		worlds[w] ??= { world: `w${String(w).padStart(3, '0')}`, seed: String(Math.floor(randomFrom(`${batch}/world/${w}`)() * 2 ** 47)), places: [] };
		const row = rows[Math.floor(random() * rows.length)];
		// Places of one world lie on a grid 1,500 blocks apart, so none sees another's ground.
		const slot = n % perWorld;
		const center = [Math.round((slot % 4 - 1.5) * 1500 + (random() - 0.5) * 600), Math.round((Math.floor(slot / 4) - 0.5) * 1500 + (random() - 0.5) * 600)];
		worlds[w].places.push({ id: `${batch}-${String(n).padStart(4, '0')}`, center, turn: Math.floor(random() * 4), stairs: Math.floor(random() * 4), kind: startKind(row.start, random), openWay: random() < OPEN_WAY_SHARE, from: row });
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

/** A walk that would end well without a step from there, by the body's own rule of arriving (ServerTravelController.arrived, heightTolerance). */
export const beginsAtGoal = ({ x, y, z, tolerance }, at) => {
	const reach = tolerance ?? 3, height = Math.max(reach <= 2 ? 1 : 3, reach);
	return [x, z].every(Number.isFinite) && Math.hypot(x - at[0], z - at[2]) <= reach && (!Number.isFinite(y) || Math.abs(y - at[1]) <= height);
};

/**
 * Whether a walk moved to a new place would be a free finish: it begins at its goal, and the recorded one did not. Without this
 * about 2 to 3 in 100 orders got such a goal, nearly all of them finished, on every side alike (two rounds, 824 places).
 */
export const freeFinish = (from, order, start) => from.type === 'travel_to' && beginsAtGoal(order, start) && !beginsAtGoal(from.args, from.start.at);

/** The seen blocks a walk may be given as its goal: neither the block nor the top of it is where the body already stands. */
export const seenGoals = (ranked, from, start) => ranked.filter(seen => ![seen.y, seen.y + 1].some(y => freeFinish(from, { x: seen.x + 0.5, y, z: seen.z + 0.5, tolerance: from.args.tolerance }, start)));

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

/**
 * The feet cells of the tunnel a body starts in. A walk to something in view gets an open way to where the recorded
 * order aimed, along one axis and then the other, at most a block up or down a step; anything else, or steeper, gets the
 * staircase the bot came down: eight steps up and away.
 */
export function tunnelCells(place, start) {
	const [x, y, z] = start.map(Math.floor), want = aim(place), cells = [[x, y, z]];
	const dx = Math.round(want.dx ?? 0), dz = Math.round(want.dz ?? 0), rise = Math.round(want.dy ?? 0), length = Math.abs(dx) + Math.abs(dz);
	if (place.openWay && place.from.type === 'travel_to' && aimsAtSeen({ ...want, dy: rise }) && length > 0 && Math.abs(rise) <= length) {
		for (let i = 1; i <= length; i++) {
			const alongX = Math.min(i, Math.abs(dx));
			cells.push([x + Math.sign(dx) * alongX, y + Math.round(rise * i / length), z + Math.sign(dz) * (i - alongX)]);
		}
		return { cells, end: cells.at(-1) };
	}
	const [sx, sz] = turned([0, 1], place.stairs);
	for (let i = 1; i <= 8; i++) cells.push([x + sx * i, y + i, z + sz * i]);
	return { cells, end: null };
}

/** Digs those cells three high, on a floor that holds. Floors go first, so a drop's floor never fills the step before it. */
export const tunnelCommands = cells => [
	...cells.map(([x, y, z]) => `fill ${x} ${y - 1} ${z} ${x} ${y - 1} ${z} minecraft:cobblestone replace #minecraft:replaceable`),
	...cells.map(([x, y, z]) => `fill ${x} ${y} ${z} ${x} ${y + 2} ${z} minecraft:air`)
];

/** The box round those cells that must hold no liquid. */
export const tunnelBox = cells => [
	...[0, 1, 2].map(axis => Math.min(...cells.map(cell => cell[axis])) - 2),
	...[0, 1, 2].map(axis => Math.max(...cells.map(cell => cell[axis])) + (axis === 1 ? 4 : 2))
];

/** Puts the recorded bag back slot by slot, with the wear on its tools. */
export function bagCommands(agent, { bag = [], sel = 0 }) {
	const place = slot => slot === 'mainhand' ? `hotbar.${sel}` : slot === 'offhand' ? 'weapon.offhand' : ['head', 'chest', 'legs', 'feet'].includes(slot) ? `armor.${slot}`
		: Number(slot) < 9 ? `hotbar.${slot}` : `inventory.${Number(slot) - 9}`;
	return bag.filter(([, item, count]) => item && item !== 'air' && count > 0)
		.map(([slot, item, count, damage]) => `item replace entity ${agent} ${place(slot)} with minecraft:${item}${damage > 0 ? `[minecraft:damage=${damage}]` : ''} ${count}`);
}

/**
 * Two-sided exact sign-flip test on whole-number differences, one per place: how often giving each place's difference a
 * random sign makes a total at least this far from zero.
 */
export function signFlip(differences) {
	const sizes = differences.map(Math.abs).filter(size => size > 0), total = Math.abs(differences.reduce((sum, value) => sum + value, 0));
	const reach = sizes.reduce((sum, size) => sum + size, 0);
	let chance = new Float64Array(2 * reach + 1);
	chance[reach] = 1;
	for (const size of sizes) {
		const next = new Float64Array(chance.length);
		for (let i = 0; i < chance.length; i++) if (chance[i]) { next[i - size] += chance[i] / 2; next[i + size] += chance[i] / 2; }
		chance = next;
	}
	return Math.min(1, chance.reduce((sum, value, i) => sum + (Math.abs(i - reach) >= total ? value : 0), 0));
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

/**
 * Two bots over the same planned places, `a` and `b` being Map(name -> result row). The place is the unit, however many
 * orders it holds. A place lost on either side counts for neither; more than 5% lost on a side, or clearly more on one
 * side than the other, is no comparison, because a bot could hide its failures that way.
 */
export function comparePlaces(names, a, b) {
	const usable = row => Boolean(row) && !row.error && !row.integrity?.length && Number.isInteger(row.finished);
	const lost = rows => names.filter(name => !usable(rows.get(name))).length, lostA = lost(a), lostB = lost(b), n = names.length;
	const lossP = fisher(lostA, n - lostA, lostB, n - lostB);
	const invalid = !n ? 'no place left to judge' : Math.max(lostA, lostB) > 0.05 * n ? 'more than 5% of places lost' : lossP < 0.05 ? 'one side lost clearly more places' : null;
	const pairs = names.filter(name => usable(a.get(name)) && usable(b.get(name))).map(name => [a.get(name), b.get(name)]);
	const sum = value => pairs.reduce((total, pair) => total + value(pair), 0), orders = sum(([one]) => one.planned);
	const rate = finished => orders ? Math.round(1000 * finished / orders) / 10 : null, differences = pairs.map(([one, two]) => two.finished - one.finished);
	return { invalid, planned: n, places: pairs.length, lostA, lostB, orders, finishedA: rate(sum(([one]) => one.finished)), finishedB: rate(sum(([, two]) => two.finished)), gap: rate(differences.reduce((x, y) => x + y, 0)),
		placesAWon: differences.filter(d => d < 0).length, placesBWon: differences.filter(d => d > 0).length, deathsA: sum(([one]) => one.deaths), deathsB: sum(([, two]) => two.deaths), p: Number(signFlip(differences).toPrecision(3)) };
}

/** What is wrong when a side's servers were lost clearly more often than main's at the first try, or null. Each list holds the worlds lost; a lost server takes all its places at once, so the world is the unit. */
export const lostServers = (main, side) => mcnemar(main.filter(world => !side.includes(world)).length, side.filter(world => !main.includes(world)).length) < 0.05 ? 'one side lost clearly more servers at the first try' : null;

/** Walks and digs of one bot, { travel_to: { asked, done }, dig_to: ... }. The two bots' later orders differ, so no test is made of these. */
export function ordersByType(rows) {
	const types = {};
	for (const order of [...rows.values()].flatMap(row => row.error ? [] : row.orders ?? [])) { const type = types[order.type] ??= { asked: 0, done: 0 }; type.asked++; if (order.done) type.done++; }
	return types;
}

// Where an order aims is the place itself, and the others decide when it counts as finished or how long it may take: the same for every side.
const ORDER_TYPES = ['travel_to', 'dig_to'], keptAim = key => [...AIM_KEYS, 'tolerance', 'maxBlocks', 'stopWhenSeen', 'timeoutMs', 'retrace', 'dimension'].includes(key) || key.startsWith('boundary');

/** What is wrong with a side's order rules, or null: each is { type, when: { arg: value or null for not given }, set: { arg: value or null to leave it out } }. */
export function orderRuleProblem(rules) {
	if (!Array.isArray(rules)) return 'orders must be a list';
	for (const { type, when, set, ...rest } of rules) {
		if (!ORDER_TYPES.includes(type)) return `type must be ${ORDER_TYPES.join(' or ')}`;
		if (Object.keys(rest).length || !when || !set || !Object.keys(set).length) return 'a rule holds type, when and set';
		const moved = Object.keys(set).find(keptAim);
		if (moved) return `a rule may not change ${moved}`;
	}
	return null;
}

/**
 * The order as this side is given it: the settings its own order code would send, by one rule fixed before the round. The
 * places replay the games' orders, so a change there would not show otherwise. Every rule reads the order as recorded.
 */
export function sideOrder(rules, type, order) {
	const out = { ...order };
	for (const rule of rules ?? []) {
		if (rule.type !== type || !Object.entries(rule.when).every(([key, value]) => JSON.stringify(order[key] ?? null) === JSON.stringify(value))) continue;
		for (const [key, value] of Object.entries(rule.set)) if (value === null) delete out[key]; else out[key] = value;
	}
	return out;
}

/**
 * Who sits where: rooms of two seats, two servers a machine. The sides of a world follow each other, so they meet the same
 * hour and machines; each side comes first, second, ... equally often, with neighbours that change. An odd count leaves
 * the last seat null.
 */
export function seatPlan(worlds, sides, batch) {
	const plays = worlds.flatMap((world, k) => {
		const random = randomFrom(`${batch}/seats/${Math.floor(k / sides.length)}`), base = [...sides];
		for (let i = base.length - 1; i > 0; i--) { const j = Math.floor(random() * (i + 1)); [base[i], base[j]] = [base[j], base[i]]; }
		return base.map((_, i) => ({ world, side: base[(i + k) % base.length] }));
	});
	return Array.from({ length: Math.ceil(plays.length / 2) }, (_, i) => ({ room: `r${String(i).padStart(3, '0')}`, seats: [plays[2 * i], plays[2 * i + 1] ?? null] }));
}

/**
 * Who plays where in the quick way: rooms of a few whole worlds, every side of a world on one machine and close in time, so the sides meet
 * the same hour, machine and ready-made ground. Each side comes first, second, ... equally often, with neighbours that change.
 */
export function playPlan(worlds, sides, batch, { worldsARoom = 3 } = {}) {
	const plays = worlds.map((world, k) => {
		const random = randomFrom(`${batch}/seats/${Math.floor(k / sides.length)}`), base = [...sides];
		for (let i = base.length - 1; i > 0; i--) { const j = Math.floor(random() * (i + 1)); [base[i], base[j]] = [base[j], base[i]]; }
		return base.map((_, i) => ({ world, side: base[(i + k) % base.length] }));
	});
	return Object.fromEntries(Array.from({ length: Math.ceil(worlds.length / worldsARoom) }, (_, i) => [`r${String(i).padStart(3, '0')}`, plays.slice(i * worldsARoom, (i + 1) * worldsARoom).flat()]));
}

/**
 * The index of the play a free server takes next, or null when all are taken: one of the side it last played, whose Java
 * is warm, in the world now being played or the one after it; else the first one left.
 */
export function nextPlay(plays, taken, last = null) {
	const left = plays.flatMap((play, i) => taken.has(i) ? [] : [i]);
	if (!left.length) return null;
	const near = [...new Set(left.map(i => plays[i].world))].slice(0, 2);
	return left.find(i => plays[i].side === last && near.includes(plays[i].world)) ?? left[0];
}

/**
 * A climb that came out on open ground at sea level or above. The height it asked for belonged to the game's own hills; here
 * nothing is left to climb, so it counts as finished on every side. Full games keep the stricter rule: there the height was real.
 */
export const cameOut = ({ code, died, end }, dim) => code === 'OPEN_SKY_REACHED' && !died && dim === OVERWORLD && end?.[1] >= 62;

const AHEAD = { north: [0, -1], south: [0, 1], east: [1, 0], west: [-1, 0] };
/**
 * A tunnel ordered by heading and length counts as finished at its block limit, whichever way it went. One that turned round
 * did not do what was asked: it must end at least a quarter of its blocks along the heading, half as far as a straight
 * tunnel gets, at two blocks a step. The length is the one the side was given. Full games are counted without this.
 */
export const turnedBack = ({ code, done, order: recorded, given, start, end }) => {
	const order = given ?? recorded, way = AHEAD[order?.heading];
	return Boolean(done && code === 'DIG_LIMIT_REACHED' && way && order.maxBlocks && start && end) && (end[0] - start[0]) * way[0] + (end[2] - start[2]) * way[1] < order.maxBlocks / 4;
};
/**
 * A played place with each order's time taken from the world's clock. The body's own receipt leaves out the time a reflex held
 * the order up, and a side whose reflexes dawdle would look as quick as main.
 */
export const withWholeTimes = row => row.orders ? { ...row, orders: row.orders.map(order => ({ ...order, gameSeconds: Number.isFinite(order.rates?.gameTicks) ? order.rates.gameTicks / 20 : null })) } : row;
/** A played place with its tunnels that turned back counted as unfinished. The same for every side. */
export function withoutTurnedBack(row) {
	if (!row.orders?.some(turnedBack)) return row;
	const orders = row.orders.map(order => turnedBack(order) ? { ...order, done: false, turnedBack: true } : order);
	return { ...row, orders, finished: orders.filter(order => order.done).length };
}

/** Why a side's orders ended unfinished, { code: count }; the orders a death cut off are DIED. */
export function stopsOf(rows) {
	const stops = {}, add = (code, n) => { if (n > 0) stops[code] = (stops[code] ?? 0) + n; };
	for (const row of rows) { for (const order of row.orders) if (!order.done) add(order.died ? 'DIED' : order.code, 1); add('DIED', row.planned - row.orders.length); }
	return stops;
}

/**
 * Gives a place its orders one after another until a death ends it. A body killed in the pause before an order makes that order
 * fail in odd ways (refused, no body to look at): that is the death, not a fault of the test, and the failure is handed back
 * in one line for the record. Any other failure is thrown on. `before` is the death count when the body was put there.
 */
export async function orderAfterOrder({ planned, before, deaths, give }) {
	for (let nth = 1; nth <= planned && await deaths() === before; nth++) {
		try { await give(nth); } catch (error) { const now = await deaths(); if (now === null || now === before) throw error; return firstLine(error); }
	}
	return null;
}
const firstLine = error => String(error).split('\n')[0];

/** A place an older run gave up with an error because the bot had died while no order ran: home again, with its death; any other row as it is. */
export const withHiddenDeath = row => {
	if (!row.error || !row.orders || causesOf(row)[0] === 'unknown') return row;
	const { error, ...rest } = row;
	return { ...rest, planned: row.planned ?? 4, finished: row.orders.filter(order => order.done).length, deaths: 1, hiddenDeath: firstLine(error) };
};

/** A played place as every reader counts it. */
export const asCounted = row => withoutTurnedBack(withWholeTimes(withHiddenDeath(row)));

/** What killed the bot in a place: the attackers of its last hits (fall, lava and drowning count as one), or ['unknown']. */
export const causesOf = row => { const lethal = Object.entries(row.hits?.byAttacker ?? {}).filter(([, hit]) => hit.lethal > 0).map(([name]) => name.replace('minecraft:', '')); return lethal.length ? lethal : ['unknown']; };

/**
 * What a side may cost and still be kept: deaths more than main's; game-minutes over main's in the same orders both finish; and
 * game-minutes more lost in unfinished orders, for each extra order finished or by luck on 400 places, whichever is larger.
 * Minutes in the other finished orders are the work itself, so they are printed and have no limit. `laterStops` is for
 * a side that may join: its later stops for anything but a tool, over main's.
 */
export const LIMITS = { deaths: 4, sameOrders: 1.05, sameShare: 2 / 3, lostPerExtra: 0.5, lostPer400: 20, laterStops: 1.05 };
/** Stops for a worn or missing tool: a side that digs on for longer wears its pickaxe out sooner, and no place hands out another. */
const TOOL_STOPS = ['NO_TOOL', 'TOOL_WORN'];

/**
 * Whether two bots had the same order from the same spot, within 3 blocks: after different endings the next ones are drawn
 * apart, and a longer walk is not a slower bot.
 */
const sameOrder = (one, two) => one.recorded?.id === two.recorded?.id && JSON.stringify(one.order) === JSON.stringify(two.order) && Math.hypot(...[0, 1, 2].map(axis => one.start?.[axis] - two.start?.[axis])) <= 3;

/**
 * Game-minutes of two bots, order by order: in the same orders both finished, in each one's unfinished ones, and in the rest
 * (finished by one, or another order for each). `shared` is every order both finished at the same place in the row, the same
 * or not. Null when an order's time is unknown.
 */
export function minutesOf(pairs) {
	const out = { both: { orders: 0, main: 0, side: 0 }, shared: { orders: 0, main: 0, side: 0 }, lost: { main: 0, side: 0 }, only: { main: 0, side: 0 } };
	for (const [one, two] of pairs) for (let i = 0; i < Math.max(one.orders.length, two.orders.length); i++) {
		const orders = { main: one.orders[i], side: two.orders[i] }, shared = Boolean(orders.main?.done && orders.side?.done), both = shared && sameOrder(orders.main, orders.side);
		if (both) out.both.orders++;
		if (shared) out.shared.orders++;
		for (const [who, order] of Object.entries(orders)) {
			if (!order) continue; // dead by then
			if (!Number.isFinite(order.gameSeconds)) return null;
			(both ? out.both : order.done ? out.only : out.lost)[who] += order.gameSeconds / 60;
			if (shared) out.shared[who] += order.gameSeconds / 60;
		}
	}
	return out;
}

/**
 * One side against main under the shared rounds' rule. KEEP: more orders finished with p under 0.05, within LIMITS. MAY JOIN
 * (only the combined version, and never as a verdict on that version, `combined`): more first orders finished with p under
 * 0.05, no fewer orders in all, and later stops for anything but a worn or missing tool about as rare as main's, within LIMITS. All but
 * the first count are over the places both sides brought home. `mainDiedOf` holds what else main has died of in random places:
 * one run has a few deaths, so the same bot's next run always shows a cause its last one did not.
 */
export function judgeSide(names, main, side, { combined = false, mainDiedOf = [] } = {}) {
	const result = comparePlaces(names, main, side), home = row => Boolean(row) && !row.error && !row.integrity?.length && Number.isInteger(row.finished);
	const both = names.filter(name => home(main.get(name)) && home(side.get(name)));
	// A place that ended with a hidden death never had its blocks counted: left out on both sides.
	const blocksKnown = both.filter(name => [main, side].every(rows => Number.isInteger(rows.get(name).blocksPlaced)));
	const cost = rows => {
		const played = both.map(name => rows.get(name)), orders = played.flatMap(row => row.orders), finished = played.reduce((sum, row) => sum + row.finished, 0);
		const known = orders.every(order => Number.isFinite(order.gameSeconds));
		const later = stopsOf(played.map(row => ({ planned: row.planned - 1, orders: row.orders.slice(1) }))), tool = TOOL_STOPS.reduce((sum, code) => sum + (later[code] ?? 0), 0);
		return { finished, cameOut: orders.filter(order => order.cameOut).length, turnedBack: orders.filter(order => order.turnedBack).length, minutesPerFinished: known && finished ? Math.round(orders.reduce((sum, order) => sum + order.gameSeconds, 0) / 0.06 / finished) / 1000 : null,
			blocksPlaced: blocksKnown.length ? blocksKnown.reduce((sum, name) => sum + rows.get(name).blocksPlaced, 0) : null, blocksCounted: blocksKnown.length, stops: stopsOf(played), later: { tool, other: Object.values(later).reduce((x, y) => x + y, 0) - tool },
			// Breath read while an order ran, 300 when full; at 0 the bot is drowning.
			outOfAir: orders.every(order => Number.isFinite(order.lowestAir)) ? played.filter(row => row.orders.some(order => order.lowestAir <= 0)).length : null,
			causes: played.filter(row => row.deaths > 0).map(row => ({ place: row.name, cause: causesOf(row) })) };
	};
	// The first order alone: nothing an earlier one did to the ground or the tools is in it.
	const first = both.map(name => [main, side].map(rows => Boolean(rows.get(name).orders[0]?.done))), only = (x, y) => first.filter(([a, b]) => a === x && b === y).length;
	const firstOrders = { places: both.length, main: only(true, true) + only(true, false), side: only(true, true) + only(false, true), p: Number(mcnemar(only(true, false), only(false, true)).toPrecision(3)) };
	const costs = { main: cost(main), side: cost(side) }, minutes = minutesOf(both.map(name => [main.get(name), side.get(name)])), extra = costs.side.finished - costs.main.finished, lostLimit = Math.max(LIMITS.lostPer400 * both.length / 400, LIMITS.lostPerExtra * extra);
	const over = [result.deathsB > result.deathsA + LIMITS.deaths ? 'more deaths' : null, ...(minutes ? [minutes.both.orders < minutes.shared.orders * LIMITS.sameShare ? 'the time limit could not be judged: too few orders were the same on both sides' : minutes.both.side > minutes.both.main * LIMITS.sameOrders ? 'slower at orders both finish' : null,
		minutes.lost.side - minutes.lost.main > lostLimit ? 'more time lost in unfinished orders' : null] : ['game time unknown'])].filter(Boolean);
	const gains = result.gap > 0 && result.p < 0.05, joins = !combined && firstOrders.side > firstOrders.main && firstOrders.p < 0.05 && extra >= 0 && costs.side.later.other <= costs.main.later.other * LIMITS.laterStops;
	const known = new Set([...mainDiedOf, ...costs.main.causes.flatMap(death => death.cause)]);
	return { ...result, costs, minutes, extra, lostLimit, firstOrders, missed: [...(gains ? [] : ['not shown to finish more']), ...over], newCauses: [...new Set(costs.side.causes.flatMap(death => death.cause))].filter(cause => cause === 'unknown' || !known.has(cause)),
		verdict: result.invalid ? 'INVALID' : over.length ? 'NOT KEPT' : gains ? 'KEEP' : joins ? 'MAY JOIN' : 'NOT KEPT' };
}

/**
 * The asked switches that did not take: some server that came home does not report exactly the value asked for, or a server of main reports that
 * value too, unless main was asked for it (mainAsked: a round measured against another build than main). asked: name to value; servers: what each of the side's servers reported, a Set of name=value; main: the same of all main's servers together.
 */
export function switchesNotTaken(asked, servers, main, mainAsked = {}) {
	return Object.entries(asked).filter(([name, value]) => {
		const wanted = word => word.startsWith(`${name}=`) && (word === `${name}=${value}` || Number(word.slice(name.length + 1)) === Number(value));
		return !servers.length || (mainAsked[name] !== value && [...main].some(wanted)) || servers.some(words => { const said = [...words].filter(word => word.startsWith(`${name}=`)); return said.length !== 1 || !wanted(said[0]); });
	}).map(([name]) => name);
}

/** What the quick way keeps of a judgement: the numbers, and INVALID, but no other verdict nor what it missed for one. */
export const sieved = ({ verdict, missed, ...numbers }) => verdict === 'INVALID' ? { ...numbers, verdict } : numbers;

/** What compare-places.mjs prints for one side: the verdict first, in words. `look` is a first look and `quick` the quick way, which give none. */
export function sideLines(name, { costs, minutes, extra, lostLimit, firstOrders, missed = [], verdict, newCauses, byType, ...result }, { look = false, quick = false } = {}) {
	const share = ({ asked = 0, done = 0 } = {}) => asked ? `${Math.round(100 * done / asked)}% of ${asked}` : 'none', word = verdict === 'INVALID' ? verdict : quick ? 'QUICK WAY, a sieve and no verdict' : look ? 'FIRST LOOK, no verdict' : verdict;
	const stops = Object.keys({ ...costs.main.stops, ...costs.side.stops }).map(code => [code, costs.main.stops[code] ?? 0, costs.side.stops[code] ?? 0]).sort((x, y) => Math.abs(y[2] - y[1]) - Math.abs(x[2] - x[1]) || y[1] - x[1]);
	const drowned = ({ causes }) => causes.filter(death => death.cause.includes('drown')).length;
	const noTool = ({ stops }) => TOOL_STOPS.reduce((sum, code) => sum + (stops[code] ?? 0), 0), min = value => Math.round(value * 10) / 10;
	const deaths = costs.side.causes.map(({ place, cause }) => `${place} ${cause.join('+')}`);
	const strict = (cost, rate) => `${Math.round(10 * (rate - 100 * cost.cameOut / result.orders)) / 10}%`;
	return [`${name}: ${word}${result.invalid ? ` (${result.invalid})` : !look && !quick && missed.length ? ` (${missed.join('; ')})` : ''}`,
		`  orders finished: main ${result.finishedA}%, ${name} ${result.finishedB}% (${result.gap > 0 ? '+' : ''}${result.gap} points, p ${result.p}) over ${result.places} places; finished more in ${result.placesBWon}, fewer in ${result.placesAWon}`,
		`  first orders alone: ${firstOrders.main} to ${firstOrders.side} of ${firstOrders.places} finished (p ${firstOrders.p}); orders lost to a missing or worn-out tool: ${noTool(costs.main)} to ${noTool(costs.side)}; later orders stopped by anything else: ${costs.main.later.other} to ${costs.side.later.other}`,
		minutes ? `  game-minutes: the ${minutes.both.orders} same orders both finish ${min(minutes.both.main)} to ${min(minutes.both.side)}; lost in unfinished orders ${min(minutes.lost.main)} to ${min(minutes.lost.side)}, for ${extra} more orders finished (limit ${min(lostLimit)} more); in the other finished orders ${min(minutes.only.main)} and ${min(minutes.only.side)} (no limit)` : '  game-minutes: unknown for an order',
		...(minutes ? [`  for reading only: ${minutes.shared.orders - minutes.both.orders} of the ${minutes.shared.orders} orders both finished were not the same order from the same spot and are left out of the time limit${minutes.both.orders < minutes.shared.orders * LIMITS.sameShare ? ' (more than a third: the limit could not be judged)' : ''}; all ${minutes.shared.orders} took ${min(minutes.shared.main)} to ${min(minutes.shared.side)} minutes`] : []),
		`  climbs that came out on open ground, counted as finished: ${costs.main.cameOut} and ${costs.side.cameOut} (without them ${strict(costs.main, result.finishedA)} and ${strict(costs.side, result.finishedB)}); tunnels that turned back, counted as unfinished: ${costs.main.turnedBack} and ${costs.side.turnedBack}`,
		`  deaths ${result.deathsA} to ${result.deathsB}; game-minutes per finished order ${costs.main.minutesPerFinished ?? 'unknown'} to ${costs.side.minutesPerFinished ?? 'unknown'}; blocks placed ${costs.main.blocksPlaced ?? 'unknown'} to ${costs.side.blocksPlaced ?? 'unknown'}${costs.main.blocksCounted < firstOrders.places ? ` (counted at ${costs.main.blocksCounted} of ${firstOrders.places} places)` : ''}; places lost ${result.lostA} and ${result.lostB} of ${result.planned}`,
		`  drownings ${drowned(costs.main)} to ${drowned(costs.side)}; places where the breath ran out ${costs.main.outOfAir ?? 'unknown'} to ${costs.side.outOfAir ?? 'unknown'}`,
		`  walks: ${share(byType.main.travel_to)} to ${share(byType.side.travel_to)}; digs: ${share(byType.main.dig_to)} to ${share(byType.side.dig_to)}`,
		`  what stopped them, main to ${name}: ${stops.slice(0, 8).map(([code, x, y]) => `${code} ${x} to ${y}`).join(', ')}`,
		...(deaths.length ? [`  deaths of ${name}: ${deaths.join(', ')}${newCauses.length ? `; NEVER SEEN ON MAIN: ${newCauses.join(', ')}` : ''}`] : [])];
}
