import test from 'node:test';
import assert from 'node:assert/strict';
import { checkedSearchBody, searchFor } from './helpers/checked-body.mjs';
import { routeLine, ROUTE_BYTES } from '../src/skill-fits.mjs';

const target = { block: 'minecraft:end_portal_frame' };
const brick = (x = 0, y = 31, z = 0) => ({ blockId: 'minecraft:stone_bricks', x, y, z });
const frame = (x = 20, y = 32, z = 0) => ({ blockId: 'minecraft:end_portal_frame', x, y, z });
function body({ eyes = 8, x = 0, y = 32, z = 0 } = {}) {
	let clock = 0;
	const o = { player: { x, y, z, health: 20, threats: [] }, world: { dimension: 'minecraft:overworld' },
		blocks: [brick(x, y - 1, z)], inventory: { selectedSlot: 0, items: [{ itemId: 'minecraft:ender_eye', count: eyes, slot: 0 }] } };
	const b = checkedSearchBody({ o, calls: [], eyeSearchState: {}, now: () => clock, observe: async () => structuredClone(o),
		look: async () => { clock += 100; return { survey: {} }; }, frontier: () => ({ candidates: [] }), known: () => ({ blocks: [] }),
		act: async (type, args, options) => {
			b.calls.push({ type, args }); clock += 1000;
			const stop = b.stop?.(type, args);
			if (stop) return stop;
			if (type === 'travel_to') Object.assign(o.player, { x: args.x, y: args.y, z: args.z });
			b.after?.(type, args);
			return { state: 'SUCCEEDED', reasonCode: 'ARRIVED', ...(options?.watch?.(o) ? { seen: options.watch(o) } : {}) };
		},
	});
	return b;
}

test('masonry is not a portal-frame success, including without remaining eyes', async () => {
	for (const eyes of [8, 0]) {
		const b = body({ eyes });
		const r = await searchFor(target, b);
		assert.equal(r.reasonCode, 'FIND_BLOCKED'); assert.equal(r.find.target, 'end_portal_frame');
		assert.equal(r.find.seen, undefined); assert.equal(b.calls.length, 0);
	}
});
test('a far seen or remembered frame requires walking into its room and fresh sight', async () => {
	for (const fresh of [true, false]) {
		const b = body();
		b.known = () => ({ blocks: [frame()] });
		if (fresh) b.o.blocks.push(frame());
		const r = await searchFor(target, b);
		assert.equal(r.reasonCode, fresh ? 'FIND_SEEN' : 'FIND_BLOCKED');
		assert.equal(b.calls[0].type, 'travel_to');
		assert.equal(b.calls[0].args.build, false);
		assert.ok(b.calls[0].args.timeoutMs <= 20_000);
		if (fresh) assert.equal(r.find.seen.id, 'minecraft:end_portal_frame');
	}
});
test('danger retains unvisited destination for resume, with no throw or search reset', async () => {
	for (const code of ['LAVA_AHEAD', 'AIR_RESERVE_REACHED', 'LOW_HEALTH', 'HOSTILE_NEAR']) {
		const b = body(); b.known = () => ({ blocks: [frame()] });
		b.stop = () => ({ state: 'FAILED', reasonCode: code });
		const first = await searchFor(target, b);
		assert.equal(first.reasonCode, 'FIND_DANGER');
		assert.equal(first.find.portal.pending.length, 1);
		b.stop = null; b.after = () => { b.o.blocks = [frame()]; };
		const resumed = await searchFor(target, b);
		assert.equal(resumed.reasonCode, 'FIND_SEEN');
		assert.deepEqual(resumed.find.portal.origin, first.find.portal.origin);
		assert.equal(b.calls.every(c => c.type === 'travel_to'), true);
	}
});
test('fresh danger precedes nearby frame success, stale frames never certify a room', async () => {
	const b = body(); b.o.blocks.push(frame(1)); b.o.player.health = 7;
	assert.equal((await searchFor(target, b)).reasonCode, 'FIND_DANGER'); assert.equal(b.calls.length, 0);
	b.o.player.health = 20; b.o.continuity = { rememberedSections: ['blocks'] };
	assert.equal((await searchFor(target, b)).reasonCode, 'FIND_BLOCKED');
});
test('a frame seen from the passage still needs physical approach into reach', async () => {
	const b = body(); b.o.blocks.push(frame(5));
	assert.equal((await searchFor(target, b)).reasonCode, 'FIND_SEEN');
	assert.equal(b.calls[0].type, 'travel_to');
});
test('portal exploration stays inside within, skips blocked footing, and stops at budget', async () => {
	const b = body(); b.frontier = () => ({ candidates: [{ x: 100, y: 32, z: 0 }, { x: 8, y: 32, z: 0, blocked: true }] });
	assert.equal((await searchFor(target, b, { within: 16 })).reasonCode, 'FIND_BLOCKED');
	assert.equal(b.calls.length, 0);
	assert.equal((await searchFor(target, b, { timeoutMs: 500 })).reasonCode, 'FIND_BUDGET');
});
test('known masonry covering a floor prevents treating its wall as walkable footing', async () => {
	const b = body(); b.o.blocks = [brick(8), brick(8, 32), brick(8, 33), brick(8, 34)];
	assert.equal((await searchFor(target, b)).reasonCode, 'FIND_BLOCKED');
	assert.equal(b.calls.length, 0);
});
test('route tells the model to explore masonry before replacing eyes lost on the journey', () => {
	const b = body(); b.o.ready = true; b.o.observedAtEpochMs = 10;
	b.o.inventory.items.push({ itemId: 'minecraft:iron_pickaxe', count: 1 }, { itemId: 'minecraft:cooked_beef', count: 20 });
	const line = routeLine({ observation: b.o, known: {}, evaluate: () => ({ ok: true }) });
	assert.match(line, /find block end_portal_frame walks observed passages/);
	assert.match(line, /resume after handling danger/);
	assert.ok(Buffer.byteLength(line) <= ROUTE_BYTES);
});
// A twelve-eyes game handed back the same unreachable wall-top spots 3-5 times each for 87 min inside a stronghold.
async function withEnv(name, value, run) {
	const old = process.env[name];
	if (value === undefined) delete process.env[name]; else process.env[name] = value;
	try { return await run(); } finally { if (old === undefined) delete process.env[name]; else process.env[name] = old; }
}
function deadSpotBody() {
	const b = body();
	// The near spot is a wall top: every walk to it fails where it stands. The far one is a real passage.
	b.frontier = () => ({ candidates: [{ x: 3, y: 32, z: 0 }, { x: 9, y: 32, z: 0 }] });
	b.stop = (type, args) => type === 'travel_to' && Math.floor(args.x) === 3 ? { state: 'FAILED', reasonCode: 'NO_ROUTE' } : null;
	return b;
}
const triesAtDeadSpot = b => b.calls.filter(c => c.type === 'travel_to' && Math.floor(c.args.x) === 3).length;
test('a spot the walk could not reach is not offered again, and the next spot is tried in the same call', async () => {
	await withEnv('MINEAGEN_PORTAL_SKIP_FAILED', undefined, async () => {
		const b = deadSpotBody();
		await searchFor(target, b, { timeoutMs: 30_000 });
		await searchFor(target, b, { timeoutMs: 30_000 });
		assert.equal(triesAtDeadSpot(b), 1, 'the dead spot is walked to once across two finds');
		assert.ok(b.calls.some(c => c.type === 'travel_to' && Math.floor(c.args.x) === 9), 'the passage beyond it is walked in the first find');
		assert.equal(b.eyeSearchState.portal.failed.length, 1);
	});
	await withEnv('MINEAGEN_PORTAL_SKIP_FAILED', 'off', async () => {
		const b = deadSpotBody();
		const first = await searchFor(target, b, { timeoutMs: 30_000 });
		assert.equal(first.reasonCode, 'FIND_BLOCKED');
		await searchFor(target, b, { timeoutMs: 30_000 });
		assert.equal(triesAtDeadSpot(b), 2, 'off arm: each find hands back the same dead spot');
		assert.equal(first.find.portal.failed, undefined);
	});
});
test('a search hands back after a few dead spots in one call', async () => {
	await withEnv('MINEAGEN_PORTAL_SKIP_FAILED', undefined, async () => {
		const b = body();
		b.frontier = () => ({ candidates: [3, 6, 9, 12, 15, 18].map(x => ({ x, y: 32, z: 0 })) });
		b.stop = type => type === 'travel_to' ? { state: 'FAILED', reasonCode: 'NO_ROUTE' } : null;
		const r = await searchFor(target, b, { timeoutMs: 60_000 });
		assert.equal(r.reasonCode, 'FIND_BLOCKED');
		assert.equal(b.calls.filter(c => c.type === 'travel_to').length, 4);
		assert.equal(r.find.portal.failed, 4);
	});
});

test('heard lava for the portal-room search: nearest source at or below the feet, from direction and height word, not one given up', async () => {
	const { heardLavaPoint } = await import('../src/find-portal-room.mjs');
	const player = { x: 1536.5, y: 36, z: 688.5, yaw: 0, heard: [
		{ sound: 'block.lava.pop', direction: 'left', elevation: 'above', distance: 6 },
		{ sound: 'block.lava.pop', direction: 'front', elevation: 'below', distance: 14 },
		{ sound: 'block.lava.ambient', direction: 'back', elevation: 'level', distance: 20 },
		{ sound: 'entity.zombie.ambient', direction: 'right', elevation: 'level', distance: 3 }] };
	const room = heardLavaPoint(player);
	assert.ok(Math.abs(room.x - 1536.5) < 1e-9 && room.y === 32 && Math.abs(room.z - 702.5) < 1e-9, 'front is +z at yaw 0, below is 4 down');
	const next = heardLavaPoint(player, [room]);
	assert.ok(Math.abs(next.z - 668.5) < 1e-9 && next.y === 36, 'a given-up source leaves the next one');
	assert.equal(heardLavaPoint({ ...player, heard: [] }), null);
});

test('a dig that stopped on seeing the frame names the cell to tunnel toward when the rows lack it', async () => {
	const { frameSeenAt } = await import('../src/find-portal-room.mjs');
	assert.deepEqual(frameSeenAt('minecraft:end_portal_frame seen at 1535,32,707, 8.8 blocks away (dy+2). At 1532,30,699, tunnel heading south'),
		{ x: 1535, y: 32, z: 707 });
	assert.equal(frameSeenAt('Reached y30. At 1532,30,690'), null);
	assert.equal(frameSeenAt(undefined), null);
});

test('heard-lava digs keep to the search circle and a safety stop from the step after the stairs ends the search', async () => {
	const was = process.env.MINEAGEN_FIND_HEARD_LAVA;
	process.env.MINEAGEN_FIND_HEARD_LAVA = 'on';
	try {
		const b = body({ y: 36 });
		Object.assign(b.o.player, { yaw: 0, heard: [{ sound: 'block.lava.pop', direction: 'front', elevation: 'below', distance: 14 }] });
		let digs = 0;
		b.stop = (type, args) => {
			if (type === 'travel_to') return { state: 'FAILED', reasonCode: 'NO_ROUTE' };
			if (type !== 'dig_to') return null;
			if (++digs === 1) { Object.assign(b.o.player, { y: 33, z: 7 }); return { state: 'FAILED', reasonCode: 'DIG_STOPPED', seen: { lavaLevel: true } }; }
			return { state: 'FAILED', reasonCode: 'LAVA_AHEAD' };
		};
		const r = await searchFor(target, b, { within: 40 });
		assert.equal(r.reasonCode, 'FIND_DANGER');
		const dug = b.calls.filter(c => c.type === 'dig_to');
		assert.equal(dug.length, 2, 'no tunnel after the step down stopped at lava');
		for (const c of dug) assert.equal(c.args.boundaryRadius, 40);
		// The sound is not used up by a danger stop: the resumed search heads for it again.
		const before = b.calls.length;
		Object.assign(b.o.player, { y: 36, z: 0 });
		await searchFor(target, b, { within: 40 });
		assert.ok(b.calls.slice(before).some(c => c.type === 'travel_to' && c.args.z > 10), 'resume walks toward the heard lava');
	} finally {
		if (was === undefined) delete process.env.MINEAGEN_FIND_HEARD_LAVA; else process.env.MINEAGEN_FIND_HEARD_LAVA = was;
	}
});

test('stairs toward heard lava that stop on seeing the frame out of reach tunnel on to it', async () => {
	const was = process.env.MINEAGEN_FIND_HEARD_LAVA;
	process.env.MINEAGEN_FIND_HEARD_LAVA = 'on';
	try {
		const b = body({ y: 36 });
		Object.assign(b.o.player, { yaw: 0, heard: [{ sound: 'block.lava.pop', direction: 'front', elevation: 'below', distance: 14 }] });
		let digs = 0;
		b.stop = (type, args) => {
			if (type === 'travel_to') return { state: 'FAILED', reasonCode: 'NO_ROUTE' };
			if (type !== 'dig_to') return null;
			if (++digs === 1) {
				Object.assign(b.o.player, { y: 33, z: 4 });
				return { state: 'SUCCEEDED', reasonCode: 'TARGET_SEEN', message: 'minecraft:end_portal_frame seen at 0,32,12, 8 blocks away' };
			}
			return { state: 'FAILED', reasonCode: 'LAVA_AHEAD' };
		};
		await searchFor(target, b, { within: 40 });
		const dug = b.calls.filter(c => c.type === 'dig_to');
		assert.ok(dug.length >= 2, 'a second dig follows the sighting');
		assert.deepEqual([dug[1].args.pattern, dug[1].args.x, dug[1].args.z], ['tunnel', 0, 12]);
	} finally {
		if (was === undefined) delete process.env.MINEAGEN_FIND_HEARD_LAVA; else process.env.MINEAGEN_FIND_HEARD_LAVA = was;
	}
});

test('a walk toward heard lava that gets partway before a drop digs stairs from where it stopped', async () => {
	const was = process.env.MINEAGEN_FIND_HEARD_LAVA;
	process.env.MINEAGEN_FIND_HEARD_LAVA = 'on';
	try {
		const b = body({ y: 36 });
		Object.assign(b.o.player, { yaw: 0, heard: [{ sound: 'block.lava.pop', direction: 'front', elevation: 'below', distance: 14 }] });
		b.stop = type => {
			if (type === 'travel_to') { b.o.player.z = 4; return { state: 'FAILED', reasonCode: 'NO_ROUTE' }; }
			return type === 'dig_to' ? { state: 'FAILED', reasonCode: 'LAVA_AHEAD' } : null;
		};
		const r = await searchFor(target, b, { within: 40 });
		assert.equal(r.reasonCode, 'FIND_DANGER');
		assert.equal(b.calls.find(c => c.type === 'dig_to')?.args.pattern, 'stairs_down');
	} finally {
		if (was === undefined) delete process.env.MINEAGEN_FIND_HEARD_LAVA; else process.env.MINEAGEN_FIND_HEARD_LAVA = was;
	}
});
