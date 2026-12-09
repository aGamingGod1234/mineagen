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
// find.portalSweep (10 Dec, 8 twelve-eye games): walks to wall tops, surface footing far overhead, a circle that ended short
// of the room and shut iron doors kept 3 of 8 strongholds' rooms unfound.
test('swept, surface footing, far-above spots and wall tops at the feet are not destinations', async () => {
	await withEnv('MINEAGEN_PORTAL_SWEEP', 'on', async () => {
		const b = body();
		b.frontier = () => ({ candidates: [{ x: 5, y: 32, z: 0, footing: 'seen_surface' }, { x: 6, y: 60, z: 0 }] });
		b.o.blocks.push(brick(4, 32));
		const r = await searchFor(target, b, { timeoutMs: 30_000 });
		assert.equal(r.reasonCode, 'FIND_BLOCKED');
		assert.equal(b.calls.length, 0);
	});
	await withEnv('MINEAGEN_PORTAL_SWEEP', undefined, async () => {
		const b = body();
		b.o.blocks.push(brick(4, 32));
		await searchFor(target, b, { timeoutMs: 5_000 });
		assert.equal(b.calls[0]?.args.y, 33, 'off arm: the wall top beside the feet is walked to');
	});
});
test('swept, the circle is at least 96 blocks whatever within the model passed', async () => {
	await withEnv('MINEAGEN_PORTAL_SWEEP', 'on', async () => {
		const b = body();
		b.frontier = () => ({ candidates: [{ x: 60, y: 32, z: 0 }] });
		await searchFor(target, b, { within: 32, timeoutMs: 5_000 });
		assert.equal(b.calls[0]?.args.x, 60.5);
		assert.equal(b.calls[0]?.args.boundaryRadius, 96);
	});
	await withEnv('MINEAGEN_PORTAL_SWEEP', undefined, async () => {
		const b = body();
		b.frontier = () => ({ candidates: [{ x: 60, y: 32, z: 0 }] });
		await searchFor(target, b, { within: 32, timeoutMs: 5_000 });
		assert.equal(b.calls.length, 0);
	});
});
test('swept, a shut iron door in reach is broken and stepped through once', async () => {
	await withEnv('MINEAGEN_PORTAL_SWEEP', 'on', async () => {
		const b = body();
		const door = [{ blockId: 'minecraft:iron_door', x: 3, y: 32, z: 0, state: { open: false } }, { blockId: 'minecraft:iron_door', x: 3, y: 33, z: 0, state: { open: false } }];
		b.o.blocks.push(...door);
		b.after = type => { if (type === 'break_block') b.o.blocks = b.o.blocks.filter(r => r.blockId !== 'minecraft:iron_door'); };
		const r = await searchFor(target, b, { timeoutMs: 60_000 });
		const broke = b.calls.filter(c => c.type === 'break_block');
		assert.equal(broke.length, 1);
		assert.deepEqual([broke[0].args.x, broke[0].args.y, broke[0].args.z], [3, 32, 0]);
		assert.ok(b.calls.some(c => c.type === 'navigate_to'));
		assert.equal(r.find.portal.doorsOpened, 1);
	});
});
test('swept, a seen frame stays a destination after hundreds of later spots, and the pathfinder walks to it', async () => {
	await withEnv('MINEAGEN_PORTAL_SWEEP', 'on', async () => {
		const b = body();
		b.o.blocks.push({ blockId: 'minecraft:end_portal_frame', x: 10, y: 31, z: 0 });
		let round = 0;
		b.frontier = () => ({ candidates: Array.from({ length: 300 }, (_, i) => ({ x: -20 - (i % 20), y: 32, z: 20 + Math.floor(i / 20) + 20 * round })) });
		b.after = () => { round++; b.o.blocks = b.o.blocks.filter(r => r.blockId !== 'minecraft:end_portal_frame'); };
		b.stop = type => type === 'travel_to' ? { state: 'FAILED', reasonCode: 'TRAVEL_TIMEOUT' } : null;
		await searchFor(target, b, { timeoutMs: 20_000 });
		assert.ok(b.eyeSearchState.portal.pending.some(p => p.frame), 'the frame is still a destination');
		assert.ok(b.calls.some(c => c.type === 'navigate_to' && c.args.x === 10), 'the pathfinder walks to the frame');
	});
});
test('swept, a door is opened only once no open passage on this floor is left', async () => {
	await withEnv('MINEAGEN_PORTAL_SWEEP', 'on', async () => {
		const b = body();
		let corridor = [{ x: 12, y: 32, z: 0 }];
		b.frontier = () => ({ candidates: corridor });
		b.o.blocks.push({ blockId: 'minecraft:iron_door', x: 3, y: 32, z: 0, state: { open: false } }, { blockId: 'minecraft:iron_door', x: 3, y: 33, z: 0, state: { open: false } });
		b.after = (type, args) => {
			if (type === 'travel_to') { Object.assign(b.o.player, { x: args.x, y: args.y, z: args.z }); corridor = []; }
			if (type === 'break_block') b.o.blocks = b.o.blocks.filter(r => r.blockId !== 'minecraft:iron_door');
		};
		await searchFor(target, b, { timeoutMs: 60_000 });
		const walk = b.calls.findIndex(c => c.type === 'travel_to' && c.args.x === 12.5);
		const broke = b.calls.findIndex(c => c.type === 'break_block');
		assert.ok(walk >= 0 && broke > walk, 'the corridor is walked before the door is broken');
	});
});
test('swept, the next spot is the one farthest from ground stood on within a leg', async () => {
	await withEnv('MINEAGEN_PORTAL_SWEEP', 'on', async () => {
		const b = body();
		b.frontier = () => ({ candidates: [{ x: 3, y: 32, z: 0 }, { x: 10, y: 32, z: 0 }, { x: 40, y: 32, z: 0 }] });
		await searchFor(target, b, { timeoutMs: 1_500 });
		assert.equal(b.calls[0].args.x, 10.5);
	});
});
test('swept, a near spot the seen-spot walk cannot route to is walked by the pathfinder', async () => {
	for (const value of ['on', undefined]) {
		await withEnv('MINEAGEN_PORTAL_SWEEP', value, async () => {
			const b = body();
			b.frontier = () => ({ candidates: [{ x: 6, y: 32, z: 0 }] });
			b.stop = type => type === 'travel_to' ? { state: 'FAILED', reasonCode: 'NO_ROUTE' } : null;
			b.after = (type, args) => { if (type === 'navigate_to') Object.assign(b.o.player, { x: args.x, y: args.y, z: args.z }); };
			await searchFor(target, b, { timeoutMs: 20_000 });
			const paths = b.calls.filter(c => c.type === 'navigate_to');
			if (value === 'on') { assert.equal(paths.length, 1); assert.equal(b.eyeSearchState.portal.failed.length, 0); }
			else assert.equal(paths.length, 0);
		});
	}
});
test('swept, passages on another level stay destinations after the walk changes level', async () => {
	await withEnv('MINEAGEN_PORTAL_SWEEP', 'on', async () => {
		const b = body();
		// A stair down 10 blocks, and a hall floor 10 above seen far off: both are kept.
		b.frontier = () => ({ candidates: [{ x: 6, y: 22, z: 0 }] });
		b.o.blocks.push(brick(30, 41, 0));
		await searchFor(target, b, { timeoutMs: 3_000 });
		assert.equal(b.calls[0].args.y, 22);
		assert.ok(b.eyeSearchState.portal.pending.some(p => p.y === 42), 'the upper hall floor is still pending from 10 blocks below');
		// The upper floor near the feet (a wall top) is not offered.
		const near = body(); near.o.blocks.push(brick(3, 33, 0));
		await searchFor(target, near, { timeoutMs: 3_000 });
		assert.equal(near.calls.length, 0);
	});
});
