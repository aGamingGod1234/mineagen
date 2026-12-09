// Walk observed stronghold passages. Coordinates come only from sight, memory and footing, never structure lookup.
import { getSwitch } from './switches.mjs';

export const skipFailed = (environment = process.env) => getSwitch('find.portalSkipFailed', environment).value;
export const portalSweep = (environment = process.env) => getSwitch('find.portalSweep', environment).value;
// Sweep (10 Dec, 8 twelve-eye games): 89 handbacks were walks to wall tops 1-5 blocks away and 3 up, surface footing
// 14-63 blocks overhead sat among the destinations, the model's 32-64 block circle ended short of the room, and iron doors
// shut one stronghold's room off. A player walks the floor, opens doors, heads for the hall it has not stood in yet and
// keeps going until the room shows.
const SWEEP_MIN_RADIUS = 96;
// Strongholds stack corridors over 3-4 levels: footing this far above or below the feet is still a passage (live g4a, 10 Dec:
// a band of 8 dropped every passage at the room's level once the walk went down a stair, 45 blocks short of the room).
const SWEEP_BAND = 14;
// The farthest-from-ground-stood-on order (draft #323) walks legs no longer than this; longer ones go last.
const LEG_MAX = 12;
// Iron doors open only by a button or a pickaxe; walking treats a shut one as a wall.
const IRON_DOOR = 'minecraft:iron_door';
const HAND_DOOR = /^minecraft:(?!iron_)[a-z_]+_door$/;
const DOOR_REACH = 4;
const SAME_FLOOR = 1.5;
// Spots this close to an opened door that a walk failed to reach before were shut behind it; they are tried again.
const BEHIND_DOOR = 12;
// Spots this near that the seen-spot walk cannot reach are walked to by the pathfinder (navigate_to).
const PATH_NEAR = 16;
// Masonry at or above the feet this near is a wall; farther it may be another level's floor.
const UPPER_FLOOR_NEAR = 6;
// Spots a walk failed to reach stay failed for the whole stronghold, and so does footing this close to one: they are the
// tops of walls and ceilings the masonry rows offer as floor. One call tries this many before it hands back.
const FAILED_NEAR = 1.5;
const FAILS_PER_CALL = 4;
export const portalTarget = target => /^(minecraft:)?end_portal_frame$/.test(target.block ?? '');
const FRAME = 'minecraft:end_portal_frame';
const MASONRY = /^minecraft:(?:(?:mossy_|cracked_)?stone_bricks|stone_brick_stairs|stone_brick_slab)$/;
const point = p => p && ['x', 'y', 'z'].every(k => Number.isFinite(p[k]));
const distance = (a, b) => Math.hypot(a.x - b.x, a.y - b.y, a.z - b.z);
const key = p => `${Math.floor(p.x)},${Math.floor(p.y)},${Math.floor(p.z)}`;
const freshRows = o => o?.continuity?.rememberedSections?.includes('blocks') ? []
	: [...(o?.blocks ?? []), ...(o?.sighted?.blocks ?? []), ...(o?.landmarks ?? [])].filter(point);
export const strongholdNearby = (o, body) => [...freshRows(o), ...(body.known?.(o, MASONRY)?.blocks ?? [])]
	.some(r => MASONRY.test(r.blockId) && distance(r, o.player) <= 24);

export async function findPortalRoom(body, { observation, deadline, within: asked, dangerCodes, dangerNow }) {
	let o = observation, survey = null;
	const sweep = portalSweep();
	const within = sweep ? Math.max(asked ?? 0, SWEEP_MIN_RADIUS) : asked;
	const eyes = body.eyeSearchState ??= {};
	const s = eyes.portal ??= { origin: { x: o.player.x, y: o.player.y, z: o.player.z }, visited: [], pending: [], walked: 0 };
	// A twelve-eyes game handed back the same few unreachable spots 3-5 times each for 87 min, 40 blocks short of the room.
	const skip = skipFailed();
	s.failed ??= [];
	let failsHere = 0;
	s.doors ??= [];
	s.doorsOpened ??= 0;
	const failedNear = p => skip && !p.frame && s.failed.some(f => distance(f, p) < FAILED_NEAR);
	const left = () => deadline - body.now();
	const rows = () => [...freshRows(o), ...(survey?.blocks ?? []), ...(survey?.poi ?? [])].filter(point);
	const safety = () => o.player.health <= 8 ? 'LOW_HEALTH' : o.player.inLava || o.player.hazard === 'lava' ? 'IN_LAVA'
		: o.player.onFire ? 'ON_FIRE' : o.player.underWater && (o.player.air < 60 || o.player.airSecondsLeft < 3) ? 'AIR_RESERVE_REACHED' : dangerNow(o);
	const nearFrame = sample => freshRows(sample).find(r => r.blockId === FRAME && distance(r, sample.player) <= 4) ?? null;
	const arrival = () => nearFrame(o) ?? rows().find(r => r.blockId === FRAME && distance(r, o.player) <= 4);
	const finish = (reasonCode, stoppedBy, seen = null, approach = null) => ({ state: reasonCode === 'FIND_SEEN' ? 'SUCCEEDED' : 'FAILED', reasonCode,
		message: `${stoppedBy}; portal search walked ${Math.round(s.walked)} blocks, ${s.pending.length} observed destinations left. Resume with find block end_portal_frame after handling the stop; no more eye throws.`,
		find: { target: 'end_portal_frame', covered: { walked: Math.round(s.walked) },
			portal: { origin: { ...s.origin }, visited: s.visited.length, pending: structuredClone(s.pending.slice(0, 6)), pendingCount: s.pending.length,
				...(skip ? { failed: s.failed.length } : {}), ...(sweep ? { doorsOpened: s.doorsOpened } : {}), stoppedBy, ...(approach ? { approach } : {}) },
			...(seen ? { seen: { ...seen, id: FRAME, via: 'portal room sight' } } : {}) } });
	const inside = p => Math.hypot(p.x - s.origin.x, p.z - s.origin.z) <= within;
	// A one-block corridor mouth lies within 3 blocks of the spot it is seen from; the sweep keeps it open until stood near.
	const seenRadius = sweep ? 1.5 : 3;
	const visited = p => s.visited.some(v => distance(v, p) < seenRadius);
	const doorDone = d => s.doors.some(q => q.x === d.x && q.z === d.z && Math.abs(q.y - d.y) <= 1);
	// One shut door per column (its lower half), within this floor band.
	const shutDoors = () => {
		if (!sweep) return [];
		const columns = new Map();
		for (const r of [...rows(), ...(body.known?.(o, /^minecraft:[a-z_]+_door$/)?.blocks ?? [])]) {
			if ((r.blockId !== IRON_DOOR && !HAND_DOOR.test(r.blockId ?? '')) || !point(r) || String(r.state?.open) === 'true') continue;
			const cell = { x: Math.floor(r.x), y: Math.floor(r.y), z: Math.floor(r.z), hand: r.blockId !== IRON_DOOR };
			const had = columns.get(`${cell.x},${cell.z}`);
			if (!had || cell.y < had.y) columns.set(`${cell.x},${cell.z}`, cell);
		}
		return [...columns.values()].filter(d => !doorDone(d) && inside(d) && Math.abs(d.y - o.player.y) <= SWEEP_BAND);
	};
	// Floor in the band around the feet: no surface footing seen through a shaft, nothing far above or below.
	const onFloor = p => Math.abs(p.y - o.player.y) <= SWEEP_BAND;
	const collect = () => {
		const known = body.known?.(o, sweep ? /^minecraft:(?:end_portal_frame|[a-z_]+_door|(?:mossy_|cracked_)?stone_bricks|stone_brick_stairs|stone_brick_slab)$/
			: /^minecraft:(?:end_portal_frame|(?:mossy_|cracked_)?stone_bricks|stone_brick_stairs|stone_brick_slab)$/)?.blocks ?? [];
		const blocks = [...rows(), ...known].filter(point);
		const solid = new Set(blocks.filter(r => !/^minecraft:(?:air|cave_air|void_air|[a-z_]+_door)$/.test(r.blockId)).map(key));
		const feet = Math.floor(o.player.y);
		const candidates = [...(body.frontier?.(o)?.candidates ?? []).filter(p => !p.blocked && (!sweep || (p.footing !== 'seen_surface' && onFloor(p))))
				.map(p => ({ ...p, x: p.x + 0.5, z: p.z + 0.5 })),
			// Swept, masonry near the feet offers its top only below them: a brick at feet height is a wall, and its top a wall top.
			// Farther off it may be the floor of a hall on another level, tried after the level ones (cost below).
			...blocks.filter(r => MASONRY.test(r.blockId) && (!sweep ? r.y <= o.player.y && r.y >= o.player.y - 8
				: r.y >= feet - SWEEP_BAND && (r.y <= feet - 1 || (r.y <= feet + SWEEP_BAND && Math.hypot(r.x + 0.5 - o.player.x, r.z + 0.5 - o.player.z) > UPPER_FLOOR_NEAR))))
				.map(r => ({ x: r.x + 0.5, y: r.y + 1, z: r.z + 0.5 })),
			...blocks.filter(r => r.blockId === FRAME).map(r => ({ ...r, frame: true }))];
		for (const p of candidates) {
			if (!point(p) || !inside(p) || (!p.frame && visited(p)) || failedNear(p)) continue;
			if (!p.frame && (solid.has(key(p)) || solid.has(key({ ...p, y: p.y + 1 })))) continue;
			if (!s.pending.some(q => key(q) === key(p))) s.pending.push(p);
		}
		const kept = s.pending.filter(p => p.frame || (!visited(p) && !failedNear(p)));
		// Swept, a seen frame stays a destination however many spots are seen after it (live g6c, 10 Dec: frames seen from the
		// cave under the room fell off the 256-spot list, and the body stood 3 blocks from the doorway with no reason to go in).
		const frames = sweep ? kept.filter(p => p.frame).slice(-64) : [];
		s.pending = sweep ? [...frames, ...kept.filter(p => !p.frame).slice(-(256 - frames.length))] : kept.slice(-256);
	};
	const act = async (args, toFrame = false) => {
		if (left() < 1000) return { end: finish('FIND_BUDGET', 'timeoutMs exhausted') };
		if (safety()) return { end: finish('FIND_DANGER', safety()) };
		const before = { ...o.player };
		survey = null;
		let result = await body.act('travel_to', { ...args, timeoutMs: Math.floor(Math.min(left(), 20_000)) }, { watch: nearFrame });
		o = await body.observe();
		// The seen-spot walk finds no route from a stair or slab half a block up (live g4a start, 10 Dec: every walk after
		// the first door handed back NO_ROUTE from y34.5). Swept, a near spot is walked to by the pathfinder instead.
		// A seen frame the seen-spot walk did not reach is walked by the pathfinder from wherever the body stopped.
		const stuck = ['NO_ROUTE', 'STALLED_IN_PLACE'].includes(result?.reasonCode) && distance(before, o.player) < 0.5;
		if (sweep && (stuck || toFrame && result?.state !== 'SUCCEEDED') && distance(args, o.player) <= PATH_NEAR
			&& left() >= 1000 && !safety() && !result?.interruptedBy) {
			const walked = await body.act('navigate_to', { x: args.x, y: args.y, z: args.z, tolerance: Math.max(1, args.tolerance ?? 1), sprint: false,
				timeoutMs: Math.floor(Math.min(left(), 15_000)) }, { watch: nearFrame });
			o = await body.observe();
			if (walked?.state === 'SUCCEEDED' || walked?.interruptedBy || dangerCodes.has(walked?.reasonCode) || walked?.seen) result = walked;
		}
		s.walked += distance(before, o.player);
		if (result?.interruptedBy || dangerCodes.has(result?.reasonCode) || safety()) {
			return { end: finish('FIND_DANGER', safety() ?? result?.reasonCode ?? result.interruptedBy) };
		}
		const frame = arrival() ?? (result?.seen?.blockId === FRAME && distance(result.seen, o.player) <= 4 ? result.seen : null);
		if (frame) return { end: finish('FIND_SEEN', `Portal room reached at ${frame.x},${frame.y},${frame.z}`, frame) };
		return { result, before };
	};
	// Per-call work bound; the goal-scoped state survives a budget, danger or blocked handback.
	for (let leg = 0; leg < 64 && left() >= 1000; leg++) {
		if (safety()) return finish('FIND_DANGER', safety());
		if (arrival()) return finish('FIND_SEEN', 'Portal room reached', arrival());
		if (!visited(o.player)) s.visited.push({ x: o.player.x, y: o.player.y, z: o.player.z });
		if (body.look) {
			const look = await body.look({ pitch: 15, survey: { include: ['blocks', 'poi', 'blocks:minecraft:end_portal_frame', ...(sweep ? [`blocks:${IRON_DOOR}`, 'blocks:minecraft:oak_door'] : [])] } });
			survey = look?.survey ?? null;
			o = await body.observe();
		}
		if (safety()) return finish('FIND_DANGER', safety());
		if (arrival()) return finish('FIND_SEEN', 'Portal room reached', arrival());
		collect();
		// A door is opened once no open passage on this floor is left to walk: a row of cell doors along a hall never wins
		// over the corridor out of it (live g6a and g6b, 10 Dec: 23-25 cell doors opened nearest first, the corridor to the
		// room 12 blocks off never walked).
		const door = shutDoors().sort((a, b) => distance(a, o.player) - distance(b, o.player))[0];
		const openHere = s.pending.some(p => p.frame || (inside(p) && distance(p, o.player) > 2 && Math.abs(p.y - o.player.y) <= SAME_FLOOR));
		if (door && !openHere) {
			const centre = { x: door.x + 0.5, y: door.y, z: door.z + 0.5 };
			if (distance(centre, o.player) > DOOR_REACH) {
				const { end } = await act({ ...centre, build: false, tolerance: 2.5, boundaryX: s.origin.x, boundaryZ: s.origin.z, boundaryRadius: within });
				if (end) return end;
			}
			let opened = false;
			if (distance(centre, o.player) <= DOOR_REACH + 0.5) {
				const { hand, ...cell } = door;
				// A wooden door opens by hand; an iron door has no button or plate in reach here, so the pickaxe opens it.
				const done = hand ? await body.act('set_door', { ...cell, open: true })
					: await body.act('break_block', { ...cell, expectedBlockId: IRON_DOOR, timeoutMs: Math.floor(Math.min(left(), 15_000)) });
				o = await body.observe();
				if (done?.interruptedBy || dangerCodes.has(done?.reasonCode) || safety()) return finish('FIND_DANGER', safety() ?? done?.reasonCode ?? done.interruptedBy);
				opened = done?.state === 'SUCCEEDED';
			}
			// Opened or out of reach, a door is tried once per stronghold.
			s.doors.push(door);
			if (opened) {
				// travel_to walks only between seen standing spots and stops short of a doorway cell: step into the doorway,
				// then two blocks past it on the far side.
				const from = { ...o.player };
				const into = await body.act('navigate_to', { x: centre.x, y: door.y, z: centre.z, tolerance: 0.6, sprint: false, timeoutMs: 10_000 });
				if (into?.state !== 'SUCCEEDED') await body.act('navigate_to', { x: centre.x, y: door.y - 1, z: centre.z, tolerance: 0.6, sprint: false, timeoutMs: 10_000 });
				const dx = centre.x - from.x, dz = centre.z - from.z, alongX = Math.abs(dx) >= Math.abs(dz);
				o = await body.observe();
				await body.act('navigate_to', { x: centre.x + (alongX ? 2 * Math.sign(dx || 1) : 0), y: Math.floor(o.player.y), z: centre.z + (alongX ? 0 : 2 * Math.sign(dz || 1)),
					tolerance: 1, sprint: false, timeoutMs: 10_000 });
				o = await body.observe();
				s.walked += distance(from, o.player);
				if (safety()) return finish('FIND_DANGER', safety());
				s.doorsOpened++;
				failsHere = 0;
				s.failed = s.failed.filter(f => distance(f, centre) > BEHIND_DOOR);
				body.progress?.({ label: `Portal room search: opened a door at ${door.x},${door.y},${door.z}` });
			}
			continue;
		}
		const novelty = p => Math.min(Infinity, ...s.visited.map(v => distance(v, p)));
		// Swept, the next spot is the one farthest from ground already stood on, within a leg; a spot more than a step
		// above the feet is a wall or ceiling top far more often than a landing, so it goes last with the long legs.
		const cost = p => !sweep ? distance(p, o.player)
			: distance(p, o.player) > LEG_MAX || p.y > o.player.y + 1.5 ? 100 + distance(p, o.player) : -novelty(p);
		const next = s.pending.filter(p => inside(p) && distance(p, o.player) > 2)
			.sort((a, b) => Number(!!b.frame) - Number(!!a.frame) || cost(a) - cost(b))[0];
		if (!next) return finish('FIND_BLOCKED', 'No unvisited observed passage; inspect the doorway or stair here, then resume');
		const dest = next;
		const { end, result, before } = await act({ x: dest.x, y: dest.y, z: dest.z, build: false, tolerance: dest.frame ? 3 : 1,
			boundaryX: s.origin.x, boundaryZ: s.origin.z, boundaryRadius: within }, !!dest.frame);
		if (end) return end;
		// Arrival within tolerance can stop short of a stair-top spot; the spot itself counts as stood on.
		if (sweep && result?.state === 'SUCCEEDED' && !dest.frame) s.visited.push({ x: dest.x, y: dest.y, z: dest.z });
		if (result?.state !== 'SUCCEEDED' && !['NO_ROUTE', 'TRAVEL_TIMEOUT', 'TRAVEL_STALLED', 'STALLED_IN_PLACE'].includes(result?.reasonCode)) return finish('FIND_BLOCKED', result?.reasonCode ?? 'Walking stopped');
		// A spot the walk did not reach is not offered again in this stronghold, whether or not the body moved on the way.
		if (skip && result?.state !== 'SUCCEEDED' && !dest.frame) {
			s.failed.push({ x: dest.x, y: dest.y, z: dest.z });
			s.pending = s.pending.filter(p => !failedNear(p));
		}
		// Another nearby target does not resolve a missing passage from this same standing spot.
		const noProgress = ['NO_ROUTE', 'STALLED_IN_PLACE'].includes(result?.reasonCode) && distance(before, o.player) < 0.5;
		// With failed spots remembered, the next spot is tried from here before the search hands back.
		if (noProgress && skip && ++failsHere < FAILS_PER_CALL) continue;
		if (noProgress) {
			const actual = { x: o.player.x, y: o.player.y, z: o.player.z };
			return finish('FIND_BLOCKED', `Walking made no progress from this standing spot. Requested floor feet y${dest.y}, stopped at y${actual.y}; inspect the observed doorway, stairs or obstruction before resuming`, null,
				{ requested: { x: dest.x, y: dest.y, z: dest.z }, actual, verticalGap: dest.y - actual.y,
					reasonCode: result.reasonCode, message: result.message });
		}
		body.progress?.({ label: `Portal room search: ${Math.round(s.walked)} blocks walked, ${s.pending.length} observed destinations` });
	}
	return finish('FIND_BUDGET', 'Portal search work/time budget exhausted');
}
