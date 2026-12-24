import test from 'node:test';
import assert from 'node:assert/strict';
import { usesItem, flightKeys, eyePickupLine } from '../src/eye-pickup.mjs';
import { pickUpThrownEye } from './helpers/checked-body.mjs';

const EYE = 'minecraft:ender_eye';
const inv = n => ({ items: n > 0 ? [{ itemId: EYE, count: n }] : [] });

// A body on flat ground: the thrown eye flies 12 blocks along +z and drops at 0,64,12 (or shatters, or flies unseen).
function fakeBody({ outcome = 'dropped', droppedAt = { x: 0, y: 64, z: 12 }, hostile = false, eyes = 4, seenDrop = true, frame = false, walkFails = false, unseen = false, stopShort = 1, reach = Infinity, player = {} } = {}) {
	let t = 0, held = eyes - 1, at = { x: 0, y: 64, z: 0 }, lying = outcome === 'dropped' && !frame;
	const acts = [];
	let turned = false;
	const flight = { type: 'eye_of_ender_flight', flightId: 7, from: { x: 0, y: 65.5, z: 0 }, yaw: 0, outcome, ...(outcome === 'dropped' ? { droppedAt } : {}) };
	return {
		acts,
		now: () => t,
		observe: async () => ({
			player: { ...at, health: 20, ...player }, inventory: inv(held),
			...(frame ? { blocks: [{ blockId: 'minecraft:end_portal_frame', x: 1, y: 64, z: 1 }] } : {}),
			entities: [...(t < 3000 && !frame && !unseen ? [{ type: 'minecraft:eye_of_ender', x: 0, y: 66, z: 1 + t / 300 }] : []), ...(hostile ? [{ type: 'minecraft:zombie', hostile: true, x: 3, y: 64, z: 0, distance: 3 }] : [])],
			threats: hostile ? { entries: [{ type: 'minecraft:zombie', distance: 3 }] } : undefined,
			items: lying && seenDrop && (!unseen || turned) ? [{ itemId: EYE, stableId: '6f1cd12f-2aa0-4a2b-b03b-d586a57a973f', ...droppedAt }] : [],
			perception: { events: t >= 4000 && !frame && !unseen ? [flight] : [] },
		}),
		act: async (type, args) => {
			acts.push(type);
			if (type === 'look_at' && args.z > 6) turned = true;
			t += type === 'wait' ? args.durationMs : type === 'travel_to' ? 3000 : 500;
			if (type === 'travel_to' && walkFails) return { state: 'FAILED', reasonCode: 'NO_ROUTE' };
			if (type === 'travel_to') at = { x: args.x, y: 64, z: args.z - stopShort };
			if (type === 'navigate_to') at = { x: args.x, y: 64, z: args.z };
			if (type === 'travel_to' && lying && Math.hypot(droppedAt.x - args.x, droppedAt.z - args.z) < 1 && !seenDrop) { lying = false; held += 1; }
			if (type === 'pick_up_item' && lying && Math.hypot(droppedAt.x - at.x, droppedAt.z - at.z) <= reach) { lying = false; held += 1; }
			return { state: 'SUCCEEDED' };
		},
	};
}

test('only an act or sequence with a use_item step may throw', () => {
	assert.equal(usesItem({ kind: 'action', actionType: 'use_item' }), true);
	assert.equal(usesItem({ kind: 'sequence', actions: [{ actionType: 'select_item' }, { actionType: 'use_item' }] }), true);
	assert.equal(usesItem({ kind: 'action', actionType: 'travel_to' }), false);
	assert.equal(usesItem({ kind: 'do_step', verb: 'find' }), false);
});

test('a dropped eye in view is walked to and picked up (eyes back to 4)', async () => {
	const body = fakeBody();
	const out = await pickUpThrownEye(body, { eyesBefore: 4, flightsBefore: [] });
	assert.equal(out.outcome, 'picked_up');
	assert.equal(out.eyesHeld, 4);
	assert.ok(body.acts.includes('travel_to') && body.acts.includes('pick_up_item'));
	assert.ok(out.seconds < 45);
	assert.match(eyePickupLine(out), /picked the dropped eye back up; eyes held 4/);
});

test('an eye dropped out of view is fetched by walking to where it dropped', async () => {
	const out = await pickUpThrownEye(fakeBody({ seenDrop: false }), { eyesBefore: 4, flightsBefore: [] });
	assert.equal(out.outcome, 'picked_up');
});

test('a shattered eye is not walked after', async () => {
	const body = fakeBody({ outcome: 'shattered' });
	const out = await pickUpThrownEye(body, { eyesBefore: 4, flightsBefore: [] });
	assert.equal(out.outcome, 'shattered');
	assert.ok(!body.acts.includes('travel_to'));
});

test('an eye put in a portal frame (no flight, no flying eye) starts nothing', async () => {
	const body = fakeBody({ frame: true });
	assert.equal(await pickUpThrownEye(body, { eyesBefore: 4, flightsBefore: [] }), null);
	assert.deepEqual(body.acts, []);
});

test('one eye fewer with no flight seen (thrown, then turned away) is still a throw: it looks round and picks the eye up', async () => {
	const body = fakeBody({ unseen: true });
	const out = await pickUpThrownEye(body, { eyesBefore: 4, flightsBefore: [] });
	assert.equal(out.outcome, 'picked_up');
	assert.ok(body.acts.includes('look_at') && body.acts.includes('pick_up_item'));
});

test('no flight seen and no eye in view after looking round: flight_not_seen, nothing walked', async () => {
	const body = fakeBody({ unseen: true, outcome: 'shattered' });
	const out = await pickUpThrownEye(body, { eyesBefore: 4, flightsBefore: [] });
	assert.equal(out.outcome, 'flight_not_seen');
	assert.ok(!body.acts.includes('travel_to'));
});

test('a hostile near stops it before any step: the eye is left', async () => {
	const body = fakeBody({ hostile: true });
	const out = await pickUpThrownEye(body, { eyesBefore: 4, flightsBefore: [] });
	assert.equal(out.outcome, 'stopped');
	assert.equal(out.stoppedBy, 'HOSTILE_NEAR');
	assert.deepEqual(body.acts, []);
});

test('a body in danger of its own leaves the eye: nothing is walked or picked up', async () => {
	for (const [player, stoppedBy] of [
		[{ health: 8 }, 'LOW_HEALTH'], [{ inLava: true }, 'IN_LAVA'], [{ hazard: 'lava' }, 'IN_LAVA'], [{ onFire: true }, 'ON_FIRE'],
		[{ underWater: true, air: 59 }, 'AIR_RESERVE_REACHED'],
	]) {
		const body = fakeBody({ player });
		const out = await pickUpThrownEye(body, { eyesBefore: 4, flightsBefore: [] });
		assert.deepEqual([out.outcome, out.stoppedBy, body.acts], ['stopped', stoppedBy, []], JSON.stringify(player));
	}
});

test('an eye that dropped past 24 blocks is left', async () => {
	const body = fakeBody({ droppedAt: { x: 0, y: 64, z: 40 } });
	const out = await pickUpThrownEye(body, { eyesBefore: 4, flightsBefore: [] });
	assert.equal(out.outcome, 'too_far');
	assert.ok(!body.acts.includes('travel_to'));
});

test('flight receipts seen before the throw are not taken for its flight', () => {
	assert.deepEqual(flightKeys({ perception: { events: [{ type: 'eye_of_ender_flight', flightId: 3, from: { x: 0, y: 0, z: 0 } }] } }), [3]);
});

test('a walk to the eye that falls short (seen still falling, high up) still tries the pickup, by ground position only', async () => {
	const body = fakeBody({ walkFails: true, droppedAt: { x: 0, y: 73, z: 12 } });
	const calls = [];
	const act = body.act;
	body.act = async (type, args) => { calls.push([type, args]); return act(type, args); };
	const out = await pickUpThrownEye(body, { eyesBefore: 4, flightsBefore: [] });
	assert.equal(out.outcome, 'picked_up');
	assert.equal(calls.find(([type]) => type === 'travel_to')[1].y, undefined);
});

test('a walk that stops 1.6 blocks off the eye steps onto its cell before the pickup, which only reaches 1 block', async () => {
	const body = fakeBody({ stopShort: 1.6, reach: 1 });
	const calls = [];
	const act = body.act;
	body.act = async (type, args) => { calls.push([type, args]); return act(type, args); };
	const out = await pickUpThrownEye(body, { eyesBefore: 4, flightsBefore: [] });
	assert.equal(out.outcome, 'picked_up');
	const step = calls.find(([type]) => type === 'navigate_to');
	assert.ok(step, 'stepped onto the eye');
	assert.deepEqual([step[1].x, step[1].z, step[1].tolerance, step[1].sprint], [0, 12, 0.5, false]);
	assert.ok(step[1].timeoutMs > 0 && step[1].timeoutMs <= 10_000, 'the step is bounded by the time left');
	assert.equal(calls.filter(([type]) => type === 'navigate_to').length, 1);
});

test('a body already within a block of the eye does not step, and the pickup takes it', async () => {
	const body = fakeBody({ stopShort: 0.8, reach: 1 });
	const out = await pickUpThrownEye(body, { eyesBefore: 4, flightsBefore: [] });
	assert.equal(out.outcome, 'picked_up');
	assert.ok(!body.acts.includes('navigate_to'));
});

test('an eye last seen still falling is not stepped to: the step goes to where it lies once a look down finds it', async () => {
	// Seen 10 blocks up at z 12 and gone from view after the walk; it lies on the ground at x 1.7, z 13.5.
	const body = fakeBody({ stopShort: 1.6, reach: 1, droppedAt: { x: 0, y: 74, z: 12 } });
	const observe = body.observe;
	let lookedDown = false;
	body.observe = async () => {
		const o = await observe();
		if (o.items.length) o.items = body.acts.includes('travel_to') ? (lookedDown ? [{ ...o.items[0], x: 1.7, y: 64, z: 13.5 }] : []) : o.items;
		return o;
	};
	const calls = [];
	const act = body.act;
	body.act = async (type, args) => { calls.push([type, args]); if (type === 'look_at' && args.y < 64) lookedDown = true; return act(type, args); };
	await pickUpThrownEye(body, { eyesBefore: 4, flightsBefore: [] });
	const step = calls.find(([type]) => type === 'navigate_to');
	assert.ok(step, 'stepped once the eye was seen lying');
	assert.deepEqual([step[1].x, step[1].z], [1.7, 13.5]);
});

test('a frame fill is known by a frame in landmarks or block memory too, not only in blocks', async () => {
	for (const where of ['landmarks', 'known']) {
		const body = fakeBody({ outcome: 'shattered', unseen: true });
		const frame = { blockId: 'minecraft:end_portal_frame', x: 1, y: 64, z: 1 };
		if (where === 'known') body.known = (o, pattern) => ({ blocks: pattern.test(frame.blockId) ? [frame] : [] });
		else { const observe = body.observe; body.observe = async () => ({ ...(await observe()), landmarks: [frame] }); }
		assert.equal(await pickUpThrownEye(body, { eyesBefore: 4, flightsBefore: [] }), null, where);
		assert.deepEqual(body.acts, [], where);
	}
});
