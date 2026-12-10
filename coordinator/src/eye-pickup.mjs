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
	// A use that put an eye in a portal frame also takes one from the hand: only a flying eye or its receipt is a throw.
	if (!(eyesHeld(o) < eyesBefore) || (!newFlight() && !eyeEntity())) return null;
	const done = (outcome, extra = {}) => ({ outcome, seconds: seconds(), eyesHeld: eyesHeld(o), ...extra });
	const act = async (type, args) => {
		const stop = unsafe(o);
		if (stop) return { stop };
		if (left() < 1000) return { stop: 'TIME_CAP' };
		const timed = ['travel_to', 'navigate_to', 'pick_up_item'].includes(type);
		const result = await body.act(type, timed ? { ...args, timeoutMs: Math.floor(left()) } : args);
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
	if (!flight) return done('flight_not_seen');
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
		// travel gave up at a step (eye rooms: blocked at a 1-high rise before a dip in 5 of 11 runs, 0 blocks covered, while
		// the same walk arrived in the rest): the short safe-terrain walk the model's moveTo uses, once.
		if (walked?.state !== 'SUCCEEDED' && Math.hypot(item.x - o.player.x, item.z - o.player.z) > 2) {
			const step = await act('navigate_to', { x: item.x, y: item.y, z: item.z, tolerance: 1.5, sprint: false });
			if (regained()) return done('picked_up');
			if (step.stop) return done('stopped', { stoppedBy: step.stop });
			item = tracked() ?? item;
		}
	}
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
