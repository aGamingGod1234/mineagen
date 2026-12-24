// What the eyes seen so far say together, worked out as a player with the coordinate screen does it: an eye flies straight
// at a chunk corner of its stronghold, and strongholds stand in known rings round the world's middle. Only the seen flights
// go in (throw point and heading); no seed, no structure lookup.
import { getSwitch } from './switches.mjs';

export const eyeSpot = (environment = process.env) => getSwitch('find.eyeSpot', environment).value;
const RAD = Math.PI / 180;
// Rings: middle 2048 + 3072 per ring, 640 to each side, and up to 112 more for the shift to a fitting biome.
const RING_MIDDLE = 2048, RING_STEP = 3072, RING_HALF = 640 + 112;
// Headings come rounded to a tenth of a degree, throw points to a tenth of a block.
const HEADING_ERROR = 0.07, PLACE_ERROR = 0.15;
const FARTHEST = 4500, STEP = 4, CORNER = 16;
/** The entrance staircase stands this far inside the corner the eyes fly to. */
export const STAIRS_IN = 4;
// An eye thrown this near sinks to the corner itself.
const OVER_BLOCKS = 12;
export const MAX_LINES = 8;
// Two spots seen from one place under a smaller angle than this give the same rounded heading.
const TELL_APART = 0.15;
// The walks aside weighed for the next throw: how far off the heading and how long.
const ASIDE_DEGREES = [15, 30, 45, 60, 80], ASIDE_BLOCKS = [64, 100, 160, 240];
// One more throw, with its pickup and the eyes that break, is worth this much walking.
const THROW_BLOCKS = 80;
// The throw at the nearest spot is made this far before it, and this far beside the line to it.
const SHORT_BLOCKS = 48, BESIDE_BLOCKS = 32;
// Farther off than this no walk goes to a spot that is not settled yet.
const NEAR_BLOCKS = 320;
export const FEW_SPOTS = 6;

const turn = (a, b) => ((a - b) % 360 + 540) % 360 - 180;
const heading = (from, to) => Math.atan2(-(to.x - from.x), to.z - from.z) / RAD;
const distance = (a, b) => Math.hypot(a.x - b.x, a.z - b.z);
const onRing = r => { const off = Math.abs(r - RING_MIDDLE) % RING_STEP; return r >= RING_MIDDLE - RING_HALF && Math.min(off, RING_STEP - off) <= RING_HALF; };
const near = line => line.vertical === 'sank';
const agrees = (line, spot) => {
	const d = distance(line, spot);
	if (near(line) ? d > OVER_BLOCKS + 1 : line.vertical === 'rose' && d < OVER_BLOCKS - 1) return false;
	return d < 1 || Math.abs(turn(heading(line, spot), line.yaw)) <= HEADING_ERROR + Math.atan(PLACE_ERROR / d) / RAD;
};

/** A seen flight as a line, or null when it showed no heading or its numbers are not the exact ones. */
export function eyeLine(flight) {
	const from = flight?.from;
	if (!Number.isFinite(from?.x) || !Number.isFinite(from?.z) || !Number.isFinite(flight.yaw)) return null;
	return { x: from.x, z: from.z, yaw: flight.yaw, vertical: flight.vertical ?? null, id: flight.flightId ?? flight.sequence ?? null };
}
/** Adds a line, or replaces the same eye's earlier one. */
export function addLine(lines, line) {
	if (!line) return lines;
	const at = lines.findIndex(l => l.id === line.id && distance(l, line) < 1);
	if (at >= 0) lines[at] = line; else lines.push(line);
	while (lines.length > MAX_LINES) lines.shift();
	return lines;
}

function corners(lines) {
	const last = lines.at(-1), u = { x: -Math.sin(last.yaw * RAD), z: Math.cos(last.yaw * RAD) }, found = new Map();
	for (let s = 0; s <= (near(last) ? OVER_BLOCKS + STEP : FARTHEST); s += STEP) {
		const x = last.x + u.x * s, z = last.z + u.z * s, w = s * Math.tan(HEADING_ERROR * RAD) + PLACE_ERROR + STEP;
		for (let cx = Math.ceil((x - w) / CORNER); cx * CORNER <= x + w; cx++) for (let cz = Math.ceil((z - w) / CORNER); cz * CORNER <= z + w; cz++) {
			const spot = { x: cx * CORNER, z: cz * CORNER }, key = `${cx},${cz}`;
			if (found.has(key) || !onRing(Math.hypot(spot.x, spot.z))) continue;
			if (lines.every(line => agrees(line, spot))) found.set(key, spot);
		}
	}
	return [...found.values()].sort((a, b) => distance(a, last) - distance(b, last));
}
/**
 * The chunk corners every seen eye can have flown to, nearest the newest throw first. An older eye that fits no spot with the
 * newer ones flew to another stronghold and is left out. Empty: this world does not follow the usual rule, or every spot
 * that fits was dug at in vain (rejected).
 */
export function eyeSpots(lines, rejected = []) {
	if (!lines.length) return [];
	let from = lines.length - 1, spots = corners(lines.slice(from));
	while (spots.length && from > 0) {
		const more = corners(lines.slice(from - 1));
		if (!more.length) break;
		from--; spots = more;
	}
	return spots.filter(spot => !rejected.some(r => r.x === spot.x && r.z === spot.z));
}
/** Whether two eyes can have flown to one and the same corner. */
export const fitTogether = (a, b) => corners([a, b]).length > 0;
/** The one spot known, if any: the only one left, or the one a sinking eye came down on. */
export function knownSpot(spots, flight = null) {
	if (spots.length === 1) return spots[0];
	if (flight?.vertical !== 'sank' || !Number.isFinite(flight.to?.x) || !Number.isFinite(flight.to?.z)) return null;
	const [first] = spots.slice().sort((a, b) => distance(a, flight.to) - distance(b, flight.to));
	return first && distance(first, flight.to) <= CORNER / 2 ? first : null;
}
/** For the AI and for a find's hand-back: what the eyes seen so far leave. Null when they say nothing usable. */
export function spotsLine(spots, known = knownSpot(spots)) {
	if (known) return `every eye seen points at ${known.x},${known.z}: the entrance staircase goes down at ${known.x + STAIRS_IN},${known.z + STAIRS_IN}, no further throw needed`;
	if (!spots.length) return null;
	return spots.length <= FEW_SPOTS ? `the eyes seen fit ${spots.length} spots: ${spots.map(s => `${s.x},${s.z}`).join('; ')}`
		: `one heading fits ${spots.length} spots along it; an eye thrown 100 blocks or more off to one side tells which`;
}
// How many of the spots an eye thrown at `at` would leave, taken over every spot it may be: 1 is a sure answer.
function leftBy(at, spots) {
	const seen = spots.map(spot => distance(at, spot) <= OVER_BLOCKS ? null : heading(at, spot));
	const same = seen.map(a => a === null ? 1 : seen.filter(b => b !== null && Math.abs(turn(a, b)) < TELL_APART).length);
	return { mean: same.reduce((a, b) => a + b, 0) / spots.length, unsure: same.filter(n => n > 1).length / spots.length };
}
/** Whether an eye thrown at `at` would tell the spots apart, to a third of them or fewer. */
export const throwTells = (at, spots) => spots.length > 1 && leftBy(at, spots).mean <= Math.max(1, spots.length / 3);
/**
 * Where to walk for the next throw: the place with the least walking there and on to the spot, a further throw counted as
 * walking too. Offered are places aside of the way to the spots and one just before the nearest spot when that is near. `side` 1 or -1.
 */
export function nextThrowAt(at, spots, side = 1) {
	const spot = spots[0], d = distance(at, spot), straight = heading(at, spots[spots.length >> 1]);
	const u = d < 1 ? { x: 1, z: 0 } : { x: (spot.x - at.x) / d, z: (spot.z - at.z) / d }, short = Math.min(SHORT_BLOCKS, d / 2);
	const places = d > NEAR_BLOCKS ? [] : [{ x: spot.x - u.x * short - u.z * side * BESIDE_BLOCKS, z: spot.z - u.z * short + u.x * side * BESIDE_BLOCKS }];
	for (const angle of ASIDE_DEGREES) for (const blocks of ASIDE_BLOCKS) {
		const yaw = (straight + side * angle) * RAD;
		places.push({ x: at.x - Math.sin(yaw) * blocks, z: at.z + Math.cos(yaw) * blocks });
	}
	// Few spots left lie close together: they only come apart from nearer by, so places most of the way there count too.
	if (spots.length <= FEW_SPOTS) for (const part of [0.4, 0.6, 0.8]) for (const beside of [40, 100])
		places.push({ x: at.x + u.x * d * part - u.z * side * beside, z: at.z + u.z * d * part + u.x * side * beside });
	const cost = place => {
		const left = leftBy(place, spots);
		return distance(at, place) + spots.reduce((sum, s) => sum + distance(place, s), 0) / spots.length + THROW_BLOCKS * (left.unsure + Math.log2(left.mean));
	};
	return places.map(place => ({ place, cost: cost(place) })).reduce((a, b) => b.cost < a.cost ? b : a).place;
}
