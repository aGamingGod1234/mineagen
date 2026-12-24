import { UNREACHED } from './find-search.mjs';
import { nightFor } from './night-cover.mjs';
import { getSwitch } from './switches.mjs';

/**
 * portal.bagReady: a bag that can build a portal goes and builds it, as a good player does: armour, food and spare iron
 * come from what is met on the way. In 29 recorded games the bag could build one a median 12 minutes after flint and
 * steel, but the next-step line named the portal in 7% of the minutes it stayed so, and food, wood, iron or armour in the
 * rest. Bag facts in, one next step out; the only state is the lava a build got nowhere at (LeftPools).
 */

// The smallest kit carried into the Nether: four steaks (63 points); 7 of 12 recorded stays ate that or less, 8 of 12 ate eight steaks or less. An errand for a missing piece is
// one short step, and only where that piece can be had.
export const PORTAL_KIT = Object.freeze({ food: 63, pickaxes: 2, logs: 4 });
// Logs one tool craft takes with its table; a shield with no table held takes one more. Below it the logs are fetched, up to
// PORTAL_KIT.logs at once.
const CRAFT_LOGS = 2;
// Hungry or hurt with less than two meals held, by day on the surface: food first, by the ordinary route.
const MEAL_POINTS = 16;
// A whole unlit frame this near is lit rather than another one built.
const FRAME_NEAR = 48;
const CHESTPLATE_IRON = 8;
const PICKAXE = /^minecraft:(stone|copper|iron|diamond|netherite)_pickaxe$/;
const GOOD_PICKAXE = /^minecraft:(iron|diamond|netherite)_pickaxe$/;
const WEAPON = /^minecraft:(stone|copper|iron|diamond|netherite)_(sword|axe)$/;
const LAVA = /^minecraft:lava$/;
// The box the build order takes its lava from is 64 across, 16 down and 8 up (ServerBuildController.lavaSources), and it
// needs a pool in view; a little less, so the pool is still inside it after a step.
const BUILD_BOX = Object.freeze({ across: 48, down: 12, up: 6 });
// Sources in view that show a pool and not a spill: a sample lists at most eight blocks of a kind.
const POOL_ROWS = 4;
// The whole errand ends inside one turn's 15 minutes: the search, the walk to the lava, the build's own default time.
export const LAVA_TRIP_MS = 420_000;
export const LAVA_WALK_MS = 90_000;
export const PORTAL_BUILD_MS = 300_000;
// A walk that ended because there is no way, not because it ran out of time or was stopped.
const NO_WAY = new Set(['NO_ROUTE', 'NO_PATH', 'NO_STANDABLE_PATH', 'NO_SEEN_ROUTE', 'PATH_BLOCKED', 'STALLED_IN_PLACE', 'NO_PROGRESS']);
// Lava rows this near one another are the same lake: a landmark sample lists it a few blocks apart.
const SAME_LAKE = 16;
const near = (a, b) => Math.hypot(a.x - b.x, a.y - b.y, a.z - b.z) <= SAME_LAKE;
// A build that found no place to work from at this lava; and one that got nowhere there but may the next time.
const NO_SITE = new Set(['BUILD_NO_SITE', 'NO_STAND_SPOT']);
const NOWHERE = new Set([...NO_SITE, 'BUILD_BLOCKED', 'TARGET_NOT_VISIBLE', 'NO_LAVA_IN_REACH', 'FRAME_SITE_INVALID', 'FRAME_CELL_BLOCKED', 'FRAME_CELL_UNSEEN', 'DIG_STUCK', 'TARGET_OBSTRUCTED']);
// Short of lava it can stand beside, unlike short of blocks, is about the place.
const NO_LAVA_BESIDE = /no lava source in reach/;
const PARTLY_CAST = /\bcast [1-9]\d* of \d+/;
// How long lava a build got nowhere at stays out of the errand's search: by then the body has other blocks and other ground.
const LEFT_MS = 900_000;
// Rows kept: a large lake shows some thirty at once, and an order that gets nowhere leaves out one lake.
const MAX_LEFT = 256;
// Plain blocks the cast needs for its mould, and how many are fetched at once.
const MOULD_BLOCKS = 13;
const MOULD_FETCH = 32;
const OTHER_LAVA = 'The next build nether_portal looks for other lava';

/** Lava this body's portal errands got nowhere at, for LEFT_MS. Only the errand leaves it out: an ordinary find or obtain still sees it. */
export class LeftPools {
	#rows = [];
	#now;

	constructor(now) { this.#now = now; }

	#fresh() { return this.#rows = this.#rows.filter(row => this.#now() - row.at < LEFT_MS); }

	/** As the search takes them: places with no way to them. */
	left(dimension) { return this.#fresh().filter(row => row.dimension === dimension && row.out).map(({ x, y, z, blockId }) => ({ x, y, z, dimension, blockId, why: UNREACHED })); }

	/** A build at this lava got nowhere: out at once, or at the second time there. True when it is out. */
	failed(dimension, place, rows, atOnce) {
		const out = atOnce || this.#fresh().some(row => row.dimension === dimension && near(row, place));
		for (const { x, y, z } of out ? rows : [place]) this.#rows.push({ x, y, z, dimension, blockId: 'minecraft:lava', at: this.#now(), out });
		this.#rows = this.#rows.slice(-MAX_LEFT);
		return out;
	}
}

export const bagReadyOn = (environment = process.env) => getSwitch('portal.bagReady', environment).value === true;

/** Whether this bag can put up and light a frame: a lighter, and ten obsidian or two buckets (one and its iron) with a pickaxe. */
export function canBuildPortal(count) {
	if (!count(/^minecraft:flint_and_steel$/)) return false;
	if (count(/^minecraft:obsidian$/) >= 10) return true;
	const buckets = count(/^minecraft:(bucket|water_bucket|lava_bucket)$/);
	return count(PICKAXE) > 0 && (buckets >= 2 || buckets === 1 && count(/^minecraft:(iron_ingot|raw_iron)$/) >= 3);
}

/**
 * The next step for a bag that can build a portal, [step, why], or null when it cannot (the ordinary route goes on).
 * f is routeLine's facts. A missing kit piece is named only when it is quick here: a craft from what is held, or on the
 * surface by day the logs and an animal already in view. Nothing sends the body back up, and a hand-back lets go.
 * Raw iron counts as iron held: obtain smelts it on the spot. A whole frame that stands unlit comes before everything.
 */
export function bagReadyStep(f, o, environment = process.env, known = null) {
	if (!bagReadyOn(environment) || o?.world?.dimension !== 'minecraft:overworld') return null;
	const { count } = f;
	const daySurface = !f.below && nightFor(o) === null;
	const starving = f.foodNeeded && f.foodPoints < MEAL_POINTS;
	if (starving && daySurface && !f.foodHandedBack) return null;
	const frame = count(/^minecraft:(flint_and_steel|fire_charge)$/) > 0 ? unlitFrame(o, known) : null;
	const hungry = !f.foodNeeded ? '' : f.food === 0 ? '; no food held: take an animal met on the way' : '; low hunger/health: eat first';
	// The remembered place is the lowest cell inside the opening; the obsidian to click is the one under it.
	if (frame) return [`light the frame: walk to ${frame.x},${frame.y},${frame.z}, clear its opening, interact_block the top of ${frame.x},${frame.y - 1},${frame.z} with ${count(/^minecraft:flint_and_steel$/) ? 'flint_and_steel' : 'fire_charge'}${!f.foodNeeded ? '' : f.food === 0 ? '; no food held' : '; eat first'}`,
		'it stands whole; if that fails build nether_portal elsewhere'];
	if (!canBuildPortal(count)) return null;
	const has = re => count(re) > 0;
	const framed = count(/^minecraft:obsidian$/) >= 10;
	if (!framed && f.buckets < 2) return [`obtain bucket count ${count(/^minecraft:bucket$/) + 1}`, 'the second bucket, from iron held; then build nether_portal'];
	const cobble = count(/^minecraft:(cobblestone|cobbled_deepslate|blackstone)$/);
	// A craft short of wood down a mine would be a climb back to the trees, so it waits until the body is up there anyway.
	const shieldLogs = has(/^minecraft:crafting_table$/) ? CRAFT_LOGS : CRAFT_LOGS + 1;
	if (f.woodLogs >= CRAFT_LOGS || daySurface && !f.woodHandedBack) {
		if (!has(WEAPON) && cobble >= 2) return ['obtain stone_sword', 'no stone-or-better sword or axe; then build nether_portal'];
		if (!has(/^minecraft:shield$/) && f.iron >= 1 && (f.woodLogs >= shieldLogs || daySurface && !f.woodHandedBack)) return ['obtain shield, then equip_item it to offhand', 'from iron held; then build nether_portal'];
		if (count(PICKAXE) < PORTAL_KIT.pickaxes) {
			if (!has(GOOD_PICKAXE) && f.iron >= 3) return ['obtain iron_pickaxe', 'a second pickaxe, from iron held; then build nether_portal'];
			if (cobble >= 3) return [`obtain stone_pickaxe count ${count(/^minecraft:stone_pickaxe$/) + 1}`, 'a second pickaxe; then build nether_portal'];
		}
		if (!f.worn.has('chest') && !has(/_chestplate$/) && f.iron >= CHESTPLATE_IRON) return ['obtain iron_chestplate, then equip_item it to chest', 'from iron held; then build nether_portal'];
	}
	if (daySurface && f.foodPoints < PORTAL_KIT.food && f.nearbyMeat !== null && !f.foodHandedBack)
		return [`obtain cooked_${f.nearbyMeat} count ${count(new RegExp(`^minecraft:cooked_${f.nearbyMeat}$`)) + 4} from the animals in view`, `food ${f.foodPoints}/${PORTAL_KIT.food} points; then build nether_portal`];
	if (daySurface && f.woodLogs < CRAFT_LOGS && !f.woodHandedBack)
		return [`obtain log count ${f.logs + Math.ceil(PORTAL_KIT.logs - f.woodLogs)}`, `wood ${Math.floor(f.woodLogs)}/${PORTAL_KIT.logs} logs for spare tools; then build nether_portal`];
	if (framed) return [`build nether_portal${hungry}`, 'the bag is ready: ten obsidian and a lighter'];
	const stone = placeOf(o)?.y < 0 ? 'cobbled_deepslate' : 'cobblestone';
	if (f.blocks < MOULD_BLOCKS) return [`obtain ${stone} count ${count(new RegExp(`^minecraft:${stone}$`)) + MOULD_FETCH}`, `plain blocks ${f.blocks}/${MOULD_BLOCKS} to cast the frame with; then build nether_portal`];
	if (!has(/^minecraft:water_bucket$/)) return [`obtain water_bucket, then build nether_portal${hungry}`, 'the bag is ready but for water'];
	return [`build nether_portal: it finds lava, casts the frame and lights it${hungry}`, 'the bag is ready; make armour from iron met on the way, no trip for it'];
}

const placed = row => [row?.x, row?.y, row?.z].every(Number.isFinite);
const placeOf = o => { const at = o?.position ?? o?.player?.position ?? o?.player; return placed(at) ? at : null; };

/** The nearest whole frame the body remembers that is not lit. */
function unlitFrame(o, known) {
	const at = placeOf(o);
	if (at === null) return null;
	const away = v => Math.hypot(v.x - at.x, v.y - at.y, v.z - at.z);
	return (known?.frames ?? []).filter(v => v?.dimension === 'minecraft:overworld' && v.lit !== true && v.obsidian >= v.needed && placed(v) && away(v) <= FRAME_NEAR)
		.sort((a, b) => away(a) - away(b))[0] ?? null;
}

const inBuildBox = (at, row) => placed(row) && Math.hypot(row.x - at.x, row.z - at.z) <= BUILD_BOX.across && row.y - at.y <= BUILD_BOX.up && at.y - row.y <= BUILD_BOX.down;
const lavaSource = row => LAVA.test(row?.blockId ?? '') && row.visible !== false && row.remembered !== true && row.small !== true && row.flowing !== true
	&& (row.fluid?.type !== undefined ? row.fluid.type === 'minecraft:lava' : String(row.state?.level ?? '0') === '0');

/**
 * A pool the build order can start from: in view now and inside its box. Lava only remembered, a spill or a single source is
 * not, nor a landmark, which does not say whether its lava flows: the search ends at its first look at one, and the errand
 * walks there. Nor is a pool left out earlier (left: LeftPools). The nearest row of it, or null.
 */
function poolInView(o, left = []) {
	const at = placeOf(o);
	if (at === null || o.continuity?.rememberedSections?.includes('blocks')) return null;
	const away = row => Math.hypot(row.x - at.x, row.y - at.y, row.z - at.z);
	const rows = (o.blocks ?? []).filter(row => lavaSource(row) && inBuildBox(at, row) && !left.some(place => near(place, row)));
	return rows.length < POOL_ROWS ? null : rows.reduce((best, row) => away(row) < away(best) ? row : best);
}

/** An order that may become the errand. It blocks its turn as a search does, so a danger stops it as it stops a search. */
export function errandOrder(tool, environment = process.env) {
	const args = tool?.arguments ?? {};
	return tool?.kind === 'start_action' && tool.actionType === 'build' && args.structure === 'nether_portal' && ['x', 'y', 'z'].every(key => args[key] === undefined) && bagReadyOn(environment);
}

/**
 * build nether_portal as one order: the search for lava, the walk to it and the build there; at a pool in view only the
 * build. The build order alone ends BUILD_NO_SITE away from lava, and again and again at a pool with no site beside it.
 * Null leaves the order as it was given.
 */
export function portalErrand(tool, o, environment = process.env, left = []) {
	if (!errandOrder(tool, environment) || tool.after !== undefined) return null;
	if (o?.world?.dimension !== 'minecraft:overworld' || !Array.isArray(o.inventory?.items)) return null;
	const count = heldIn(o);
	if (!canBuildPortal(count) || count(/^minecraft:obsidian$/) >= 10 || !count(/^minecraft:water_bucket$/) || count(/^minecraft:(bucket|lava_bucket)$/) === 0) return null;
	const args = tool.arguments ?? {};
	return { kind: 'find', arguments: { block: 'minecraft:lava', within: 512, timeoutMs: LAVA_TRIP_MS }, ...(poolInView(o, left) ? { atPool: true } : {}),
		thenBuild: { ...args, ...(args.timeoutMs > PORTAL_BUILD_MS ? { timeoutMs: PORTAL_BUILD_MS } : {}) } };
}

const heldIn = o => re => (o?.inventory?.items ?? []).filter(i => i?.count > 0 && re.test(i.itemId ?? '')).reduce((n, i) => n + i.count, 0);

/** With a bag that can build a portal, obtain's iron trip for armour waits: armour comes from iron met on the way. */
export const skipsIronTrip = (o, environment = process.env) => bagReadyOn(environment) && o?.world?.dimension === 'minecraft:overworld' && canBuildPortal(heldIn(o));

/**
 * One find; for a portal errand also the walk to the lava seen (a search ends at its first sight, which can be 100 blocks
 * off) and the build there. Each part asks for its own time. A search, a walk or a danger that ends it hands back. Lava with
 * no way to it, or where the build got nowhere, is left out of the next errand (pools: LeftPools, find: a search that is
 * given what is left out, body: the search body, moving: called before each move of the errand's own).
 */
export async function runErrand(tool, { find, body, moving, interrupted = () => false, pools, extendLease }) {
	const extend = ms => { try { extendLease?.(ms); } catch { /* the lease is the planner's */ } };
	if (tool.thenBuild === undefined) return find();
	const act = (type, args) => { moving?.(); return body.act(type, args); };
	let seen = null;
	if (!tool.atPool) {
		extend(tool.arguments.timeoutMs);
		const found = await find();
		if (found?.state !== 'SUCCEEDED') return found;
		seen = placed(found.find?.seen) ? found.find.seen : null;
	}
	const where = seen !== null ? `Lava seen at ${seen.x},${seen.y},${seen.z}` : tool.atPool ? 'Lava in view' : 'Lava seen';
	const stop = () => ({ state: 'INTERRUPTED', reasonCode: 'DANGER', message: `${where}; stopped for danger before the build. Deal with it, then order build nether_portal again` });
	if (interrupted()) return stop();
	let now = await body.observe();
	const left = () => pools?.left(now?.world?.dimension) ?? [];
	// The lava at this place and the rows of the same lake in view.
	const leaveOut = (place, atOnce) => pools?.failed(now?.world?.dimension, place, [place, ...[...(now?.blocks ?? []), ...(now?.landmarks ?? [])]
		.filter(row => placed(row) && LAVA.test(row.blockId ?? '') && near(row, place) && (row.x !== place.x || row.y !== place.y || row.z !== place.z))], atOnce) === true;
	let pool = poolInView(now, left()), judged = pool ?? null;
	if (seen !== null && pool === null) {
		extend(LAVA_WALK_MS);
		const walk = await act('travel_to', { x: seen.x + 0.5, y: seen.y + 1, z: seen.z + 0.5, tolerance: 5, build: true, timeoutMs: LAVA_WALK_MS });
		if (interrupted()) return stop();
		now = await body.observe(); pool = poolInView(now, left());
		const there = placeOf(now), noWay = NO_WAY.has(walk?.reasonCode);
		if (walk?.state !== 'SUCCEEDED' && pool === null && (there === null || !inBuildBox(there, seen))) {
			if (noWay) leaveOut(seen, true);
			const next = noWay ? OTHER_LAVA : walk?.reasonCode === 'OUT_OF_BLOCKS' ? 'Get spare blocks first, then order build nether_portal again' : 'Order build nether_portal again to go on';
			return { ...walk, message: `${where}, but the walk to it ended: ${walk?.message ?? walk?.reasonCode ?? walk?.state}. ${next}` };
		}
		// Only a pool in view, or lava the body stood beside or has no way to, is judged by the build: not one a mob or the clock kept it from.
		judged = pool ?? (walk?.state === 'SUCCEEDED' || noWay ? seen : null);
	}
	extend(tool.thenBuild.timeoutMs ?? PORTAL_BUILD_MS);
	const built = await act('build', tool.thenBuild);
	// With part of the frame cast there was a site: that lava gets a second try.
	const nowhere = NOWHERE.has(built?.reasonCode) || built?.reasonCode === 'BUILD_SHORT' && NO_LAVA_BESIDE.test(built.message ?? '');
	const out = judged !== null && nowhere && leaveOut(judged, NO_SITE.has(built.reasonCode) && !PARTLY_CAST.test(built.message ?? ''));
	return { ...built, message: `${where}, then build nether_portal: ${built?.message ?? built?.reasonCode ?? built?.state}${out ? `. ${OTHER_LAVA}` : ''}` };
}

const KIT_SENTENCE = /Stock cooked food before mining\. (?:Aim for full iron and a shield before lighting\.|Before building a portal, wear an iron chestplate and leggings and hold a shield in the off hand\.)/;
const BAG_SENTENCE = 'Cook a few meals before mining. With flint_and_steel, two buckets and a pickaxe in the bag, order build nether_portal next: it finds lava, casts and lights. Make armour and a shield from iron you meet, not on a trip.';

/** The in-game instructions with the same rule: the kit sentence no longer asks for full iron before the portal. */
export function bagReadyInstructions(text, environment = process.env) {
	// portal.door and prep.rulesOff replace the same sentence with their own rule.
	if (!bagReadyOn(environment) || getSwitch('portal.door', environment).value || getSwitch('prep.rulesOff', environment).value) return text;
	if (!KIT_SENTENCE.test(text)) throw new Error('AGENTS.md no longer holds the sentence portal.bagReady replaces');
	return text.replace(KIT_SENTENCE, BAG_SENTENCE);
}
