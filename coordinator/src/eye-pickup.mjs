// eyes.pickup: an eye the model throws itself (act or sequence use_item, not find's throws, which find-eyes.mjs recovers)
// is watched to where it drops and picked up, as a player walks over to a dropped eye. 8 twelve-eyes games: 36 of 45 throws
// were the model's own, nothing went back for them, and about 22 dropped eyes were left lying.
import { getSwitch } from './switches.mjs';
import { eyesHeld, DROP_SEARCH_BLOCKS, EYE_FLIGHT_BLOCKS, EYE_WATCH_BLOCKS, NO_WAY_CODES } from './find-eyes.mjs';
import { hostileIsDanger } from './find-search.mjs';

export const eyePickupEnabled = (environment = process.env) => getSwitch('eyes.pickup', environment).value;
const EYE = 'minecraft:ender_eye';
// The whole pickup, watch included, from the throw's hand-back: past this the eye is left and the call hands back.
export const EYE_PICKUP_MS = 45_000;
// An eye's flight lasts about 4 s (80 ticks); its receipt comes at the end.
const FLIGHT_WATCH_MS = 6_000;
// The step onto the eye's cell is a short walk only: farther off, travel_to and the pickup's own route do the walking.
const STEP_ON_BLOCKS = 4;
// A step of at most 4 blocks takes about a second; past this it is stuck.
const STEP_ON_MS = 10_000;
const point = p => p && ['x', 'y', 'z'].every(k => Number.isFinite(p[k]));
const flights = o => (o?.perception?.events ?? []).filter(e => e?.type === 'eye_of_ender_flight' && point(e.from));
export const flightKeys = o => flights(o).map(e => e.flightId ?? e.sequence);

/** Whether a call the model made may throw an eye: an act or sequence with a use_item step. */
export function usesItem(tool) {
	if (tool?.kind === 'action') return tool.actionType === 'use_item';
	if (tool?.kind === 'sequence') return (tool.actions ?? []).some(a => a?.actionType === 'use_item');
	return false;
}

function unsafe(o) {
	const p = o?.player ?? {};
	if (p.health <= 8) return 'LOW_HEALTH';
	if (p.inLava || p.hazard === 'lava') return 'IN_LAVA';
	if (p.onFire) return 'ON_FIRE';
	if (p.underWater && (p.air < 60 || p.airSecondsLeft < 3)) return 'AIR_RESERVE_REACHED';
	const threats = (p.threats?.length ?? o?.threats?.entries?.length ?? 0) > 0 || (o?.entities ?? []).some(e => e?.hostile);
	return threats && hostileIsDanger(o) ? 'HOSTILE_NEAR' : null;
}

/**
 * After a call that held an eye and used it: watch the flight, then walk to a dropped eye within DROP_SEARCH_BLOCKS and pick
 * it up. Never bridges or pillars (travel build:false). Returns a summary, or null when no eye was thrown.
 */
export async function pickUpThrownEye(body, { eyesBefore, flightsBefore }) {
	const started = body.now(), deadline = started + EYE_PICKUP_MS;
	const left = () => deadline - body.now();
	let o = await body.observe();
	const seconds = () => Math.round((body.now() - started) / 100) / 10;
	const newFlight = () => flights(o).find(e => !flightsBefore.includes(e.flightId ?? e.sequence)) ?? null;
	const eyeEntity = () => (o.entities ?? []).find(r => r.type === 'minecraft:eye_of_ender' && point(r)) ?? null;
	// A use that put an eye in a portal frame also takes one from the hand. One eye fewer with no frame in sight is a throw
	// even when its flight was never seen: a sequence that throws and then walks off turns the body away before the eye is
	// watched (eye rooms: 0 of 5 picked up after a throw-then-walk sequence, the eye 20 blocks behind).
	// Frames come in blocks, landmarks or the body's block memory (as find-eyes reads them); any of them near is a frame fill.
	const frameNear = () => [...(o.blocks ?? []), ...(o.sighted?.blocks ?? []), ...(o.landmarks ?? []), ...(body.known?.(o, /^minecraft:end_portal_frame$/)?.blocks ?? [])]
		.some(r => r?.blockId === 'minecraft:end_portal_frame' && point(r)
		&& Math.hypot(r.x + 0.5 - o.player.x, r.z + 0.5 - o.player.z) <= 6);
	if (!(eyesHeld(o) < eyesBefore) || (!newFlight() && !eyeEntity() && frameNear())) return null;
	const done = (outcome, extra = {}) => ({ outcome, seconds: seconds(), eyesHeld: eyesHeld(o), ...extra });
	const act = async (type, args) => {
		const stop = unsafe(o);
		if (stop) return { stop };
		if (left() < 1000) return { stop: 'TIME_CAP' };
		const timed = ['travel_to', 'pick_up_item'].includes(type);
		const timeoutMs = type === 'navigate_to' ? Math.floor(Math.min(left(), STEP_ON_MS)) : timed ? Math.floor(left()) : undefined;
		const result = await body.act(type, timeoutMs === undefined ? args : { ...args, timeoutMs });
		o = await body.observe();
		if (result?.interruptedBy) return { stop: `interrupted (${result.interruptedBy})`, result };
		const after = unsafe(o);
		return after ? { stop: after, result } : { result };
	};
	const regained = () => eyesHeld(o) >= eyesBefore;
	// Watch the flight, as find does: once the eye has left the hand, look along its heading above where it will drop.
	let flight = newFlight(), looked = false;
	while (!flight && body.now() - started < FLIGHT_WATCH_MS) {
		const eye = eyeEntity(), from = o.player;
		const gone = eye ? Math.hypot(eye.x - from.x, eye.z - from.z) : 0;
		const step = !looked && eye && gone >= 0.3
			? (looked = true, await act('look_at', { x: from.x + (eye.x - from.x) / gone * EYE_WATCH_BLOCKS, y: from.y + 4, z: from.z + (eye.z - from.z) / gone * EYE_WATCH_BLOCKS }))
			: await act('wait', { durationMs: 250 });
		if (step.stop) return done('stopped', { stoppedBy: step.stop });
		flight = newFlight();
	}
	// No flight seen at all: look round, as a player turns to find where the eye fell, and take an eye item in view.
	if (!flight) {
		const lying = () => (o.items ?? []).filter(r => r.itemId === EYE && point(r) && r.stableId && Math.hypot(r.x - o.player.x, r.z - o.player.z) <= DROP_SEARCH_BLOCKS)
			.sort((a, b) => Math.hypot(a.x - o.player.x, a.z - o.player.z) - Math.hypot(b.x - o.player.x, b.z - o.player.z))[0] ?? null;
		let seen = lying();
		for (let turn = 0; !seen && turn < 4; turn++) {
			const r = turn * Math.PI / 2;
			const step = await act('look_at', { x: o.player.x - Math.sin(r) * EYE_FLIGHT_BLOCKS, y: o.player.y, z: o.player.z + Math.cos(r) * EYE_FLIGHT_BLOCKS });
			if (step.stop) return done('stopped', { stoppedBy: step.stop });
			seen = lying();
		}
		if (!seen) return done('flight_not_seen');
		flight = { outcome: 'dropped', droppedAt: { x: seen.x, y: seen.y, z: seen.z } };
	}
	if (flight.outcome === 'shattered') return done('shattered');
	let dropAt = point(flight.droppedAt) ? flight.droppedAt : null;
	if (!dropAt && flight.outcome === 'unseen' && Number.isFinite(flight.yaw)) {
		const r = flight.yaw * Math.PI / 180;
		dropAt = { x: flight.from.x - Math.sin(r) * EYE_FLIGHT_BLOCKS, y: flight.from.y, z: flight.from.z + Math.cos(r) * EYE_FLIGHT_BLOCKS };
	}
	if (!dropAt) return done('no_drop', { flightOutcome: flight.outcome ?? null });
	const away = () => Math.hypot(dropAt.x - o.player.x, dropAt.z - o.player.z);
	if (away() > DROP_SEARCH_BLOCKS) return done('too_far', { blocks: Math.round(away()) });
	const near = point(flight.droppedAt) ? 4 : 6;
	const visible = () => (o.items ?? []).find(r => r.itemId === EYE && point(r) && r.stableId && Math.hypot(r.x - dropAt.x, r.z - dropAt.z) < near) ?? null;
	let item = visible();
	if (!item) {
		const looking = await act('look_at', { x: dropAt.x, y: dropAt.y - 1, z: dropAt.z });
		if (looking.stop) return done('stopped', { stoppedBy: looking.stop });
		item = visible();
	}
	// Out of sight (behind a rise, in grass): walk to where it dropped once; the walk itself may collect it.
	if (!item) {
		const walk = await act('travel_to', { x: dropAt.x, z: dropAt.z, tolerance: 2, build: false });
		if (regained()) return done('picked_up');
		if (walk.stop) return done('stopped', { stoppedBy: walk.stop });
		item = visible();
		if (!item) return done('not_found');
	}
	// By its ground position only: an eye just dropped is often still falling (eye rooms: seen 9 blocks up, and a walk to that
	// height was refused as NO_ROUTE in 10 of 11 eyes left). A walk that falls short still tries the pickup, which plans its
	// own way onto a dip or a shore.
	const tracked = () => (o.items ?? []).find(r => r.stableId === item.stableId && point(r)) ?? null;
	let walked = null;
	if (Math.hypot(item.x - o.player.x, item.z - o.player.z) > 2) {
		const walk = await act('travel_to', { x: item.x, z: item.z, tolerance: 2, build: false });
		if (regained()) return done('picked_up');
		if (walk.stop) return done('stopped', { stoppedBy: walk.stop });
		walked = walk.result;
		item = tracked() ?? item;
	}
	// Close by and still more than a block off: step onto the eye's cell once, as a player walks over an item to take it
	// (eye rooms: the pickups that left the eye ended 1.4-1.8 blocks off it, the ones that took it within 1.2).
	// Only onto where the eye lies now: one last seen still falling drifts 1.5-2.5 blocks before it lands, and a step to that
	// old spot walked past it and left it behind the body (eye rooms: 3 of 3 such steps lost the eye). Look down at it once to
	// see where it lies.
	let steppedOn = false, lookedDown = false;
	const lying = () => { const now = tracked(); return now && Math.abs(now.y - o.player.y) <= 2 ? now : null; };
	const stepOn = async () => {
		if (steppedOn) return null;
		let at = lying();
		if (!at && !lookedDown) {
			lookedDown = true;
			const look = await act('look_at', { x: item.x, y: Math.min(item.y, o.player.y) - 1, z: item.z });
			if (look.stop) return look;
			at = lying();
		}
		if (!at) return null;
		item = at;
		const off = Math.hypot(at.x - o.player.x, at.z - o.player.z);
		if (off <= 1 || off > STEP_ON_BLOCKS) return null;
		steppedOn = true;
		// navigate_to, not move_to: it takes a timeout, so the step stays inside the pickup's time cap.
		const step = await act('navigate_to', { x: at.x, y: at.y, z: at.z, tolerance: 0.5, sprint: false });
		item = tracked() ?? item;
		return step;
	};
	const stepped = await stepOn();
	if (regained()) return done('picked_up');
	if (stepped?.stop) return done('stopped', { stoppedBy: stepped.stop });
	let take = null;
	// Twice at most: an eye floating on water drifts while the body comes up to it.
	for (let tries = 0; tries < 2 && !regained(); tries++) {
		take = await act('pick_up_item', { targetSelector: item.stableId });
		if (regained()) return done('picked_up');
		if (take.stop) return done('stopped', { stoppedBy: take.stop });
		if (NO_WAY_CODES.has(take.result?.reasonCode)) break;
		const now = tracked();
		if (!now) break;
		item = now;
		const again = await stepOn();
		if (regained()) return done('picked_up');
		if (again?.stop) return done('stopped', { stoppedBy: again.stop });
	}
	const reasonCode = take?.result?.reasonCode ?? walked?.reasonCode ?? null;
	return done(NO_WAY_CODES.has(reasonCode) ? 'not_reached' : 'not_picked_up', { reasonCode });
}

/** One line for the call's message: what became of the thrown eye. */
export function eyePickupLine(summary) {
	const what = {
		picked_up: 'picked the dropped eye back up', shattered: 'the eye shattered', too_far: `the eye dropped ${summary.blocks} blocks off, too far to fetch`,
		not_found: 'walked to where the eye dropped and did not see it', not_reached: 'no safe walk to the dropped eye; left it',
		not_picked_up: 'the dropped eye was not picked up', no_drop: 'the eye did not drop', flight_not_seen: 'the eye\'s flight was not seen',
		stopped: `stopped fetching the eye (${summary.stoppedBy})`,
	}[summary.outcome] ?? summary.outcome;
	return `eye pickup (${summary.seconds} s): ${what}; eyes held ${summary.eyesHeld}`;
}
