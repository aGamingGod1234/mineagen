// Walk observed stronghold passages. Coordinates come only from sight, memory and footing, never structure lookup.
import { getSwitch } from './switches.mjs';

export const skipFailed = (environment = process.env) => getSwitch('find.portalSkipFailed', environment).value;
export const heardLavaSteer = (environment = process.env) => getSwitch('find.heardLava', environment).value;
const SOUND_YAW = Object.freeze({ front: 0, front_right: 45, right: 90, back_right: 135, back: 180, back_left: -135, left: -90, front_left: -45 });
// A heard source this close (horizontally) to where the body stood is given up: reached with no frame in view.
const HEARD_THERE = 4;
// A tunnel toward a sound heard behind a wall aims this many blocks past the estimate: the estimate is coarse (eighth of a
// turn, rounded distance) and the pool sits at the near edge of the room.
const PAST_SOUND = 4;
// A tunnel into a room behind lava plugs each source it opens (3 in the g4 room): 20 s ran out at the wall.
const TUNNEL_MS = 60_000;
/**
 * Where the nearest lava the body hears lies, from its direction, height word and distance (the room's pool, or a decoy
 * cave pool): { x, y, z } or null. Lava above the feet is skipped; the room's pool lies at or below a passage floor.
 */
/**
 * After a tunnel toward heard lava stops on seeing the frame from the room's wall, the pool's channel usually lies between
 * (the walk will not cross it unbuilt): the body tunnels on toward the frame it sees, plugging what it opens, until it stands
 * near it. Returns the tunnel's result or null when no frame is in the rows.
 */
async function tunnelToFrame(body, frame, left, nearFrame, timeoutMs, bound) {
	if (!frame || left() <= 5000) return null;
	return body.act('dig_to', { pattern: 'tunnel', x: Math.floor(frame.x), z: Math.floor(frame.z), maxBlocks: 8, ...bound,
		timeoutMs: Math.floor(Math.min(left(), timeoutMs)) }, { watch: nearFrame });
}
/** The cell a dig's TARGET_SEEN message names ("... end_portal_frame seen at x,y,z, ..."), or null. */
export const frameSeenAt = message => {
	const m = String(message ?? '').match(/end_portal_frame seen at (-?\d+),(-?\d+),(-?\d+)/);
	return m ? { x: Number(m[1]), y: Number(m[2]), z: Number(m[3]) } : null;
};
/** Lava heard level with the head within 16 blocks: a player digging down toward a pool stops there and tunnels across. */
export const soundsLevel = sample => (Array.isArray(sample?.player?.heard) ? sample.player.heard : [])
	.some(row => String(row?.sound ?? '').includes('lava') && row.elevation === 'level' && Number.isFinite(row.distance) && row.distance <= 16);
export function heardLavaPoint(player, dropped = []) {
	if (![player?.x, player?.y, player?.z, player?.yaw].every(Number.isFinite)) return null;
	const rows = (Array.isArray(player.heard) ? player.heard : []).filter(row => String(row?.sound ?? '').includes('lava')
		&& SOUND_YAW[row.direction] !== undefined && Number.isFinite(row.distance) && row.elevation !== 'above')
		.sort((a, b) => a.distance - b.distance);
	for (const row of rows) {
		const yaw = (player.yaw + SOUND_YAW[row.direction]) * Math.PI / 180;
		const p = { x: player.x - Math.sin(yaw) * row.distance, y: player.y + (row.elevation === 'below' ? -4 : 0), z: player.z + Math.cos(yaw) * row.distance };
		if (!dropped.some(d => Math.hypot(d.x - p.x, d.z - p.z) < 8)) return p;
	}
	return null;
}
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

export async function findPortalRoom(body, { observation, deadline, within, dangerCodes, dangerNow }) {
	let o = observation, survey = null;
	const eyes = body.eyeSearchState ??= {};
	const s = eyes.portal ??= { origin: { x: o.player.x, y: o.player.y, z: o.player.z }, visited: [], pending: [], walked: 0 };
	// A twelve-eyes game handed back the same few unreachable spots 3-5 times each for 87 min, 40 blocks short of the room.
	const skip = skipFailed();
	const steer = heardLavaSteer();
	s.failed ??= [];
	s.heardDropped ??= [];
	let failsHere = 0;
	const failedNear = p => skip && !p.frame && s.failed.some(f => distance(f, p) < FAILED_NEAR);
	const left = () => deadline - body.now();
	const rows = () => [...freshRows(o), ...(survey?.blocks ?? []), ...(survey?.poi ?? [])].filter(point);
	const safety = () => o.player.health <= 8 ? 'LOW_HEALTH' : o.player.inLava || o.player.hazard === 'lava' ? 'IN_LAVA'
		: o.player.onFire ? 'ON_FIRE' : o.player.underWater && (o.player.air < 60 || o.player.airSecondsLeft < 3) ? 'AIR_RESERVE_REACHED' : dangerNow(o);
	const nearFrame = sample => freshRows(sample).find(r => r.blockId === FRAME && distance(r, sample.player) <= 4) ?? null;
	const arrival = () => nearFrame(o) ?? rows().find(r => r.blockId === FRAME && distance(r, o.player) <= 4);
	// The frame a tunnel stopped on: the nearest frame row, else the cell the dig names (its own look sees past the rows).
	const seenFrame = tunnel => rows().filter(r => r.blockId === FRAME).sort((a, b) => distance(a, o.player) - distance(b, o.player))[0]
		?? frameSeenAt(tunnel?.message);
	const finish = (reasonCode, stoppedBy, seen = null, approach = null) => ({ state: reasonCode === 'FIND_SEEN' ? 'SUCCEEDED' : 'FAILED', reasonCode,
		message: `${stoppedBy}; portal search walked ${Math.round(s.walked)} blocks, ${s.pending.length} observed destinations left. Resume with find block end_portal_frame after handling the stop; no more eye throws.`,
		find: { target: 'end_portal_frame', covered: { walked: Math.round(s.walked) },
			portal: { origin: { ...s.origin }, visited: s.visited.length, pending: structuredClone(s.pending.slice(0, 6)), pendingCount: s.pending.length,
				...(skip ? { failed: s.failed.length } : {}), stoppedBy, ...(approach ? { approach } : {}) },
			...(seen ? { seen: { ...seen, id: FRAME, via: 'portal room sight' } } : {}) } });
	const inside = p => Math.hypot(p.x - s.origin.x, p.z - s.origin.z) <= within;
	// Every heard-lava dig keeps to the walk's search circle and ends the search on any safety stop it reports.
	const bound = { boundaryX: s.origin.x, boundaryZ: s.origin.z, boundaryRadius: within };
	const digStop = r => r?.interruptedBy || (dangerCodes.has(r?.reasonCode) ? r.reasonCode : null);
	const visited = p => s.visited.some(v => distance(v, p) < 3);
	const collect = () => {
		const known = body.known?.(o, /^minecraft:(?:end_portal_frame|(?:mossy_|cracked_)?stone_bricks|stone_brick_stairs|stone_brick_slab)$/)?.blocks ?? [];
		const blocks = [...rows(), ...known].filter(point);
		const solid = new Set(blocks.filter(r => !/^minecraft:(?:air|cave_air|void_air|[a-z_]+_door)$/.test(r.blockId)).map(key));
		const candidates = [...(body.frontier?.(o)?.candidates ?? []).filter(p => !p.blocked).map(p => ({ ...p, x: p.x + 0.5, z: p.z + 0.5 })),
			...blocks.filter(r => MASONRY.test(r.blockId) && r.y <= o.player.y && r.y >= o.player.y - 8)
				.map(r => ({ x: r.x + 0.5, y: r.y + 1, z: r.z + 0.5 })),
			...blocks.filter(r => r.blockId === FRAME).map(r => ({ ...r, frame: true }))];
		for (const p of candidates) {
			if (!point(p) || !inside(p) || (!p.frame && visited(p)) || failedNear(p)) continue;
			if (!p.frame && (solid.has(key(p)) || solid.has(key({ ...p, y: p.y + 1 })))) continue;
			if (!s.pending.some(q => key(q) === key(p))) s.pending.push(p);
		}
		s.pending = s.pending.filter(p => p.frame || (!visited(p) && !failedNear(p))).slice(-256);
	};
	const act = async args => {
		if (left() < 1000) return { end: finish('FIND_BUDGET', 'timeoutMs exhausted') };
		if (safety()) return { end: finish('FIND_DANGER', safety()) };
		const before = { ...o.player };
		survey = null;
		const result = await body.act('travel_to', { ...args, timeoutMs: Math.floor(Math.min(left(), 20_000)) }, { watch: nearFrame });
		o = await body.observe();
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
			const look = await body.look({ pitch: 15, survey: { include: ['blocks', 'poi', 'blocks:minecraft:end_portal_frame'] } });
			survey = look?.survey ?? null;
			o = await body.observe();
		}
		if (safety()) return finish('FIND_DANGER', safety());
		if (arrival()) return finish('FIND_SEEN', 'Portal room reached', arrival());
		collect();
		// find.heardLava: the room's pool pops; spots nearest the lava heard go first, and with none left the walk heads
		// for the sound itself. A source reached with no frame in view is given up (decoy pools were heard 27-51 min).
		let heard = steer ? heardLavaPoint(o.player, s.heardDropped) : null;
		if (heard && Math.hypot(heard.x - o.player.x, heard.z - o.player.z) <= HEARD_THERE) {
			s.heardDropped.push(heard);
			heard = heardLavaPoint(o.player, s.heardDropped);
		}
		const from = heard ? p => Math.hypot(p.x - heard.x, p.z - heard.z) + Math.abs(p.y - heard.y) : p => distance(p, o.player);
		const next = s.pending.filter(p => inside(p) && distance(p, o.player) > 2)
			.sort((a, b) => Number(!!b.frame) - Number(!!a.frame) || from(a) - from(b))[0]
			?? (heard ? { x: heard.x, y: heard.y, z: heard.z, heard: true } : null);
		if (!next) return finish('FIND_BLOCKED', 'No unvisited observed passage; inspect the doorway or stair here, then resume');
		const dest = next;
		const { end, result, before } = await act({ x: dest.x, y: dest.y, z: dest.z, build: false, tolerance: dest.frame ? 3 : dest.heard ? HEARD_THERE : 1,
			boundaryX: s.origin.x, boundaryZ: s.origin.z, boundaryRadius: within });
		if (end) return end;
		// A walk toward the sound itself is tried once from each spot: reached or not, that estimate is given up.
		const dropped = dest.heard ? { x: dest.x, y: dest.y, z: dest.z } : null;
		if (dropped) s.heardDropped.push(dropped);
		// A dig toward the sound that stops for danger has not used the sound up: a resumed search heads for it again.
		const danger = why => { s.heardDropped = s.heardDropped.filter(d => d !== dropped); return finish('FIND_DANGER', why); };
		// The walk got next to the sound but a wall stands between (the g4 room's north wall, 2 blocks from where the walk
		// stopped): as a player who hears the pool right behind the stone, the body tunnels on through toward it, past it by
		// a few blocks, until the frame shows. Lava the tunnel opens is plugged by the dig's own guard.
		const near = Math.hypot(dest.x - o.player.x, dest.z - o.player.z);
		if (dest.heard && near <= HEARD_THERE + 1 && left() > 5000 && !arrival()) {
			const from = { ...o.player };
			const ux = (dest.x - o.player.x) / Math.max(near, 0.5), uz = (dest.z - o.player.z) / Math.max(near, 0.5);
			const tunnel = await body.act('dig_to', { pattern: 'tunnel', x: Math.floor(dest.x + ux * PAST_SOUND), z: Math.floor(dest.z + uz * PAST_SOUND),
				maxBlocks: 10, stopWhenSeen: FRAME, ...bound, timeoutMs: Math.floor(Math.min(left(), TUNNEL_MS)) }, { watch: nearFrame });
			o = await body.observe();
			let stop = digStop(tunnel);
			if (!stop && tunnel?.reasonCode === 'TARGET_SEEN' && !arrival() && !safety()) {
				stop = digStop(await tunnelToFrame(body, seenFrame(tunnel), left, nearFrame, TUNNEL_MS, bound));
				o = await body.observe();
			}
			s.walked += distance(from, o.player);
			if (stop || safety()) return danger(safety() ?? stop);
			if (arrival()) return finish('FIND_SEEN', 'Portal room reached', arrival());
			if (distance(from, o.player) >= 0.5) continue;
		}
		// The room lies below a drop the walk will not take unseen (its stairs, or a corridor floor 3-6 blocks over it): as a
		// player who hears the pool below, the body digs stairs down toward the sound until the frame comes into view, from
		// wherever the walk stopped short of it.
		if (dest.heard && result?.state !== 'SUCCEEDED' && left() > 5000 && Math.floor(dest.y) < Math.floor(o.player.y)) {
			const from = { ...o.player };
			const dig = await body.act('dig_to', { pattern: 'stairs_down', x: Math.floor(dest.x), y: Math.floor(dest.y) - 3, z: Math.floor(dest.z),
				maxBlocks: 32, stopWhenSeen: FRAME, ...bound, timeoutMs: Math.floor(Math.min(left(), 30_000)) },
				{ watch: sample => nearFrame(sample) ?? (soundsLevel(sample) ? { lavaLevel: true } : null) });
			o = await body.observe();
			let stop = digStop(dig);
			// Lava first sounds level when its top is at the feet (the pool lies one block lower): one more step down brings the
			// cut level with the pool, where the dig opens and plugs it, instead of a block over it.
			let sighted = dig?.reasonCode === 'TARGET_SEEN' ? dig : null;
			if (!stop && dig?.seen?.lavaLevel && left() > 5000 && !safety()) {
				const step = await body.act('dig_to', { pattern: 'stairs_down', x: Math.floor(dest.x), y: Math.floor(o.player.y) - 1, z: Math.floor(dest.z),
					maxBlocks: 4, stopWhenSeen: FRAME, ...bound, timeoutMs: Math.floor(Math.min(left(), 10_000)) }, { watch: nearFrame });
				o = await body.observe();
				stop = digStop(step);
				if (step?.reasonCode === 'TARGET_SEEN') sighted = step;
			}
			// The stairs stopped on seeing the frame out of reach: tunnel on to it, as the flat tunnels do.
			if (!stop && sighted && !arrival() && !safety()) {
				stop = digStop(await tunnelToFrame(body, seenFrame(sighted), left, nearFrame, TUNNEL_MS, bound));
				o = await body.observe();
			}
			s.walked += distance(from, o.player);
			if (stop || safety()) return danger(safety() ?? stop);
			if (arrival()) return finish('FIND_SEEN', 'Portal room reached', arrival());
			// Stairs stop where the lava sounds level with the head (or at the depth alone); the last blocks to the sound are a
			// flat tunnel at that depth.
			if ((dig?.reasonCode === 'DIG_GOAL_REACHED' || dig?.seen?.lavaLevel) && Math.hypot(dest.x - o.player.x, dest.z - o.player.z) > 2 && left() > 5000) {
				const across = { ...o.player };
				const tunnel = await body.act('dig_to', { pattern: 'tunnel', x: Math.floor(dest.x), z: Math.floor(dest.z), maxBlocks: 16, stopWhenSeen: FRAME,
					...bound, timeoutMs: Math.floor(Math.min(left(), TUNNEL_MS)) }, { watch: nearFrame });
				o = await body.observe();
				stop = digStop(tunnel);
				if (!stop && tunnel?.reasonCode === 'TARGET_SEEN' && !arrival() && !safety()) {
					stop = digStop(await tunnelToFrame(body, seenFrame(tunnel), left, nearFrame, TUNNEL_MS, bound));
					o = await body.observe();
				}
				s.walked += distance(across, o.player);
				if (stop || safety()) return danger(safety() ?? stop);
				if (arrival()) return finish('FIND_SEEN', 'Portal room reached', arrival());
			}
			if (distance(from, o.player) >= 0.5) continue;
		}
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
