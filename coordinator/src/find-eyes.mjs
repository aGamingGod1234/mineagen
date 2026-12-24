// Eye guidance uses only the thrower's visible-flight receipts, never a server structure lookup.
import { getSwitch } from './switches.mjs';
import { FEW_SPOTS, STAIRS_IN, addLine, eyeLine, eyeSpot, eyeSpots, knownSpot, nextThrowAt, spotsLine, throwTells } from './eye-lines.mjs';

const EYE = 'minecraft:ender_eye';
export const longLegs = (environment = process.env) => getSwitch('find.eyeLongLegs', environment).value;
export const unseenHeading = (environment = process.env) => getSwitch('find.unseenHeading', environment).value;
export const swimDrop = (environment = process.env) => getSwitch('find.swimDrop', environment).value;
// After a throw whose heading was not seen and with none seen before, the next throw is made at least this far away.
const HEADLESS_SPOT_BLOCKS = 4, HEADLESS_STEP_BLOCKS = 8, HEADLESS_THROWS = 4;
export const STRONGHOLD_BLOCKS = ['stone_bricks', 'mossy_stone_bricks', 'cracked_stone_bricks', 'iron_bars', 'end_portal_frame'].map(id => `minecraft:${id}`);
export const eyesHeld = o => (o.inventory?.items ?? []).filter(r => r.itemId === EYE).reduce((n, r) => n + r.count, 0);
export const eyeTarget = target => /^(minecraft:)?stronghold$/.test(target.structure ?? '');
const point = p => p && ['x', 'y', 'z'].every(k => Number.isFinite(p[k]));
const direction = yaw => ({ x: -Math.sin(yaw * Math.PI / 180), z: Math.cos(yaw * Math.PI / 180) });
export function intersectEyes(a, b) {
	if (!Number.isFinite(a?.yaw) || !Number.isFinite(b?.yaw) || Math.hypot(a.from.x - b.from.x, a.from.z - b.from.z) < 8) return null;
	const u = direction(a.yaw), v = direction(b.yaw), cross = u.x * v.z - u.z * v.x;
	if (Math.abs(cross) < Math.sin(Math.PI / 180)) return null;
	const dx = b.from.x - a.from.x, dz = b.from.z - a.from.z;
	const t = (dx * v.z - dz * v.x) / cross, s = (dx * u.z - dz * u.x) / cross;
	return t > 0 && s > 0 ? { x: Math.round(a.from.x + t * u.x), z: Math.round(a.from.z + t * u.z) } : null;
}
// Two throws this far apart whose headings cross at this angle locate the stronghold: a 1 degree error moves the crossing a few blocks per 100.
export const TRUSTED_BASE_BLOCKS = 24;
export const TRUSTED_CROSS_DEGREES = 8;
// Close enough to a trusted crossing to dig down there (the eye targets the stronghold's start, its rooms spread ~50 blocks).
export const ESTIMATE_DIG_BLOCKS = 16;
// A dropped eye out of view is searched for once, and only this near: the body walks to where it dropped and looks.
export const DROP_SEARCH_BLOCKS = 24;
// How far a thrown eye flies along its heading before it drops or breaks (vanilla: about 12 blocks).
export const EYE_FLIGHT_BLOCKS = 12;
// Where the body looks while an eye flies, so the end of the flight and the drop below it stay inside the view cone.
export const EYE_WATCH_BLOCKS = 10;
// A use click that something at hand took (a villager, a door) throws no eye: after this many in one find it hands back.
export const BLOCKED_THROW_TRIES = 3;
// Well up, over a villager's head or a door's top. An eye flies toward the stronghold whatever the aim, so the heading is not lost.
export const CLEAR_THROW_PITCH = -75;
// After covering ground these still count as a leg; a pickup that ends with one found no way to the eye at all.
export const NO_WAY_CODES = new Set(['NO_SEEN_ROUTE', 'NO_STANDABLE_PATH', 'NO_ROUTE', 'REACHED_FRONTIER', 'CAVE_OPENING', 'ITEM_PICKUP_TIMED_OUT']);
export const SOFT_LEG_CODES = new Set(['TRAVEL_TIMEOUT', 'NO_ROUTE', 'TRAVEL_STALLED', 'STALLED_IN_PLACE', 'BUILD_FAILED', 'OUT_OF_BLOCKS', 'NO_FLOOR', 'NO_STANDABLE_PATH', 'TUNNEL_FLOODED']);
export function trustedCross(a, b) {
	if (!Number.isFinite(a?.yaw) || !Number.isFinite(b?.yaw) || !point(a.from) || !point(b.from)) return false;
	if (Math.hypot(a.from.x - b.from.x, a.from.z - b.from.z) < TRUSTED_BASE_BLOCKS) return false;
	const angle = Math.abs(((a.yaw - b.yaw) % 360 + 540) % 360 - 180);
	return angle >= TRUSTED_CROSS_DEGREES && angle <= 180 - TRUSTED_CROSS_DEGREES && intersectEyes(a, b) !== null;
}
export function eyeLeg(flight, throwNumber = 1) {
	if (flight.vertical === 'sank' || (flight.lostFromView !== true && Number.isFinite(flight.flewBlocks) && flight.flewBlocks < 3)) return 0;
	// A rising eye says only "that way": the first leg is long, later ones shorter so a pass over the stronghold is small.
	return flight.vertical === 'level' ? 24 : throwNumber <= 1 ? 120 : 64;
}
// While the eye keeps its bearing a player walks much further before the next throw. A leg is at most this long.
export const LONG_LEG_BLOCKS = 300;
// Two throws within this many degrees point the same way: the stronghold is still well ahead.
export const SAME_BEARING_DEGREES = 2;
// A flight receipt's crossing with an earlier bearing counts for the leg when it lies this close to the flight's heading.
export const CROSS_AHEAD_DEGREES = 10;
// The leg stops this short of a crossing, so the next throw is made before the stronghold, not past it.
export const CROSS_SHORT_BLOCKS = 16;
// Throws held back over the sea in a row before one is thrown anyway (an ocean stronghold still gets its bearing).
export const SEA_SKIPS = 3;
// The extra leg walked on along the last heading instead of a throw over the sea.
export const SEA_LEG_BLOCKS = 64;
// find.eyeSpot: after this many walks to a throwing place that led nowhere the search goes on the old way, and after this many
// walks toward one place it throws where it stands.
const SPOT_FAILS = 4, SPOT_WALKS = 12;
// Two or three eyes leave a handful of spots at most; past this many with more left the world does not follow the usual rule.
const SPOT_THROWS = 5;
// Room past the walks to a spot, enough for a sea leg.
const SPOT_ROOM = 96;
// A dig farther than this from its own staircase is no longer that dig.
const SPOT_DIG_BLOCKS = 32;
export const seaBiome = biome => /(?:^|:)(?:deep_)?(?:warm_|lukewarm_|cold_|frozen_)?ocean$|(?:^|:)(?:frozen_)?river$/.test(String(biome ?? ''));
const angleBetween = (a, b) => Math.abs(((a - b) % 360 + 540) % 360 - 180);
const yawToward = (from, to) => Math.atan2(-(to.x - from.x), to.z - from.z) * 180 / Math.PI;
/** Never longer than LONG_LEG_BLOCKS. */
export function eyeLegLong(flight, throwNumber, previous = null, previousLeg = null) {
	const base = eyeLeg(flight, throwNumber);
	if (base === 0 || flight.vertical === 'level' || !Number.isFinite(flight.yaw)) return base;
	if (point({ ...flight.cross, y: 0 }) && Number.isFinite(flight.crossBlocks) && point(flight.from)
		&& angleBetween(yawToward(flight.from, flight.cross), flight.yaw) <= CROSS_AHEAD_DEGREES) {
		return Math.min(LONG_LEG_BLOCKS, Math.max(24, flight.crossBlocks - CROSS_SHORT_BLOCKS));
	}
	if (Number.isFinite(previous?.yaw) && angleBetween(previous.yaw, flight.yaw) <= SAME_BEARING_DEGREES && Number.isFinite(previousLeg)) {
		return Math.min(LONG_LEG_BLOCKS, Math.max(base, previousLeg * 2));
	}
	return base;
}
/** Two throws whose headings oppose have the stronghold between them: the next throw goes from the middle of that span. */
export function eyeBracket(bracket, previous, last) {
	if (!Number.isFinite(last?.yaw)) return bracket;
	const d = direction(last.yaw);
	if (bracket) {
		const towardA = d.x * (bracket.a.x - last.from.x) + d.z * (bracket.a.z - last.from.z) > 0;
		return towardA ? { a: bracket.a, b: { x: last.from.x, z: last.from.z } } : { a: { x: last.from.x, z: last.from.z }, b: bracket.b };
	}
	if (!Number.isFinite(previous?.yaw)) return null;
	const p = direction(previous.yaw);
	return p.x * d.x + p.z * d.z < -0.17 ? { a: { x: previous.from.x, z: previous.from.z }, b: { x: last.from.x, z: last.from.z } } : null;
}
const flights = o => (o.perception?.events ?? []).filter(e => e.type === 'eye_of_ender_flight' && point(e.from));

export async function followEyes(target, body, { observation: initial, deadline, within, dangerCodes, dangerNow, seenAtOf, discard }) {
	let o = initial, survey = null;
	const state = body.eyeSearchState ?? (body.eyeSearchState = {});
	state.origin ??= { ...o.player };
	state.throws ??= [];
	state.walked ??= 0;
	state.filled ??= [];
	state.phase ??= 'throw';
	const left = () => deadline - body.now();
	const long = longLegs(), spotOn = eyeSpot();
	if (spotOn) { state.lines ??= []; state.rejected ??= []; }
	if (state.spotWalk && (!spotOn || !state.destination)) { delete state.destination; state.spotWalk = false; }
	const spots = () => {
		if (!spotOn || (state.spotFails ?? 0) >= SPOT_FAILS) return [];
		const fit = eyeSpots(state.lines, state.rejected);
		return state.throws.length >= SPOT_THROWS && fit.length > FEW_SPOTS ? [] : fit;
	};
	let blocked = 0, steppedFor = 0;
	// An eye that was seen and hid says something about the spot; one never seen in flight does not (the next find just throws again).
	const hiddenThrows = () => state.throws.filter(t => !Number.isFinite(t.yaw) && t.outcome !== 'not_observed');
	const hidEyeHere = () => hiddenThrows().some(t => Math.hypot(t.from.x - o.player.x, t.from.z - o.player.z) <= HEADLESS_SPOT_BLOCKS);
	const wet = () => o.player.inWater === true || o.player.underWater === true;
	const refresh = async () => {
		o = await body.observe();
		const last = state.throws.at(-1);
		const update = last?.flightId == null ? null : flights(o).findLast(e => e.flightId === last.flightId);
		if (update && update.sequence > (last.sequence ?? -1)) Object.assign(last, update);
		// Also the eyes the AI threw itself: a line is a line.
		if (spotOn) for (const e of flights(o)) if (e.dimension === undefined || e.dimension === 'minecraft:overworld') addLine(state.lines, eyeLine(e));
		for (const r of [...(o.blocks ?? []), ...(o.landmarks ?? []), ...(survey?.blocks ?? []), ...(body.known?.(o, /^minecraft:end_portal_frame$/)?.blocks ?? [])]) {
			if (r.blockId === 'minecraft:end_portal_frame' && ([true, 'true'].includes(r.state?.eye) || /["\[]eye["=:\s]+(?:"?true)/.test(r.blockState ?? ''))) {
				const key = `${r.x},${r.y},${r.z}`;
				if (!state.filled.includes(key)) state.filled.push(key);
			}
		}
	};
	const seen = sample => {
		if (sample?.continuity?.rememberedSections?.includes('blocks')) return null;
		return [...(sample?.blocks ?? []), ...(sample?.sighted?.blocks ?? [])].find(r => STRONGHOLD_BLOCKS.includes(r.blockId) && point(r)) ?? null;
	};
	const arrival = () => seen(o) ?? seen({ blocks: survey?.blocks });
	// One eye may break on the way: a body holding exactly 12 could otherwise never throw, and a portal has a filled frame more often than not (each frame 1 in 10).
	const reserve = () => Math.max(0, 11 - Math.min(11, state.filled.length));
	const finish = (reasonCode, stop, found = null) => {
		const left = state.throws.filter(t => t.recovery === 'not_found').map(t => t.droppedAt ?? t.estimatedDrop).filter(point);
		const facts = { throwsMade: state.throws.length, eyesLeft: eyesHeld(o), throws: structuredClone(state.throws), lastHeading: state.throws.at(-1)?.yaw ?? null,
			...(left.length ? { eyesLeftBehind: left.map(at => ({ x: Math.floor(at.x), y: Math.floor(at.y), z: Math.floor(at.z) })) } : {}),
			estimatedStronghold: state.estimate ?? null, travelled: Math.round(state.walked), stoppedBy: stop, reserve: reserve(), allowEyeReserveUse: target.allowEyeReserveUse === true, phase: state.phase };
		const known = spotOn ? spotsLine(spots(), knownSpot(spots(), state.throws.at(-1))) : null;
		const bearings = state.throws.map((t, i) => `#${i + 1} at ${['x', 'y', 'z'].map(k => Math.round(t.from[k])).join(',')}: ${t.yaw ?? '?'} degrees, ${t.eyesAfter ?? '?'} eyes after throw`).join('; ');
		return { state: reasonCode === 'FIND_SEEN' ? 'SUCCEEDED' : 'FAILED', reasonCode,
			message: `${stop}; throws ${facts.throwsMade}, eyes left ${facts.eyesLeft}; ${bearings || 'no headings yet'}; estimated stronghold ${state.estimate ? `${state.estimate.x},${state.estimate.z}${state.estimateTrusted && !state.estimateRejected ? ' (two throws cross)' : ''}` : 'unknown'}; ${known ? `${known}; ` : ''}${left.length ? `eye left at ${left.map(at => ['x', 'y', 'z'].map(k => Math.floor(at[k])).join(',')).join('; ')}; ` : ''}travelled ${facts.travelled} blocks. Reserve ${reserve()} (11 minus known filled frames; the portal takes 12 minus its filled frames); throwing below reserve requires allowEyeReserveUse:true.`,
			find: { target: 'stronghold', eyes: facts, covered: { walked: facts.travelled }, ...(found ? { seen: { ...found, id: found.blockId, via: 'eye search' } } : {}) } };
	};
	const safety = () => {
		const p = o.player;
		return p.health <= 8 ? 'LOW_HEALTH' : p.inLava || p.hazard === 'lava' ? 'IN_LAVA' : p.onFire ? 'ON_FIRE' : p.underWater && (p.air < 60 || p.airSecondsLeft < 3) ? 'AIR_RESERVE_REACHED' : dangerNow(o);
	};
	const act = async (type, args, { soft = false, breathStop = false } = {}) => {
		if (left() < 1000) return finish('FIND_BUDGET', 'timeoutMs exhausted');
		const unsafe = safety();
		if (unsafe) return finish('FIND_DANGER', unsafe);
		const before = { ...o.player };
		const timed = ['travel_to', 'dig_to', 'pick_up_item'].includes(type);
		survey = null;
		const result = await body.act(type, { ...args, ...(timed ? { timeoutMs: Math.floor(Math.min(left(), type === 'travel_to' ? 150_000 : 60_000)) } : {}) },
			['travel_to', 'dig_to'].includes(type) ? { watch: seen } : {});
		await refresh();
		if (type === 'use_item') state.throws.at(-1).eyesAfter = eyesHeld(o);
		state.walked += Math.hypot(o.player.x - before.x, o.player.z - before.z);
		// Travel's tunnel through a hill flooded and the body backed out dry: the leg still covered its ground, so throw again from here.
		if (breathStop && ['BREATH_NOT_COVERED', 'AIR_RESERVE_REACHED'].includes(result?.reasonCode) && !safety() && o.player.underWater !== true) return null;
		const dryFlood = result?.reasonCode === 'TUNNEL_FLOODED' && !result?.interruptedBy && !safety() && o.player.underWater !== true;
		if (soft && dryFlood && Math.hypot(o.player.x - before.x, o.player.z - before.z) >= 8) return null;
		// With no ground covered it is a blocked walk, not a danger: the eye walk leaves the eye, the leg tries the water.
		if (dryFlood) return finish('FIND_BLOCKED', 'TUNNEL_FLOODED');
		if (result?.interruptedBy || dangerCodes.has(result?.reasonCode) || safety()) return finish('FIND_DANGER', dangerCodes.has(result?.reasonCode) ? result.reasonCode : safety() ?? result?.interruptedBy ?? 'interrupted');
		const found = result?.seen ?? arrival();
		if (found) return finish('FIND_SEEN', `Stronghold blocks seen at ${found.x},${found.y},${found.z}`, found);
		if (result?.reasonCode === 'TARGET_SEEN') {
			const at = seenAtOf(result.message);
			if (at) return finish('FIND_SEEN', result.message, { ...at, blockId: 'minecraft:stone_bricks' });
		}
		// A leg cut short by its time or by water with ground covered is still a leg: throw again from here.
		if (soft && SOFT_LEG_CODES.has(result?.reasonCode) && Math.hypot(o.player.x - before.x, o.player.z - before.z) >= 8) return null;
		if (result?.state !== 'SUCCEEDED') return finish('FIND_BLOCKED', result?.reasonCode ?? 'action did not complete');
		return null;
	};
	// With long legs the circle reaches `within` past the newest throw, not the first: each throw says "on that way".
	const radius = () => {
		const from = state.throws.findLast(t => point(t.from))?.from;
		const reach = long && from ? within + Math.hypot(from.x - state.origin.x, from.z - state.origin.z) : within;
		// A spot the eyes point at lies inside the search, however far, and so does the body on its way there.
		return state.spotReach ? Math.max(reach, state.spotReach, Math.hypot(o.player.x - state.origin.x, o.player.z - state.origin.z) + SPOT_ROOM) : reach;
	};
	const bounded = args => ({ ...args, boundaryX: state.origin.x, boundaryZ: state.origin.z, boundaryRadius: radius() });
	// How far along unit heading d from `from` stays inside the search circle with 2 blocks to brake.
	const hopRoom = (from, d) => {
		const r = radius() - 2, fx = from.x - state.origin.x, fz = from.z - state.origin.z;
		const b = fx * d.x + fz * d.z, c = fx * fx + fz * fz - r * r, disc = b * b - c;
		return disc < 0 ? 0 : Math.max(0, -b + Math.sqrt(disc));
	};
	const reachSpot = at => { state.spotReach = Math.max(state.spotReach ?? 0, Math.hypot(at.x - state.origin.x, at.z - state.origin.z) + SPOT_ROOM); };
	const mayThrow = () => state.throws.length < (target.throwCap ?? 8) && eyesHeld(o) >= 1 && (target.allowEyeReserveUse === true || eyesHeld(o) - 1 >= reserve());
	// None of these after a use click means something at hand took the click (a villager's trade, a door) and nothing was thrown.
	const notThrown = t => Number.isFinite(t?.eyesBefore) && eyesHeld(o) >= t.eyesBefore
		&& !(o.entities ?? []).some(r => r.type === 'minecraft:eye_of_ender')
		&& !flights(o).some(e => !(state.beforeFlights ?? []).includes(e.flightId ?? e.sequence));
	// Forget a throw that did not happen and throw again from the throw phase, so no find is left waiting for a flight.
	const unthrown = () => {
		state.throws.pop();
		state.phase = 'throw';
		blocked++;
		return blocked >= BLOCKED_THROW_TRIES ? finish('FIND_BLOCKED', `Eye not thrown: something at hand took the use click ${blocked} times`) : null;
	};
	const ingest = flight => {
		const t = state.throws.at(-1);
		Object.assign(t, flight);
		for (const earlier of state.throws.slice(0, -1).reverse()) {
			const cross = intersectEyes(earlier, t);
			if (cross) { state.estimate = cross; state.estimateTrusted = trustedCross(earlier, t); break; }
		}
		// An eye lost from view still ends about 12 blocks along its heading and drops there 4 times in 5 (vanilla).
		if (!t.droppedAt && t.outcome === 'unseen' && Number.isFinite(t.yaw) && point(t.from)) {
			const d = direction(t.yaw);
			t.estimatedDrop = { x: t.from.x + d.x * EYE_FLIGHT_BLOCKS, y: t.from.y, z: t.from.z + d.z * EYE_FLIGHT_BLOCKS };
		}
		state.phase = flight.droppedAt || t.estimatedDrop ? 'recover' : 'leg';
	};
	await refresh();
	if (!safety() && left() >= 2000 && body.look) {
		const look = await body.look({ pitch: 0, survey: { include: ['blocks', 'poi'] } });
		survey = look?.survey ?? null;
		await refresh();
	}
	while (left() >= 1000) {
		const unsafe = safety();
		if (unsafe) return finish('FIND_DANGER', unsafe);
		if (arrival()) return finish('FIND_SEEN', `Stronghold blocks seen at ${arrival().x},${arrival().y},${arrival().z}`, arrival());
		const last = state.throws.at(-1);
		if (state.phase === 'flight') {
			const event = flights(o).find(e => !state.beforeFlights.includes(e.flightId ?? e.sequence));
			if (event) { ingest(event); continue; }
			// Flight receipts are published at the end. Turn through visible space during the flight.
			if ((state.scanTurns ?? 0) < 4) {
				const eye = (o.entities ?? []).find(r => r.type === 'minecraft:eye_of_ender' && point(r));
				const from = last.from, gone = eye ? Math.hypot(eye.x - from.x, eye.z - from.z) : 0;
				// Just thrown, the eye is still at the hand (looking there pitches the view at the feet); once it moves, its heading from the throw point is its heading to the stronghold.
				if (eye && gone < 0.3 && (state.eyeWaits ?? 0) < 4) {
					state.eyeWaits = (state.eyeWaits ?? 0) + 1;
					const end = await act('wait', { durationMs: 100 });
					if (end) return end;
					continue;
				}
				if (eye) {
					state.scanTurns = 4;
					const ahead = gone >= 0.3 ? { x: (eye.x - from.x) / gone, z: (eye.z - from.z) / gone } : direction(o.player.yaw ?? 0);
					const end = await act('look_at', { x: from.x + ahead.x * EYE_WATCH_BLOCKS, y: from.y + 4, z: from.z + ahead.z * EYE_WATCH_BLOCKS });
					if (end) return end;
				} else {
					const yaw = [-180, -90, 0, 90][state.scanTurns ?? 0];
					state.scanTurns = (state.scanTurns ?? 0) + 1;
					const end = await act('control', { forward: 0, strafe: 0, jump: false, sneak: false, sprint: false, attack: false, use: false,
						yaw, pitch: -15, selectedSlot: o.inventory.selectedSlot ?? 0, hand: 'main', ticks: 2 });
					if (end) return end;
				}
				continue;
			}
			if (notThrown(last)) {
				const end = unthrown();
				if (end) return end;
				continue;
			}
			if (state.waited) {
				// The eye left the hand but its flight was never seen: the next find throws again rather than waiting on.
				last.outcome ??= 'not_observed';
				state.phase = 'throw';
				return finish('FIND_BLOCKED', 'Eye flight not observed; heading unknown');
			}
			state.waited = true;
			const end = await act('wait', { durationMs: Math.min(5000, left()) });
			if (end) return end;
			continue;
		}
		if (state.phase === 'recover') {
			// Walking can collect the eye even when that leg stops in water or is interrupted.
			if (Number.isFinite(last.eyesAfter) && eyesHeld(o) > last.eyesAfter) {
				last.eyesAfterPickup = eyesHeld(o);
				state.phase = 'leg';
				continue;
			}
			// droppedAt may be an airborne end marker. Only a currently seen item justifies recovery travel.
			const visibleDrop = () => {
				const dropAt = last.droppedAt ?? last.estimatedDrop, near = last.droppedAt ? 4 : 6;
				return (o.items ?? []).find(r => r.itemId === EYE && point(r) && r.stableId
					&& (last.dropId ? r.stableId === last.dropId : Math.hypot(r.x - dropAt.x, r.z - dropAt.z) < near));
			};
			let dropAt = last.droppedAt ?? last.estimatedDrop;
			let current = visibleDrop();
			// Lost from view in flight: look where it should have dropped before walking there (the drop then reads as seen).
			if (!current && !last.dropId && !last.lookedAtDrop && !last.droppedAt && point(dropAt)) {
				last.lookedAtDrop = true;
				const end = await act('look_at', { x: dropAt.x, y: dropAt.y - 1, z: dropAt.z });
				if (end) return end;
				dropAt = last.droppedAt ?? last.estimatedDrop;
				current = visibleDrop();
			}
			// Out of view (it fell behind a rise or into grass): walk once to where it dropped and look, when that is near. A tracked id gone from view was taken or despawned.
			const gap = point(dropAt) ? Math.hypot(dropAt.x - o.player.x, dropAt.z - o.player.z) : Infinity;
			if (!current && !last.dropId && !last.searchedDrop && gap > 4 && gap <= DROP_SEARCH_BLOCKS) {
				last.searchedDrop = true;
				const end = await act('travel_to', bounded({ x: dropAt.x, z: dropAt.z, tolerance: last.droppedAt ? 1 : 2, build: true }));
				if (end && end.reasonCode !== 'FIND_BLOCKED') return end;
				if (Number.isFinite(last.eyesAfter) && eyesHeld(o) > last.eyesAfter) continue;
				current = visibleDrop();
			}
			// Standing where it dropped and still not in view: look up (it came to rest on leaves or a ledge above the walk), then down.
			if (!current && last.searchedDrop && !last.lookedAround && point(dropAt)) {
				last.lookedAround = true;
				for (const dy of [5, -2]) {
					const end = await act('look_at', { x: dropAt.x, y: dropAt.y + dy, z: dropAt.z });
					if (end) return end;
					current = visibleDrop();
					if (current) break;
				}
			}
			// A drop it saw land and cannot pick out now (in grass, at its feet): step onto the spot.
			const landed = last.droppedAt;
			if (!current && point(landed) && !last.steppedOn && Math.hypot(landed.x - o.player.x, landed.z - o.player.z) <= 4) {
				last.steppedOn = true;
				const end = await act('move_to', { x: landed.x, y: Math.abs(landed.y - o.player.y) <= 2 ? landed.y : o.player.y, z: landed.z, tolerance: 0.5, sprint: false });
				if (end && end.reasonCode !== 'FIND_BLOCKED') return end;
				if (Number.isFinite(last.eyesAfter) && eyesHeld(o) > last.eyesAfter) continue;
				current = visibleDrop();
			}
			if (!current) {
				last.recovery = last.searchedDrop ? 'not_found' : 'not_visible';
				state.phase = 'leg';
				continue;
			}
			last.dropId = current.stableId;
			// A travel_to at tolerance 1 must end within a block of the eye's height, which it often cannot.
			const end = await act('travel_to', bounded({ x: current.x, y: current.y, z: current.z, tolerance: 2, build: true }));
			const reach = () => Math.hypot(current.x - o.player.x, current.z - o.player.z);
			if (end && end.reasonCode !== 'FIND_BLOCKED') return end;
			// A walk to the eye that fails leaves the eye behind and the find goes on along its heading.
			const leave = () => {
				last.eyesAfterPickup = eyesHeld(o);
				if (!(Number.isFinite(last.eyesAfter) && eyesHeld(o) > last.eyesAfter)) last.recovery = 'not_reached';
				state.phase = 'leg';
			};
			if (end && reach() > 4) { leave(); continue; }
			let drop = visibleDrop(), failed = null;
			// Arrived and the eye neither came to hand nor stays in view (it lies a block below the feet, in a dip or water): step onto it.
			if ((end || !drop) && eyesHeld(o) <= last.eyesAfter && !last.steppedOn && reach() <= 4) {
				last.steppedOn = true;
				const at = drop ?? current;
				const stepped = await act('move_to', { x: at.x, y: Math.abs(at.y - o.player.y) <= 2 ? at.y : o.player.y, z: at.z, tolerance: 0.5, sprint: false });
				if (stepped && stepped.reasonCode !== 'FIND_BLOCKED') return stepped;
				drop = visibleDrop();
			}
			// The pickup plans its own way onto leaves or a ledge; only a pickup with no way to the eye gives it up.
			if (end && !drop?.stableId) { leave(); continue; }
			if (drop?.stableId && eyesHeld(o) <= last.eyesAfter) {
				failed = await act('pick_up_item', { targetSelector: drop.stableId });
				if (failed && failed.reasonCode !== 'FIND_BLOCKED') return failed;
				if (failed && NO_WAY_CODES.has(failed.find?.eyes?.stoppedBy)) { leave(); continue; }
				drop = visibleDrop();
			}
			// The pickup failed with the eye still in view (it rolled or fell into a hole): walk to where it is now and try once more.
			if (failed && drop?.stableId && eyesHeld(o) <= last.eyesAfter) {
				const end = await act('travel_to', bounded({ x: drop.x, y: drop.y, z: drop.z, tolerance: 1, build: true }));
				if (end && end.reasonCode !== 'FIND_BLOCKED') return end;
				if (end) { leave(); continue; }
				if (eyesHeld(o) <= last.eyesAfter && visibleDrop()) {
					failed = await act('pick_up_item', { targetSelector: drop.stableId });
					if (failed && failed.reasonCode !== 'FIND_BLOCKED') return failed;
				}
			}
			// Still not regained after a failed pickup: hand back in the recovery phase, so the next find tries it again.
			if (failed && eyesHeld(o) <= last.eyesAfter) return failed;
			last.eyesAfterPickup = eyesHeld(o);
			state.phase = 'leg';
			continue;
		}
		if (state.phase === 'leg') {
			// A sea walk goes on along its own heading first: a crossing or bracket behind it would lead back over the water.
			const sea = Number.isFinite(state.seaYaw) && state.destination;
			// A walk cut short by a mob goes on to the same place, unless another eye was seen meanwhile.
			if (state.spotWalk && state.spotWalkLines !== state.lines?.at(-1)?.id) { delete state.destination; state.spotWalk = false; }
			if (spotOn && !sea && !state.spotWalk) {
				state.spotWalkLines = state.lines.at(-1)?.id;
				const fit = spots(), known = knownSpot(fit, last);
				if (known) {
					const stairs = { x: known.x + STAIRS_IN, z: known.z + STAIRS_IN }, off = () => Math.hypot(stairs.x - o.player.x, stairs.z - o.player.z);
					state.estimate = { ...known }; state.estimateTrusted = true; state.estimateRejected = false;
					// Under a tree, at a wall: from this near the stair goes down all the same.
					if (off() <= 4 || state.spotBlocked && off() <= ESTIMATE_DIG_BLOCKS) {
						state.phase = 'dig'; state.digAt = { ...known }; state.digCentre = { ...stairs }; state.digWest = undefined;
						delete state.destination; delete state.spotBlocked;
						body.progress?.({ label: `Digging down to the entrance staircase the eyes point at, ${stairs.x},${stairs.z}` });
						continue;
					}
					state.destination = stairs; state.spotWalk = 'known';
					reachSpot(stairs);
				} else if (fit.length > 1 && mayThrow()) {
					state.destination = nextThrowAt(o.player, fit, state.spotSide ?? 1);
					state.spotWalk = 'tell';
					reachSpot(state.destination);
				}
				if (state.spotWalk) body.progress?.({ label: known ? `The eyes seen so far point at one spot: walking to the entrance staircase at ${state.destination.x},${state.destination.z}`
					: `The eyes seen so far fit ${fit.length} spots: walking to ${Math.round(state.destination.x)},${Math.round(state.destination.z)}, where the next eye tells them apart` });
			}
			const spotWalk = spotOn && !sea && state.spotWalk;
			if (!last && !spotWalk) { state.phase = 'throw'; continue; }
			if (!sea && !spotWalk && state.estimateTrusted && !state.estimateRejected && point({ ...state.estimate, y: 0 }) && eyeLeg(last, state.throws.length) !== 0) {
				const near = () => Math.hypot(state.estimate.x - o.player.x, state.estimate.z - o.player.z) <= ESTIMATE_DIG_BLOCKS;
				if (!near()) {
					const end = await act('travel_to', bounded({ x: state.estimate.x, z: state.estimate.z, build: true, tolerance: 3 }), { soft: true });
					if (end) return end;
				}
				if (near()) { state.phase = 'dig'; state.digAt = { ...state.estimate }; state.digCentre = { ...state.estimate }; }
				continue;
			}
			state.bracket = eyeBracket(state.bracket, state.throws.at(-2), last) ?? state.bracket;
			if (!sea && !spotWalk && state.bracket && eyeLeg(last, state.throws.length) !== 0) {
				const { a, b } = state.bracket, middle = { x: (a.x + b.x) / 2, z: (a.z + b.z) / 2 };
				const end = await act('travel_to', bounded({ ...middle, build: true, tolerance: 2 }), { soft: true });
				if (end) return end;
				state.phase = Math.hypot(a.x - b.x, a.z - b.z) <= 24 ? 'dig' : 'throw';
				if (state.phase === 'dig') state.digCentre = middle;
				continue;
			}
			const distance = spotWalk ? Math.hypot(state.destination.x - o.player.x, state.destination.z - o.player.z) || 1 : sea ? SEA_LEG_BLOCKS : long ? eyeLegLong(last, state.throws.length, state.throws.at(-2), state.lastLeg) : eyeLeg(last, state.throws.length);
			if (distance === 0) {
				if (point(last.to)) {
					const end = await act('travel_to', bounded({ x: last.to.x, z: last.to.z, tolerance: 2, build: true }));
					if (end) return end;
					state.digCentre = { x: last.to.x, z: last.to.z };
				}
				state.phase = 'dig'; continue;
			}
			// A flight that came back with no heading (thrown from water, the eye lost from view at once) would leave every later find refusing here.
			const shown = !sea && !spotWalk && !Number.isFinite(last.yaw) && unseenHeading() ? state.throws.findLast(t => Number.isFinite(t.yaw)) : null;
			if (!sea && !spotWalk && !Number.isFinite(last.yaw) && unseenHeading() && !shown) {
				// One more eye at most, and never from the spot that just hid one.
				const hidden = hiddenThrows().length, moved = () => !hidEyeHere();
				if (hidden >= HEADLESS_THROWS) return finish('FIND_BLOCKED', `Eye heading not observed ${hidden} times; no more eyes are spent on this`);
				// Twice hidden: this find is over, and the next one throws once the body stands on other dry ground, as the refusal asks.
				if (hidden >= 2 && (!moved() || wet())) return finish('FIND_BLOCKED', 'Eye heading not observed twice; walk to open dry ground before the next find');
				if (wet() && !state.leftWater) {
					state.leftWater = true;
					const end = await act('escape', { timeoutMs: Math.floor(Math.min(60_000, left())) });
					if (end) return end;
				}
				for (const turn of state.walkedOff ? [] : [0, 90, 180, 270]) {
					state.walkedOff = true;
					if (moved() || wet()) break;
					const d = direction(turn);
					const end = await act('travel_to', bounded({ x: o.player.x + d.x * HEADLESS_STEP_BLOCKS, z: o.player.z + d.z * HEADLESS_STEP_BLOCKS, tolerance: 2, build: false }));
					if (end && end.reasonCode !== 'FIND_BLOCKED') return end;
				}
				if (!moved() || wet()) return finish('FIND_BLOCKED', 'Eye heading not observed; no open dry ground in reach to throw from');
				state.phase = 'throw';
				continue;
			}
			if (!sea && !spotWalk && !shown && !Number.isFinite(last.yaw)) return finish('FIND_BLOCKED', 'Eye heading not observed');
			const d = spotWalk ? { x: (state.destination.x - o.player.x) / distance, z: (state.destination.z - o.player.z) / distance } : direction(sea ? state.seaYaw : shown ? shown.yaw : last.yaw);
			if (!state.destination) state.lastLeg = distance;
			state.destination ??= { x: last.from.x + d.x * distance, z: last.from.z + d.z * distance };
			const legTolerance = spotWalk === 'known' ? 2 : 3;
			let end = await act('travel_to', bounded({ ...state.destination, build: true, tolerance: legTolerance }), { soft: true });
			// Stopped at the edge of water it could not bridge (out of blocks, or travel will not build there): swim the rest.
			if (SOFT_LEG_CODES.has(end?.find?.eyes?.stoppedBy)) {
				// travel_to walks only on seen standing spots; move_to swims at the surface, at most 12 hops (about 100 blocks).
				for (let hop = 0; hop < 12; hop++) {
					const from = { x: o.player.x, z: o.player.z };
					// Inside the search circle, as every bounded walk is (2 blocks kept to brake): a hop shortens at the edge.
					const step = Math.min(8, hopRoom(from, d));
					if (step < 3) break;
					// From the bank the water surface is a block or two below the feet; afloat it is where the body is.
					let swam = null;
					// find.swimDrop: from a bridge or high bank the water is further down, and hops aimed 1-2 below the feet are air.
					const aims = o.player.inWater === true ? [0, -1] : swimDrop() ? [-1, -2, -3, -4, -5, -6, -7, -8] : [-1, -2];
					for (const dy of aims) {
						swam = await act('move_to', { x: from.x + d.x * step, y: Math.floor(o.player.y) + dy, z: from.z + d.z * step, tolerance: 2, sprint: false }, { breathStop: true });
						if (!(swam?.find?.eyes?.stoppedBy === 'NO_STANDABLE_PATH')) break;
					}
					if (swam && swam.reasonCode !== 'FIND_BLOCKED') return swam;
					if (Math.hypot(o.player.x - from.x, o.player.z - from.z) < 3) break;
					if (o.player.underWater !== true && o.player.inWater !== true) break;
				}
				end = await act('travel_to', bounded({ ...state.destination, build: true, tolerance: legTolerance }), { soft: true });
			}
			if (spotWalk) {
				const to = state.destination, still = Math.hypot(to.x - o.player.x, to.z - o.player.z), stopped = end?.reasonCode === 'FIND_BLOCKED';
				if (end && !stopped) return end;
				if (spotWalk === 'tell') state.spotWalks = (state.spotWalks ?? 0) + 1;
				// Cut short by its time with ground covered: on to the same place.
				if (!stopped && still > legTolerance + 1 && distance - still >= 8 && state.spotWalks < SPOT_WALKS && spotWalk === 'tell') continue;
				// The spots are worked out anew from where the body stands now.
				delete state.destination; state.spotWalk = false;
				if (spotWalk === 'known') {
					// On from here while it gets nearer; at a wall near the staircase it digs from there.
					if (!stopped && distance - still >= 1) { state.spotStuck = 0; continue; }
					if (still <= ESTIMATE_DIG_BLOCKS) { state.spotBlocked = true; continue; }
					state.spotStuck = (state.spotStuck ?? 0) + 1;
					// No way there again and again: the old way, with a new throw from where the body stands.
					if (state.spotStuck >= SPOT_FAILS) { state.spotFails = SPOT_FAILS; state.estimateTrusted = false; }
				} else if (stopped) {
					// No way there: the next walk goes to the other side of the line, once in this same call.
					state.spotSide = -(state.spotSide ?? 1);
					state.spotFails = (state.spotFails ?? 0) + 1;
					if (state.spotFails % 2 === 1) continue;
				} else state.throwHere = { x: o.player.x, z: o.player.z };
			}
			if (end) return end;
			delete state.destination; delete state.seaYaw;
			state.phase = 'throw';
			continue;
		}
		if (state.phase === 'dig') {
			// The body walked or came back to life elsewhere since: a dig here would find nothing and strike out the right spot.
			if (spotOn && state.digAt && Math.hypot(state.digCentre.x - o.player.x, state.digCentre.z - o.player.z) > SPOT_DIG_BLOCKS) { state.phase = 'leg'; delete state.digAt; continue; }
			if (o.player.y <= -54) {
				// A crossing that led nowhere is dropped: the next find climbs to open sky and throws again.
				if (spotOn && state.digAt) state.rejected.push({ ...state.digAt });
				if (state.digAt) { state.estimateRejected = true; delete state.digAt; state.phase = 'throw'; }
				return finish('FIND_NOT_FOUND', 'Staircase reached y-54 without stronghold blocks');
			}
			const before = o.player.y;
			// The first flight heads back across the point the eyes went down at, so the to-and-fro strip straddles it.
			if (state.digWest === undefined && Number.isFinite(state.digCentre?.x)) state.digWest = o.player.x > state.digCentre.x;
			// steep_down drops two levels a step: a third fewer blocks a level, so one iron pickaxe reaches stronghold depth.
			const end = await act('dig_to', bounded({ pattern: 'steep_down', heading: state.digWest ? 'west' : 'east', y: Math.max(-54, Math.floor(before) - 8), maxBlocks: 32,
				throughCaves: 'small', stopWhenSeen: 'minecraft:stone_bricks', ...(discard && { discard }) }));
			// A flight slowed by gravel that ran out of time on the way down is still progress: dig the next one.
			if (end && !(['ACTION_TIMED_OUT', 'DIG_LIMIT_REACHED'].includes(end.find?.eyes?.stoppedBy) && o.player.y < before - 1)) return end;
			state.digWest = !state.digWest;
			if (o.player.y >= before - 1) return finish('FIND_BLOCKED', 'Staircase made no downward progress');
			continue;
		}
		// An eye is thrown only where its heading tells the spots left apart; one spot left needs no eye at all. From under a
		// roof the way goes up to open sky first, as for a throw.
		if (spotOn && (o.player.skyOpen === true || wet())) {
			const fit = spots(), throwHere = state.throwHere && Math.hypot(state.throwHere.x - o.player.x, state.throwHere.z - o.player.z) <= 24;
			if (knownSpot(fit, last) || fit.length > 1 && mayThrow() && !throwHere && (state.spotWalks ?? 0) < SPOT_WALKS && !throwTells(o.player, fit)) { state.phase = 'leg'; continue; }
		}
		if (o.player.skyOpen !== true) {
			const sky = body.openSky?.();
			// No open sky seen away from here (the body starts under a tree): step out from under the cover before digging up through it.
			const skyNear = sky && Math.hypot(sky.x - o.player.x, sky.z - o.player.z) <= 3;
			// Also when the only open sky remembered is right here (seen before a fall or a teleport): it would dig up through the cover.
			if ((!sky || skyNear) && !state.coverTried) {
				state.coverTried = true;
				const at = { x: o.player.x, z: o.player.z };
				for (const [dx, dz] of [[6, 0], [0, 6], [-6, 0], [0, -6]]) {
					const end = await act('travel_to', bounded({ x: at.x + dx, z: at.z + dz, tolerance: 1.5, build: false }));
					if (end && end.reasonCode !== 'FIND_BLOCKED') return end;
					if (o.player.skyOpen === true) break;
				}
				continue;
			}
			const before = o.player.y;
			const end = sky && Math.hypot(sky.x - o.player.x, sky.z - o.player.z) > 3
				? await act('travel_to', bounded({ ...sky, retrace: true, build: true, tolerance: 2 }))
				: await act('dig_to', bounded({ pattern: 'stairs_up', y: Math.floor(before) + 16, maxBlocks: 64, throughCaves: 'small', ...(discard && { discard }) }));
			// The throwing place was under a roof: the open sky nearest to it is the throwing place now.
			if (state.throwHere) state.throwHere = { x: o.player.x, z: o.player.z };
			if (end) return end;
			if (o.player.skyOpen !== true && o.player.y <= before) return finish('FIND_BLOCKED', 'Open sky not reached');
			continue;
		}
		if (state.throws.length >= (target.throwCap ?? 8)) return finish('FIND_BUDGET', 'Throw cap reached');
		// Over the sea a thrown eye drops into the water and is lost: walk on along the last heading and throw from land.
		const lastHeading = state.throws.findLast(t => Number.isFinite(t.yaw));
		if (long && lastHeading && !state.bracket && seaBiome(o.world?.biome) && (state.seaSkips ?? 0) < SEA_SKIPS) {
			state.seaSkips = (state.seaSkips ?? 0) + 1;
			const d = direction(lastHeading.yaw);
			state.destination = { x: o.player.x + d.x * SEA_LEG_BLOCKS, z: o.player.z + d.z * SEA_LEG_BLOCKS };
			state.seaYaw = lastHeading.yaw;
			state.phase = 'leg';
			body.progress?.({ label: `Over the sea: walking on ${SEA_LEG_BLOCKS} blocks before the next eye` });
			continue;
		}
		// The walk to open sky just above can end on a spot that hid an eye, or the AI walked off into water: no throw there.
		if (unseenHeading() && !state.throws.some(t => Number.isFinite(t.yaw)) && (hidEyeHere() || hiddenThrows().length > 0 && wet()))
			return finish('FIND_BLOCKED', 'An eye showed no heading here or in water; walk to other open dry ground before the next find');
		// Once one hid, the ones never seen in flight count toward the limit too.
		if (unseenHeading() && hiddenThrows().length > 0 && state.throws.length >= HEADLESS_THROWS && !state.throws.some(t => Number.isFinite(t.yaw)))
			return finish('FIND_BLOCKED', `Eye heading not observed ${state.throws.length} times; no more eyes are spent on this`);
		if (eyesHeld(o) < 1 || (target.allowEyeReserveUse !== true && eyesHeld(o) - 1 < reserve())) return finish('FIND_BLOCKED', 'Eye reserve reached');
		const eye = (o.inventory?.items ?? []).find(r => r.itemId === EYE && r.count > 0);
		const end = await act(Number.isInteger(eye.slot) && eye.slot >= 9 ? 'select_tool' : 'select_item', Number.isInteger(eye.slot) && eye.slot >= 9
			? { sourceSlot: eye.slot, hotbarSlot: o.inventory.selectedSlot ?? 0, expectedItemId: EYE, minRemainingDurability: 0 } : { itemId: EYE });
		if (end) return end;
		// A click taken twice from here: step back from what is in the way before the next try, as a player does.
		if (blocked >= 2 && steppedFor < blocked) {
			steppedFor = blocked;
			const back = direction((o.player.yaw ?? 0) + 180);
			const end = await act('travel_to', bounded({ x: o.player.x + back.x * 4, z: o.player.z + back.z * 4, tolerance: 1.5, build: false }));
			if (end && end.reasonCode !== 'FIND_BLOCKED') return end;
			continue;
		}
		// Face the way the last eye flew, a little up, so this one flies into view from the hand.
		const previous = state.throws.at(-1);
		if (blocked > 0) {
			// The last click was taken at eye level: turn aside and look well up, over what took it.
			const faced = await act('control', { forward: 0, strafe: 0, jump: false, sneak: false, sprint: false, attack: false, use: false,
				yaw: (((Number.isFinite(previous?.yaw) ? previous.yaw : o.player.yaw ?? 0) + 90 * blocked + 180) % 360 + 360) % 360 - 180, pitch: CLEAR_THROW_PITCH,
				selectedSlot: o.inventory.selectedSlot ?? 0, hand: 'main', ticks: 2 });
			if (faced) return faced;
		} else if (Number.isFinite(previous?.yaw)) {
			const faced = await act('control', { forward: 0, strafe: 0, jump: false, sneak: false, sprint: false, attack: false, use: false,
				yaw: previous.yaw, pitch: -20, selectedSlot: o.inventory.selectedSlot ?? 0, hand: 'main', ticks: 2 });
			if (faced) return faced;
		}
		if (left() < 1000) return finish('FIND_BUDGET', 'timeoutMs exhausted before throw');
		state.scanTurns = 0;
		state.eyeWaits = 0;
		state.beforeFlights = flights(o).map(e => e.flightId ?? e.sequence);
		state.seaSkips = 0;
		if (spotOn) { state.spotWalks = 0; delete state.throwHere; }
		state.throws.push({ from: { x: o.player.x, y: o.player.y, z: o.player.z }, eyesBefore: eyesHeld(o) });
		state.phase = 'flight';
		state.waited = false;
		const thrown = await act('use_item', { expectedItemId: EYE, mode: 'once', hand: 'main', durationMs: Math.min(250, left()) });
		state.throws.at(-1).eyesAfter = eyesHeld(o);
		if (thrown && notThrown(state.throws.at(-1))) {
			if (thrown.reasonCode === 'FIND_BLOCKED') {
				const end = unthrown();
				if (end) return end;
				continue;
			}
			state.throws.pop();
			state.phase = 'throw';
			return finish(thrown.reasonCode, thrown.find?.eyes?.stoppedBy ?? 'interrupted', thrown.find?.seen ?? null);
		}
		body.progress?.({ label: `Eye throw ${state.throws.length}: ${eyesHeld(o)} eyes held` });
		if (thrown) return thrown;
	}
	return finish('FIND_BUDGET', 'timeoutMs exhausted');
}
