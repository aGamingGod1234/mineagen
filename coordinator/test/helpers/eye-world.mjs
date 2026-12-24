// A flat made-up world with one stronghold: eyes fly 12 blocks straight at its chunk corner (headings to a tenth of a degree,
// as the mod reports them), walks go 100 blocks an order and are refused outside the search circle, and stone bricks show only
// where the staircase goes down. `roof` and `biome` say what is over and under a place.
import { checkedSearchBody, searchFor } from './checked-body.mjs';

const tenth = v => Math.round(v * 10) / 10;
export function eyeWorld({ corner, start = { x: 0, z: 0 }, eyes = 16, stride = 100, keep = () => true, floor = 20, blocked = () => false, roof = () => false, biome = () => 'minecraft:plains' }) {
	let clock = 0, flown = 0, walked = 0, sky = null;
	const o = { player: { x: start.x, y: 70, z: start.z, yaw: 0, health: 20, skyOpen: true, threats: [] }, world: { dimension: 'minecraft:overworld' },
		inventory: { selectedSlot: 0, items: [{ itemId: 'minecraft:ender_eye', count: eyes, slot: 0 }] }, perception: { events: [] }, blocks: [], items: [] };
	const calls = [], throwsAt = [], digsAt = [];
	const throwEye = () => {
		const p = o.player, d = Math.hypot(corner.x - p.x, corner.z - p.z), sank = d <= 12;
		o.inventory.items[0].count--;
		throwsAt.push({ x: p.x, z: p.z });
		const u = d ? { x: (corner.x - p.x) / d, z: (corner.z - p.z) / d } : { x: 0, z: 1 }, far = Math.min(12, d);
		const event = { type: 'eye_of_ender_flight', flightId: ++flown, sequence: flown, from: { x: tenth(p.x), y: 71, z: tenth(p.z) },
			to: { x: tenth(p.x + u.x * far), y: sank ? 60 : 78, z: tenth(p.z + u.z * far) }, yaw: tenth(Math.atan2(-u.x, u.z) * 180 / Math.PI), vertical: sank ? 'sank' : 'rose', flewBlocks: far,
			outcome: keep(flown) ? 'dropped' : 'shattered' };
		if (keep(flown)) { event.droppedAt = { ...event.to, y: 70 }; o.items = [{ itemId: 'minecraft:ender_eye', stableId: `00000000-0000-4000-8000-${String(flown).padStart(12, '0')}`, ...event.droppedAt }]; }
		o.perception.events = [...o.perception.events.slice(-7), event];
	};
	const walk = (x, z) => {
		const p = o.player, d = Math.hypot(x - p.x, z - p.z), go = Math.min(stride, d);
		if (blocked(x, z)) return false;
		if (d) { p.x += (x - p.x) / d * go; p.z += (z - p.z) / d * go; }
		walked += go; clock += go * 230;
		return go === d;
	};
	const settle = () => {
		const p = o.player;
		if (p.y >= 70) p.skyOpen = !roof(p.x, p.z);
		if (p.skyOpen) sky = { x: p.x, y: p.y, z: p.z };
		o.world.biome = biome(p.x, p.z);
	};
	const outside = args => args.boundaryRadius !== undefined && Math.hypot(o.player.x - args.boundaryX, o.player.z - args.boundaryZ) + 2 >= args.boundaryRadius;
	const body = checkedSearchBody({ calls, o, eyeSearchState: {}, now: () => clock, openSky: () => sky && { ...sky }, observe: async () => { settle(); return structuredClone(o); }, look: async () => ({ survey: {} }), progress: () => {},
		act: async (type, args, options) => {
			calls.push({ type, args }); clock += 200;
			let result = { state: 'SUCCEEDED', reasonCode: 'ARRIVED' };
			if (type === 'use_item') throwEye();
			if (type === 'travel_to' || type === 'move_to') {
				if (outside(args)) result = { state: 'FAILED', reasonCode: 'SEARCH_BOUNDARY' };
				else if (blocked(args.x, args.z)) result = { state: 'FAILED', reasonCode: 'NO_PATH' };
				else if (!walk(args.x, args.z)) result = { state: 'FAILED', reasonCode: 'TRAVEL_TIMEOUT' };
			}
			if (type === 'pick_up_item') { const drop = o.items.find(r => r.stableId === args.targetSelector); if (drop) { walk(drop.x, drop.z); o.items = []; o.inventory.items[0].count++; } }
			if (type === 'dig_to') {
				if (args.pattern === 'steep_down' && o.player.y === 70) digsAt.push({ x: o.player.x, z: o.player.z });
				clock += 25_000; o.player.y = args.y;
				if (args.pattern === 'stairs_up') { o.player.y = 70; o.player.skyOpen = true; } else o.player.skyOpen = false;
				// The way down is seen from a dig that comes within 8 blocks of the staircase.
				if (o.player.y <= floor && Math.hypot(o.player.x - corner.x - 4, o.player.z - corner.z - 4) <= 8) o.blocks = [{ blockId: 'minecraft:stone_bricks', x: Math.floor(o.player.x), y: o.player.y, z: Math.floor(o.player.z) }];
			}
			const seen = options?.watch?.(o);
			return { ...result, ...(seen ? { seen } : {}) };
		},
	});
	return { body, o, calls, throwsAt, digsAt, throwEye, walked: () => walked, minutes: () => clock / 60_000 };
}
/** Finds, one after the other as the AI asks again, until stronghold blocks are seen or `finds` are used up. */
export async function searchOn(world, finds = 12, target = { structure: 'stronghold' }) {
	let result = null, used = 0;
	while (used < finds) {
		used++;
		result = await searchFor(target, world.body);
		if (result.reasonCode === 'FIND_SEEN') break;
	}
	return { result, used };
}
