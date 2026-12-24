// food.fishToo: a hungry bot with a salmon or cod near and no land animal in view has its dinner there (meal-rule.mjs asks),
// and any hunt for these fish goes in dives with a full breath between them. One long fight does neither well: the body
// comes up at 4.5 s of air, takes half a second of breath and is down again for two, and the "drowning" call at the first
// second under water ended 5 of 8 recorded hunts with 14.4 of 15 s of air left.
import { getSwitch } from './switches.mjs';

/** Hunger plus saturation of each fish once cooked (skill-fits.mjs FOOD_POINTS). */
export const FISH = Object.freeze({ salmon: 12.6, cod: 9 });
/** One dive, short enough to be back up before 5 of the 15 s of air (fork-rule.mjs bodyDanger) are left. */
const DIVE_MS = 9_000;
/** The first dive gets the time of the way to the water on top: blocks a second, and at most this long. */
const RUN = 4;
const RUN_MS = 3_000;
/** Dives in a row without a fish before the hunt is given up. */
const EMPTY_DIVES = 4;
const HUNT_MS = 180_000;
/** Breath to go down with, and one-second swims up to wait for it. */
const FULL_BREATH = 0.95;
const BREATHS = 6;

const bare = (id) => String(id ?? '').replace(/^minecraft:/, '');

export function fishTooOn(environment) {
	return getSwitch('food.fishToo', environment).value === true;
}

export function isFish(mob) {
	return Object.hasOwn(FISH, bare(mob));
}

const heldOf = (o, item) => (o?.inventory?.items ?? []).reduce((sum, row) => sum + (bare(row.itemId) === bare(item) ? row.count : 0), 0);
const breath = (o) => {
	const { air, maxAir = 300 } = o?.player ?? {};
	return Number.isFinite(air) ? air / maxAir : 1;
};

/** Up to the surface and there until the breath is full again. */
async function breathe(body) {
	for (let n = 0; n < BREATHS && !body.interrupted() && !body.stopped(); n += 1) {
		const o = await body.observe();
		if (o?.player?.underWater !== true && breath(o) >= FULL_BREATH) return;
		const slot = o?.inventory?.selectedSlot;
		await body.act('control', { forward: 0, strafe: 0, jump: true, sneak: false, sprint: false, attack: false, use: false,
			yaw: Number.isFinite(o?.player?.yaw) ? o.player.yaw : 0, pitch: -30, selectedSlot: Number.isSafeInteger(slot) ? slot : 0, hand: 'main', ticks: 20 });
	}
}

/**
 * Hunts the fish `mob` ({mob, x, z}) with fight_until arguments `fight`, dive by dive, and returns the last fight's
 * result. body.diving tells the runtime (order-stops.mjs) that the air is looked after here.
 */
export async function catchFish(body, mob, fight, now = Date.now) {
	const end = now() + Math.min(HUNT_MS, fight.timeoutMs);
	let result = null, empty = 0, first = true;
	body.diving?.(true);
	try {
		while (!body.interrupted() && !body.stopped() && end - now() > 1_000) {
			const o = await body.observe();
			const run = first && o?.player?.inWater !== true && o?.player?.underWater !== true ? Math.hypot(mob.x - o?.player?.x, mob.z - o?.player?.z) / RUN * 1_000 : 0;
			first = false;
			result = await body.act('fight_until', { ...fight, timeoutMs: Math.round(Math.max(1_000, Math.min(end - now(), DIVE_MS + (run > 0 ? Math.min(RUN_MS, run) : 0)))) });
			if (body.interrupted() || body.stopped()) break;
			await breathe(body);
			// Only a dive that ran out of time is followed by another: a filled hunt or one with no fish left is over.
			if (!/TIMED_OUT/.test(`${result?.state} ${result?.reasonCode}`)) break;
			const got = heldOf(await body.observe(), fight.untilItem);
			if (got >= fight.untilCount) return { ...result, state: 'SUCCEEDED' };
			empty = got > heldOf(o, fight.untilItem) ? 0 : empty + 1;
			if (empty >= EMPTY_DIVES) break;
		}
	} finally { body.diving?.(false); }
	return result;
}
