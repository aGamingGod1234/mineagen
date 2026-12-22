import test from 'node:test';
import assert from 'node:assert/strict';
import { CROSS_SHORT_BLOCKS, LONG_LEG_BLOCKS, SEA_SKIPS, eyeBracket, eyeLeg, eyeLegLong, intersectEyes, seaBiome } from '../src/find-eyes.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { checkedSearchBody, searchFor } from './helpers/checked-body.mjs';
const flight = (extra = {}) => ({ type: 'eye_of_ender_flight', flightId: 17, from: { x: 0, y: 70, z: 0 }, to: { x: -12, y: 75, z: 0 }, yaw: 90, vertical: 'rose', flewBlocks: 12, outcome: 'shattered', ...extra });
function fake({ eyes = 16, event = flight(), skyOpen = true, filled = [] } = {}) {
	let clock = 0;
	const o = { player: { x: 0, y: 70, z: 0, health: 20, skyOpen, threats: [] }, world: { dimension: 'minecraft:overworld' },
		inventory: { selectedSlot: 0, items: [{ itemId: 'minecraft:ender_eye', count: eyes, slot: 11 }] }, perception: { events: [] }, blocks: filled };
	const calls = [];
	const body = checkedSearchBody({ calls, o, eyeSearchState: {}, now: () => clock, observe: async () => structuredClone(o),
		look: async () => ({ survey: {} }), progress: () => {},
		act: async (type, args, options) => {
			calls.push({ type, args }); clock += ['control', 'look_at'].includes(type) ? 100 : 1000;
			if (type === 'use_item') { o.inventory.items[0].count--; }
			if (type === 'wait') o.perception.events.push(event);
			if (type === 'travel_to') { o.player.x = args.x ?? o.player.x; o.player.z = args.z ?? o.player.z; }
			if (type === 'dig_to') {
				o.player.y = args.y;
				if (args.pattern === 'stairs_up') o.player.skyOpen = true;
				else o.blocks = [{ blockId: 'minecraft:stone_bricks', x: 0, y: args.y, z: 0 }];
			}
			if (type === 'pick_up_item') o.inventory.items[0].count++;
			return { state: 'SUCCEEDED', reasonCode: 'ARRIVED', ...(options?.watch?.(o) ? { seen: options.watch(o) } : {}) };
		},
	});
	return body;
}
const target = { structure: 'stronghold', throwCap: 1 };
test('two nonparallel seen headings intersect ahead at the stronghold', () => {
	assert.deepEqual(intersectEyes({ from: { x: 0, z: 0 }, yaw: -45 }, { from: { x: 100, z: 0 }, yaw: 45 }), { x: 50, z: 50 });
	assert.equal(intersectEyes(flight(), flight()), null);
});
test('level eye shortens leg; incomplete short sighting never claims overhead', () => {
	assert.equal(eyeLeg(flight()), 120); assert.equal(eyeLeg(flight({ vertical: 'level' })), 24);
	assert.equal(eyeLeg(flight({ lostFromView: true, flewBlocks: 1 })), 120);
});
test('downward and nearly overhead eyes switch to staircase descent and stop at seen blocks', async () => {
	for (const event of [flight({ vertical: 'sank' }), flight({ flewBlocks: 1 })]) {
		const b = fake({ event }); const r = await searchFor(target, b);
		assert.equal(r.reasonCode, 'FIND_SEEN');
		assert.equal(b.calls.find(c => c.type === 'dig_to').args.pattern, 'steep_down');
		assert.equal(b.calls.some(c => c.args.pattern === 'shaft'), false);
	}
});
test('reserve keeps eleven, accounts for filled frames, and accepts explicit override', async () => {
	const twelve = fake({ eyes: 12 }); await searchFor(target, twelve);
	assert.equal(twelve.calls.filter(c => c.type === 'use_item').length >= 1, true, 'exactly 12 eyes may throw');
	const b = fake({ eyes: 11 }); assert.equal((await searchFor(target, b)).find.eyes.stoppedBy, 'Eye reserve reached');
	assert.equal(b.calls.length, 0);
	const override = fake({ eyes: 11 }); await searchFor({ ...target, allowEyeReserveUse: true }, override);
	assert.equal(override.calls.filter(c => c.type === 'use_item').length, 1);
	const filled = fake({ eyes: 12 }); filled.o.blocks = []; filled.known = () => ({ blocks: [{ blockId: 'minecraft:end_portal_frame', x: 1, y: 30, z: 1, blockState: '{"eye":"true"}' }] });
	await searchFor(target, filled); assert.equal(filled.calls.filter(c => c.type === 'use_item').length, 1);
});
test('walk to visible dropped eye and pick it up before travelling onward', async () => {
	const b = fake({ event: flight({ outcome: 'dropped', droppedAt: { x: -12, y: 70, z: 0 } }) });
	b.o.items = [{ itemId: 'minecraft:ender_eye', stableId: '00000000-0000-4000-8000-000000000001', x: -12, y: 70, z: 0 }];
	const r = await searchFor(target, b);
	assert.equal(r.find.eyes.eyesLeft, 16); assert.equal(r.find.eyes.throws[0].eyesAfterPickup, 16);
	assert.equal(b.calls.find(c => c.type === 'travel_to').args.x, -12);
	assert.ok(b.calls.find(c => c.type === 'pick_up_item'));
});
test('find flags normalize without adding a tool or verb', () => {
	const call = normalizeMinecraftToolCall('do_step', { verb: 'find', target: { ...target, allowEyeReserveUse: true }, why: 'stronghold' });
	assert.equal(call.arguments.throwCap, 1); assert.equal(call.arguments.allowEyeReserveUse, true);
	assert.throws(() => normalizeMinecraftToolCall('do_step', { verb: 'find', target: { ...target, throwCap: 0 }, why: 'x' }));
});
test('unseen flight hands back unknown and never chooses a generic heading', async () => {
	const b = fake();
	const original = b.act;
	b.act = async (...args) => { const result = await original(...args); b.o.perception.events = []; return result; };
	const r = await searchFor(target, b);
	assert.equal(r.reasonCode, 'FIND_BLOCKED'); assert.match(r.message, /heading unknown/);
	assert.equal(b.calls.some(c => c.type === 'travel_to'), false);
});
test('stronghold route states the skill inside ROUTE_BYTES', async () => {
	const { routeLine, ROUTE_BYTES } = await import('../src/skill-fits.mjs');
	const b = fake(); b.o.inventory.items.push({ itemId: 'minecraft:iron_pickaxe', count: 1 }, { itemId: 'minecraft:cooked_beef', count: 20 });
	const line = routeLine({ observation: { ...b.o, ready: true, observedAtEpochMs: 10 }, known: {}, evaluate: () => ({ ok: true }) });
	assert.match(line, /find structure stronghold follows thrown eyes and digs down/);
	assert.ok(Buffer.byteLength(line) <= ROUTE_BYTES);
});
test('eye collected during an interrupted recovery is recognized on the next find', async () => {
	const b = fake({ event: flight({ outcome: 'dropped', droppedAt: { x: -12, y: 70, z: 0 } }) });
	b.o.items = [{ itemId: 'minecraft:ender_eye', stableId: '00000000-0000-4000-8000-000000000001', x: -12, y: 70, z: 0 }];
	const original = b.act; let interrupted = false;
	b.act = async (...args) => {
		const r = await original(...args);
		if (args[0] === 'travel_to' && !interrupted) {
			interrupted = true; b.o.inventory.items[0].count++;
			return { state: 'FAILED', reasonCode: 'NO_ROUTE' };
		}
		return r;
	};
	// The blocked walk collected the eye: the find goes on, counts it back and never walks to that drop again.
	const r = await searchFor(target, b);
	assert.equal(r.reasonCode, 'FIND_BUDGET');
	assert.equal(r.find.eyes.throws[0].eyesAfterPickup, 16); assert.equal(r.find.eyes.eyesLeft, 16);
	assert.equal(b.calls.filter(c => c.type === 'travel_to' && c.args.x === -12).length, 1);
	assert.equal(b.calls.some(c => c.type === 'pick_up_item'), false);
});
test('a drop the body cannot reach is left behind and the find goes on along the heading', async () => {
	const b = fake({ event: flight({ outcome: 'dropped', droppedAt: { x: -12, y: 69, z: 0 } }) });
	b.o.items = [{ itemId: 'minecraft:ender_eye', stableId: '00000000-0000-4000-8000-000000000001', x: -12, y: 69, z: 0 }];
	const original = b.act;
	b.act = async (...args) => {
		if (args[0] === 'travel_to' && args[1].x === -12 && args[1].y === 69) { b.calls.push({ type: args[0], args: args[1] }); return { state: 'FAILED', reasonCode: 'NO_ROUTE' }; }
		return original(...args);
	};
	const r = await searchFor(target, b);
	assert.equal(r.reasonCode, 'FIND_BUDGET'); assert.equal(r.find.eyes.stoppedBy, 'Throw cap reached');
	assert.equal(r.find.eyes.throws[0].recovery, 'not_reached'); assert.equal(r.find.eyes.eyesLeft, 15);
	assert.equal(b.calls.some(c => c.type === 'pick_up_item'), false, 'no pickup from 12 blocks off');
	assert.ok(b.calls.some(c => c.type === 'travel_to' && c.args.x < -50), 'walks the next leg');
});
test('an eye on leaves above that neither the walk nor the pickup can reach is left behind after one step and one pickup try', async () => {
	const b = fake({ event: flight({ outcome: 'dropped', droppedAt: { x: -12, y: 74, z: 0 } }) });
	b.o.items = [{ itemId: 'minecraft:ender_eye', stableId: '00000000-0000-4000-8000-000000000001', x: -12, y: 74, z: 0 }];
	const original = b.act;
	b.act = async (...args) => {
		if (args[0] === 'travel_to' && args[1].y === 74) { b.calls.push({ type: args[0], args: args[1] }); b.o.player.x = -12; return { state: 'FAILED', reasonCode: 'CAVE_OPENING' }; }
		if (args[0] === 'pick_up_item') { b.calls.push({ type: args[0], args: args[1] }); return { state: 'FAILED', reasonCode: 'NO_SEEN_ROUTE' }; }
		return original(...args);
	};
	const r = await searchFor(target, b);
	assert.equal(r.reasonCode, 'FIND_BUDGET'); assert.equal(r.find.eyes.throws[0].recovery, 'not_reached');
	assert.equal(b.calls.filter(c => c.type === 'move_to').length, 1, 'one step onto the spot');
	assert.equal(b.calls.filter(c => c.type === 'pick_up_item').length, 1, 'the pickup by the eye id is tried once before leaving it');
	assert.equal(b.calls.find(c => c.type === 'travel_to' && c.args.y === 74).args.tolerance, 2, 'the walk goes near the eye, not into its cell');
});
test('an eye on leaves above that the walk falls short of is still picked up by its id', async () => {
	const b = fake({ event: flight({ outcome: 'dropped', droppedAt: { x: -12, y: 74, z: 0 } }) });
	b.o.items = [{ itemId: 'minecraft:ender_eye', stableId: '00000000-0000-4000-8000-000000000001', x: -12, y: 74, z: 0 }];
	const original = b.act;
	b.act = async (...args) => {
		if (args[0] === 'travel_to' && args[1].y === 74) { b.calls.push({ type: args[0], args: args[1] }); b.o.player.x = -12; return { state: 'FAILED', reasonCode: 'CAVE_OPENING' }; }
		return original(...args);
	};
	const r = await searchFor(target, b);
	assert.ok(b.calls.find(c => c.type === 'pick_up_item'), 'picked up by id after the walk fell short');
	assert.notEqual(r.find.eyes.throws[0].recovery, 'not_reached');
});
test('a leg out of blocks at water swims the rest, and a flooded tunnel backed out of after ground covered is a leg', async () => {
	const b = fake({ event: flight({ outcome: 'shattered' }) });
	const original = b.act;
	// A lake from x -1 to x -30: travel cannot bridge it with no blocks left; move_to swims across it at the surface.
	b.act = async (...args) => {
		if (args[0] === 'travel_to' && Math.abs(args[1].x) > 50 && b.o.player.x > -30) { b.calls.push({ type: args[0], args: args[1] }); return { state: 'FAILED', reasonCode: 'OUT_OF_BLOCKS' }; }
		if (args[0] === 'move_to') { b.calls.push({ type: args[0], args: args[1] }); b.o.player.x = args[1].x; b.o.player.inWater = b.o.player.x > -30; return { state: 'SUCCEEDED', reasonCode: 'DESTINATION_REACHED' }; }
		return original(...args);
	};
	const r = await searchFor(target, b);
	assert.equal(r.reasonCode, 'FIND_BUDGET', r.message);
	assert.equal(b.calls.filter(c => c.type === 'move_to').length, 4, 'swims 8-block hops until out of the water');
	assert.equal(b.calls.at(-1).type === 'travel_to' || b.calls.some(c => c.type === 'travel_to' && c.args.x === -120 && b.calls.indexOf(c) > b.calls.findIndex(m => m.type === 'move_to')), true);
	const flood = fake({ event: flight({ outcome: 'shattered' }) });
	const plain = flood.act;
	flood.act = async (...args) => {
		if (args[0] === 'travel_to' && Math.abs(args[1].x) > 50) { flood.calls.push({ type: args[0], args: args[1] }); flood.o.player.x -= 40; return { state: 'FAILED', reasonCode: 'TUNNEL_FLOODED' }; }
		return plain(...args);
	};
	const dry = await searchFor(target, flood);
	assert.equal(dry.reasonCode, 'FIND_BUDGET', dry.message);
});
test('find.swimDrop: out of blocks on a bridge 5 above the lake, the hops aim down to the water and swim on (eye room g6)', async () => {
	const run = async (environment) => {
		const saved = process.env.MINEAGEN_FIND_SWIM_DROP;
		if (environment === undefined) delete process.env.MINEAGEN_FIND_SWIM_DROP; else process.env.MINEAGEN_FIND_SWIM_DROP = environment;
		try {
			const b = fake({ event: flight({ outcome: 'shattered' }) });
			const original = b.act;
			// The body stands at y 70 on its own bridge; the lake surface is at y 65, from x -1 to x -30.
			b.act = async (...args) => {
				if (args[0] === 'travel_to' && Math.abs(args[1].x) > 50 && b.o.player.x > -30) { b.calls.push({ type: args[0], args: args[1] }); return { state: 'FAILED', reasonCode: 'OUT_OF_BLOCKS' }; }
				if (args[0] === 'move_to') {
					b.calls.push({ type: args[0], args: args[1] });
					if (b.o.player.inWater !== true && args[1].y > 66) return { state: 'FAILED', reasonCode: 'NO_STANDABLE_PATH' };
					b.o.player.x = args[1].x; b.o.player.y = 65; b.o.player.inWater = b.o.player.x > -30;
					return { state: 'SUCCEEDED', reasonCode: 'DESTINATION_REACHED' };
				}
				return original(...args);
			};
			return { r: await searchFor(target, b), b };
		} finally {
			if (saved === undefined) delete process.env.MINEAGEN_FIND_SWIM_DROP; else process.env.MINEAGEN_FIND_SWIM_DROP = saved;
		}
	};
	const off = await run(undefined);
	assert.equal(off.r.reasonCode, 'FIND_BLOCKED', 'off: hops 1-2 below the feet are air, the find stops at the gap');
	assert.deepEqual(off.b.calls.filter(c => c.type === 'move_to').map(c => c.args.y), [69, 68]);
	const on = await run('on');
	assert.equal(on.r.reasonCode, 'FIND_BUDGET', on.r.message);
	const hops = on.b.calls.filter(c => c.type === 'move_to');
	assert.deepEqual(hops.slice(0, 5).map(c => c.args.y), [69, 68, 67, 66, 65], 'the first hop aims lower until it plans');
	assert.ok(hops.filter(c => c.args.x < -1).length >= 3, 'then swims on across');
});
test('swim hops stay inside the search circle', async () => {
	const b = fake({ event: flight({ outcome: 'shattered' }) });
	b.o.player.x = -25; b.o.player.inWater = true;
	const original = b.act;
	b.act = async (...args) => {
		if (args[0] === 'travel_to' && Math.abs(args[1].x) > 30) { b.calls.push({ type: args[0], args: args[1] }); return { state: 'FAILED', reasonCode: 'OUT_OF_BLOCKS' }; }
		if (args[0] === 'move_to') { b.calls.push({ type: args[0], args: args[1] }); b.o.player.x = args[1].x; b.o.player.z = args[1].z; return { state: 'SUCCEEDED', reasonCode: 'DESTINATION_REACHED' }; }
		return original(...args);
	};
	b.eyeSearchState = { origin: { x: 0, y: 70, z: 0 } };
	await searchFor(target, b, { within: 32 });
	const hops = b.calls.filter(c => c.type === 'move_to');
	assert.ok(hops.length >= 1);
	for (const h of hops) assert.ok(Math.hypot(h.args.x, h.args.z) <= 30.001, `hop to ${h.args.x},${h.args.z} leaves the circle`);
});
test('with no open sky seen yet the body steps out from under cover before digging up', async () => {
	const b = fake({ skyOpen: false });
	const original = b.act;
	b.act = async (...args) => { const r = await original(...args); if (args[0] === 'travel_to' && args[1].z === 6) b.o.player.skyOpen = true; return r; };
	await searchFor(target, b);
	const moves = b.calls.filter(c => c.type === 'travel_to').slice(0, 2).map(c => [c.args.x, c.args.z, c.args.build]);
	assert.deepEqual(moves, [[6, 0, false], [0, 6, false]]);
	assert.equal(b.calls.some(c => c.type === 'dig_to' && c.args.pattern === 'stairs_up'), false);
	assert.equal(b.calls.filter(c => c.type === 'use_item').length, 1);
	// Open sky remembered only right here (seen before a teleport) still steps out first.
	const here = fake({ skyOpen: false }); here.openSky = () => ({ x: 1, y: 75, z: 0 });
	const plain = here.act;
	here.act = async (...args) => { const r = await plain(...args); if (args[0] === 'travel_to' && args[1].x === 6) here.o.player.skyOpen = true; return r; };
	await searchFor(target, here);
	assert.equal(here.calls.some(c => c.type === 'dig_to' && c.args.pattern === 'stairs_up'), false);
});
test('a pickup with no way to the eye leaves it behind and the find goes on', async () => {
	const b = fake({ event: flight({ outcome: 'dropped', droppedAt: { x: -12, y: 73, z: 0 } }) });
	b.o.items = [{ itemId: 'minecraft:ender_eye', stableId: '00000000-0000-4000-8000-000000000001', x: -12, y: 73, z: 0 }];
	const original = b.act;
	b.act = async (...args) => {
		if (args[0] === 'pick_up_item') { b.calls.push({ type: args[0], args: args[1] }); return { state: 'FAILED', reasonCode: 'NO_SEEN_ROUTE' }; }
		return original(...args);
	};
	const r = await searchFor(target, b);
	assert.equal(r.reasonCode, 'FIND_BUDGET', r.message); assert.equal(r.find.eyes.throws[0].recovery, 'not_reached');
	assert.equal(b.calls.filter(c => c.type === 'pick_up_item').length, 1);
});
test('a walk to an eye whose tunnel floods, backed out of dry, leaves the eye instead of ending the find as danger', async () => {
	const b = fake({ event: flight({ outcome: 'dropped', droppedAt: { x: -12, y: 69, z: 0 } }) });
	b.o.items = [{ itemId: 'minecraft:ender_eye', stableId: '00000000-0000-4000-8000-000000000001', x: -12, y: 69, z: 0 }];
	const original = b.act;
	b.act = async (...args) => {
		if (args[0] === 'travel_to' && args[1].y === 69) { b.calls.push({ type: args[0], args: args[1] }); return { state: 'FAILED', reasonCode: 'TUNNEL_FLOODED' }; }
		return original(...args);
	};
	const r = await searchFor(target, b);
	assert.equal(r.reasonCode, 'FIND_BUDGET', r.message); assert.equal(r.find.eyes.throws[0].recovery, 'not_reached');
});
test('a leg that covered ground before water it cannot bridge still counts as a leg', async () => {
	const b = fake({ event: flight({ outcome: 'shattered' }) });
	const original = b.act;
	b.act = async (...args) => {
		const from = b.o.player.x, result = await original(...args);
		if (args[0] === 'wait') b.o.perception.events = [flight({ outcome: 'shattered', flightId: 17 + b.calls.filter(c => c.type === 'use_item').length, from: { x: from, y: 70, z: 0 }, to: { x: from - 12, y: 75, z: 0 } })];
		// Every leg stops 40 blocks on, at the shore.
		if (args[0] === 'travel_to' && Math.abs(args[1].x - from) > 50) { b.o.player.x = from - 40; return { state: 'FAILED', reasonCode: 'BUILD_FAILED' }; }
		return result;
	};
	const r = await searchFor({ ...target, throwCap: 2 }, b);
	assert.equal(r.reasonCode, 'FIND_BUDGET', r.message); assert.equal(r.find.eyes.throwsMade, 2);
	assert.equal(r.find.eyes.throws[1].from.x, -40);
	const stuck = fake({ event: flight({ outcome: 'shattered' }) });
	stuck.act = async (type, args) => { stuck.calls.push({ type, args }); if (type === 'use_item') stuck.o.inventory.items[0].count--; if (type === 'wait') stuck.o.perception.events.push(flight({ outcome: 'shattered' }));
		return type === 'travel_to' ? { state: 'FAILED', reasonCode: 'BUILD_FAILED' } : { state: 'SUCCEEDED', reasonCode: 'ARRIVED' }; };
	const blocked = await searchFor({ ...target, throwCap: 2 }, stuck);
	assert.equal(blocked.reasonCode, 'FIND_BLOCKED', 'a leg that went nowhere still hands back');
});

test('opposed bearings bracket the dig area and later rising legs shorten', () => {
 assert.equal(eyeLeg({ vertical: 'rose' }, 2), 64);
 assert.deepEqual(eyeBracket(null, { from: { x: 0, z: 0 }, yaw: 90 }, { from: { x: -32, z: 0 }, yaw: -90 }), { a: { x: 0, z: 0 }, b: { x: -32, z: 0 } });
});
async function withEnv(name, value, run) {
	const old = process.env[name];
	if (value === undefined) delete process.env[name]; else process.env[name] = value;
	try { return await run(); } finally { if (old === undefined) delete process.env[name]; else process.env[name] = old; }
}
// Every throw flies on the same bearing (yaw 90, toward -x) from where the body stands, and breaks.
function bearingBody(extra = () => ({})) {
	const b = fake();
	let id = 100;
	const original = b.act;
	b.act = async (type, args, options) => {
		if (type === 'wait') { b.calls.push({ type, args }); b.o.perception.events.push(flight({ flightId: ++id, from: { ...b.o.player }, ...extra(b) })); return { state: 'SUCCEEDED', reasonCode: 'DONE' }; }
		return original(type, args, options);
	};
	return b;
}
const legsOf = b => {
	const out = [];
	let from = null;
	for (const c of b.calls) {
		if (c.type === 'use_item') from = c.at;
		if (c.type === 'travel_to' && from) { out.push(Math.round(Math.hypot(c.args.x - from.x, c.args.z - from.z))); from = null; }
	}
	return out;
};
function recordThrowSpots(b) {
	const inner = b.act;
	b.act = async (type, args, options) => {
		const r = await inner(type, args, options);
		if (type === 'use_item') b.calls.at(-1).at = { x: b.o.player.x, z: b.o.player.z };
		return r;
	};
}
test('throws that keep one bearing double the leg up to 300 blocks; off keeps 120 then 64', async () => {
	await withEnv('MINEAGEN_EYE_LONG_LEGS', undefined, async () => {
		const b = bearingBody(); recordThrowSpots(b);
		await searchFor({ structure: 'stronghold', throwCap: 4 }, b, { timeoutMs: 120_000, within: 2000 });
		assert.deepEqual(legsOf(b), [120, 240, 300, 300]);
	});
	await withEnv('MINEAGEN_EYE_LONG_LEGS', 'off', async () => {
		const b = bearingBody(); recordThrowSpots(b);
		await searchFor({ structure: 'stronghold', throwCap: 4 }, b, { timeoutMs: 120_000, within: 2000 });
		assert.deepEqual(legsOf(b), [120, 64, 64, 64]);
	});
});
test('a crossing along the heading sizes the leg; one off to the side does not', async () => {
	await withEnv('MINEAGEN_EYE_LONG_LEGS', undefined, async () => {
		assert.equal(eyeLegLong(flight({ cross: { x: -800, z: 10 }, crossBlocks: 800 }), 1), LONG_LEG_BLOCKS);
		assert.equal(eyeLegLong(flight({ cross: { x: -100, z: 0 }, crossBlocks: 100 }), 2), 100 - CROSS_SHORT_BLOCKS);
		assert.equal(eyeLegLong(flight({ cross: { x: -100, z: 400 }, crossBlocks: 412 }), 1), 120);
		assert.equal(eyeLegLong(flight({ vertical: 'sank', cross: { x: -800, z: 0 }, crossBlocks: 800 }), 1), 0);
	});
});
test('the search circle counts from the newest throw with long legs, from the first without', async () => {
	for (const [value, expected] of [[undefined, 512 + 120], ['off', 512]]) {
		await withEnv('MINEAGEN_EYE_LONG_LEGS', value, async () => {
			const b = bearingBody();
			await searchFor({ structure: 'stronghold', throwCap: 2 }, b, { timeoutMs: 120_000 });
			const second = b.calls.filter(c => c.type === 'travel_to')[1];
			assert.equal(Math.round(second.args.boundaryRadius), expected);
		});
	}
});
test('over the sea it walks on along the heading instead of throwing, at most three times in a row', async () => {
	await withEnv('MINEAGEN_EYE_LONG_LEGS', undefined, async () => {
		const b = bearingBody(); b.o.world.biome = 'minecraft:deep_ocean';
		await searchFor({ structure: 'stronghold', throwCap: 2 }, b, { timeoutMs: 120_000, within: 2000 });
		const throws = b.calls.map((c, i) => c.type === 'use_item' ? i : -1).filter(i => i >= 0);
		assert.equal(throws.length, 2);
		const between = b.calls.slice(throws[0], throws[1]).filter(c => c.type === 'travel_to');
		assert.equal(between.length, 1 + SEA_SKIPS, 'the bearing leg, then three sea legs before the next throw');
	});
	await withEnv('MINEAGEN_EYE_LONG_LEGS', 'off', async () => {
		const b = bearingBody(); b.o.world.biome = 'minecraft:deep_ocean';
		await searchFor({ structure: 'stronghold', throwCap: 2 }, b, { timeoutMs: 120_000, within: 2000 });
		const throws = b.calls.map((c, i) => c.type === 'use_item' ? i : -1).filter(i => i >= 0);
		assert.equal(b.calls.slice(throws[0], throws[1]).filter(c => c.type === 'travel_to').length, 1);
	});
	assert.equal(seaBiome('minecraft:river'), true); assert.equal(seaBiome('minecraft:beach'), false); assert.equal(seaBiome('minecraft:lukewarm_ocean'), true);
});
test('once opposed throws bracket the area, the next eye is thrown from the bracket middle even over the sea', async () => {
	await withEnv('MINEAGEN_EYE_LONG_LEGS', undefined, async () => {
		// Throws alternate bearing (toward -x, then +x), so the second one brackets the area; then the body is over the sea.
		let n = 0;
		const b = bearingBody(() => ({ yaw: n++ % 2 ? -90 : 90 }));
		const inner = b.act;
		b.act = async (type, args, options) => {
			const r = await inner(type, args, options);
			if (type === 'use_item' && b.calls.filter(c => c.type === 'use_item').length === 2) b.o.world.biome = 'minecraft:ocean';
			return r;
		};
		await searchFor({ structure: 'stronghold', throwCap: 3 }, b, { timeoutMs: 120_000, within: 2000 });
		const throws = b.calls.map((c, i) => c.type === 'use_item' ? i : -1).filter(i => i >= 0);
		assert.equal(throws.length, 3);
		const walks = b.calls.slice(throws[1], throws[2]).filter(c => c.type === 'travel_to').map(c => Math.round(c.args.x));
		assert.deepEqual(walks, [-60], 'to the bracket middle, then throw: sea legs would leave the bracket');
	});
});
test('find.unseenHeading: a flight back with no heading walks on along the last shown heading, or throws again; off refuses on every find', async () => {
	// Thrown from water: the receipt's eye was lost from view 0.4 blocks out and carries no yaw.
	const headless = b => ({ yaw: undefined, outcome: 'unseen', lostFromView: true, vertical: undefined, flewBlocks: undefined, to: { x: b.o.player.x + 0.4, y: 70, z: b.o.player.z } });
	let n = 0;
	const secondHeadless = b => (++n % 2 === 0 ? headless(b) : {});
	await withEnv('MINEAGEN_FIND_UNSEEN_HEADING', 'off', async () => {
		n = 0;
		const b = bearingBody(secondHeadless);
		const first = await searchFor({ structure: 'stronghold', throwCap: 3 }, b, { timeoutMs: 120_000, within: 2000 });
		assert.equal(first.reasonCode, 'FIND_BLOCKED'); assert.match(first.message, /Eye heading not observed/);
		const calls = b.calls.length;
		const again = await searchFor({ structure: 'stronghold', throwCap: 3 }, b, { timeoutMs: 120_000, within: 2000 });
		assert.match(again.message, /Eye heading not observed/, 'the next find refuses on the same throw');
		assert.equal(b.calls.slice(calls).some(c => ['use_item', 'travel_to'].includes(c.type)), false);
	});
	await withEnv('MINEAGEN_FIND_UNSEEN_HEADING', 'on', async () => {
		n = 0;
		const b = bearingBody(secondHeadless); recordThrowSpots(b);
		const r = await searchFor({ structure: 'stronghold', throwCap: 3 }, b, { timeoutMs: 120_000, within: 2000 });
		assert.doesNotMatch(r.message, /Eye heading not observed/);
		const spots = b.calls.filter(c => c.type === 'use_item').map(c => c.at);
		assert.equal(spots.length, 3, 'walks on after the headless throw and throws the third eye');
		assert.ok(spots[2].x < spots[1].x - 30 && Math.abs(spots[2].z - spots[1].z) < 1, 'along the first throw\'s heading (yaw 90, toward -x)');
	});
	// No heading shown yet, afloat: leave the water first, throw once more, and stop throwing at that spot after a second
	// headless throw.
	for (const afloat of [true, false]) await withEnv('MINEAGEN_FIND_UNSEEN_HEADING', 'on', async () => {
		const b = bearingBody(headless);
		b.o.player.inWater = afloat;
		const inner = b.act;
		b.act = async (type, args, options) => {
			if (type === 'escape') { b.calls.push({ type, args }); b.o.player.inWater = false; b.o.player.x += 2; return { state: 'SUCCEEDED', reasonCode: 'ESCAPED' }; }
			return inner(type, args, options);
		};
		const r = await searchFor({ structure: 'stronghold', throwCap: 8 }, b, { timeoutMs: 120_000, within: 2000 });
		const kinds = b.calls.filter(c => ['use_item', 'escape', 'travel_to'].includes(c.type)).map(c => c.type);
		assert.deepEqual(kinds, afloat ? ['use_item', 'escape', 'travel_to', 'use_item'] : ['use_item', 'travel_to', 'use_item'], 'out of the water, a walk off the spot, then one more throw');
		assert.equal(r.reasonCode, 'FIND_BLOCKED'); assert.match(r.message, /Eye heading not observed twice/);
		const calls = b.calls.length;
		const again = await searchFor({ structure: 'stronghold', throwCap: 8 }, b, { timeoutMs: 120_000, within: 2000 });
		assert.match(again.message, /twice/);
		assert.equal(b.calls.slice(calls).some(c => ['use_item', 'escape', 'travel_to'].includes(c.type)), false, 'no more eyes after two headless throws at that spot');
		// The AI walks off as told: the next find throws once from there, not again from the same place.
		b.o.player.x += 30;
		const elsewhere = await searchFor({ structure: 'stronghold', throwCap: 8 }, b, { timeoutMs: 120_000, within: 2000 });
		assert.match(elsewhere.message, /twice/);
		assert.equal(b.calls.slice(calls).filter(c => c.type === 'use_item').length, 1, 'one more eye from the new spot');
		// Afloat there is no throw: the refusal stands.
		b.o.player.x += 30; b.o.player.inWater = true;
		await searchFor({ structure: 'stronghold', throwCap: 8 }, b, { timeoutMs: 120_000, within: 2000 });
		assert.equal(b.calls.slice(calls).filter(c => c.type === 'use_item').length, 1);
	});
	// The AI walks to and fro between two spots that both hid an eye: no third eye from either.
	const eyesThrown = b => b.calls.filter(c => c.type === 'use_item').length;
	const search = b => searchFor({ structure: 'stronghold', throwCap: 32, allowEyeReserveUse: true }, b, { timeoutMs: 120_000, within: 2000 });
	await withEnv('MINEAGEN_FIND_UNSEEN_HEADING', 'on', async () => {
		const b = bearingBody(headless), first = { x: b.o.player.x, z: b.o.player.z };
		await search(b);
		const second = { x: b.o.player.x, z: b.o.player.z };
		assert.equal(eyesThrown(b), 2);
		for (const spot of [first, second, first, second]) { Object.assign(b.o.player, spot); await search(b); }
		assert.equal(eyesThrown(b), 2, 'a spot that hid an eye never gets another');
		// New ground each time: four hidden eyes in all, then no more.
		let last;
		for (let i = 1; i <= 6; i++) { b.o.player.x += 30; last = await search(b); }
		assert.equal(eyesThrown(b), 4);
		assert.match(last.message, /not observed 4 times/);
	});
	// Under a tree beside such a spot, the bot's own walk back to open sky ends on it: no eye there either.
	await withEnv('MINEAGEN_FIND_UNSEEN_HEADING', 'on', async () => {
		const b = bearingBody(headless);
		await search(b);
		const sky = { x: b.o.player.x, y: b.o.player.y, z: b.o.player.z };
		b.openSky = () => sky;
		const inner = b.act;
		b.act = async (type, args, options) => { const result = await inner(type, args, options);
			if (type === 'travel_to') b.o.player.skyOpen = Math.hypot(b.o.player.x - sky.x, b.o.player.z - sky.z) < 2; return result; };
		for (let i = 0; i < 4; i++) { b.o.player.x = sky.x + 6; b.o.player.skyOpen = false; await search(b); }
		assert.equal(eyesThrown(b), 2);
		// Walked off into water instead: no eye from there.
		b.o.player.x = sky.x + 40; b.o.player.skyOpen = true; b.o.player.inWater = true;
		await search(b);
		assert.equal(eyesThrown(b), 2);
	});
	// One hides, the later ones are never seen in flight: they count toward the four as well.
	await withEnv('MINEAGEN_FIND_UNSEEN_HEADING', 'on', async () => {
		const b = bearingBody(headless);
		const inner = b.act;
		b.act = async (type, args, options) => type === 'wait' && eyesThrown(b) > 1 ? (b.calls.push({ type, args }), { state: 'SUCCEEDED', reasonCode: 'WAITED' }) : inner(type, args, options);
		let last;
		for (let i = 0; i < 8; i++) last = await search(b);
		assert.equal(eyesThrown(b), 4);
		assert.match(last.message, /not observed 4 times/);
	});
	// Walled in on every side: one throw, four short walks tried once, no second eye.
	await withEnv('MINEAGEN_FIND_UNSEEN_HEADING', 'on', async () => {
		const b = bearingBody(headless);
		const inner = b.act;
		b.act = async (type, args, options) => type === 'travel_to' ? (b.calls.push({ type, args }), { state: 'FAILED', reasonCode: 'NO_ROUTE' }) : inner(type, args, options);
		const r = await searchFor({ structure: 'stronghold', throwCap: 8 }, b, { timeoutMs: 120_000, within: 2000 });
		assert.equal(b.calls.filter(c => c.type === 'use_item').length, 1);
		assert.match(r.message, /no open dry ground/);
		const walks = b.calls.filter(c => c.type === 'travel_to').length;
		assert.ok(walks >= 1 && walks <= 4);
		await searchFor({ structure: 'stronghold', throwCap: 8 }, b, { timeoutMs: 120_000, within: 2000 });
		assert.equal(b.calls.filter(c => c.type === 'travel_to').length, walks, 'the walks are tried once');
		assert.equal(b.calls.filter(c => c.type === 'use_item').length, 1);
	});
	// Three sides blocked, the fourth open: a blocked side is not the end of the walk-off, the next side is tried.
	await withEnv('MINEAGEN_FIND_UNSEEN_HEADING', 'on', async () => {
		const b = bearingBody(headless);
		const inner = b.act;
		let walks = 0;
		b.act = async (type, args, options) => type === 'travel_to' && ++walks <= 3 ? (b.calls.push({ type, args }), { state: 'FAILED', reasonCode: 'NO_ROUTE' }) : inner(type, args, options);
		await searchFor({ structure: 'stronghold', throwCap: 8 }, b, { timeoutMs: 120_000, within: 2000 });
		assert.ok(walks >= 4, 'all four sides tried');
		assert.equal(b.calls.filter(c => c.type === 'use_item').length, 2, 'the open fourth side gets the second throw');
	});
	await withEnv('MINEAGEN_FIND_UNSEEN_HEADING', 'on', async () => {
		const b = bearingBody(headless);
		b.o.player.inWater = true;
		const inner = b.act;
		b.act = async (type, args, options) => type === 'escape' ? (b.calls.push({ type, args }), { state: 'FAILED', reasonCode: 'ESCAPE_NO_SHORE' }) : inner(type, args, options);
		const r = await searchFor({ structure: 'stronghold', throwCap: 8 }, b, { timeoutMs: 120_000, within: 2000 });
		assert.equal(b.calls.filter(c => c.type === 'use_item').length, 1, 'no shore: no second throw from the water');
		assert.equal(r.reasonCode, 'FIND_BLOCKED');
		const again = await searchFor({ structure: 'stronghold', throwCap: 8 }, b, { timeoutMs: 120_000, within: 2000 });
		assert.equal(b.calls.filter(c => c.type === 'use_item').length, 1);
		assert.match(again.message, /no open dry ground/);
	});
});
