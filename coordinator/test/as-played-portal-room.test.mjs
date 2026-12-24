import test from 'node:test';
import assert from 'node:assert/strict';
import { searchFor } from './helpers/checked-body.mjs';

// The search for the End portal room, played by a body that can only see and walk what a small made-up stronghold allows:
// rooms joined by corridors, windows onto floors no walk reaches, and rooms behind solid rock found by the sound of lava.
// Each stronghold lies somewhere else in the world, on both sides of zero.
const FRAME = 'minecraft:end_portal_frame', BRICKS = 'minecraft:stone_bricks';
const target = { block: FRAME };

function dice(seed) {
	let state = seed >>> 0;
	const next = () => { state = (state + 0x6D2B79F5) >>> 0; let t = state; t = Math.imul(t ^ (t >>> 15), t | 1); t ^= t + Math.imul(t ^ (t >>> 7), t | 61); return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
	return { next, int: (low, high) => low + Math.floor(next() * (high - low + 1)), pick: (list) => list[Math.floor(next() * list.length)] };
}
const cell = (x, y, z) => `${x},${y},${z}`;
const flat = (a, b) => Math.hypot(a.x - b.x, a.z - b.z);
const apart = (a, b) => Math.hypot(a.x - b.x, a.y - b.y, a.z - b.z);
const SIDES = [[1, 0], [-1, 0], [0, 1], [0, -1]];

/** air: open cells. floors: the masonry under them. frames: solid frame blocks. pool: lava cells that can be heard. */
class Stronghold {
	constructor(roll, at) { Object.assign(this, { roll, at, air: new Set(), frames: [], pool: [] }); }
	open(x, y, z) { this.air.add(cell(x, y, z)); this.air.add(cell(x, y + 1, z)); }
	room(cx, y, cz, half) { for (let x = cx - half; x <= cx + half; x++) for (let z = cz - half; z <= cz + half; z++) { this.open(x, y, z); this.air.add(cell(x, y + 2, z)); } }
	corridor(a, b) { for (let x = Math.min(a.x, b.x); x <= Math.max(a.x, b.x); x++) for (let z = Math.min(a.z, b.z); z <= Math.max(a.z, b.z); z++) this.open(x, a.y, z); }
	/** A frame stands on the floor of its room. */
	frame(x, y, z) { this.frames.push({ x, y, z }); this.air.delete(cell(x, y, z)); }
	stands(x, y, z) { return this.air.has(cell(x, y, z)) && this.air.has(cell(x, y + 1, z)) && !this.air.has(cell(x, y - 1, z)); }
	/** Whether an eye at a stander's height sees the middle of a cell, or the top of a floor. */
	sees(from, to, reach, height = 0.5) {
		const eye = { x: from.x, y: from.y + 1.62, z: from.z }, end = { x: to.x + 0.5, y: to.y + height, z: to.z + 0.5 };
		const length = apart(eye, end);
		if (length > reach) return false;
		for (let step = 0; step < length - 0.9; step += 0.2) {
			const t = step / length, at = [eye.x + (end.x - eye.x) * t, eye.y + (end.y - eye.y) * t, eye.z + (end.z - eye.z) * t].map(Math.floor);
			if (!this.air.has(cell(...at)) && !(at[0] === to.x && at[1] === to.y && at[2] === to.z)) return false;
		}
		return true;
	}
}

const SIGHT = 14, HEARING = 24;
const WORDS = ['front', 'front_right', 'right', 'back_right', 'back', 'back_left', 'left', 'front_left'];

class Body {
	constructor(hold, start, { unreachable = [], hears = false, short = 0.5 } = {}) {
		Object.assign(this, { hold, unreachable, hears, short, clock: 0, at: { x: start.x + 0.5, y: start.y, z: start.z + 0.5 }, orders: [], moved: 0, eyeSearchState: {}, labels: [], known: () => ({ blocks: [] }) });
	}
	now() { return this.clock; }
	feet() { return { x: Math.floor(this.at.x), y: this.at.y, z: Math.floor(this.at.z) }; }
	floors() {
		// The same spot in unchanged rock shows the same floors.
		const key = `${this.at.x},${this.at.y},${this.at.z},${this.hold.air.size}`;
		if (this.spot === key) return this.shown;
		const rows = [], here = this.feet();
		for (let x = here.x - SIGHT; x <= here.x + SIGHT; x++) for (let z = here.z - SIGHT; z <= here.z + SIGHT; z++) for (let y = here.y - 8; y <= here.y + 1; y++) {
			if (this.hold.stands(x, y, z) && this.hold.sees(this.at, { x, y: y - 1, z }, SIGHT, 1.02)) rows.push({ x, y: y - 1, z, blockId: BRICKS });
		}
		this.spot = key; this.shown = rows;
		return rows;
	}
	sample(floors = true) {
		const yaw = this.hold.roll.int(-180, 179);
		const heard = this.hears ? this.hold.pool.map((p) => {
			const dx = p.x + 0.5 - this.at.x, dz = p.z + 0.5 - this.at.z, dy = p.y - this.at.y;
			const turn = ((Math.atan2(-dx, dz) * 180 / Math.PI - yaw) % 360 + 360) % 360;
			return { sound: 'block.lava.pop', direction: WORDS[Math.round(turn / 45) % 8], elevation: dy < -2 ? 'below' : dy > 2 ? 'above' : 'level', distance: Math.round(Math.hypot(dx, dy, dz)) };
		}).filter((row) => row.distance <= HEARING) : [];
		const frames = this.hold.frames.filter((f) => this.hold.sees(this.at, f, SIGHT)).map((f) => ({ ...f, blockId: FRAME }));
		return { player: { ...this.at, yaw, health: 20, threats: [], heard }, world: { dimension: 'minecraft:overworld' }, inventory: { selectedSlot: 0, items: [] },
			blocks: [...(floors ? this.floors() : []), ...this.unreachable, ...frames] };
	}
	async observe() { return this.sample(); }
	async look() { this.clock += 1000; return { survey: null }; }
	frontier() { return { candidates: [] }; }
	progress(row) { this.labels.push(row.label); }
	step(to, watch) {
		this.moved += apart(this.at, to); this.at = to; this.clock += 250;
		return watch?.(this.sample(false)) ?? null;
	}
	async act(type, args, { watch } = {}) {
		const from = { ...this.at }, order = { type, args, from, start: this.clock };
		this.orders.push(order);
		order.result = type === 'travel_to' ? this.travel(args, watch) : this.dig(args, watch);
		order.to = { ...this.at };
		return order.result;
	}
	travel(args, watch) {
		const until = this.clock + args.timeoutMs, start = this.feet(), before = new Map([[cell(start.x, start.y, start.z), null]]), queue = [start];
		const middle = { x: args.x - 0.5, z: args.z - 0.5 };
		const there = (p) => Math.hypot(p.x + 0.5 - args.x, p.z + 0.5 - args.z) <= (args.tolerance === 1 ? this.short : args.tolerance) && Math.abs(p.y - args.y) <= 1;
		let end = null, nearest = null;
		for (let i = 0; i < queue.length && !end; i++) {
			const p = queue[i];
			if (there(p)) { end = p; break; }
			if (!nearest || flat(p, middle) < flat(nearest, middle)) nearest = p;
			for (const [dx, dz] of SIDES) for (const dy of [0, 1, -1]) {
				const n = { x: p.x + dx, y: p.y + dy, z: p.z + dz }, key = cell(n.x, n.y, n.z);
				if (before.has(key) || !this.hold.stands(n.x, n.y, n.z)) continue;
				before.set(key, p); queue.push(n);
			}
		}
		// Toward a sound behind rock it gets as far as the way goes.
		const stuck = !end;
		if (stuck) { this.clock += 1000; if (args.tolerance <= 1) return { state: 'FAILED', reasonCode: 'NO_ROUTE' }; end = nearest; }
		const path = [];
		for (let p = end; p; p = before.get(cell(p.x, p.y, p.z))) path.unshift(p);
		for (const p of path.slice(1)) {
			if (this.clock > until) return { state: 'FAILED', reasonCode: 'TRAVEL_TIMEOUT' };
			const seen = this.step({ x: p.x + 0.5, y: p.y, z: p.z + 0.5 }, watch);
			if (seen) return { state: 'SUCCEEDED', reasonCode: 'TARGET_SEEN', seen };
		}
		return stuck ? { state: 'FAILED', reasonCode: 'NO_ROUTE' } : { state: 'SUCCEEDED', reasonCode: 'ARRIVED' };
	}
	dig(args, watch) {
		const until = this.clock + args.timeoutMs, down = args.pattern === 'stairs_down';
		const seen = () => args.stopWhenSeen && this.hold.frames.find((f) => this.hold.sees(this.at, f, 12));
		for (let count = 0; count < args.maxBlocks; count++) {
			const p = this.feet(), dx = args.x - p.x, dz = args.z - p.z;
			const f = seen();
			if (f) return { state: 'SUCCEEDED', reasonCode: 'TARGET_SEEN', message: `${FRAME} seen at ${f.x},${f.y},${f.z}, ${apart(this.at, f).toFixed(1)} blocks away. At ${p.x},${p.y},${p.z}, tunnel` };
			if (down ? p.y <= args.y : dx === 0 && dz === 0) return { state: 'SUCCEEDED', reasonCode: 'DIG_GOAL_REACHED', message: `Reached. At ${p.x},${p.y},${p.z}` };
			if (this.clock > until) return { state: 'FAILED', reasonCode: 'DIG_TIMEOUT' };
			const side = dx === 0 && dz === 0 ? [1, 0] : Math.abs(dx) >= Math.abs(dz) ? [Math.sign(dx), 0] : [0, Math.sign(dz)];
			const n = { x: p.x + side[0], y: p.y - (down ? 1 : 0), z: p.z + side[1] };
			if (this.hold.frames.some((g) => g.x === n.x && g.z === n.z && Math.abs(g.y - n.y) <= 1)) return { state: 'FAILED', reasonCode: 'DIG_BLOCKED' };
			for (const y of down ? [n.y, n.y + 1, n.y + 2] : [n.y, n.y + 1]) if (!this.hold.air.has(cell(n.x, y, n.z))) { this.hold.air.add(cell(n.x, y, n.z)); this.clock += 750; }
			// Through into an open room the body drops to its floor.
			while (this.hold.air.has(cell(n.x, n.y - 1, n.z))) n.y -= 1;
			const stop = this.step({ x: n.x + 0.5, y: n.y, z: n.z + 0.5 }, watch);
			if (stop) return { state: 'FAILED', reasonCode: 'DIG_STOPPED', seen: stop };
		}
		return { state: 'SUCCEEDED', reasonCode: 'DIG_BLOCKS_DONE' };
	}
}

/** Rooms on a grid joined into one tree of corridors, the frame in the room farthest from the start by rooms. */
function maze(seed, { frame = true } = {}) {
	const roll = dice(seed), at = { x: roll.int(-9000, 9000), y: roll.int(-30, 40), z: roll.int(-9000, 9000) };
	const hold = new Stronghold(roll, at), wide = roll.int(2, 3), deep = roll.int(2, 3), gap = roll.int(9, 12);
	const rooms = [], spot = (i, j) => ({ i, j, x: at.x + i * gap, y: at.y, z: at.z + j * gap, steps: 0 });
	const start = spot(roll.int(0, wide - 1), roll.int(0, deep - 1));
	rooms.push(start);
	while (rooms.length < wide * deep) {
		const from = roll.pick(rooms), [di, dj] = roll.pick(SIDES), i = from.i + di, j = from.j + dj;
		if (i < 0 || j < 0 || i >= wide || j >= deep || rooms.some((r) => r.i === i && r.j === j)) continue;
		const to = { ...spot(i, j), steps: from.steps + 1 };
		rooms.push(to); hold.corridor(from, to);
	}
	for (const r of rooms) hold.room(r.x, r.y, r.z, roll.int(1, 2));
	const last = rooms.reduce((a, b) => b.steps > a.steps ? b : a);
	if (frame) hold.frame(last.x, last.y, last.z);
	return { hold, start, last, rooms, gap, roll };
}

/** Calls the search again after each time budget, as the model does, up to a number of calls. */
async function play(body, options = {}, calls = 12) {
	let result;
	for (let i = 0; i < calls; i++) {
		const before = body.orders.length, start = body.clock, timeoutMs = options.timeoutMs ?? 60_000;
		result = await searchFor(target, body, { within: 200, ...options, timeoutMs });
		for (const order of body.orders.slice(before)) checkOrder(order, body.eyeSearchState.portal.origin, options.within ?? 200, start + timeoutMs);
		if (result.reasonCode !== 'FIND_BUDGET') break;
	}
	return result;
}

function checkOrder({ type, args, start }, origin, within, deadline) {
	assert.deepEqual([args.boundaryX, args.boundaryZ, args.boundaryRadius], [origin.x, origin.z, within], 'every order stays in the circle round where the search began');
	const limit = type === 'travel_to' ? 20_000 : args.pattern === 'stairs_down' ? 30_000 : 60_000;
	assert.ok(args.timeoutMs >= 1000 && args.timeoutMs <= Math.min(limit, deadline - start), `${type} gets ${args.timeoutMs} ms with ${deadline - start} left`);
	assert.equal(Number.isInteger(args.timeoutMs), true);
	if (type === 'travel_to') assert.ok(flat(args, origin) <= within, 'no walk is sent outside the circle');
}

test('in any stronghold it can walk through, the bot finds the portal room and stands by the frame', async () => {
	for (let seed = 1; seed <= 30; seed++) {
		const { hold, start } = maze(seed);
		const body = new Body(hold, start), result = await play(body), where = `stronghold ${seed}`;
		assert.equal(result.reasonCode, 'FIND_SEEN', `${where}: ${result.message}`);
		assert.equal(result.state, 'SUCCEEDED');
		assert.ok(apart(hold.frames[0], body.at) <= 4, `${where}: it stands by the frame`);
		assert.deepEqual([result.find.seen.x, result.find.seen.y, result.find.seen.z], [hold.frames[0].x, hold.frames[0].y, hold.frames[0].z]);
		assert.ok(body.orders.every((o) => o.type === 'travel_to' && o.args.build === false), `${where}: it walks, and neither digs nor builds`);
		// Straight-line sums per walk can only be shorter than the steps taken.
		const legs = body.orders.reduce((sum, o) => sum + apart(o.from, o.to), 0);
		assert.ok(Math.abs(result.find.covered.walked - legs) <= 1, `${where}: it reports ${result.find.covered.walked} blocks walked of ${legs}`);
	}
});

test('each walk goes to the nearest floor seen so far that is not near a place it already stood', async () => {
	for (let seed = 100; seed < 115; seed++) {
		const { hold, start } = maze(seed), body = new Body(hold, start);
		const stood = [], seen = new Map();
		const look = body.look.bind(body), act = body.act.bind(body);
		body.look = async () => {
			if (!stood.some((s) => apart(s, body.at) < 3)) stood.push({ ...body.at });
			const survey = await look();
			for (const row of body.floors()) seen.set(cell(row.x, row.y, row.z), { x: row.x + 0.5, y: row.y + 1, z: row.z + 0.5 });
			return survey;
		};
		body.act = async (type, args, options) => {
			const frame = hold.frames.find((f) => hold.sees(body.at, f, SIGHT)) ?? null;
			if (frame || body.eyeSearchState.portal.pending.some((p) => p.frame)) assert.deepEqual([args.x, args.y, args.z, args.tolerance], [hold.frames[0].x, hold.frames[0].y, hold.frames[0].z, 3], 'a frame once seen comes first');
			else {
				const left = [...seen.values()].filter((p) => !stood.some((s) => apart(s, p) < 3)).map((p) => apart(p, body.at)).filter((d) => d > 2);
				assert.equal(args.tolerance, 1);
				assert.ok(Math.abs(apart(args, body.at) - Math.min(...left)) < 1e-9, `stronghold ${seed}: walks ${apart(args, body.at)}, the nearest is ${Math.min(...left)}`);
			}
			return act(type, args, options);
		};
		assert.equal((await play(body)).reasonCode, 'FIND_SEEN');
	}
});

test('without a portal room it walks past every floor once, then says there is no passage left', async () => {
	for (let seed = 200; seed < 215; seed++) {
		const { hold, start, rooms } = maze(seed, { frame: false });
		const body = new Body(hold, start), result = await play(body), where = `stronghold ${seed}`;
		assert.equal(result.reasonCode, 'FIND_BLOCKED', `${where}: ${result.message}`);
		assert.match(result.message, /No unvisited observed passage/);
		const stood = [start, ...body.orders.map((o) => o.to)];
		for (const r of rooms) assert.ok(stood.some((s) => apart(s, r) < 6), `${where}: room ${r.i},${r.j} was entered`);
		const asked = body.orders.map((o) => cell(o.args.x, o.args.y, o.args.z));
		assert.equal(new Set(asked).size, asked.length, `${where}: no place is asked for twice`);
	}
});

test('a portal room outside the search circle is left alone', async () => {
	for (let seed = 300; seed < 312; seed++) {
		const { hold, start, last } = maze(seed), within = Math.floor(flat(start, last)) - 5;
		const body = new Body(hold, start);
		const result = await play(body, { within });
		if (body.eyeSearchState.portal.pending.some((p) => p.frame)) assert.fail(`stronghold ${seed}: a frame outside the circle was put on the list`);
		assert.equal(result.reasonCode, 'FIND_BLOCKED', `stronghold ${seed}`);
		assert.ok(body.orders.every((o) => flat(o.to, body.eyeSearchState.portal.origin) <= within + 1));
	}
});

test('floors seen through a window that no walk reaches cost one try each and do not end the search', async () => {
	let tried = 0;
	for (let seed = 400; seed < 420; seed++) {
		const { hold, start, roll } = maze(seed);
		// Pockets of floor beside the start, shut in by bars: seen, never reached.
		const unreachable = Array.from({ length: 6 }, (_, i) => ({ x: start.x + (i % 2 ? 1 : -1) * roll.int(4, 5), y: start.y - 1, z: start.z + (i - 3) * 2, blockId: BRICKS }))
			.filter((b) => !hold.stands(b.x, b.y + 1, b.z));
		const body = new Body(hold, start, { unreachable });
		let result;
		for (let i = 0; i < 6; i++) { result = await play(body); if (result.reasonCode !== 'FIND_BLOCKED') break; }
		assert.equal(result.reasonCode, 'FIND_SEEN', `stronghold ${seed}: ${result.message}`);
		const failed = body.orders.filter((o) => o.result.reasonCode === 'NO_ROUTE');
		tried += failed.length;
		failed.forEach((o, i) => { for (const p of failed.slice(0, i)) assert.ok(apart(o.args, p.args) >= 1.5, `stronghold ${seed}: beside a floor it could not reach it tries again`); });
	}
	assert.ok(tried >= 15, `only ${tried} unreachable floors were tried: the windows do not test anything`);
});

/** A closed room with the frame, lava under it, in solid rock off the start room; passage: an open way to just before its wall. */
function sealed(seed, { drop, passage = false }) {
	const roll = dice(seed), at = { x: roll.int(-9000, 9000), y: roll.int(-30, 40), z: roll.int(-9000, 9000) };
	const hold = new Stronghold(roll, at);
	hold.room(at.x, at.y, at.z, 2);
	const [dx, dz] = roll.pick(SIDES), far = roll.int(passage ? 13 : 10, passage ? 16 : 13), aside = passage ? 0 : roll.int(-1, 1), half = 3;
	const middle = { x: at.x + dx * far + dz * aside, y: at.y - drop, z: at.z + dz * far + dx * aside };
	hold.room(middle.x, middle.y, middle.z, half);
	hold.frame(middle.x + dx, middle.y, middle.z + dz);
	// Behind a passage the pool lies at the room's near edge, four blocks past the end of the way.
	hold.pool = [{ x: middle.x - (passage ? dx * half : 0), y: middle.y - 1, z: middle.z - (passage ? dz * half : 0) }];
	if (passage) hold.corridor(at, { x: at.x + dx * (far - half - 4), z: at.z + dz * (far - half - 4) });
	return { hold, start: at };
}

async function dugTo(scene, seed) {
	const { hold, start } = sealed(seed, scene), body = new Body(hold, start, { hears: true });
	let result;
	for (let i = 0; i < 4; i++) { result = await play(body, { within: 60, timeoutMs: 120_000 }); if (result.reasonCode !== 'FIND_BLOCKED') break; }
	assert.equal(result.reasonCode, 'FIND_SEEN', `room ${seed} ${JSON.stringify(scene)}: ${result.message}`);
	assert.ok(apart(hold.frames[0], body.at) <= 4);
	const digs = body.orders.filter((o) => o.type === 'dig_to'), broken = digs.reduce((sum, o) => sum + o.args.maxBlocks, 0);
	assert.ok(digs.length > 0 && digs.every((o) => o.args.maxBlocks <= 32), 'it digs, a bounded piece at a time');
	return { digs, broken };
}

test('a portal room shut in rock below is dug to by the sound of its lava: stairs first, then level', async () => {
	for (const drop of [5, 7]) for (let seed = 500; seed < 512; seed++) {
		const { digs } = await dugTo({ drop }, seed);
		assert.equal(digs[0].args.pattern, 'stairs_down');
		assert.ok(digs.slice(0, -1).every((o) => o.to.y >= o.args.y || o.args.y === undefined));
	}
});

test('a portal room four blocks past the end of a passage is tunnelled to on the level, when the sound seems near enough', async () => {
	// The sound gives eight directions and whole blocks, so from some passages the lava seems too close or too far for a tunnel.
	let through = 0;
	for (let seed = 600; seed < 630; seed++) {
		const { hold, start } = sealed(seed, { drop: 0, passage: true }), body = new Body(hold, start, { hears: true });
		let result;
		for (let i = 0; i < 4; i++) { result = await play(body, { within: 60, timeoutMs: 120_000 }); if (result.reasonCode !== 'FIND_BLOCKED') break; }
		const digs = body.orders.filter((o) => o.type === 'dig_to');
		assert.ok(digs.every((o) => o.args.pattern === 'tunnel' && o.args.maxBlocks <= 16), `room ${seed}: it digs level, a bounded piece at a time`);
		if (result.reasonCode !== 'FIND_SEEN') continue;
		assert.ok(digs.length > 0 && apart(hold.frames[0], body.at) <= 4, `room ${seed}`);
		through++;
	}
	assert.ok(through >= 14, `only ${through} of 30 rooms were tunnelled to`);
});
