import { getSwitch } from './switches.mjs';
import { missingNetherEquipment } from './kit-habit.mjs';
import { heldCounts } from './obtain-plan.mjs';
import { liveSample } from './fact-provenance.mjs';
import { survivalDangerShown } from './observation-facts.mjs';
import { nativeSteerInterruption } from './danger-lines.mjs';

// Keep the earlier door and no-preparation experiments independent.
export function crossingEnabled(environment = process.env) {
	return getSwitch('portal.readyCrossing', environment).value && getSwitch('kit.netherEntry', environment).value
		&& !getSwitch('portal.door', environment).value;
}

/** portal.goIn: at a lit portal the bot goes in as it is, until a death takes the kit. It puts on what it carries and heals first, and fetches nothing. */
export const goInEnabled = (environment = process.env) => crossingEnabled(environment) && getSwitch('portal.goIn', environment).value;

const TOOL = /^minecraft:(stone|copper|iron|diamond|netherite)_(sword|axe|pickaxe)$/;
const COVER = /^minecraft:(cobblestone|cobbled_deepslate|stone|deepslate|andesite|granite|diorite|tuff|blackstone|basalt|netherrack)$/;
/** What portalReadiness sends the player to obtain: a failed obtain of one of these gives it up for this life. */
export const CROSSING_ITEMS = /^minecraft:(shield|iron_(chestplate|leggings)|stone_(pickaxe|sword))$/;
const usable = i => !(i.maxDamage > 0) || i.maxDamage - (i.damage ?? 0) >= 16;
const wait = (next, reason) => ({ ready: false, next, reason });

// A frame's origin is its first interior cell. A bare block proves only its own column.
function insideOpening(frame, x, z) {
	const width = Number.isSafeInteger(frame.interior?.[0]) ? frame.interior[0] : 1;
	const dx = Math.floor(x) - frame.x, dz = Math.floor(z) - frame.z;
	return dx >= 0 && dz >= 0 && dx < (frame.axis === 'x' ? width : 1) && dz < (frame.axis === 'z' ? width : 1);
}

function targetsOpening(frames, at, { x, y, z, dimension } = {}) {
	if (dimension === 'minecraft:the_nether') return x === undefined && z === undefined;
	if (dimension !== undefined && dimension !== 'minecraft:overworld' || ![x, z].every(Number.isFinite)) return false;
	if (y !== undefined) return Number.isFinite(y) && frames.some(f =>
		Math.abs(x - f.x) <= 3 && Math.abs(y - f.y) <= 4 && Math.abs(z - f.z) <= 3);
	// Height is optional on travel. Never guess a different floor or pick between stacked openings.
	const column = frames.filter(f => insideOpening(f, x, z));
	const floor = Math.floor(at.y);
	return column.some(f => f.y === floor) && column.every(f =>
		f.y === floor || f.blockId === 'minecraft:nether_portal' && f.y > floor && f.y < floor + 3);
}

// Only a present, visible portal qualifies. A remembered frame across a cave or above the player does not.
// foodNeed: the cooked food still short, null once enough is held or its hunt failed; foodHeld: anything to eat now.
// stored: the step that puts food within the body's reach when all of it lies in the main inventory.
// givenUp: pieces an obtain already failed to get this life. Null leaves the choice to the ordinary route.
// goIn (portal.goIn): only danger, healing that can happen and carried armour come before the crossing. With nothing to eat it
// goes in from health 10 up; below that food is still the step, until its hunt failed.
export function portalReadiness(o, { foodNeed = null, foodHeld = true, stored = null, givenUp = new Set(), goIn = false } = {}) {
	const stale = key => o.continuity?.rememberedSections?.includes(key);
	if (o.ready !== true || !liveSample(o) || o.world?.dimension !== 'minecraft:overworld'
		|| ['player', 'world', 'inventory', 'position'].some(stale)) return null;
	const at = o.position ?? o.player;
	const frames = [
		...(stale('sighted') ? [] : (o.sighted?.portalFrames ?? []).filter(f => f.lit === true)),
		...(stale('blocks') ? [] : (o.blocks ?? []).filter(b => b.blockId === 'minecraft:nether_portal')),
	].filter(f => f.visible !== false && !f.remembered && (!f.dimension || f.dimension === o.world.dimension)
		&& Math.hypot(f.x - at.x, f.y - at.y, f.z - at.z) <= 8);
	const [frame] = frames;
	if (!frame) return null;
	const p = o.player;
	const danger = !(p?.onGround === true) || survivalDangerShown(p)
		|| nativeSteerInterruption({ observation: o }) === 'danger' || p.threats?.some(t => t.targeting || t.signals?.includes('ranged_aiming'));
	const food = () => wait(`obtain ${foodNeed.item} count ${foodNeed.count} before crossing`, 'cook held meat first, protect the route back');
	// Hunger under 18 heals nothing and does not pass by waiting: with nothing to eat, food is the step, or the wait never ends.
	const cannotHeal = p?.foodLevel < 18 && !foodHeld;
	const goesHungry = goIn && cannotHeal && (p.health >= 10 || foodNeed === null);
	if (!danger && cannotHeal && !goesHungry) return foodNeed ? food() : null;
	if (!danger && p.foodLevel < 18 && stored) return wait(...stored);
	if (danger || !(p.health >= 18 && p.foodLevel >= 18) && !goesHungry)
		return wait('take cover, recover and check the portal approach', 'wait for safe footing and health and hunger at least 18');
	const items = o.inventory.items.filter(i => i.count > 0 && usable(i));
	// obtain still counts a worn tool until it is about to break, so its replacement is one more than it counts now.
	const held = heldCounts(o);
	const get = (name, reason) => givenUp.has(`minecraft:${name}`) ? null : wait(`obtain ${name}${held.get(name) > 0 ? ` count ${held.get(name) + 1}` : ''}`, reason);
	const missing = missingNetherEquipment({ ...o.inventory, items });
	const piece = missing.find(i => i.carried || !goIn && !['feet', 'head'].includes(i.slot));
	if (piece?.carried) return wait(`equip_item ${piece.carried.itemId.slice(10)} to ${piece.slot}`, 'protection for the portal');
	const ready = reason => ({ ready: true, frame, reason, targets: target => targetsOpening(frames, at, target) });
	if (goIn) return ready('as it is');
	if (piece) return get(piece.itemId.slice(10), 'protection for the portal');
	const tools = items.filter(i => TOOL.test(i.itemId));
	if (!tools.some(i => i.itemId.endsWith('_pickaxe'))) return get('stone_pickaxe', 'keep a way to dig out');
	if (!tools.some(i => /_(sword|axe)$/.test(i.itemId))) return get('stone_sword', 'defend the exit');
	if (items.reduce((n, i) => n + (COVER.test(i.itemId) ? i.count : 0), 0) < 32)
		return wait('gather 32 solid stone blocks nearby', 'cover for the exit');
	// Four cooked steaks or porkchops give 63 points. Without a helmet or boots keep the full food target.
	if (foodNeed && (missing.length || foodNeed.points < 60))
		return food();
	return ready(missing.length ? 'protected' : 'full armour');
}

// A player standing inside the frame can step clear without first going on a supply trip.
// Restrict this to short local moves off the plane of the same visible portal.
export function leavingPortal(o, moves, environment = process.env) {
	if (!crossingEnabled(environment) || !o?.position || o.world?.dimension !== 'minecraft:overworld'
		|| o.continuity?.rememberedSections?.some(key => ['position', 'world', 'blocks'].includes(key))) return false;
	const { x, y, z } = o.position;
	const here = o.blocks?.find(b => b.blockId === 'minecraft:nether_portal' && b.visible !== false && !b.remembered
		&& b.x === Math.floor(x) && b.y === Math.floor(y) && b.z === Math.floor(z));
	const axis = here?.state?.axis;
	if (axis !== 'x' && axis !== 'z') return false;
	const side = axis === 'x' ? 'z' : 'x';
	const direction = Math.sign(Math.floor(moves[0]?.arguments?.[side]) - here[side]);
	return moves.length > 0 && Math.abs(direction) === 1 && moves.every(({ actionType, arguments: t }) =>
		actionType === 'move_to' && (!t.dimension || t.dimension === 'minecraft:overworld')
		&& Math.hypot(t.x - x, t.y - y, t.z - z) <= 6 && Math.sign(Math.floor(t[side]) - here[side]) === direction);
}
