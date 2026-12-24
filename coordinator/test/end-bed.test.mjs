import assert from 'node:assert/strict';
import test from 'node:test';
import { NativeToolRuntime } from '../src/native-tool-runtime.mjs';
import { normalizeMinecraftToolCall } from '../src/native-minecraft-tools.mjs';
import { bedCells, bedStep, endDropsBy } from '../src/end-bed.mjs';
import { LiveTaskViews } from '../src/live-task-view.mjs';
import { runBed } from './helpers/checked-body.mjs';
import { listed, portalRoom } from '../../scripts/quality/lib/portal-room.mjs';
import { immutableGoalSpec } from './fixtures/dynamic-main-fixture.mjs';

// end.bedByPortal: the bed goes down in the End portal's room and is used once before the body steps in.

const ON = { MINEAGEN_END_BED_BY_PORTAL: 'on' };
const it = (id, count = 1, slot = undefined) => ({ itemId: `minecraft:${id}`, count, slot });
const act = (actionType, args) => normalizeMinecraftToolCall('act', { actionType, arguments: args });
const walk = () => act('travel_to', { x: 0, y: 67, z: 6, tolerance: 1, timeoutMs: 10_000 });
/** A portal room: floor at y 63, steps at z 4 to 5, the frame at y 66 round 0,8 with lava under it. */
function room({ filled = 2, wall = () => false, lava = [] } = {}) {
	const rows = [];
	for (let x = -5; x <= 5; x++) for (let z = -5; z <= 11; z++) rows.push({ x, y: 63, z, blockId: 'minecraft:stone_bricks' });
	for (let x = -1; x <= 1; x++) for (const [z, y] of [[4, 64], [5, 65]]) rows.push({ x, y, z, blockId: 'minecraft:stone_brick_stairs' });
	const ring = [-1, 0, 1].flatMap(i => [[-2, i], [2, i], [i, -2], [i, 2]]);
	ring.slice(0, 8).forEach(([dx, dz], i) => rows.push({ x: dx, y: 66, z: 8 + dz, blockId: 'minecraft:end_portal_frame', state: { eye: String(i < filled) } }));
	for (let x = -5; x <= 5; x++) for (let z = -5; z <= 11; z++) if (wall(x, z)) rows.push({ x, y: 64, z, blockId: 'minecraft:stone_bricks' }, { x, y: 65, z, blockId: 'minecraft:stone_bricks' });
	return [...rows, ...lava.map(([x, z]) => ({ x, y: 63, z, blockId: 'minecraft:lava' }))];
}
const sample = (items = [it('ender_eye', 10, 0), it('white_bed', 1, 20)], blocks = room(), extra = {}) => ({ ready: true, observedAtEpochMs: 1000, world: { worldId: 'w', dimension: 'minecraft:overworld' },
	player: { x: 0.5, y: 64, z: 0.5, yaw: 0, health: 20, foodLevel: 20, onGround: true }, position: { x: 0.5, y: 64, z: 0.5 },
	inventory: { selectedSlot: 0, items }, blocks, items: [], entities: [], perception: { events: [] }, ...extra });
const VIEW = { spawn: null, frame: null, worldId: 'w', deaths: 0 };
const step = (tool, o, view = VIEW, env = ON) => bedStep(tool, o, view, env);

test('only in the portal room, with a bed, the eyes to open it, and no respawn set there yet', () => {
	const o = sample();
	assert.deepEqual(step(walk(), o), { bed: 'minecraft:white_bed', at: null, stand: '0,64,0' });
	assert.equal(step(walk(), o, VIEW, {}), null, 'off');
	assert.equal(step(walk(), sample([it('ender_eye', 10, 0)])), null, 'no bed');
	assert.equal(step(walk(), sample([it('ender_eye', 9, 0), it('white_bed', 1, 20)])), null, 'an eye short');
	assert.notEqual(step(walk(), sample(undefined, [], { landmarks: room().filter(b => /frame/.test(b.blockId)) })), null, 'the frame seen from the doorway');
	assert.notEqual(step(walk(), sample([it('ender_eye', 9, 0), it('white_bed', 1, 20)]), { ...VIEW, frame: { set: 3 } }), null, 'the remembered frame holds three');
	assert.notEqual(step(walk(), sample([it('white_bed', 1, 20)]), { ...VIEW, frame: { set: 12, open: true } }), null, 'open already');
	assert.equal(step(walk(), sample(undefined, room().filter(b => !/end_portal/.test(b.blockId)))), null, 'no frame in view');
	assert.equal(step(walk(), sample(undefined, undefined, { world: { worldId: 'w', dimension: 'minecraft:the_end' } })), null, 'beds explode there');
	assert.equal(step(walk(), o, { ...VIEW, spawn: { kind: 'set', dimension: 'minecraft:overworld', x: 3, y: 64, z: 3 } }), null, 'set already');
	assert.notEqual(step(walk(), o, { ...VIEW, spawn: { kind: 'set', dimension: 'minecraft:overworld', x: 900, y: 64, z: 3 } }), null);
	assert.equal(step(walk(), { ...o, player: { ...o.player, threats: [{ type: 'minecraft:silverfish', targeting: true }] } }), null, 'attacked');
	assert.equal(step(normalizeMinecraftToolCall('observe', {}), o), null);
	assert.equal(step(act('wait', { durationMs: 500 }), o), null);
});

test('the bed keeps clear of lava, the steps and the frame, with room to wake up beside it', () => {
	const free = bedCells(sample(), []);
	assert.ok(free.length > 0);
	for (const c of free) assert.ok(c.z <= 2, `beside the steps: ${JSON.stringify(c)}`);
	assert.deepEqual(bedCells(sample(undefined, room({ lava: [[3, 0], [-2, 0], [0, 3], [0, -2]] })), []), []);
	assert.deepEqual(bedCells(sample(undefined, room({ wall: (x, z) => x !== 0 || z !== 0 })), []), [], 'a passage one block wide');
	assert.deepEqual(bedCells(sample(undefined, []), []), [], 'no floor seen');
});

test('in the room as the game builds it a bed goes down beside every stand on the floor but the foot of the steps, and never shuts the doorway', () => {
	const rows = portalRoom(), cells = (x, z) => bedCells(sample(undefined, rows, { player: { x, y: 1, z }, position: { x, y: 1, z } }), []);
	// Where recorded bots stood before they stepped in: before the steps, in the corners by the door, and down both sides of the frame.
	for (const [x, z] of [[5.5, 2.5], [5.5, 1.5], [3.5, 2.5], [7.5, 2.5], [7.5, 3.5], [1.5, 6.5], [1.5, 8.5], [9.5, 7.5], [9.5, 9.5], [1.5, 10.5]]) {
		const found = cells(x, z);
		assert.ok(found.length > 0, `no place from ${x},${z}`);
		for (const c of found) {
			const dx = c.x + 0.5 - x, dz = c.z + 0.5 - z, head = Math.abs(dx) > Math.abs(dz) ? [c.x + Math.sign(dx), c.z] : [c.x, c.z + Math.sign(dz)];
			for (const [bx, bz] of [[c.x, c.z], head]) assert.ok(bx !== 5 || ![-1, 0, 1].includes(bz), `the doorway shut from ${x},${z} by ${JSON.stringify(c)}`);
		}
	}
	const besideSteps = [[3.5, 2.5], [3.5, 4.5], [7.5, 2.5], [2.5, 5.5]].flatMap(([x, z]) => cells(x, z)).filter(c => c.x >= 3 && c.x <= 7 && c.z >= 3);
	assert.deepEqual(besideSteps, [], 'nothing against the steps or under the frame');
	// A gap beyond a wall is floor too, but not the body's.
	const walled = bedCells(sample(undefined, room({ wall: (x, z) => x === 1 && z <= 3 })), []);
	assert.ok(walled.length > 0 && walled.every(c => c.x < 1), JSON.stringify(walled));
	assert.deepEqual(cells(5.5, 3.5), [], 'at the foot of the steps: the next stand will do');
});

function world({ items = [it('ender_eye', 10, 0), it('white_bed', 1, 20)], blocks = room(), sets = true, place = () => true, danger = () => false } = {}) {
	const bag = items.map(row => ({ ...row })), moves = [], events = [], beds = [];
	let hand = 'minecraft:ender_eye', now = 1000;
	const look = () => sample(bag.filter(i => i.count > 0), [...blocks, ...beds], { observedAtEpochMs: now += 50, inventory: { selectedSlot: 0, selectedItem: hand, items: bag.filter(i => i.count > 0) }, perception: { events: [...events] } });
	const run = (type, args) => {
		moves.push({ type, ...args }); now += 50;
		if (type === 'place_block') {
			if (!place(args)) return { state: 'FAILED', reasonCode: 'PLACE_REFUSED' };
			beds.push({ x: args.x, y: args.y, z: args.z, blockId: args.itemId }); bag.find(i => i.itemId === args.itemId).count -= 1; hand = 'minecraft:air';
		} else if (type === 'interact_block') { assert.equal(args.expectedItemId, hand); if (sets) events.push({ type: 'system_message', text: 'Respawn point set', observedAtEpochMs: now }); }
		else if (type === 'select_item') hand = args.itemId;
		else if (type === 'wake_up') return { state: 'FAILED', reasonCode: 'NOT_SLEEPING' };
		return { state: 'SUCCEEDED', reasonCode: 'DONE' };
	};
	return { look, run, moves, beds, body: { act: async (t, a) => run(t, a), observe: async () => look(), blocksNear: async () => look().blocks, interrupted: () => danger(moves) } };
}
const kinds = w => w.moves.map(m => m.type);

test('the bed goes down, is used once, and the eyes are back in hand', async () => {
	const w = world(), done = await runBed({ bed: 'minecraft:white_bed', at: null }, w.body);
	assert.deepEqual([done.ok, done.why], [true, null]);
	assert.deepEqual(kinds(w), ['place_block', 'interact_block', 'wake_up', 'select_item']);
	assert.equal(w.moves.at(-1).itemId, 'minecraft:ender_eye');
});

test('a bed standing there is only used; one that takes no respawn is clicked twice and left; danger stops it', async () => {
	const standing = world(), at = { x: 2, y: 64, z: 0 };
	assert.equal((await runBed({ bed: null, at }, standing.body)).ok, true);
	assert.equal(kinds(standing).includes('place_block'), false);
	const refused = world({ sets: false }), done = await runBed({ bed: 'minecraft:white_bed', at: null }, refused.body);
	assert.deepEqual([done.ok, done.why, kinds(refused).filter(t => t === 'interact_block').length], [false, 'no respawn set', 2]);
	const nowhere = world({ place: () => false }), none = await runBed({ bed: 'minecraft:white_bed', at: null }, nowhere.body);
	assert.deepEqual([none.ok, none.why, kinds(nowhere)], [false, 'PLACE_REFUSED', ['place_block', 'place_block', 'place_block']]);
	const attacked = world({ danger: moves => moves.length > 0 });
	assert.equal((await runBed({ bed: 'minecraft:white_bed', at: null }, attacked.body)).ok, false);
	assert.deepEqual(kinds(attacked), ['place_block']);
});

test('woken by that bed with everything lying in the End, the line says step back in; elsewhere, or with nothing there, it does not', () => {
	const recovery = { lastDeath: { dimensionId: 'minecraft:the_end', x: 60, y: 60, z: 0, cause: 'x was slain by Enderman' }, lastLostInventory: [it('iron_pickaxe')] };
	const known = { spawn: { kind: 'set', dimension: 'minecraft:overworld', x: 2, y: 64, z: 0 } }, o = sample([], undefined, { recovery });
	assert.match(endDropsBy(o, known, ON), /40 blocks from where the portal puts you/);
	assert.equal(endDropsBy(o, known, {}), null);
	assert.equal(endDropsBy(o, { spawn: { ...known.spawn, x: 900 } }, ON), null);
	assert.equal(endDropsBy({ ...o, recovery: { ...recovery, lastLostInventory: [it('dirt')] } }, known, ON), null);
	assert.equal(endDropsBy({ ...o, recovery: { ...recovery, lastDeath: { ...recovery.lastDeath, cause: 'x fell out of the world' } } }, known, ON), null);
	assert.equal(endDropsBy({ ...o, recovery: { ...recovery, dropTicking: { tickedSeconds: 300 } } }, known, ON), null);
});

test('through plan memory: a used bed is known, and after the death the route line leads back in', async () => {
	const goal = { agentId: 'bed', goalRevision: 1, currentGoal: 'beat the game', currentGoalSpec: immutableGoalSpec('beat the game', { type: 'entity_killed_by_agent', entityType: 'minecraft:ender_dragon', afterGoalStart: true }) };
	for (const environment of [ON, {}]) {
		const views = new LiveTaskViews({ environment, now: () => 5000 });
		await views.observe(goal, sample([], undefined, { world: { worldId: 'w', dimension: 'minecraft:the_nether' }, blocks: [] }));
		await views.observe(goal, sample(undefined, [...room(), { x: 2, y: 64, z: 0, blockId: 'minecraft:white_bed' }], { perception: { events: [{ type: 'system_message', text: 'Respawn point set', observedAtEpochMs: 2000 }] } }));
		assert.deepEqual([views.endBedView(goal).spawn?.x, views.endBedView(goal).spawn?.kind], [2, 'set']);
		await views.observe(goal, sample([], undefined, { observedAtEpochMs: 3000, recovery: { lastDeath: { dimensionId: 'minecraft:the_end', x: 60, y: 60, z: 0, cause: 'x was slain by Enderman' }, lastLostInventory: [it('iron_pickaxe')] } }));
		const route = views.continuity(goal).route;
		if (environment === ON) assert.match(route, /step into the End portal again \(what you carried lies in the End, 40 blocks/); else assert.match(route, /wooden_pickaxe/);
	}
});

test('the bed standing by the portal is not asked for again', async () => {
	const goal = { agentId: 'bed', goalRevision: 1, currentGoal: 'beat the game', currentGoalSpec: immutableGoalSpec('beat the game', { type: 'entity_killed_by_agent', entityType: 'minecraft:ender_dragon', afterGoalStart: true }) };
	for (const [environment, asked] of [[ON, false], [{}, true]]) {
		const views = new LiveTaskViews({ environment, now: () => 5000 });
		await views.observe(goal, sample([], undefined, { observedAtEpochMs: 500, world: { worldId: 'w', dimension: 'minecraft:the_nether' }, blocks: [] }));
		await views.observe(goal, sample([it('iron_pickaxe'), it('cooked_beef', 20, 1)], [...room(), { x: 0, y: 66, z: 8, blockId: 'minecraft:end_portal' }, { x: 2, y: 64, z: 0, blockId: 'minecraft:white_bed' }], { perception: { events: [{ type: 'system_message', text: 'Respawn point set', observedAtEpochMs: 900 }] } }));
		const route = views.continuity(goal).route;
		assert.match(route, /enter the End portal/);
		assert.equal(/water bucket, bed\)/.test(route), asked, route);
	}
});

test('through the runtime, in the room as the game builds it and lists it: the bed first, then the order as it was; off, only the order', async t => {
	const rows = portalRoom({ lit: 3 }), stand = { x: 5.5, y: 1, z: 3.5 };
	const record = { agentId: 'bed', provider: 'codex', model: 'gpt-6.1-sol', reasoningEffort: 'low', goalRevision: 1 };
	for (const environment of [ON, {}]) {
		const w = world({ blocks: rows, items: [it('ender_eye', 11, 0), it('white_bed', 1, 20)] }), traces = [], actions = [], at = { ...stand };
		const seen = perKind => { const o = w.look(); return { ...o, player: { ...o.player, ...at }, position: { ...at }, blocks: listed(o.blocks, at, perKind) }; };
		let runtime, n = 0;
		runtime = new NativeToolRuntime({ registry: { get: () => record }, environment, trace: (event, fields) => traces.push({ event, ...fields }), bedMemory: () => VIEW,
			inspectObservation: async (_, tool) => ({ eventSequence: n, entries: seen(Infinity).blocks.slice(tool.offset, tool.offset + 24), coverage: { hasMore: tool.offset + 24 < seen(Infinity).blocks.length, nextOffset: tool.offset + 24 } }),
			bridge: { send: async (type, agentId, payload) => {
				if (type !== 'action_command') return;
				actions.push(payload);
				const result = w.run(payload.actionType, payload.arguments);
				setTimeout(() => runtime.onActionResult(record, { actionId: payload.actionId, goalRevision: 1, executionStarted: true, physicalAttempted: true, ...result }), 1);
			} },
			requestObservation: async () => ({ observation: seen(8), eventSequence: ++n + 1 }) });
		t.after(() => runtime.dispose(record.agentId, 'test_complete'));
		const order = async callId => { runtime.updateObservation(record, seen(8), { eventSequence: ++n + 1 }); return runtime.execute({ agentId: record.agentId, goalRevision: 1, turnId: 't1', callId, tool: walk(), extendLease: () => {} }, record); };
		// The foot of the steps has no room for it: three orders there try nothing and use up nothing.
		for (const id of ['a', 'b', 'c']) await order(id);
		assert.deepEqual(actions.map(a => a.actionType), ['travel_to', 'travel_to', 'travel_to']);
		actions.length = 0; at.z = 2.5;
		const result = await order('d');
		if (environment === ON) {
			assert.deepEqual(actions.map(a => a.actionType), ['place_block', 'interact_block', 'wake_up', 'select_item', 'travel_to']);
			assert.match(result.endBed, /^Set the bed at .* wakes you here/);
			assert.equal(traces.filter(r => r.event === 'native_end_bed' && r.ok).length, 1);
		} else {
			assert.deepEqual(actions.map(a => a.actionType), ['travel_to']);
			assert.equal('endBed' in result, false);
		}
	}
});

test('one sample never lists the floor: the place is read from the block pages', () => {
	const rows = portalRoom(), at = { x: 5.5, y: 1, z: 2.5 }, o = sample(undefined, listed(rows, at), { player: { ...at, health: 20 }, position: at });
	assert.deepEqual(bedCells(o, []), []);
	assert.ok(bedCells(o, listed(rows, at, Infinity).slice(0, 120)).length > 0);
});
