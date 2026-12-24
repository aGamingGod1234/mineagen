import { nightFor } from './night-cover.mjs';
import { getSwitch } from './switches.mjs';

/**
 * portal.bagReady: a bag that can build a portal goes and builds it, as a good player does: armour, food and spare iron
 * come from what is met on the way. In 29 recorded games the bag could build one a median 12 minutes after flint and
 * steel, but the next-step line named the portal in 7% of the minutes it stayed so, and food, wood, iron or armour in the
 * rest. Bag facts in, one next step out; no planner and no state of its own.
 */

// The smallest kit carried into the Nether. 13 of 17 recorded stays ate 64 points or less; an errand for a missing piece is
// one short step, and only where that piece can be had.
export const PORTAL_KIT = Object.freeze({ food: 63, pickaxes: 2, logs: 4 });
// Sticks, a table and a shield's planks for one craft; below it the logs are fetched, up to PORTAL_KIT.logs at once.
const CRAFT_LOGS = 2;
const CHESTPLATE_IRON = 8;
const PICKAXE = /^minecraft:(stone|copper|iron|diamond|netherite)_pickaxe$/;
const GOOD_PICKAXE = /^minecraft:(iron|diamond|netherite)_pickaxe$/;
const WEAPON = /^minecraft:(stone|copper|iron|diamond|netherite)_(sword|axe)$/;
const LAVA = /^(minecraft:)?lava$/;
// Lava this near is the build order's own to reach: it looks round and walks back to pools it has seen.
const LAVA_AT_HAND = 48;
export const LAVA_TRIP_MS = 540_000;
// The build's own default time (act build), added to the job's lease once the lava is found.
export const PORTAL_BUILD_MS = 300_000;

export const bagReadyOn = (environment = process.env) => getSwitch('portal.bagReady', environment).value === true;

/** Whether this bag can put up and light a frame: a lighter, and ten obsidian or two buckets (one and its iron) with a pickaxe. */
export function canBuildPortal(count) {
	if (!count(/^minecraft:flint_and_steel$/)) return false;
	if (count(/^minecraft:obsidian$/) >= 10) return true;
	const buckets = count(/^minecraft:(bucket|water_bucket|lava_bucket)$/);
	return count(PICKAXE) > 0 && (buckets >= 2 || buckets === 1 && count(/^minecraft:iron_ingot$/) >= 3);
}

/**
 * The next step for a bag that can build a portal, [step, why], or null when it cannot (the ordinary route goes on).
 * f is routeLine's facts. A missing kit piece is named only when it is quick here: a craft from what is held, or on the
 * surface by day the logs and an animal already in view. Nothing sends the body back up, and a hand-back lets go.
 */
export function bagReadyStep(f, o, environment = process.env) {
	if (!bagReadyOn(environment) || o?.world?.dimension !== 'minecraft:overworld' || !canBuildPortal(f.count)) return null;
	const { count } = f;
	const has = re => count(re) > 0;
	const framed = count(/^minecraft:obsidian$/) >= 10;
	if (!framed && f.buckets < 2) return [`obtain bucket count ${count(/^minecraft:bucket$/) + 1}`, 'the second bucket, from iron held; then build nether_portal'];
	const cobble = count(/^minecraft:(cobblestone|cobbled_deepslate|blackstone)$/);
	const daySurface = !f.below && nightFor(o) === null;
	// A craft short of wood down a mine would be a climb back to the trees, so it waits until the body is up there anyway.
	if (f.woodLogs >= CRAFT_LOGS || daySurface && !f.woodHandedBack) {
		if (!has(WEAPON) && cobble >= 2) return ['obtain stone_sword', 'no stone-or-better sword or axe; then build nether_portal'];
		if (!has(/^minecraft:shield$/) && f.ingots >= 1) return ['obtain shield, then equip_item it to offhand', 'from iron held; then build nether_portal'];
		if (count(PICKAXE) < PORTAL_KIT.pickaxes) {
			if (!has(GOOD_PICKAXE) && f.ingots >= 3) return ['obtain iron_pickaxe', 'a second pickaxe, from iron held; then build nether_portal'];
			if (cobble >= 3) return [`obtain stone_pickaxe count ${count(/^minecraft:stone_pickaxe$/) + 1}`, 'a second pickaxe; then build nether_portal'];
		}
		if (!f.worn.has('chest') && !has(/_chestplate$/) && f.ingots >= CHESTPLATE_IRON) return ['obtain iron_chestplate, then equip_item it to chest', 'from iron held; then build nether_portal'];
	}
	if (daySurface && f.foodPoints < PORTAL_KIT.food && f.nearbyMeat !== null && !f.foodHandedBack)
		return [`obtain cooked_${f.nearbyMeat} count ${count(new RegExp(`^minecraft:cooked_${f.nearbyMeat}$`)) + 4} from the animals in view`, `food ${f.foodPoints}/${PORTAL_KIT.food} points; then build nether_portal`];
	if (daySurface && f.woodLogs < CRAFT_LOGS && !f.woodHandedBack)
		return [`obtain log count ${f.logs + Math.ceil(PORTAL_KIT.logs - f.woodLogs)}`, `wood ${Math.floor(f.woodLogs)}/${PORTAL_KIT.logs} logs for spare tools; then build nether_portal`];
	const hungry = f.food === 0 && f.foodNeeded ? '; no food held: take an animal met on the way' : '';
	if (framed) return [`build nether_portal${hungry}`, 'the bag is ready: ten obsidian and a lighter'];
	if (!has(/^minecraft:water_bucket$/)) return [`obtain water_bucket, then build nether_portal${hungry}`, 'the bag is ready but for water'];
	return [`build nether_portal: it finds lava, casts the frame and lights it${hungry}`, 'the bag is ready; make armour from iron met on the way, no trip for it'];
}

/** Lava the body can see or remembers within LAVA_AT_HAND, big enough to cast from. */
function lavaAtHand(o, known) {
	const at = o.position ?? o.player?.position ?? o.player;
	if (![at?.x, at?.y, at?.z].every(Number.isFinite)) return false;
	const near = row => [row?.x, row?.y, row?.z].every(Number.isFinite) && Math.hypot(row.x - at.x, row.y - at.y, row.z - at.z) <= LAVA_AT_HAND;
	return [...(o.blocks ?? []), ...(o.landmarks ?? []), ...(known?.blocks ?? [])].some(row => LAVA.test(row?.blockId ?? '') && row.small !== true && near(row))
		|| (known?.sightings ?? []).some(row => LAVA.test(row?.what ?? '') && row.small !== true && near(row));
}

/**
 * build nether_portal with no lava at hand, as one order: the search for lava with the build after it, a background find
 * job. The build order alone ends NO_LAVA_IN_REACH there. Null leaves the order as it was given.
 */
export function portalErrand(tool, o, known, environment = process.env) {
	if (!bagReadyOn(environment) || tool?.kind !== 'start_action' || tool.actionType !== 'build' || tool.after !== undefined) return null;
	const args = tool.arguments ?? {};
	if (args.structure !== 'nether_portal' || ['x', 'y', 'z'].some(key => args[key] !== undefined)) return null;
	if (o?.world?.dimension !== 'minecraft:overworld' || !Array.isArray(o.inventory?.items)) return null;
	const count = re => o.inventory.items.filter(i => i?.count > 0 && re.test(i.itemId ?? '')).reduce((n, i) => n + i.count, 0);
	if (!canBuildPortal(count) || count(/^minecraft:obsidian$/) >= 10 || !count(/^minecraft:water_bucket$/) || lavaAtHand(o, known)) return null;
	return { kind: 'find', arguments: { block: 'minecraft:lava', within: 512, timeoutMs: LAVA_TRIP_MS }, thenBuild: { ...args } };
}

/**
 * One find, and for a portal errand the build where the lava was seen. The model's build order was given a build's time,
 * so the errand asks for the search's first and the build's after it. A search that saw no lava hands back its own result.
 */
export async function runErrand(tool, { find, build, extendLease }) {
	const extend = ms => { try { extendLease?.(ms); } catch { /* the lease is the planner's */ } };
	if (tool.thenBuild === undefined) return find();
	extend(tool.arguments.timeoutMs);
	const found = await find();
	if (found?.state !== 'SUCCEEDED') return found;
	extend(tool.thenBuild.timeoutMs ?? PORTAL_BUILD_MS);
	const built = await build(tool.thenBuild);
	return { ...built, message: `Lava found, then build nether_portal: ${built?.message ?? built?.reasonCode ?? built?.state}` };
}

const KIT_SENTENCE = /Stock cooked food before mining\. (?:Aim for full iron and a shield before lighting\.|Before building a portal, wear an iron chestplate and leggings and hold a shield in the off hand\.)/;
const BAG_SENTENCE = 'Cook a few meals before mining. With flint_and_steel, two buckets and a pickaxe in the bag, order build nether_portal next: it finds lava, casts and lights. Make armour and a shield from iron you meet, not on a trip.';

/** The in-game instructions with the same rule: the kit sentence no longer asks for full iron before the portal. */
export function bagReadyInstructions(text, environment = process.env) {
	if (!bagReadyOn(environment)) return text;
	if (!KIT_SENTENCE.test(text)) throw new Error('AGENTS.md no longer holds the sentence portal.bagReady replaces');
	return text.replace(KIT_SENTENCE, BAG_SENTENCE);
}
