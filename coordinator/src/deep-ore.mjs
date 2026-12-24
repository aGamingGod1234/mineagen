import { getSwitch } from './switches.mjs';

/**
 * obtain.deepOre: how a player goes for diamonds and redstone. The level: just above the lava level (cave air at y-55 and
 * below is lava), where a tunnel meets a vein as often as at y-58 and lava far less (8 recorded worlds, 17,202 chunks: a
 * vein every 147 against 140 steps, lava in the way 0.2 against 4.0 times in 1,000 steps). The tools: stone pickaxes for
 * the plain rock before the way down, for one iron pickaxe is used up by the way down alone.
 */
export const deepOre = (environment = process.env) => getSwitch('obtain.deepOre', environment).value;
export const DEEP_ORE_Y = -53;
const DEEP_ORE = /^(?:minecraft:)?(?:deepslate_)?(?:diamond|redstone)_ore$/;
// Two blocks a level on the way down (steep_down), and the tunnels to a vein: 280 blocks on average, 400 in three of four.
const BLOCKS_A_LEVEL = 2, TUNNEL_BLOCKS = 400;
const STONE_USES = 129;
export const MAX_TRIP_PICKS = 3;

export const isDeepOre = (block) => DEEP_ORE.test(block ?? '');

/** The level a search digs for the ore at, given the level it had. */
export const oreLevel = (name, before) => isDeepOre(name) && deepOre() ? DEEP_ORE_Y : before;

/** Stone pickaxes to make before a blind trip from height `y` with `uses` pickaxe uses in the bag. */
export function tripPicks(y, uses) {
	if (!Number.isFinite(y) || !Number.isFinite(uses)) return 0;
	const short = BLOCKS_A_LEVEL * Math.max(0, Math.floor(y) - DEEP_ORE_Y) + TUNNEL_BLOCKS - uses;
	return Math.min(MAX_TRIP_PICKS, Math.max(0, Math.ceil(short / STONE_USES)));
}

/** Whether a plan's next work is a blind search for deep ore: its pickaxe is made, nothing else is open, none is in sight. */
export function goesDeep(plan, seen) {
	return plan.ops.every((op) => op.kind !== 'craft' || !/_pickaxe$/.test(op.outputs[0])) && plan.needs.some((need) => !need.tool && need.blocks.length > 0 && need.blocks.every(isDeepOre))
		&& !plan.needs.some((need) => need.blocks.some((block) => isDeepOre(block) && seen.has(block)));
}
