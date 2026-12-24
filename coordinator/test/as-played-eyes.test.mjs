import test from 'node:test';
import assert from 'node:assert/strict';
import { searchFor } from './helpers/checked-body.mjs';
import { eyeLegLong, intersectEyes, trustedCross } from '../src/find-eyes.mjs';

// The way to the stronghold by thrown eyes, played in made-up worlds. The body knows nothing the game would not show it:
// an eye flies its 4 seconds toward the stronghold, is seen only while the body looks that way, and one in five breaks.
const EYE = 'minecraft:ender_eye', GROUND = 64, WATER = 62;

function dice(seed) {
	let state = seed >>> 0;
	const next = () => { state = (state + 0x6D2B79F5) >>> 0; let t = state; t = Math.imul(t ^ (t >>> 15), t | 1); t ^= t + Math.imul(t ^ (t >>> 7), t | 61); return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
	return { next, within: (low, high) => low + next() * (high - low), int: (low, high) => low + Math.floor(next() * (high - low + 1)), chance: (part) => next() < part };
}
const flat = (a, b) => Math.sqrt((a.x - b.x) ** 2 + (a.z - b.z) ** 2);
/** The facing from one spot to another by the game's compass: 0 south, 90 west, 180 north, -90 east. */
const facing = (from, to) => Math.atan2(from.x - to.x, to.z - from.z) / Math.PI * 180;
const turn = (a, b) => { let d = Math.abs(a - b) % 360; if (d > 180) d = 360 - d; return d; };

class World {
	constructor(seed, { cover = 'none', lake = false, blocks = true, eyes = 18, near = 150, far = 1200, first = 0 } = {}) {
		const roll = this.roll = dice(seed), way = roll.within(0, Math.PI * 2), distance = roll.within(near, far);
		const home = this.home = { x: roll.int(-1500, 1500) + 0.5, z: roll.int(-1500, 1500) + 0.5 };
		this.along = { x: Math.cos(way), z: Math.sin(way) };
		this.hold = { x: home.x + this.along.x * distance, y: roll.int(18, 32), z: home.z + this.along.z * distance };
		this.distance = distance;
		// An eye aims at the corner of the start room, at the bottom of the world.
		// The start room and the rooms spread round it.
		this.rooms = [{ ...this.hold, half: 5 }];
		for (let i = 0; i < 14; i++) this.rooms.push({ x: this.hold.x + roll.within(-45, 45), y: this.hold.y + roll.within(-12, 8), z: this.hold.z + roll.within(-45, 45), half: roll.int(4, 7) });
		const middle = distance * roll.within(0.35, 0.65);
		this.lake = lake ? [middle - roll.within(12, 25), middle + roll.within(12, 25)] : null;
		Object.assign(this, { cover, blocks, clock: 0, tick: 0, flights: [], items: [], thrown: 0, broke: 0, drowned: 0, unseen: 0, walked: 0, buried: 0, throwsAt: [], digs: [], first });
		this.o = { player: { x: home.x, y: cover === 'cave' ? 40 : GROUND, z: home.z, yaw: roll.within(-180, 180), health: 20, threats: [] }, world: { dimension: 'minecraft:overworld' },
			inventory: { selectedSlot: 0, items: [{ itemId: EYE, count: eyes, slot: 3 }] }, perception: { events: [] }, blocks: [], items: [], entities: [] };
	}
	get held() { return this.o.inventory.items[0]?.count ?? 0; }
	give(n) { const row = this.o.inventory.items[0]; if (row) row.count += n; else if (n > 0) this.o.inventory.items = [{ itemId: EYE, count: n, slot: 3 }]; if (this.held === 0) this.o.inventory.items = []; }
	wet(at) { if (!this.lake) return false; const s = (at.x - this.home.x) * this.along.x + (at.z - this.home.z) * this.along.z; return s > this.lake[0] && s < this.lake[1]; }
	sky() { const p = this.o.player; return p.y >= WATER - 1 && !(this.cover === 'tree' && flat(p, this.home) < 5); }
	/** Time goes by a game tick at a time: flying eyes move, and the body sees those in front of it. */
	pass(ms) {
		this.clock += ms;
		for (let left = Math.round(ms / 50); left > 0; left--) for (const f of this.flights.filter(f => !f.over)) {
			f.age++;
			// The eye's own motion in the game: it speeds up toward its target, and climbs or sinks faster and faster.
			const to = flat(f, f.end), slow = to < 1 ? 0.8 : 1, pace = (f.pace + (to - f.pace) * 0.0025) * slow;
			f.lift = f.lift * slow + ((f.y < f.end.y ? 1 : -1) - f.lift * slow) * 0.015;
			f.pace = pace;
			if (to > 0) { f.x += (f.end.x - f.x) / to * pace; f.z += (f.end.z - f.z) / to * pace; }
			f.y += f.lift;
			if (this.shows(f)) { f.seen = { x: f.x, y: f.y, z: f.z }; f.seenAge = f.age; f.low = Math.min(f.low, f.y); f.high = Math.max(f.high, f.y); }
			if (f.age < 80) continue;
			f.over = true;
			const watching = f.seenAge >= 80;
			if (f.breaks) this.broke++;
			else if (f.y < GROUND - 1) this.buried++;
			else if (this.wet(f)) this.drowned++;
			else this.items.push({ itemId: EYE, count: 1, stableId: `00000000-0000-4000-8000-${String(this.items.length + 1).padStart(12, '0')}`, x: f.x, y: GROUND, z: f.z });
			if (!watching) this.unseen++;
			const tenth = (v) => Math.round(v * 10) / 10, spot = (at) => ({ x: tenth(at.x), y: tenth(at.y), z: tenth(at.z) }), shown = flat(f.seen, f.from);
			const event = { type: 'eye_of_ender_flight', flightId: f.id, sequence: f.id, from: spot(f.from), to: spot(f.seen), outcome: !watching ? 'unseen' : f.breaks ? 'shattered' : 'dropped' };
			// The game names no heading, length or climb for an eye that hardly moved sideways.
			if (shown >= 0.5) {
				event.yaw = tenth(facing(f.from, f.seen));
				if (watching) event.flewBlocks = tenth(shown); else event.lostFromView = true;
				const climb = f.high - f.from.y > 1 ? 'rose' : f.low - f.from.y < -0.5 ? 'sank' : f.seenAge >= 15 ? 'level' : null;
				if (climb) event.vertical = climb;
			}
			if (event.outcome === 'dropped') Object.assign(event, { droppedAt: { ...spot(f), y: GROUND }, flewBlocks: tenth(shown) });
			this.o.perception.events.push(event);
		}
	}
	/** An eye at hand or in front is in view until it is under the ground. */
	shows(f) { const p = this.o.player; return f.y > Math.min(GROUND, p.y) - 0.3 && (flat(f, p) < 0.5 || turn(facing(p, f), p.yaw) < 50); }
	view() {
		const p = this.o.player, o = this.o;
		p.skyOpen = this.sky();
		p.inWater = this.wet(p) && p.y < GROUND && p.y > WATER - 3;
		o.entities = this.flights.filter(f => !f.over && this.shows(f)).map(f => ({ type: 'minecraft:eye_of_ender', x: f.x, y: f.y, z: f.z }));
		o.items = this.items.filter(i => p.y >= WATER && (flat(i, p) < 3 || flat(i, p) < 20 && turn(facing(p, i), p.yaw) < 50));
		// Bricks show where the way down breaks into a room.
		o.blocks = this.rooms.filter(r => Math.abs(p.x - r.x) <= r.half + 1.5 && Math.abs(p.z - r.z) <= r.half + 1.5 && Math.abs(p.y - r.y) <= 4).slice(0, 1)
			.map(r => ({ blockId: 'minecraft:stone_bricks', x: Math.floor(r.x), y: Math.floor(r.y), z: Math.floor(r.z) }));
		return structuredClone(o);
	}
	step(to) {
		const p = this.o.player;
		if (flat(p, to) > 0.01) p.yaw = facing(p, to);
		this.walked += flat(p, to);
		p.x = to.x; p.z = to.z;
		this.items = this.items.filter(i => { if (p.y < WATER || flat(i, p) > 1) return true; this.give(1); return false; });
	}
	walk(args, tolerance) {
		const p = this.o.player, start = this.clock;
		while (flat(p, args) > tolerance) {
			if (this.clock - start >= (args.timeoutMs ?? Infinity)) return 'TRAVEL_TIMEOUT';
			const d = flat(p, args), pace = Math.min(1, d), next = { x: p.x + (args.x - p.x) / d * pace, z: p.z + (args.z - p.z) / d * pace };
			if (args.boundaryRadius !== undefined && Math.hypot(next.x - args.boundaryX, next.z - args.boundaryZ) > args.boundaryRadius) return 'NO_ROUTE';
			if (!this.blocks && this.wet(next)) return 'OUT_OF_BLOCKS';
			this.step(next); p.y = Math.max(p.y, GROUND);
			this.pass(200);
		}
		return null;
	}
	async act(type, args, options = {}) {
		const p = this.o.player, done = (code) => ({ state: code === null ? 'SUCCEEDED' : 'FAILED', reasonCode: code ?? 'ARRIVED', message: '' });
		if (type === 'control' || type === 'look_at') { p.yaw = args.yaw ?? facing(p, args); this.pass(100); return done(null); }
		if (type === 'wait') { this.pass(args.durationMs); return done(null); }
		if (type === 'select_item' || type === 'select_tool') { this.pass(100); return done(null); }
		if (type === 'use_item') {
			const at = { x: p.x, y: p.y + 0.9, z: p.z }, away = flat(p, this.hold), t = 12 / away;
			const end = away > 12 ? { x: p.x + (this.hold.x - p.x) * t, y: at.y + 8, z: p.z + (this.hold.z - p.z) * t } : { x: this.hold.x, y: 0, z: this.hold.z };
			this.throwsAt.push({ x: p.x, z: p.z, held: this.held, open: this.sky(), away });
			this.flights.push({ id: ++this.thrown, from: at, end, x: at.x, y: at.y, z: at.z, age: 0, pace: 0, lift: 0, low: at.y, high: at.y, seen: at, seenAge: 0, breaks: this.roll.chance(0.2) });
			this.give(-1); this.pass(250);
			return done(null);
		}
		if (type === 'travel_to') {
			if (args.retrace) { this.step(args); p.y = GROUND; this.pass(60_000); return done(null); }
			if (p.y < WATER - 1) return done('NO_ROUTE');
			return done(this.walk(args, Math.max(0.2, args.tolerance - 0.5)));
		}
		if (type === 'move_to') {
			if (this.wet(args) || this.wet(p)) {
				if (args.y > WATER + 0.5 && this.wet(args) || flat(p, args) > 10) return done('NO_STANDABLE_PATH');
				this.step(args); p.y = this.wet(p) ? WATER : GROUND; this.pass(3000);
				return done(null);
			}
			if (Math.abs(args.y - p.y) > 2) return done('NO_STANDABLE_PATH');
			return done(this.walk(args, args.tolerance));
		}
		if (type === 'pick_up_item') {
			const item = this.items.find(i => i.stableId === args.targetSelector);
			if (!item) return done('ITEM_GONE');
			return done(this.walk(item, 0.8));
		}
		if (type === 'dig_to') {
			const side = { east: 1, west: -1 }[args.heading] ?? 1;
			if (args.pattern === 'steep_down') this.digs.push({ x: p.x, z: p.z, y: p.y, side });
			let broken = 0;
			while (args.pattern === 'stairs_up' ? p.y < args.y && !this.sky() : p.y > args.y) {
				if (broken >= args.maxBlocks) return done('DIG_LIMIT_REACHED');
				broken += args.pattern === 'stairs_up' ? 3 : 4;
				this.step({ x: p.x + side, z: p.z });
				p.y += args.pattern === 'stairs_up' ? 1 : -2;
				if (args.pattern === 'stairs_up' && p.y > GROUND) p.y = GROUND;
				this.pass(1500);
				const seen = options.watch?.(this.view());
				if (seen) return { state: 'SUCCEEDED', reasonCode: 'TARGET_SEEN', message: '', seen };
			}
			return done(null);
		}
		throw new Error(`the made-up body cannot ${type}`);
	}
	body() {
		return { eyeSearchState: {}, now: () => this.clock, observe: async () => this.view(), look: async () => { this.pass(2000); return { survey: null }; }, progress: () => {},
			openSky: () => this.cover === 'cave' && this.digs.length === 0 ? null : this.digs.length ? { x: this.digs[0].x, y: GROUND, z: this.digs[0].z } : null,
			act: (type, args, options) => this.act(type, args, options) };
	}
	/** Asks for the stronghold as the AI does: again after a find that ran out of time or came up empty. */
	async play(asks = 5) {
		const body = this.body();
		for (this.asks = 1; this.asks <= asks; this.asks++) {
			this.last = await searchFor({ structure: 'stronghold', throwCap: this.cap ?? 24 }, body);
			if (this.last.reasonCode === 'FIND_SEEN') break;
		}
		return this;
	}
}


const KINDS = { plain: {}, tree: { cover: 'tree' }, cave: { cover: 'cave' }, lake: { lake: true }, swim: { lake: true, blocks: false }, close: { near: 0, far: 100 }, few: { eyes: 13 } };
const played = Promise.all(Object.entries(KINDS).flatMap(([kind, options]) => Array.from({ length: 24 }, (_, i) => new World((i + 1) * 7919, options).play().then(world => Object.assign(world, { kind, seed: i + 1 })))));
const name = (w) => `${w.kind} world ${w.seed}`;

test('the search ends beside a real room of the stronghold, or says honestly why not', async () => {
	const worlds = await played, seen = worlds.filter(w => w.last.reasonCode === 'FIND_SEEN');
	for (const w of seen) {
		const at = w.last.find.seen;
		assert.ok(w.rooms.some(r => Math.floor(r.x) === at.x && Math.floor(r.z) === at.z), `${name(w)}: nothing stands at ${at.x},${at.z}`);
		assert.ok(flat(w.o.player, at) < 14, `${name(w)}: ended ${flat(w.o.player, at)} blocks off`);
	}
	for (const w of worlds.filter(w => !seen.includes(w))) assert.match(`${w.last.reasonCode} ${w.last.find.eyes.stoppedBy}`, /^FIND_(BLOCKED Eye reserve reached|NOT_FOUND Staircase|BUDGET Throw cap)/, name(w));
	for (const kind of Object.keys(KINDS)) assert.ok(seen.filter(w => w.kind === kind).length >= 8, `${kind}: only ${seen.filter(w => w.kind === kind).length} of 24 found`);
});
test('no eye that came down on land in reach is left lying, and none is thrown that the portal needs', async () => {
	const worlds = await played;
	for (const w of worlds) {
		assert.equal(w.items.length, 0, `${name(w)}: ${w.items.length} eyes left lying`);
		assert.equal(w.held, (w.kind === 'few' ? 13 : 18) - w.broke - w.drowned - w.buried, `${name(w)}: eyes held`);
		assert.equal(w.last.find.eyes.eyesLeft, w.held, name(w));
		for (const t of w.throwsAt) {
			assert.ok(t.held >= 12, `${name(w)}: threw with only ${t.held} left`);
			assert.ok(t.open, `${name(w)}: threw under a roof`);
		}
	}
	assert.ok(worlds.reduce((n, w) => n + w.thrown - w.broke - w.drowned - w.buried, 0) > 500, 'too few eyes came down on land to say anything');
});
test('the walk leads to the stronghold and the count of blocks walked is true', async () => {
	for (const w of await played) {
		if (w.kind !== 'swim') assert.ok(w.walked <= w.distance + 750, `${name(w)}: walked ${Math.round(w.walked)} for ${Math.round(w.distance)}`);
		// Straight walks add up to the blocks truly covered; a dig counts from end to end.
		assert.ok(Math.abs(w.last.find.eyes.travelled - w.walked) <= 3, `${name(w)}: says ${w.last.find.eyes.travelled}, walked ${w.walked}`);
		assert.equal(w.last.find.eyes.throwsMade, w.thrown, name(w));
	}
});
test('digs start at the stronghold and go to and fro over it, deeper each time', async () => {
	const dug = (await played).filter(w => w.digs.length > 0);
	assert.ok(dug.length > 60, `only ${dug.length} worlds dug`);
	for (const w of dug) {
		assert.ok(flat(w.digs[0], w.hold) <= 16, `${name(w)}: dug ${Math.round(flat(w.digs[0], w.hold))} blocks from it`);
		for (const dig of w.digs) assert.ok(flat(dig, w.digs[0]) <= 6, `${name(w)}: the digs drift away sideways`);
		for (let i = 1; i < w.digs.length; i++) {
			if (w.digs[i].y > w.digs[i - 1].y) continue;
			assert.equal(w.digs[i].side, -w.digs[i - 1].side, `${name(w)}: two flights the same way`);
			assert.ok(w.digs[i].y <= w.digs[i - 1].y - 6, `${name(w)}: a flight that went ${w.digs[i - 1].y - w.digs[i].y} down`);
		}
	}
});
test('two headings cross where the stronghold is, and only a wide crossing is trusted', () => {
	const roll = dice(77);
	let met = 0, apart = 0, trusted = 0, near = 0;
	for (let i = 0; i < 3000; i++) {
		const hold = { x: roll.within(-900, 900), z: roll.within(-900, 900) }, a = { x: roll.within(-900, 900), y: 64, z: roll.within(-900, 900) }, way = roll.within(0, 7), step = roll.within(1, 120);
		const b = { x: a.x + Math.cos(way) * step, y: 64, z: a.z + Math.sin(way) * step };
		const throwA = { from: a, yaw: facing(a, hold) }, throwB = { from: b, yaw: facing(b, hold) }, angle = turn(throwA.yaw, throwB.yaw), cross = intersectEyes(throwA, throwB);
		if (step < 8) { near++; assert.equal(cross, null, 'two throws from one place cross nowhere'); continue; }
		if (Math.min(angle, 180 - angle) > 1.01) { met++; assert.ok(flat(cross, hold) <= 0.75, `crossing ${JSON.stringify(cross)} for ${JSON.stringify(hold)}`); }
		if (Math.min(angle, 180 - angle) < 0.99) { apart++; assert.equal(cross, null, 'headings side by side cross nowhere'); }
		// Turned right round, one of them looks away from the place where the lines meet.
		assert.equal(intersectEyes(throwA, { from: b, yaw: throwB.yaw + 180 }), null);
		if (Math.abs(step - 24) < 0.01 || Math.abs(Math.min(angle, 180 - angle) - 8) < 0.01) continue;
		const wide = step > 24 && angle > 8 && angle < 172;
		trusted += wide;
		assert.equal(trustedCross(throwA, throwB), wide, `${step.toFixed(1)} apart, ${angle.toFixed(1)} degrees`);
	}
	assert.ok(met > 1000 && apart > 100 && trusted > 200 && near > 60, `${met} ${apart} ${trusted} ${near}`);
	for (const hole of [{ from: undefined }, { yaw: undefined }, { from: { x: 0, z: 0 } }]) {
		const good = { from: { x: 0, y: 64, z: 0 }, yaw: 0 }, other = { from: { x: 100, y: 64, z: 0 }, yaw: 45 };
		assert.equal(trustedCross(good, other), true);
		assert.equal(trustedCross({ ...good, ...hole }, other), false);
		assert.equal(trustedCross(good, { ...other, ...hole }), false);
	}
});
test('a leg stops just short of a crossing ahead, doubles on a steady heading, and is never over 300', () => {
	const roll = dice(78), from = { x: 10, y: 64, z: -20 };
	for (let i = 0; i < 1000; i++) {
		const yaw = roll.within(-180, 180), away = roll.int(5, 700), off = roll.within(-40, 40), side = (yaw + off) * Math.PI / 180;
		if (Math.abs(Math.abs(off) - 10) < 0.1) continue;
		const cross = { x: from.x - Math.sin(side) * away, z: from.z + Math.cos(side) * away }, flight = { from, yaw, vertical: 'rose', flewBlocks: 12, cross, crossBlocks: away };
		const wanted = Math.abs(off) < 10 ? Math.min(300, Math.max(24, away - 16)) : 64;
		assert.equal(eyeLegLong(flight, 3), wanted, `${away} away, ${off.toFixed(1)} degrees off`);
		const { cross: _cross, crossBlocks: _blocks, ...plain } = flight, before = roll.int(30, 300), drift = roll.within(-6, 6);
		assert.equal(eyeLegLong({ ...plain, crossBlocks: away }, 3), 64, 'a length without a place is no crossing');
		assert.equal(eyeLegLong({ ...plain, cross }, 3), 64, 'a place without a length is no crossing');
		if (Math.abs(Math.abs(drift) - 2) > 0.01) assert.equal(eyeLegLong(plain, 3, { yaw: yaw + drift + 360 }, before), Math.abs(drift) < 2 ? Math.min(300, Math.max(64, before * 2)) : 64);
		assert.equal(eyeLegLong(plain, 3, { yaw }, null), 64);
	}
});
