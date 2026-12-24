import { completeInventory } from './order-evidence.mjs';
import { crossingEnabled, portalReadiness } from './portal-readiness.mjs';
import { PORTAL_KIT, bagReadyOn, bagReadyStep } from './portal-bag.mjs';
import { MEAL_POINTS, anyMeatOn, foodForTrip } from './meal-rule.mjs';
import { approachAdvice, fortressDanger } from './fortress-focus.mjs';
import { blazeCages } from './spawner-evidence.mjs';
import { EYE_PLAN, eyeTarget } from './eye-plan.mjs';
import { frameHeld } from './frame-count.mjs';
import { bedStandsByPortal } from './end-bed.mjs';
import { NETHER, NOTHING, fullestNear, haulHeld, haulShort, haulStored, haulText, haulTotal } from './haul-facts.mjs';
import { getSwitch } from './switches.mjs';
import { endKit } from './end-readiness.mjs';
import { foodAdviceNeeded, portalBedSource } from './survival-advice.mjs';
import { heldCounts, keepPickaxeMakings, planObtain } from './obtain-plan.mjs';
import { IRON_KIT_ITEMS, ironTripArmourEnabled, kitHabitEnabled, missingNetherEquipment, needsIronLevel, netherKitEnabled, tripOverruleEnabled } from './kit-habit.mjs';

// One wake fact: a goal skill whose preconditions hold right now. It names a call the model may make; nothing runs from it.

export const SKILL_FITS_BYTES = 240;
// Off switch for the eyes-in-hand route below: MINEAGEN_EYES_HOLD=0 (or off) restores the count-and-go-back route.
const EYES_HOLD = () => getSwitch('route.eyesHold').value;
// fight_until's default area radius; barter_until looks for piglins within 32 blocks (it walks that far to one), cast_obsidian for lava within 16.
const FIGHT_RANGE = 24;
const BARTER_RANGE = 32;
const LAVA_RANGE = 16;
const MELEE = /^minecraft:(wooden|golden|stone|copper|iron|diamond|netherite)_(sword|axe)$/;
const GOLD_ARMOUR = /^minecraft:golden_(helmet|chestplate|leggings|boots)$/;
const WORN = new Set(['head', 'chest', 'legs', 'feet']);

export function blazeSpawnerDistance(o, sightings, fortress) {
	if (!live(o)) return null;
	const at = o.position ?? o.player?.position ?? o.player;
	if (o.world?.dimension !== 'minecraft:the_nether' || ![at?.x, at?.y, at?.z].every(Number.isFinite)
		|| ['world', 'position', 'player'].some(key => remembered(o, key))) return null;
	const rows = blazeCages(o, sightings, fortress);
	const nearest = Math.min(...rows.map(row => Math.hypot(row.x - at.x, row.y - at.y, row.z - at.z)).filter(Number.isFinite));
	return nearest <= FIGHT_RANGE ? nearest : null;
}

export function skillFitsLine({ observation: o = null, needs = [], sightings = [], lavaPools = [], fortress = null, structures = [] } = {}) {
	if (!live(o) || !Array.isArray(o.inventory?.items) || remembered(o, 'inventory') || !needs.length) return null;
	const at = o.position ?? o.player?.position ?? o.player;
	if (![at?.x, at?.y, at?.z].every(Number.isFinite)) return null;
	const items = o.inventory.items.filter(i => i?.count > 0);
	const count = re => items.filter(i => re.test(i.itemId ?? '')).reduce((n, i) => n + i.count, 0);
	const entities = remembered(o, 'entities') ? [] : (o.entities ?? []).filter(e => e?.alive !== false && Number.isFinite(e?.distance));
	const nearest = (type, range, ok = () => true) => entities.filter(e => e.type === type && e.distance <= range && ok(e)).sort((a, b) => a.distance - b.distance)[0] ?? null;
	const away = row => Math.hypot(row.x - at.x, row.y - at.y, row.z - at.z);
	const dimension = o.world?.dimension;
	const spawner = blazeSpawnerDistance(o, [...sightings, ...structures], fortress);
	if (dimension === 'minecraft:the_nether' && fortressDanger(o, spawner !== null) && needs.some(n => n?.id === 'minecraft:blaze_rod' && n.have < n.need)) return null;
	const running = o.currentAction?.active === true ? o.currentAction.actionType : null;
	const melee = items.filter(i => MELEE.test(i.itemId)).sort((a, b) => tier(b.itemId) - tier(a.itemId))[0]?.itemId.slice(10) ?? null;
	const bow = count(/^minecraft:(bow|crossbow)$/) > 0 ? count(/^minecraft:(arrow|spectral_arrow|tipped_arrow)$/) : 0;
	const m = n => `${Math.round(n)} m`;

	const blaze = need => {
		if (dimension !== 'minecraft:the_nether' || running === 'fight_until' || (!melee && !bow)) return null;
		const mob = nearest('minecraft:blaze', FIGHT_RANGE);
		if (spawner === null && !mob) return null;
		const gear = [melee, bow ? `bow + ${bow} arrows` : null].filter(Boolean).join(', ');
		return `fight_until mob:minecraft:blaze untilItem:minecraft:blaze_rod untilCount:${need.need} (${spawner === null ? `blaze ${m(mob.distance)}` : `spawner ${m(spawner)}`}, ${gear}, rods ${need.have}/${need.need})`;
	};
	const enderman = need => {
		// An enderman is always fought in melee (fight_until never shoots one).
		if (running === 'fight_until' || !melee) return null;
		const mob = nearest('minecraft:enderman', FIGHT_RANGE);
		return mob && `fight_until mob:minecraft:enderman untilItem:minecraft:ender_pearl untilCount:${need.need} (enderman ${m(mob.distance)}, ${melee}, pearls ${need.have}/${need.need})`;
	};
	const barter = need => {
		// Nuggets need a crafting table carried or one seen within reach (4.5 blocks), as barter_until crafts them there.
		const table = count(/^minecraft:crafting_table$/) > 0 || (remembered(o, 'blocks') ? [] : o.blocks ?? [])
			.some(b => b?.blockId === 'minecraft:crafting_table' && [b.x, b.y, b.z].every(Number.isFinite) && away({ x: b.x + .5, y: b.y + .5, z: b.z + .5 }) <= 4.5);
		const gold = count(/^minecraft:gold_ingot$/) + 9 * count(/^minecraft:gold_block$/) + (table ? Math.floor(count(/^minecraft:gold_nugget$/) / 9) : 0);
		const worn = items.some(i => WORN.has(i.slot) && GOLD_ARMOUR.test(i.itemId));
		if (running === 'barter_until' || gold === 0 || !worn && !items.some(i => GOLD_ARMOUR.test(i.itemId))) return null;
		const piglin = nearest('minecraft:piglin', BARTER_RANGE, e => e.baby !== true && e.targetingAgent !== true);
		return piglin && `barter_until itemId:minecraft:ender_pearl count:${Math.min(64, need.need - need.have)} (piglin ${m(piglin.distance)}, gold ${gold}, gold armour ${worn ? 'worn' : 'carried, put on first'}, pearls ${need.have}/${need.need})`;
	};
	const cast = need => {
		// Water poured in the Nether evaporates, so casting is an Overworld (or End) fact.
		if (dimension === 'minecraft:the_nether' || running === 'cast_obsidian' || count(/^minecraft:water_bucket$/) === 0) return null;
		const seen = remembered(o, 'blocks') ? [] : (o.blocks ?? []).filter(b => b?.blockId === 'minecraft:lava' && String(b.state?.level) === '0' && b.visible !== false);
		const pools = lavaPools.filter(p => p?.dimension === dimension).flatMap(p => Array.isArray(p.cells) && p.cells.length ? p.cells.map(c => { const [x, y, z] = String(c).split(',').map(Number); return { x, y, z }; }) : [p]);
		const source = [...seen, ...pools].filter(c => [c.x, c.y, c.z].every(Number.isFinite)).map(c => ({ c, d: away(c) })).filter(r => r.d <= LAVA_RANGE).sort((a, b) => a.d - b.d)[0];
		if (!source) return null;
		// With a second bucket the build verb casts the whole frame beside the pool and lights it (a frame needs 10).
		if (count(/^minecraft:(bucket|lava_bucket)$/) > 0 && need.need >= 10 && running !== 'build')
			return `build nether_portal (casts the frame by the lava source at ${source.c.x},${source.c.y},${source.c.z}, ${m(source.d)}, and lights it; ${need.step ? `for ${need.step}; ` : ''}water_bucket + bucket, plain blocks ${count(MOULD)}/13, obsidian ${need.have}/${need.need})`;
		return `cast_obsidian x:${source.c.x} y:${source.c.y} z:${source.c.z} count:${Math.min(64, need.need - need.have)} (${need.step ? `for ${need.step}; ` : ''}lava source ${m(source.d)}, water_bucket, obsidian ${need.have}/${need.need})`;
	};
	const iron = need => {
		if (running === 'break_block' || remembered(o, 'blocks')) return null;
		const pick = items.filter(i => /^(?:minecraft:)(stone|copper|iron|diamond|netherite)_pickaxe$/.test(i.itemId) && (i.usesLeft === undefined || i.usesLeft > 0))
			.sort((a, b) => tier(b.itemId) - tier(a.itemId))[0];
		if (!pick) return null;
		const ore = (o.blocks ?? []).filter(b => /^minecraft:(deepslate_)?iron_ore$/.test(b?.blockId) && b.visible !== false && b.remembered !== true && [b.x,b.y,b.z].every(Number.isFinite))
			.map(c => ({ c, d: away(c) })).filter(r => r.d <= 4.5).sort((a,b) => a.d - b.d)[0];
		return ore && `break_block x:${ore.c.x} y:${ore.c.y} z:${ore.c.z} with ${pick.itemId.slice(10)} (iron ore seen ${m(ore.d)}; for ${need.step ?? 'iron'}; click reach/line must be clear)`;
	};
	const ways = { 'minecraft:raw_iron': [iron], 'minecraft:iron_ingot': [iron], 'minecraft:iron_ore': [iron], 'minecraft:deepslate_iron_ore': [iron], 'minecraft:blaze_rod': [blaze], 'minecraft:ender_pearl': [enderman, barter], 'minecraft:obsidian': [cast] };
	const atSpawner = spawner === null ? null : needs.find(need => need?.id === 'minecraft:blaze_rod' && need.have < need.need);
	for (const need of atSpawner ? [atSpawner, ...needs.filter(need => need !== atSpawner)] : needs) {
		if (!(need?.have < need?.need)) continue;
		for (const way of ways[need.id] ?? []) {
			const line = way(need);
			if (line) return Buffer.byteLength(line) <= SKILL_FITS_BYTES ? line : null;
		}
	}
	return null;
}

function live(o) { return o?.ready === true && o.player?.dead !== true && o.continuity?.phase !== 'dead'; }
function remembered(o, section) { return o.continuity?.rememberedSections?.includes(section) === true; }
function tier(id) { return ['wooden', 'golden', 'stone', 'copper', 'iron', 'diamond', 'netherite'].indexOf(id.slice(10).split('_')[0]); }

// The usual route to beat the game, as data: each stage is done when its plan check holds (plan-checks.mjs), and the
// first stage not done is the usual next step. It names a step the model may take or ignore, and starts nothing.
export const ROUTE_BYTES = 220;
export const PORTAL_ENTRY_NEXT = 'enter the Nether through the lit portal now';
// The food floor (stock.foodFloor): a minimum, never a cap. FOOD_FLOOR_PORTAL covers the trip from the last surface
// stock to the dragon; FOOD_FLOOR_DESCENT adds one mining trip. Healing 1 HP costs 1.5 hunger+saturation points.
export const FOOD_FLOOR_PORTAL = 256;
export const FOOD_FLOOR_DESCENT = 320;
// Logs (planks count a quarter) carried down and into the Nether: table, sticks, two shields and one rebuild after a death,
// plus 3 logs of plank fuel to cook the stock when fewer than 3 coal are held.
export const WOOD_FLOOR = 12;
const woodFloor = f => WOOD_FLOOR + (f.count(/^minecraft:(coal|charcoal)$/) >= 3 ? 0 : 3);
export const foodFloorOn = (environment = process.env) => getSwitch('stock.foodFloor', environment).value;
const ENTRY_FOOD = 'food stocks are optional unless health or hunger is low';
const ENTRY_KIT = 'offhand shield, full iron or better, and 16 cooked food or 128 food points before crossing';
// portal.door: at a lit portal the bot crosses with the food it carries; the iron and shield stay required.
export const doorOn = (environment = process.env) => getSwitch('portal.door', environment).value;
const ENTRY_DOOR = 'offhand shield, full iron or better; cross with the food carried, no quota, no hunt';
const ENTRY_DOOR_FOOD = 'cross with the food carried, no quota, no hunt';
const entryText = (environment = process.env) => doorOn(environment) ? (netherKitEnabled(environment) ? ENTRY_DOOR : ENTRY_DOOR_FOOD)
	: netherKitEnabled(environment) ? ENTRY_KIT : ENTRY_FOOD;
// Also the PORTAL_LIT result's hint, which cannot see the inventory, so it names the bed step's condition.
export const portalEntryPrep = (environment = process.env) => `place and use a bed by the portal first if a bed, 3 matching wool or sheep are in reach; ${entryText(environment)}`;
export const portalNextStage = (environment = process.env) => crossingEnabled(environment)
	? 'Check the approach and now.route. If ready, cross and secure the exit. Avoid supply detours.'
	: `${PORTAL_ENTRY_NEXT}; ${portalEntryPrep(environment)}.`;
// A respawn set this close to the portal already brings a Nether death back to it.
const BED_NEAR = 24;
// Height counts: a surface bed above an underground portal is still a long way back from a Nether death.
const byPortal = (a, near) => Math.hypot(a.x - near.x, Number.isFinite(a.y) && Number.isFinite(near.y) ? a.y - near.y : 0, a.z - near.z) <= BED_NEAR;
const USE_BED = 'interact_block it until "Respawn point set" (by day too), keep it';

/**
 * The respawn bed by the Overworld portal, so a Nether death does not mean a long walk back.
 * Only from what is in reach (portalBedSource), never a wool search.
 */
function portalBed(o, known, { lit, frame = null }) {
	const at = o.position ?? o.player?.position ?? o.player;
	const near = frame ?? at;
	const spawn = known.spawn;
	if (spawn?.kind === 'set' && spawn.dimension === 'minecraft:overworld' && [near?.x, near?.z].every(Number.isFinite)
		&& byPortal(spawn, near)) return { skip: 'respawn set by the portal' };
	const source = portalBedSource(o);
	if (source === null) return { skip: 'no bed, 3 matching wool or sheep in reach: no portal bed' };
	const by = frame ? `the portal at ${frame.x},${frame.y},${frame.z}` : 'the portal';
	const place = lit ? `place_block it by ${by}, ${USE_BED}` : 'carry it to the portal';
	if (source.kind === 'held') return lit ? { step: [`place_block ${source.itemId.slice(10)} by ${by}, ${USE_BED}`, 'bed held; a Nether death then respawns here'] } : { skip: 'bed held' };
	if (source.kind === 'seen') {
		const b = source.block, id = b.blockId.slice(10), cell = `${b.x},${b.y},${b.z}`;
		if (lit && byPortal(b, near)) return { step: [`interact_block the ${id} at ${cell} until "Respawn point set" (by day too), keep it`, 'bed by the portal'] };
		return { step: [`break_block the ${id} at ${cell}, then ${place}`, 'bed in view'] };
	}
	const bed = `${source.colour}_bed`;
	if (source.kind === 'wool') return { step: [`obtain ${bed}, then ${place}`, `${source.held} ${source.colour}_wool held`] };
	const from = [source.sheep ? `${source.sheep} sheep` : null, source.blocks ? `${source.blocks} wool blocks` : null].filter(Boolean).join(' and ');
	return { step: [`get ${source.colour}_wool from the ${from} in view, obtain ${bed}, then ${lit ? 'place and use it by the portal' : 'carry it to the portal'}`,
		`${source.held} held, no wool search; skip if they leave`] };
}

const FOOD = /^minecraft:(cooked_(beef|porkchop|mutton|chicken|rabbit|cod|salmon)|bread|baked_potato|golden_carrot|pumpkin_pie|rabbit_stew|mushroom_stew|beetroot_soup)$/;
// Raw meat and fish count as carried food for the spawn food step (any of it eaten restores hunger).
const RAW_FOOD = /^minecraft:(beef|porkchop|mutton|chicken|rabbit|cod|salmon)$/;
// Anything a player eats from the inventory without crafting: what 'food held' counts everywhere in the route line.
const EDIBLE = new RegExp(`${FOOD.source}|${RAW_FOOD.source}|^minecraft:(apple|carrot|potato|sweet_berries|glow_berries|melon_slice|beetroot|cookie|dried_kelp)$`);
// About 4 raw meat from one animal at spawn (health comes back only at hunger 18+).
const MEAT = 4;
const MEAT_STOCK = 8;
const MEATS = ['beef', 'porkchop', 'mutton', 'chicken', 'rabbit', 'cod', 'salmon'];
const COOKED_MEAT = /^minecraft:cooked_(beef|porkchop|mutton|chicken|rabbit|cod|salmon)$/;
const ANIMAL_MEAT = { cow: 'beef', pig: 'porkchop', sheep: 'mutton', chicken: 'chicken', rabbit: 'rabbit' };
// What one item is worth to the floor: its saturation plus the hunger the bar can take when the eat reflex fires (it
// eats below 18, so at most 3; health regrows only at 18+).
const FOOD_POINTS = Object.freeze({ cooked_beef: 15.8, cooked_porkchop: 15.8, golden_carrot: 17.4, rabbit_stew: 15, cooked_mutton: 12.6, cooked_salmon: 12.6,
	cooked_chicken: 10.2, mushroom_stew: 10.2, beetroot_soup: 10.2, pumpkin_pie: 7.8, bread: 9, baked_potato: 9, cooked_cod: 9, cooked_rabbit: 9,
	carrot: 6.6, apple: 5.4, beef: 4.8, porkchop: 4.8, rabbit: 4.8, mutton: 3.2, chicken: 3.2, melon_slice: 3.2, sweet_berries: 2.4, glow_berries: 2.4,
	cod: 2.4, salmon: 2.4, cookie: 2.4, beetroot: 2.2, potato: 1.6, dried_kelp: 1.6 });
const foodWorth = items => items.reduce((sum, i) => sum + (FOOD_POINTS[String(i.itemId ?? '').replace(/^minecraft:/, '')] ?? 0) * i.count, 0);
export const foodPoints = items => Math.round(foodWorth(items));
// Pieces still short of a limit that foodPoints is held to: from the exact worth, for three steaks (47.4) are one short of 63, not two.
const piecesShort = (limit, worth, each) => Math.ceil((limit - 0.5 - worth) / each - 1e-6);
const NETHER_FOOD_COUNT = 16;
export const NETHER_FOOD_POINTS = 128;
// The food carried back through the portal after a death past the portal stage or on a return trip (back): with
// kit.netherEntry on it is the kit's own number, so the route and both portal gates ask for one amount.
const portalFloor = (f, back) => f.bagReady ? PORTAL_KIT.food : floorFor(f, back && f.netherKit ? NETHER_FOOD_POINTS : FOOD_FLOOR_PORTAL);
// portal.bagReady: the lit portal asks for no more than the step that built it did, whatever is in view.
const portalFoodHeld = (f, back) => f.bagReady ? f.foodPoints >= PORTAL_KIT.food
	: back && f.netherKit && !f.anyMeat ? f.kitFoodHeld : floorHeld(f, FOOD_FLOOR_PORTAL);
// food.anyMeat: one amount for the mine, the first portal and the way back. An order asks for MEAL_POINTS, and the step
// lets go at four steaks once no grown animal is in view.
const floorFor = (f, usual) => f.anyMeat ? MEAL_POINTS : usual;
const floorHeld = (f, usual) => f.anyMeat ? foodForTrip(f.foodPoints, f.nearbyMeat !== null) : f.foodPoints >= usual;

export function netherFoodNeed(o, tried = 0, environment = process.env) {
	const items = o.inventory.items.filter(item => item.count > 0);
	const cooked = items.filter(item => FOOD.test(item.itemId));
	const portions = cooked.reduce((sum, item) => sum + item.count, 0);
	const points = foodPoints(cooked);
	const bagReady = bagReadyOn(environment), enough = bagReady ? PORTAL_KIT.food : NETHER_FOOD_POINTS;
	if (portions >= NETHER_FOOD_COUNT || points >= enough) return null;
	// The same amount the step before the portal let go at: no second hunt at the frame for the last steak.
	if (!bagReady && anyMeatOn(environment) && foodForTrip(points, nearbyMeat(o) !== null)) return null;
	const seen = meatInView(o);
	const count = id => items.filter(item => item.itemId === `minecraft:${id}`).reduce((sum, item) => sum + item.count, 0);
	const options = [...MEATS].sort((a, b) => count(b) - count(a) || (seen[b] ?? 0) - (seen[a] ?? 0)
		|| count(`cooked_${b}`) - count(`cooked_${a}`));
	const item = `cooked_${options[tried % options.length]}`;
	const short = Math.min(NETHER_FOOD_COUNT - portions, bagReady ? piecesShort(enough, foodWorth(cooked), FOOD_POINTS[item]) : Math.ceil((enough - points) / FOOD_POINTS[item]));
	return { item, count: count(item) + short, portions, points };
}
// Use the same prepared-food accounting for advice and the fresh check before dispatch.
// A failed hunt with no animal left in view (foodReleased) lets the food go, as it does at every other gate; a piece
// given up this life goes back to the ordinary route, which no longer asks for it.
export function crossingPlan(o, environment = process.env, { foodReleased = false, givenUp } = {}) {
	if (!crossingEnabled(environment) || !completeInventory(o)) return null;
	// The eat reflex leaves raw chicken alone from hunger 14 up (ReflexActions.topUpLacks): waiting would never end.
	const eaten = i => i.count > 0 && EDIBLE.test(i.itemId) && !(i.itemId === 'minecraft:chicken' && o.player?.foodLevel >= 14);
	return portalReadiness(o, { foodNeed: foodReleased ? null : netherFoodNeed(o, 0, environment), foodHeld: o.inventory.items.some(eaten),
		stored: storedFoodStep(o), givenUp });
}

// Adult meat animals in view within 32 blocks, per meat: each drops at least one.
function meatInView(o) {
	if (remembered(o, 'entities')) return {};
	const seen = {};
	for (const row of o.entities ?? []) {
		const meat = ANIMAL_MEAT[String(row?.type).replace(/^minecraft:/, '')];
		if (!meat || row.alive === false || row.visible === false || row.perceivedBy === 'sound' || row.baby === true || row.appearance?.baby === true) continue;
		if (!(Number.isFinite(row.distance) ? row.distance <= 32 : true)) continue;
		seen[meat] = (seen[meat] ?? 0) + 1;
	}
	return seen;
}

/**
 * Whether a finished obtain or find says the food stock has no source here. A danger, low-health or cancelled
 * stop is not one (the source may still be there), nor a failed observation.
 */
export function foodStockHandback(tool, result) {
	if (!['FAILED', 'TIMED_OUT'].includes(result?.state) || result.reasonCode === 'OBSERVATION_UNAVAILABLE') return false;
	const id = value => String(value ?? '').trim().toLowerCase().replace(/[\s-]+/g, '_').replace(/^minecraft:/, '');
	if (tool?.kind === 'obtain') return COOKED_MEAT.test(`minecraft:${id(typeof result.item === 'string' ? result.item : tool.arguments?.item)}`);
	return tool?.kind === 'find' && Object.hasOwn(ANIMAL_MEAT, id(tool.arguments?.mob)) && (result.reasonCode === 'FIND_NOT_FOUND' || result.state === 'TIMED_OUT');
}

/**
 * Whether a finished obtain says the trip's wood has no source here: an obtain of logs or planks that failed or ran out
 * of time. The trip then goes down with the wood it has, as a player who finds no tree nearby does.
 */
export function woodStockHandback(tool, result) {
	if (tool?.kind !== 'obtain' || !['FAILED', 'TIMED_OUT'].includes(result?.state) || result.reasonCode === 'OBSERVATION_UNAVAILABLE') return false;
	const id = String(typeof result.item === 'string' ? result.item : tool.arguments?.item ?? '').trim().toLowerCase().replace(/^#?minecraft:/, '').replace(/^#/, '');
	return /^(log|logs|planks|[a-z_]+_(log|planks|stem))$/.test(id);
}

function nearbyMeat(o) {
	if (remembered(o, 'entities')) return null;
	const at = o.position ?? o.player;
	return (o.entities ?? []).filter(row => row?.alive !== false && row.visible !== false && row.perceivedBy !== 'sound' && row.baby !== true && row.appearance?.baby !== true && ANIMAL_MEAT[String(row.type).replace(/^minecraft:/, '')])
		.map(row => ({ meat: ANIMAL_MEAT[String(row.type).replace(/^minecraft:/, '')], distance: Number.isFinite(row.distance) ? row.distance : Math.hypot(row.x - at?.x, row.y - at?.y, row.z - at?.z) }))
		.filter(row => row.distance <= 32).sort((a, b) => a.distance - b.distance)[0]?.meat ?? null;
}

// The floor's step: the cooked meat that brings the carried points to the floor, raised to every animal of that kind in
// view, so a herd at hand is taken in one go rather than met again on a later trip.
function stockFloorNext(f, floor, where) {
	const exact = meat => f.count(new RegExp('^minecraft:' + meat + '$'));
	const raw = MEATS.find(meat => exact(meat) > 0);
	const meat = raw ?? f.nearbyMeat;
	const why = `food ${f.foodPoints}/${floor} points (minimum, not a cap)`;
	if (meat === null || meat === undefined) return [`look for cows/pigs/sheep/chickens nearby, then obtain cooked meat with a furnace ${where}`, why];
	const cooked = exact('cooked_' + meat);
	// Held raw meat counts at its cooked value: it is cooked first, so the count asks for what is still short after that.
	const rawHeld = raw ? exact(raw) : 0, each = FOOD_POINTS['cooked_' + meat];
	const cooking = rawHeld * (each - (FOOD_POINTS[meat] ?? 0));
	const short = f.anyMeat || f.bagReady ? piecesShort(floor, f.foodWorth + cooking, each) : Math.ceil((floor - f.foodPoints - cooking) / each);
	const total = cooked + Math.max(1, rawHeld + Math.max(0, short), f.meatInView[meat] ?? 0);
	return [`obtain cooked_${meat} count ${total} using a furnace, taking every ${meat === 'porkchop' ? 'pig' : meat === 'beef' ? 'cow' : meat === 'mutton' ? 'sheep' : meat} in view, ${where}`,
		`${why}; ${raw ? 'raw meat held' : `${f.meatInView[meat] ?? 1} in view`}`];
}

/**
 * stock.portalGate's obtain for the floor's "look for" step (no meat animal in view): the cooked meat held most (cooked
 * beef when none), counted up to the floor.
 */
export function portalSearchStock(o, floor = FOOD_FLOOR_PORTAL) {
	const items = Array.isArray(o?.inventory?.items) ? o.inventory.items.filter(i => i?.count > 0) : [];
	const held = meat => items.filter(i => i.itemId === `minecraft:cooked_${meat}`).reduce((n, i) => n + i.count, 0);
	const meat = MEATS.filter(m => held(m) > 0).sort((a, b) => held(b) - held(a))[0] ?? 'beef';
	const short = Math.max(0, floor - foodPoints(items));
	return { item: `cooked_${meat}`, count: held(meat) + Math.max(1, Math.ceil(short / FOOD_POINTS[`cooked_${meat}`])) };
}

function stockFoodNext(f) {
	if (f.floorOn) return f.rekit === true ? stockFloorNext(f, portalFloor(f, true), 'before going back') : stockFloorNext(f, floorFor(f, FOOD_FLOOR_DESCENT), 'before going down');
	const exact = meat => f.count(new RegExp('^minecraft:' + meat + '$'));
	const raw = MEATS.find(meat => exact(meat) > 0);
	const meat = raw ?? f.nearbyMeat;
	const why = `cooked meat ${f.cookedMeat}/${MEAT_STOCK}`;
	if (meat === null || meat === undefined) return ['look for nearby cows/pigs/sheep/chickens, then obtain cooked meat with a furnace before digging below Y40', why];
	// Obtain counts are totals of this cooked type; cook held raw meat before hunting for more.
	const total = exact('cooked_' + meat) + Math.min(MEAT_STOCK - f.cookedMeat, raw ? exact(raw) : MEAT_STOCK);
	return [`obtain cooked_${meat} count ${total} using a furnace before digging below Y40`, `${why}; ${raw ? 'raw meat held' : 'animal seen nearby'}`];
}
// The blocks a cast frame's mould is made of: plain full blocks that neither burn nor fall (planks would catch fire).
const MOULD = /^minecraft:(cobblestone|cobbled_deepslate|dirt|stone|deepslate|andesite|diorite|granite|tuff|blackstone|basalt|end_stone)$/;
const BUCKETS = 'has:minecraft:bucket|minecraft:water_bucket|minecraft:lava_bucket*2';
// Plain blocks a cast frame's mould takes (build nether_portal), with one to step up on.
const CAST_BLOCKS = 13;
const EYES = 12;
// The armour step: a carried kit piece put on, else the next piece crafted from iron the rest of the kit does not need.
function armourStep(f) {
	if (f.netherKit) {
		const missing = f.netherEquipment.find(piece => piece.slot !== 'offhand');
		if (!missing) return null;
		const id = (missing.carried?.itemId ?? missing.itemId).slice(10);
		if (missing.carried) return [`equip_item ${id} to ${missing.slot}`, 'Nether kit needs iron or better in all four slots'];
		const kept = f.rekit ? 0 : f.kitOther;
		if (kept > 0 && f.iron - kept < missing.iron) return null;
		return [`obtain ${id}, then equip_item it to ${missing.slot}`, `Nether kit needs ${id}, ${missing.iron} iron`];
	}
	const missing = KIT_ARMOUR.filter(piece => !f.worn.has(piece.slot));
	// The carried piece's own id: a golden chestplate in the pack is put on as it is, not named as the iron one.
	const carried = missing.map(piece => ({ piece, id: f.carriedId(piece.part) })).find(c => c.id);
	if (carried) return [`equip_item ${carried.id} to ${carried.piece.slot}`, `${carried.id} carried, not worn`];
	const next = missing.find(piece => !f.count(piece.part));
	if (!next) return null;
	// Before the kit is done, only from iron it leaves (the kit habit's rule); after it, the step mines its own. A re-kit
	// after a death mines its own too.
	const kept = f.rekit === true ? 0 : f.kitOther;
	if (kept > 0 && f.iron - kept < next.iron) return null;
	return [`obtain ${next.id}, then equip_item it to ${next.slot}`, `iron ${f.iron} held${kept > 0 ? `, ${kept} kept for the rest of the kit` : f.rekit === true ? '' : ', kit made'}; ${next.id} takes ${next.iron}, no ${next.slot} armour worn`];
}
const ROUTE = [
	// Food at spawn from the nearest passive animal. Optional: once the first pickaxe is made, the portal is lit or the Nether
	// visited, the route no longer holds it up.
	// rekit: the row's done-condition in a re-kit after a death past the portal stage; false: only its held fact ends it there.
	{ id: 'food', done: 'tool:pickaxe:wooden+ | frame:lit | visited:minecraft:the_nether', rekit: 'tool:pickaxe:wooden+', held: f => f.food >= 1 || !f.foodNeeded,
		next: f => [`obtain beef count ${MEAT} (or porkchop, mutton or chicken from the nearest animal; skip if none in view)`, 'no food held, health regrows only at hunger 18+'] },
	{ id: 'wood', done: 'tool:pickaxe:wooden+', next: f => [`obtain wooden_pickaxe`, f.wood ? `${f.wood} logs/planks held` : 'no tools yet'] },
	// Food before stone and furnace, so the bite does not mean a climb back out of a mine. Surface preparation only: down a
	// mine there is no animal to hunt. stock.foodFloor: a points minimum over every food, not ended by the Nether visit.
	{ id: 'food_stock', done: 'visited:minecraft:the_nether', rekit: false, next: stockFoodNext,
		held: f => f.floorOn ? (f.rekit === true ? portalFoodHeld(f, true) : floorHeld(f, FOOD_FLOOR_DESCENT)) || f.below || f.foodHandedBack && f.nearbyMeat === null : f.cookedMeat >= MEAT_STOCK || f.below || f.foodHandedBack && f.nearbyMeat === null || !f.foodNeeded && f.cookedMeat >= MEAT && f.rawMeat === 0 && f.nearbyMeat === null },
	{ id: 'stone', done: 'tool:pickaxe:stone+', next: () => ['obtain stone_pickaxe', 'wooden pickaxe, no stone tools'] },
	{ id: 'furnace', done: 'has:minecraft:furnace*1 | has:minecraft:iron_ingot*3 | tool:pickaxe:iron+', next: f => ['obtain furnace', `stone tools, ${f.count(/^minecraft:cobblestone$/)} cobblestone`] },
	// One trip down for the whole kit, as a player goes: the wood its crafts and smelting take is carried down first
	// (the obtain helper climbs back to the surface for any log it lacks underground), then all of its iron in one obtain.
	{ id: 'trip_wood', done: 'frame:lit | visited:minecraft:the_nether', held: f => f.below || f.woodHandedBack || f.tripLogs === 0 && (!f.floorOn || f.woodLogs >= woodFloor(f)),
		next: f => [`obtain log count ${f.logs + (f.floorOn ? Math.max(f.tripLogs, Math.ceil(woodFloor(f) - f.woodLogs)) : f.tripLogs)} before going down`, `wood for the kit's crafts and smelting, so the trip needs no climb back; ${f.wood} logs/planks held`] },
	{ id: 'iron_trip', done: 'frame:lit | visited:minecraft:the_nether', held: f => f.kitIron <= f.ingots,
		next: f => f.ironLevel ? ['dig_to stairs_up y:16 and mine seen ore on the way', 'the deep mine has no iron in sight']
			: [`obtain iron_ingot count ${f.kitIron} in one trip, then craft the kit`, `kit iron ${f.kitIron}: ${f.kitParts}; ${f.iron} iron held`] },
	{ id: 'iron_pickaxe', done: 'tool:pickaxe:iron+', next: f => ['obtain iron_pickaxe', f.iron ? `stone tools, ${f.iron}/3 iron held` : 'stone tools, no iron yet'] },
	// A shield in the off hand blocks skeleton arrows.
	// A shield lost after the portal is lit (or the Nether visited) no longer holds the route back.
	{ id: 'shield', done: 'offhand:minecraft:shield | frame:lit | visited:minecraft:the_nether', rekit: 'offhand:minecraft:shield', next: f => f.count(/^minecraft:shield$/) ? ['equip_item shield to offhand', 'shield held, not in the off hand']
		: ['obtain shield, then equip_item it to offhand', `iron ${f.iron} held, shield takes 1`] },
	{ id: 'iron_kit', done: `${BUCKETS} & has:minecraft:flint_and_steel*1`,
		held: f => f.count(/^minecraft:obsidian$/) >= 10 && f.count(/^minecraft:flint_and_steel$/) > 0, next: f => {
		// A carried frame skips the casting buckets, but still needs its lighter.
		if (f.count(/^minecraft:obsidian$/) >= 10) return ['obtain flint_and_steel', `iron ${f.iron} held, 1 needed for flint_and_steel`];
		const missing = [f.buckets < 2 ? `${2 - f.buckets} bucket${2 - f.buckets > 1 ? 's' : ''}` : null, f.count(/^minecraft:flint_and_steel$/) ? null : 'flint_and_steel'].filter(Boolean);
		// obtain takes one item at a time and its count is the total to hold: empty buckets held plus the ones still
		// missing (a filled bucket counts toward the two but is not an empty bucket).
		const first = f.buckets < 2 ? `bucket count ${f.count(/^minecraft:bucket$/) + 2 - f.buckets}` : missing[0];
		// Iron still needed for what is missing (3 per bucket, 1 for flint_and_steel), not the whole kit's 11.
		const need = Math.max(0, 2 - f.buckets) * 3 + (f.count(/^minecraft:flint_and_steel$/) ? 0 : 1);
		return [`obtain ${first}${missing.length > 1 ? `, then ${missing.slice(1).join(', ')}` : ''}`, `iron ${f.iron} held, ${need} needed for ${missing.join(', ')}`];
	} },
	// Armour once the kit is made, before the portal: the Nether and the nights after the kit are where it keeps the body
	// alive. Before the kit is done it is made only from iron the kit leaves.
	{ id: 'armour', done: 'frame:lit | visited:minecraft:the_nether', rekit: false, held: f => armourStep(f) === null, next: armourStep },
	// Without a diamond pickaxe the frame is cast in place: build nether_portal does it beside a seen lava pool.
	{ id: 'portal', done: 'frame:lit | visited:minecraft:the_nether', next: f => {
		const kit = `plain blocks ${f.blocks}/${CAST_BLOCKS}, lava pools seen ${f.pools}`;
		if (f.count(/^minecraft:obsidian$/) >= 10) return ['build nether_portal', `${f.count(/^minecraft:obsidian$/)} obsidian held`];
		// obtain fills a carried bucket at the nearest water.
		if (!f.count(/^minecraft:water_bucket$/)) return [`obtain water_bucket, then ${f.pools ? 'build nether_portal beside the lava pool' : 'find block minecraft:lava and build nether_portal beside it'}`, kit];
		if (!f.pools) return ['find block minecraft:lava, then build nether_portal beside the pool (casts the frame with your buckets, lights it)', `water bucket held, ${kit}`];
		return ['build nether_portal beside the lava pool (casts the frame with your buckets and lights it)', `water bucket held, ${kit}`];
	} },
];

// The weapon habit is a route step, because a reflex cannot craft. Wooden and golden do not count; a lit portal or a
// Nether visit ends it, as it does the shield.
const WEAPON = { id: 'weapon', done: 'tool:sword:stone+ | tool:axe:stone+ | frame:lit | visited:minecraft:the_nether', rekit: 'tool:sword:stone+ | tool:axe:stone+',
	next: () => ['obtain stone_sword', 'no stone-or-better sword or axe; defend and fights swing the best one held'] };
const INSTINCT_ROUTE = ROUTE.flatMap(row => row.id === 'stone' ? [row, WEAPON] : [row]);
// The kit a death past the portal stage takes and the route asks for again before the body goes (back) in: a lit frame
// or a Nether visit no longer ends the shield and armour rows. The trip's iron and wood rows stay out.
const REKIT = new Set(['food', 'wood', 'stone', 'weapon', 'furnace', 'iron_pickaxe', 'shield', 'armour']);

/**
 * The deaths counted at the portal stage, for routeLine diedSincePortal (died = deaths > the mark): the count while the
 * body stands alive in the Nether, else the count when the portal stage is first seen.
 */
export function portalDeathMark(mark, deaths, observation, known) {
	if (!Number.isSafeInteger(deaths)) return mark ?? null;
	if (observation?.world?.dimension === 'minecraft:the_nether') return deaths;
	if (Number.isSafeInteger(mark)) return mark;
	const entered = [...(known?.advancements ?? []), ...(observation?.advancements ?? [])].some(id => /^(minecraft:)?story\/enter_the_nether$/.test(id));
	return (known?.frames ?? []).some(f => f?.lit === true) || (known?.visitedDimensions ?? []).includes('minecraft:the_nether') || entered ? deaths : null;
}

// The eat reflex reads only the hotbar and offhand (ReflexActions.lacks), so food in the main inventory is food the body
// cannot eat in a fight. Rows with no slot facts count as in reach.
const outOfReach = item => item.slot !== 'mainhand' && item.slot !== 'offhand'
	&& (item.hotbar === false || Number.isInteger(item.slot) && item.slot >= 9 && item.hotbar !== true);

// The default eat reflex does not top up (hunger 14+) on these, or on a golden apple above health 8 (ReflexActions.topUpLacks),
// so food like this in the hotbar does not put food in its reach.
const TOP_UP_SKIPPED = /^minecraft:(rotten_flesh|spider_eye|poisonous_potato|pufferfish|suspicious_stew|chorus_fruit|chicken)$/;
const HEALING_FOOD = /^minecraft:(enchanted_)?golden_apple$/;
// Every vanilla item with a food component, as the eat reflex reads them (ReflexActions.Held.food): EDIBLE plus the foods
// the route never counts as a stock (last-resort food, golden apples, honey).
const REFLEX_FOOD = new RegExp(`${EDIBLE.source}|^minecraft:(golden_apple|enchanted_golden_apple|rotten_flesh|spider_eye|poisonous_potato|pufferfish|tropical_fish|suspicious_stew|chorus_fruit|honey_bottle)$`);
const reflexEats = (item, o) => !(o.player?.foodLevel >= 14
	&& (TOP_UP_SKIPPED.test(item.itemId ?? '') || HEALING_FOOD.test(item.itemId ?? '') && !(o.player?.health <= 8)));

// The step that brings food from the main inventory into the body's reach, null when it can eat already or has nothing.
function storedFoodStep(o) {
	const items = o.inventory.items.filter(i => i?.count > 0);
	const eats = items.filter(i => REFLEX_FOOD.test(i.itemId ?? '') && reflexEats(i, o));
	const stored = eats.filter(outOfReach);
	const best = stored.find(i => FOOD.test(i.itemId) && Number.isInteger(i.slot)) ?? stored.find(i => Number.isInteger(i.slot));
	if (stored.length !== eats.length || best === undefined) return null;
	const taken = new Set(items.filter(i => Number.isInteger(i.slot) && i.slot >= 0 && i.slot <= 8).map(i => i.slot));
	const hotbarSlot = [8, 7, 6, 5, 4, 3, 2, 1, 0].find(slot => !taken.has(slot)) ?? 8;
	return [`select_tool sourceSlot:${best.slot} hotbarSlot:${hotbarSlot} expectedItemId:${best.itemId} minRemainingDurability:0`,
		'food only in the main inventory; the eat reflex reads the hotbar and offhand'];
}

const HOGLIN_HEALTH = 10;

function foodSource(o) {
	const dimension = o.world?.dimension;
	if (dimension === 'minecraft:the_nether') {
		if (remembered(o, 'entities')) return null;
		const hoglin = (o.entities ?? []).find(row => row?.alive !== false && row.visible !== false && row.perceivedBy !== 'sound' && row.type === 'minecraft:hoglin'
			&& row.baby !== true && row.appearance?.baby !== true && (!Number.isFinite(row.distance) || row.distance <= 32));
		// A hoglin hits hard: at low health it is not a food source but a reason to recover first.
		return hoglin && !(o.player?.health <= HOGLIN_HEALTH) ? 'fight_target the hoglin in view for porkchop (cook it or eat it raw)' : null;
	}
	if (dimension === 'minecraft:the_end') return null;
	const meat = nearbyMeat(o);
	return meat ? `obtain ${meat} count ${MEAT} from the animal in view` : null;
}

// route.forestPearls sends the body into enderman fights only when it is fit for one: health 16+, a sword or axe, food
// carried or hunger 18+, and iron or better armour worn: a chestplate, or two pieces.
const IRON_ARMOUR = /^minecraft:(iron|diamond|netherite)_(helmet|chestplate|leggings|boots)$/;
export function forestFit(o, items, count) {
	const health = o?.player?.health, hunger = o?.player?.foodLevel;
	if (!Number.isFinite(health) || health < 16) return false;
	if (!items.some(i => !WORN.has(i.slot) && /^minecraft:[a-z_]+_(sword|axe)$/.test(i.itemId ?? ''))) return false;
	if (count(EDIBLE) < 1 && !(Number.isFinite(hunger) && hunger >= 18)) return false;
	const worn = items.filter(i => WORN.has(i.slot) && IRON_ARMOUR.test(i.itemId ?? ''));
	return worn.some(i => i.slot === 'chest') || worn.length >= 2;
}

/** diedSincePortal: the body died after it last stood in the Nether, or after the portal stage was first seen, so the kit comes back first. */
export function routeLine({ observation: o = null, approach = null, fortress = null, known = null, memory = null, foodHandedBack = false, woodHandedBack = false, kitHandedBack = new Set(), diedSincePortal = false, endDrops = null, evaluate, instincts = false, environment = process.env } = {}) {
	if (!live(o) || !Array.isArray(o.inventory?.items) || remembered(o, 'inventory') || known === null || typeof evaluate !== 'function') return null;
	const items = o.inventory.items.filter(i => i?.count > 0);
	const count = re => items.filter(i => re.test(i.itemId ?? '')).reduce((n, i) => n + i.count, 0);
	const ok = check => { try { return evaluate(check, o, known).ok === true; } catch { return false; } };
	const done = row => row.held?.(facts) === true || ok(row.done);
	const dimension = o.world?.dimension;
	const food = count(EDIBLE);
	// The End needs 12 eyes in its portal frames. What is still missing counts down from the eyes already held or set in a
	// frame (a thrown eye that broke counts up again), then the powder and rods that make them, and pearls likewise.
	const frames = remembered(o, 'blocks') ? [] : [...(o.blocks ?? []), ...(o.landmarks ?? [])];
	const frame = frameHeld(known, environment), inView = frames.some(b => b?.blockId === 'minecraft:end_portal_frame');
	const filled = Math.max(frame?.set ?? 0, Math.min(EYES, frames.filter(b => b?.blockId === 'minecraft:end_portal_frame' && [true, 'true'].includes(b.state?.eye)).length));
	const portalOpen = frames.some(b => b?.blockId === 'minecraft:end_portal');
	const eyesHeld = count(/^minecraft:ender_eye$/), eyesNeeded = portalOpen ? 0 : Math.max(0, EYES - eyesHeld - filled);
	const powderNeeded = Math.max(0, eyesNeeded - count(/^minecraft:blaze_powder$/));
	// One spare rod while nothing is crafted yet: the usual 7 rods for 12 eyes.
	const rodsNeeded = Math.ceil(powderNeeded / 2) + (eyesHeld + filled + count(/^minecraft:blaze_powder$/) === 0 && eyesNeeded > 0 ? 1 : 0);
	const rods = count(/^minecraft:blaze_rod$/), pearls = count(/^minecraft:ender_pearl$/);
	const rodsMissing = Math.max(0, rodsNeeded - rods), pearlsMissing = Math.max(0, eyesNeeded - pearls);
	const stored = haulStored(known, NETHER, environment), inNether = dimension === NETHER ? stored : NOTHING;
	const eyeFacts = `rods ${rods}/${rodsNeeded}, pearls ${pearls}/${eyesNeeded}, eyes ${eyesHeld} held + ${filled} set of ${EYES}${frame ? ` at ${frame.x},${frame.y},${frame.z}` : ''}${haulTotal(stored) > 0 ? `; a chest in the Nether holds ${haulText(stored)}` : ''}`;
	// The Nether gathers to the eye plan (eye-plan.mjs): throws and lost drops cost eyes before the frame.
	// Eyes already made to fill the frame are enough: the margin is for raw rods and pearls, never a trip back.
	// plan.haulChest: in the Nether what its chests hold counts as got; the asks below are for the rest.
	// A frame seen with eyes in it needs no margin for throws: only what it still lacks.
	const eyeAim = frame?.set > 0 ? EYES : eyeTarget(environment);
	const eyesPlanned = portalOpen || eyesHeld + filled + inNether.eyes >= EYES ? 0 : Math.max(0, eyeAim - eyesHeld - filled - inNether.eyes);
	const rodsPlanned = Math.ceil(Math.max(0, eyesPlanned - count(/^minecraft:blaze_powder$/) - inNether.powder) / 2);
	const rodsShort = Math.max(0, rodsPlanned - rods - inNether.rods), pearlsShort = Math.max(0, eyesPlanned - pearls - inNether.pearls);
	let planFacts = `rods ${rods}/${rodsPlanned}, pearls ${pearls}/${eyesPlanned}, eyes ${eyesHeld} held + ${filled} set; plan ${eyeAim} eyes, ${EYES} fill the frame`;
	const facts = { count, foodNeeded: foodAdviceNeeded(o), foodHandedBack: foodHandedBack === true, food: count(EDIBLE), cookedMeat: count(COOKED_MEAT), rawMeat: count(RAW_FOOD), nearbyMeat: nearbyMeat(o), blocks: count(MOULD), wood: count(/^minecraft:([a-z_]+_(log|planks|stem))$/), iron: count(/^minecraft:(iron_ingot|raw_iron)$/),
		buckets: count(/^minecraft:(bucket|water_bucket|lava_bucket)$/), pools: (known.lavaPools ?? []).filter(p => p?.dimension === dimension).length,
		below: belowGround(o), woodHandedBack: woodHandedBack === true, logs: count(/^minecraft:[a-z_]+_log$/), ingots: count(/^minecraft:iron_ingot$/),
		floorOn: foodFloorOn(environment), anyMeat: anyMeatOn(environment), bagReady: bagReadyOn(environment), door: doorOn(environment), foodPoints: foodPoints(items), foodWorth: foodWorth(items), meatInView: meatInView(o),
		woodLogs: count(/^minecraft:[a-z_]+_(log|stem)$/) + count(/^minecraft:[a-z_]+_planks$/) / 4 };
	const worn = new Set(items.filter(i => ['head', 'chest', 'legs', 'feet'].includes(i.slot)).map(i => i.slot));
	const carriedId = re => items.find(i => !['head', 'chest', 'legs', 'feet'].includes(i.slot) && re.test(i.itemId ?? ''))?.itemId?.replace(/^minecraft:/, '') ?? null;
	Object.assign(facts, { worn, carriedId });
	const kit = kitLeft(count);
	const netherKit = netherKitEnabled(environment);
	const netherEquipment = netherKit && dimension === 'minecraft:overworld' ? missingNetherEquipment(o.inventory) : [];
	Object.assign(facts, { kitIron: kit.iron, kitParts: kit.parts, kitOther: kit.other, netherKit, netherEquipment, ironLevel: netherKit && needsIronLevel(o), kitFoodHeld: netherKit && Array.isArray(o.inventory?.items) && netherFoodNeed(o, 0, environment) === null });
	const armourForTrip = netherEquipment.filter(piece => piece.slot !== 'offhand' && !piece.carried)
		.map(piece => ({ id: piece.itemId.slice(10), count: 1 }));
	// Planned only when the route reaches the step: a whole-kit obtain plan per wake is not free.
	Object.defineProperty(facts, 'tripLogs', { get: () => tripLogs(o, { items: [...kit.items, ...armourForTrip] }) });
	// kit.tripOverrule: an iron kit obtain down a mine is followed by the kit habit's iron trip (kit-habit.mjs nextKitStep,
	// topUp), which no line named. The note goes after the route's byte cap so a clip never drops the skip.
	const tripNote = next => {
		if (!tripOverruleEnabled(environment) || !kitHabitEnabled(environment) || !ironTripArmourEnabled(environment)) return '';
		const item = /^obtain ([a-z_]+)/.exec(next)?.[1];
		if (item === undefined || !(IRON_KIT_ITEMS.test(item) || netherKit && /^iron_(chestplate|leggings|boots|helmet)$/.test(item))) return '';
		if (!facts.below || o.player?.skyOpen !== false || !count(/^minecraft:(stone|iron|diamond|netherite)_pickaxe$/)) return '';
		if (netherKit ? missingNetherEquipment(o.inventory).every(piece => piece.slot === 'offhand' || piece.carried) : count(/_chestplate$/) > 0) return '';
		return ` After that obtain the kit habit mines armour iron here: about 2 min on average, up to ${netherKit ? 5 : 2.5} min of mining (6-7 Dec games: 37 of 86 such trips found iron, 49 found none). To skip it, add ironTrip:false to that obtain.`;
	};
	// The re-kit after a death past the portal stage: the kit rows in route order, each ended by its rekit condition.
	const kitFacts = Object.create(facts, { rekit: { value: true } });
	const rekit = () => {
		if (diedSincePortal !== true) return null;
		const row = (instincts === true ? INSTINCT_ROUTE : ROUTE).filter(r => REKIT.has(r.id) || facts.floorOn && !facts.door && r.id === 'food_stock')
			.find(r => !(r.held?.(kitFacts) === true || r.rekit !== false && ok(r.rekit ?? r.done)));
		if (row === undefined) return null;
		const [next, why] = row.next(kitFacts);
		// The food check the portal return makes: when hungry or hurt, food on the way (eaten where it is down a mine).
		const restock = row.id !== 'food' && foodNote === '' && (facts.below ? food === 0 : food < 10) && foodAdviceNeeded(o) ? `; low hunger/health, food ${food} held: obtain cooked_beef on the way` : '';
		return line(`${next}${restock}`, `${why}; re-kit after a death`) + tripNote(next);
	};
	// stock.foodFloor at the Overworld portal: food to the floor and the trip's wood, from the surface, before going
	// through. Released as the descent's stock is: down a mine, or by a hand-back while nothing is in view to take.
	const portalStock = (back = false) => {
		if (!facts.floorOn) return null;
		if (facts.below) return cookHeldRaw();
		if (!portalFoodHeld(facts, back) && !(facts.foodHandedBack && facts.nearbyMeat === null)) return line(...stockFloorNext(facts, portalFloor(facts, back), 'before entering the portal'));
		const wood = woodFloor(facts);
		if (facts.woodLogs < wood && !facts.woodHandedBack) return line(`obtain log count ${facts.logs + Math.ceil(wood - facts.woodLogs)} before entering the portal`, `wood ${Math.floor(facts.woodLogs)}/${wood} logs (minimum) for tables, sticks and shields after a death`);
		return null;
	};
	// Underground the stock lets go (no climb back for food), but raw meat already carried is cooked before the portal:
	// a furnace held or 8 stone to make one, and fuel, cost a minute; a steak is worth 3 times a raw cut.
	const cookHeldRaw = () => {
		const meat = MEATS.find(m => count(new RegExp('^minecraft:' + m + '$')) > 0);
		if (meat === undefined || !FOOD_POINTS['cooked_' + meat]) return null;
		const furnace = count(/^minecraft:furnace$/) > 0 || count(/^minecraft:(cobblestone|cobbled_deepslate|blackstone)$/) >= 8;
		const fuel = count(/^minecraft:(coal|charcoal|coal_block|[a-z_]+_(log|planks|stem|wood|hyphae))$/) > 0;
		if (!furnace || !fuel) return null;
		const raw = count(new RegExp('^minecraft:' + meat + '$')), cooked = count(new RegExp('^minecraft:cooked_' + meat + '$'));
		return line(`obtain cooked_${meat} count ${cooked + raw} using a furnace before entering the portal`,
			`${raw} raw ${meat} held: cook it here, no hunt (food ${facts.foodPoints} points)`);
	};
	// portal.door at a lit portal: no floor and no wood errand. Raw meat carried is cooked when a furnace is at hand; with no
	// food at all, one try at the meat animals already in view, then the crossing.
	const doorStock = () => {
		if (facts.foodHandedBack) return null;
		if (food > 0) return cookHeldRaw();
		const seen = Object.entries(facts.meatInView).sort((a, b) => b[1] - a[1])[0];
		if (seen === undefined) return null;
		const [meat, n] = seen;
		const animal = Object.keys(ANIMAL_MEAT).find(kind => ANIMAL_MEAT[kind] === meat);
		return line(`obtain cooked_${meat} count ${n} using a furnace, taking only the ${animal} in view, before entering the portal`,
			'no food held: one try at the animals in view, then cross');
	};
	// Food first in every dimension, before more resource travel.
	let foodNote = '';
	if (instincts === true) {
		const food = items.filter(i => EDIBLE.test(i.itemId ?? ''));
		// Only while eating is due soon (the eat reflex fires below 18) or the body is hurt: at full hunger it would only
		// crowd out the step that matters.
		const eatingDue = !Number.isFinite(o.player?.foodLevel) || o.player.foodLevel < 18 || o.player?.health <= 14;
		const step = eatingDue ? storedFoodStep(o) : null;
		if (step) return line(...step);
		if (food.length === 0 && foodAdviceNeeded(o)) {
			const source = foodSource(o);
			if (source) return line(source, 'no food held; health regrows only at hunger 18+');
			foodNote = 'no food source in view, take one when seen; ';
		}
	}
	function line(next, why) {
		const text = `usual next step: ${foodNote}${next} (${why})`;
		if (Buffer.byteLength(text) <= ROUTE_BYTES) return text;
		let clipped = '', used = 0;
		for (const char of text) {
			const bytes = Buffer.byteLength(char);
			if (used + bytes > ROUTE_BYTES - 3) break;
			clipped += char; used += bytes;
		}
		return `${clipped}…`;
	}
	if (dimension === 'minecraft:the_end') {
		// A queued wake can render an older sample after the live tally has changed.
		const seen = o.endCrystals;
		const crystals = Array.isArray(seen?.standing) && Number.isSafeInteger(seen.broken) && seen.broken >= 0
			? { standing: seen.standing.length, broken: seen.broken } : known.crystals;
		if (crystals?.standing === 0 && crystals.broken > 0)
			return line('fight the dragon from open ground near the exit fountain', 'no remembered standing crystals; if it heals, look for others');
		return line('kill the ender_dragon: break the end crystals first', 'in the End');
	}
	if (dimension === NETHER) {
		// A bag that holds the whole set goes home past whatever a chest still holds.
		const bagShort = haulShort(haulHeld(o), NOTHING, eyeAim);
		const chest = haulTotal(inNether) > 0 && bagShort.rods + bagShort.pearls > 0 ? fullestNear(known.hauls, o) : null;
		if (chest !== null) {
			planFacts = `in bag and chest: rods ${rods + inNether.rods}/${rodsPlanned}, pearls ${pearls + inNether.pearls}/${eyesPlanned}; chest at ${chest.x},${chest.y},${chest.z}`;
			// The body empties the chest itself before the next order given beside it (haul-chest.mjs).
			if (rodsShort === 0 && pearlsShort === 0) return line(`travel_to the haul chest at ${chest.x},${chest.y},${chest.z}, then order the way home: the body takes everything out first`, planFacts);
		}
		// A recently seen fortress is a local opportunity even while its spawner is still hidden.
		if (rodsShort > 0 && approach) return line(approachAdvice(approach, o), planFacts);
		// Away from a fortress, a warped forest can make pearls the next local opportunity.
		// Only when fit to fight (forestFit).
		if (rodsShort > 0 && blazeSpawnerDistance(o, [...(memory?.known?.sightings ?? []), ...(known.structuresSeen ?? [])], fortress) !== null) {
			if (fortressDanger(o, true)) return line('take cover, retreat or heal first. Return to the blaze spawner once safe', planFacts);
			return line(`hold the spawner with fight_until for ${rodsPlanned - inNether.rods} blaze_rods before switching to pearls`, planFacts);
		}
		if (pearlsShort > 0 && o.world?.biome === 'minecraft:warped_forest' && o.world?.reducedDebugInfo !== true && getSwitch('route.forestPearls').value && forestFit(o, items, count))
			return line(`hunt here first: fight_until minecraft:enderman untilItem minecraft:ender_pearl untilCount ${eyesPlanned - inNether.pearls}; call it again after a hand-back${rodsShort > 0 ? `; then find a fortress for ${rodsPlanned - inNether.rods} blaze_rods` : ''}`, planFacts);
		if (rodsShort > 0) {
			const fortress = `find a fortress and fight_until ${rodsPlanned - inNether.rods} blaze_rods`;
			if (items.some(i => WORN.has(i.slot) && GOLD_ARMOUR.test(i.itemId))) return line(fortress, planFacts);
			const gold = items.find(i => GOLD_ARMOUR.test(i.itemId));
			const prep = gold ? `consider equip_item ${gold.itemId.slice(10)} before searching` : 'consider gold armour if safely nearby; skip a gold hunt';
			return line(`${prep}; ${fortress}`, `no gold worn; ${planFacts}`);
		}
		if (pearlsShort > 0) return line(`get ${eyesPlanned - inNether.pearls} ender_pearls: warped-forest endermen, or barter_until with gold`, planFacts);
		// The remembered Nether portal, by its coordinates: after the spawner the walk home is the next leg.
		const here = o.position ?? o.player?.position ?? {};
		const home = knownPortal(o, memory, 'minecraft:the_nether') ?? (known?.frames ?? [])
			.filter(f => f?.lit === true && f.dimension === 'minecraft:the_nether' && [f.x, f.y, f.z].every(Number.isFinite))
			.sort((a, b) => Math.hypot(a.x - (here.x ?? 0), a.z - (here.z ?? 0)) - Math.hypot(b.x - (here.x ?? 0), b.z - (here.z ?? 0)))[0]
			?? ownPortal(o, 'minecraft:the_nether');
		return line(home ? `return home through the portal at ${home.x},${home.y},${home.z}` : 'return home through the portal', planFacts);
	}
	const crossing = crossingPlan(o, environment, { foodReleased: facts.foodHandedBack && facts.nearbyMeat === null, givenUp: kitHandedBack });
	const atPortal = () => {
		if (!crossing) return null;
		if (!crossing.ready) return line(crossing.next, crossing.reason);
		const bed = portalBed(o, known, { lit: true, frame: crossing.frame });
		if (bed.step) return line(...bed.step);
		return line(PORTAL_ENTRY_NEXT, 'kit ready. Secure the approach, cross, step clear and protect the exit. Skip extra supplies');
	};
	const visitedNether = ok('visited:minecraft:the_nether') || [...(known.advancements ?? []), ...(o.advancements ?? [])]
		.some(id => /^(minecraft:)?story\/enter_the_nether$/.test(id));
	if (visitedNether) {
		// End readiness (end-readiness.mjs): a note behind the head, never the head; fixes only from what is in reach.
		const kit = endKit(o, { handedBack: kitHandedBack, bedSet: bedStandsByPortal(o, known, environment) });
		const first = kit?.fixes.length ? `; in reach first: ${kit.fixes.join(', ')}` : '';
		const lacks = kit?.missing.length ? `; End kit lacks ${kit.missing.join(', ')}` : '';
		// end.bedByPortal: woken by the portal with everything carried lying in the End, whose clock stands still meanwhile.
		if (endDrops !== null) return line(`step into the End portal${frame ? ` at ${frame.x},${frame.y},${frame.z}` : ''} again`, endDrops);
		if (portalOpen) return line(`enter the End portal${first}`, `portal open${lacks}`);
		// At the frames with eyes in hand, set them first: an observation lists at most 8 blocks of a kind, so the filled
		// count seen here is a lower bound and must not send the agent back to the Nether while it still holds eyes.
		const empty = frame && frame.unseen === 0 && frame.empty.length > 0 && frame.empty.length <= 3 ? ` at ${frame.empty.join(' and ')}` : '';
		if (eyesHeld > 0 && inView && frame?.open !== true) return line(`set the ender_eyes in the empty End portal frames${empty}${first}`, `${eyeFacts}${lacks}`);
		// A death since the visit lost the kit: it comes back before the portal return or the rebuild below.
		const again = rekit();
		if (again !== null) return again;
		// Eyes in hand: no trip back to the Nether until they are set. A player follows the eyes to the stronghold and sets every
		// eye before counting what is still short, since a portal often comes with eyes already set.
		if (EYES_HOLD() && eyesHeld > 0 && (rodsMissing > 0 || pearlsMissing > 0) && !(frame && frame.unseen === 0)) {
			// Hungry or hurt with little food: the search stops on low health, so food comes first.
			if (foodAdviceNeeded(o) && food < 10) return line(`obtain cooked_beef count ${20 - food} before going on (food ${food}/10)`, eyeFacts);
			// No stone pickaxe left (worn out): the search digs down through stone, so the pickaxe comes first.
			const tool = ROUTE.find(row => (row.id === 'wood' || row.id === 'stone') && !done(row));
			if (tool !== undefined) { const [next, why] = tool.next(facts); return line(next, `${why}; the stronghold search digs down`); }
			const short = `${eyeFacts}; ${eyesNeeded} short only if no frame is set`;
			const hold = (known.structuresSeen ?? []).find(v => v.id === 'minecraft:stronghold' && v.dimension === 'minecraft:overworld');
			if (!hold && !ok('seen:minecraft:stronghold'))
				return line(`find structure stronghold follows thrown eyes and digs down; then find block end_portal_frame; set the eyes and count the set frames before going back${first}`, short);
			// Its masonry in view: the find walks the passages seen (the line below the portal return).
			if (frames.some(b => /^minecraft:(?:(?:mossy_|cracked_)?stone_bricks|iron_bars)$/.test(b?.blockId ?? '')))
				return line('find block end_portal_frame walks observed passages to the portal room; resume after handling danger or a blocked doorway', eyeFacts);
			const at = o.position ?? o.player?.position ?? o.player;
			const far = hold && [at?.x, at?.z].every(Number.isFinite) && Math.hypot(at.x - hold.x, at.z - hold.z) > 48;
			return line(`${far ? `go to the stronghold seen at ${Math.round(hold.x)},${Math.round(hold.z)}, then ` : ''}find block end_portal_frame walks its passages to the portal room; set the eyes held, then count the set frames before going back${first}`, short);
		}
		if (crossing && (rodsMissing > 0 || pearlsMissing > 0)) return atPortal();
		const portal = overworldPortal(o, memory);
		if ((rodsMissing > 0 || pearlsMissing > 0) && portal) {
			const stock = facts.door ? doorStock() : portalStock(true);
			if (stock !== null) return stock;
			const survival = foodAdviceNeeded(o) ? `low health/hunger, food ${food} held: recover first; ` : '';
			const entry = facts.door ? entryText(environment) : netherKit ? ENTRY_KIT : 'active portal needs no iron pick or ignition; use held tools';
			return line(`return via known Overworld portal at ${portal.x},${portal.y},${portal.z} to the Nether`, `${survival}${!netherKit && !facts.door && survival === '' ? 'food stocking optional while healthy; ' : ''}${entry}`);
		}
		// Without a retained portal, keep the existing preparation route; no coordinates are inferred from history.
		const rebuild = ROUTE.slice(0, ROUTE.findIndex(row => row.id === 'iron_pickaxe') + 1).find(row => !['food_stock', 'trip_wood', 'iron_trip'].includes(row.id) && !done(row));
		if (rebuild !== undefined) { const [next, why] = rebuild.next(facts); return line(next, `${why}; rebuild after the Nether visit`); }
		if (foodAdviceNeeded(o) && food < 10) return line(`obtain cooked_beef count ${20 - food} before going on (food ${food}/10)`, eyeFacts);
		// The frame is remembered (frame-count.mjs): in once it is open, back with what it lacks.
		if (frame) {
			const place = `the End portal at ${frame.x},${frame.y},${frame.z}`;
			if (frame.open) return line(`${inView ? 'enter' : 'go back to'} ${place}${inView ? '' : ' and enter it'}${first}`, `it is open: no more eyes needed${lacks}`);
			if (!inView && eyesHeld > 0 && eyesNeeded === 0) return line(`go back to ${place} and set ${EYES - filled} ender_eyes in its empty frames${first}`, `${eyeFacts}${lacks}`);
		}
		if (!frame && frames.some(b => /^minecraft:(?:(?:mossy_|cracked_)?stone_bricks|iron_bars)$/.test(b?.blockId ?? '')))
			return line('find block end_portal_frame walks observed passages to the portal room; resume after handling danger or a blocked doorway', eyeFacts);
		if (rodsMissing > 0 || pearlsMissing > 0) return line(`go back to the Nether for ${[rodsMissing ? `${rodsMissing} blaze_rods` : null, pearlsMissing ? `${pearlsMissing} ender_pearls` : null].filter(Boolean).join(' and ')}`, eyeFacts);
		// Craft to the eye plan from what is held (the margin pays for throws and lost drops), never fewer than the frame needs.
		const craftable = Math.min(pearls, count(/^minecraft:blaze_powder$/) + 2 * rods);
		const craft = Math.max(eyesNeeded, Math.min(craftable, Math.max(0, EYE_PLAN - eyesHeld - filled)));
		if (eyesNeeded > 0) return line(`craft ${craft} ender_eyes from pearls and blaze powder${first}`, `${eyeFacts}${lacks}`);
		if (filled > 0 || frames.some(b => b?.blockId === 'minecraft:end_portal_frame')) return line(`set the ender_eyes in the empty End portal frames${first}`, `${eyeFacts}${lacks}`);
		if (craft > 0 && !portalOpen) return line(`craft ${craft} spare ender_eyes from the pearls and blaze powder held, then find structure stronghold`, `${eyeFacts}; throws break 1 in 5`);
		return line(`find structure stronghold follows thrown eyes and digs down; then find block end_portal_frame walks passages; resume after danger${first}`, eyeFacts);
	}
	// After a lit portal, the portal bed is the one surface preparation step allowed, and only from what is in reach.
	if (crossing && (!diedSincePortal || crossing.ready)) return atPortal();
	if (ok('frame:lit')) {
		const again = rekit();
		if (again !== null) return again;
		// The bed comes first: it is only offered from what is in reach now, and may be gone after a hunt.
		const bed = portalBed(o, known, { lit: true, frame: litFrame(o, known) });
		if (bed.step) return line(...bed.step);
		if (facts.door) return doorStock() ?? line(PORTAL_ENTRY_NEXT, `${bed.skip}; ${entryText(environment)}`);
		const back = diedSincePortal === true;
		const held = facts.floorOn && portalFoodHeld(facts, back) ? `food ${facts.foodPoints}/${portalFloor(facts, back)} points held` : netherKit ? ENTRY_KIT : ENTRY_FOOD;
		return portalStock(back) ?? line(PORTAL_ENTRY_NEXT, `${bed.skip}; ${held}`);
	}
	const bagStep = bagReadyStep(facts, o, environment, known);
	if (bagStep !== null) return line(...bagStep);
	const stage = (instincts === true ? INSTINCT_ROUTE : ROUTE).find(row => !done(row));
	if (stage !== undefined) {
		// Checked before lighting too: the sheep or wool in view now may be gone once the portal is lit.
		const bed = stage.id === 'portal' ? portalBed(o, known, { lit: false }) : null;
		const [next, why] = bed?.step ? [`before lighting the portal, ${bed.step[0]}`, bed.step[1]] : stage.next(facts);
		// Food on the way when hungry, once the stone tools are made. Down a mine, food carried is eaten there (the eat reflex)
		// rather than hunted: the hunt is a climb back up, so it is named only once the food is gone.
		const restock = !['food', 'food_stock', 'wood', 'stone'].includes(stage.id) && foodNote === '' && (facts.below ? food === 0 : food < 10) && foodAdviceNeeded(o) ? `; low hunger/health, food ${food} held: obtain cooked_beef on the way` : '';
		return line(`${next}${restock}`, why) + tripNote(next);
	}
	return null;
}

// Down a mine: under the sky and below this height. Cave and tunnel floors are under it; a spawn on dry land is not.
const MINE_Y = 50;
function belowGround(o) {
	const at = o.position ?? o.player?.position ?? o.player;
	return o.world?.dimension === 'minecraft:overworld' && Number.isFinite(at?.y) && at.y < MINE_Y && o.player?.skyOpen !== true;
}

// Armour the route makes after the kit: the chestplate and boots, in the kit habit's own order of points per iron
// (kit-habit.mjs ARMOUR). The kit habit spends only iron beyond the kit's 11, so armour needs its own step.
export const KIT_ARMOUR = Object.freeze([
	{ id: 'iron_chestplate', slot: 'chest', iron: 8, part: /^minecraft:[a-z_]+_chestplate$/ },
	{ id: 'iron_boots', slot: 'feet', iron: 4, part: /^minecraft:[a-z_]+_boots$/ },
]);

/** The iron kit still to make (pickaxe, shield, 2 buckets, flint and steel) from count(regex) over held items. */
export function kitLeft(count) {
	const items = [];
	if (!count(/^minecraft:(iron|diamond|netherite)_pickaxe$/)) items.push({ id: 'iron_pickaxe', count: 1, iron: 3, name: 'pickaxe 3' });
	if (!count(/^minecraft:shield$/)) items.push({ id: 'shield', count: 1, iron: 1, name: 'shield 1' });
	const buckets = count(/^minecraft:obsidian$/) >= 10 ? 0 : Math.max(0, 2 - count(/^minecraft:(bucket|water_bucket|lava_bucket)$/));
	if (buckets > 0) items.push({ id: 'bucket', count: count(/^minecraft:bucket$/) + buckets, iron: 3 * buckets, name: `${buckets} bucket${buckets > 1 ? 's' : ''} ${3 * buckets}` });
	if (!count(/^minecraft:flint_and_steel$/)) items.push({ id: 'flint_and_steel', count: 1, iron: 1, name: 'flint_and_steel 1' });
	// Armour is not in the trip (mining its 12 iron with the kit's 11 holds the iron pickaxe back); it is the armour row.
	const other = items.reduce((n, item) => n + item.iron, 0);
	return { items, iron: other, other, parts: items.map(item => item.name).join(', ') };
}


// Logs the rest of the kit still takes from what is held, by obtain's own planner over the whole kit at once: sticks, the
// shield's planks, a table when none is carried, and plank fuel for smelting its iron unless coal is held or in view.
function tripLogs(o, kit) {
	if (kit.items.length === 0) return 0;
	try {
		const ids = kit.items.map(item => item.id);
		const held = keepPickaxeMakings(heldCounts(o), ids);
		const seen = new Set(remembered(o, 'blocks') ? [] : (o.blocks ?? []).filter(b => b?.visible !== false).map(b => String(b.blockId ?? '').replace(/^minecraft:/, '')));
		const [first, ...also] = kit.items.map(item => ({ ids: [item.id], count: item.count }));
		const plan = planObtain({ ...first, also }, { held, seen, dimension: o.world?.dimension });
		return plan.needs.filter(need => need.kind === 'mine' && need.blocks.length > 0 && need.blocks.every(block => /_(log|stem)$/.test(block)))
			.reduce((n, need) => n + need.count, 0);
	} catch { return 0; }
}

// The lit Overworld frame nearest the player, from the plan-check facts that made frame:lit hold.
function litFrame(o, known) {
	const at = o.position ?? o.player?.position ?? o.player;
	return (known.frames ?? []).filter(f => f?.lit === true && f.dimension === 'minecraft:overworld' && [f.x, f.y, f.z].every(Number.isFinite))
		.sort((a, b) => Math.hypot(a.x - at?.x, a.z - at?.z) - Math.hypot(b.x - at?.x, b.z - at?.z))[0] ?? null;
}

// knownSources already scopes and withdraws sources. Never refill an empty result from historical frames or poi.
function overworldPortal(o, memory) {
	return knownPortal(o, memory, 'minecraft:overworld');
}

/**
 * The portal the body's own route memory holds for `dimension` (the one it last came through there): kept with the
 * world across a server restart and carried by a save point, whose regenerated world this coordinator never saw.
 */
function ownPortal(o, dimension) {
	const own = o.routeMemory?.portal;
	return o.world?.dimension === dimension && own?.dimension === dimension && [own.x, own.y, own.z].every(Number.isFinite) ? own : null;
}

function knownPortal(o, memory, dimension) {
	if (o.world?.dimension !== dimension || remembered(o, 'world')) return null;
	const scoped = row => (row.worldId === undefined || row.worldId === o.world?.worldId)
		&& (row.dimension === undefined || row.dimension === o.world?.dimension);
	const known = memory?.known;
	if (known != null && !scoped(known)) return null;
	const rows = known != null ? [...(known.sightings ?? []).filter(r => /^(minecraft:)?nether_portal$/.test(r?.what)),
		...(known.blocks ?? []).filter(r => r?.blockId === 'minecraft:nether_portal')]
		: remembered(o, 'blocks') ? [] : [...(o.blocks ?? []), ...(o.landmarks ?? [])]
			.filter(r => r?.blockId === 'minecraft:nether_portal' && r.visible !== false && r.remembered !== true);
	const at = memory?.position ?? o.position ?? o.player?.position ?? o.player;
	const distance = row => [at?.x, at?.y, at?.z].every(Number.isFinite) ? Math.hypot(row.x - at.x, row.y - at.y, row.z - at.z) : 0;
	return rows.filter(r => r && scoped(r) && [r.x, r.y, r.z].every(Number.isFinite)).sort((a, b) => distance(a) - distance(b))[0] ?? null;
}
