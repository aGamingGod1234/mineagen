import { bodyDanger, carriedFoodToEat, naturalRegeneration, REGEN_RESUME_HEALTH } from './fork-rule.mjs';
import { ENGAGE_CLOSE, threatRows } from './search-danger.mjs';
import { getSwitch } from './switches.mjs';
import { madeFromBag } from './bag-order.mjs';

// Give one sprint and a meal time to finish. A chaser still there after this needs a new decision.
// Require a recent sample before refusing an order, even when the last sighting was dangerous.
const RECOVERY_MS = 8_000;
const FRESH_MS = 2_000;
// A mob that steps out of range or blinks behind cover is still the same chase until it stays away this long.
const CLEAR_MS = 10_000;
const SHOOTERS = /^minecraft:(skeleton|stray|bogged|parched|blaze|pillager|drowned)$/;

/** retreat.finishFirst: off starts no hold and leaves the retreat and meal lines of a hurt body as they were. */
export const finishFirst = () => getSwitch('retreat.finishFirst').value;

function liveRetreatSample(o) {
	return o?.ready === true && Number.isFinite(o.player?.health) && o.player.health > 0 && !o.player.dead
		&& !['creative', 'spectator'].includes(o.player.gameMode)
		&& !o.continuity?.rememberedSections?.some(section => section === 'player' || section === 'threats');
}

function pursuers(o) {
	return (threatRows(o) ?? []).filter(row => row.alive !== false
		&& (row.targeting || row.signals?.some(signal => ['targeting', 'attacked', 'imminent', 'ranged_aiming'].includes(signal)))
		&& (row.distance <= ENGAGE_CLOSE || row.distance <= 12 && (row.signals?.includes('ranged_aiming')
			|| row.lineOfSight && SHOOTERS.test(row.type))));
}

function sprinting(o) {
	return !o.continuity?.rememberedSections?.includes('reflexes') && o.reflexes?.firing?.id === 'default-retreat';
}

function underPressure(o) {
	return sprinting(o) || pursuers(o).length > 0;
}

export function urgentRetreat(o, floor = REGEN_RESUME_HEALTH) {
	return finishFirst() && liveRetreatSample(o) && (sprinting(o) || o.player.health < floor && pursuers(o).length > 0);
}

/** Whether waiting pays: the body eats what it carries, or its health regenerates on its own. */
export function canHeal(o) {
	return Boolean(naturalRegeneration(o?.player, o?.world) || carriedFoodToEat(o?.player ?? {}));
}

// A blaze alone starts no episode without the sprint: the mod holds the sprint back in the cell a rod fight stands in.
function startsRetreat(o, floor) {
	return urgentRetreat(o, floor) && (sprinting(o) || pursuers(o).some(row => row.type !== 'minecraft:blaze'));
}

// One episode has one deadline. It ends when no pursuer has shown for CLEAR_MS or the body has recovered; a mob that
// flickers in and out of view before that cannot start another. With a pursuer still there, recovered means the deadline
// has passed and health is a full heart above the line, so one point gained and lost again is not a new chase.
// It holds orders back only while the body can heal: with nothing to eat and no regeneration, waiting gains nothing and
// striking back may be the way out.
export function sampleRetreat(previous, o, goalRevision, now, retreatHealth) {
	if (previous?.goalRevision !== goalRevision) previous = null;
	if (!liveRetreatSample(o)) return previous;
	const dimension = o.world?.dimension, worldId = o.world?.worldId;
	if (previous?.dimension !== dimension || previous?.worldId !== worldId) previous = null;
	// A wither skeleton raises the actual retreat rule above the usual recovery floor.
	const floor = Math.max(REGEN_RESUME_HEALTH, retreatHealth ?? 0);
	const pressured = previous ? underPressure(o) : startsRetreat(o, floor);
	if (previous && now >= previous.until && !sprinting(o) && o.player.health >= Math.min(floor + 2, 20)) return null;
	if (!pressured && (!previous || o.player.health >= floor || now - previous.pressedAt >= CLEAR_MS)) return null;
	return { goalRevision, dimension, worldId, at: now, until: previous?.until ?? now + RECOVERY_MS,
		pressedAt: pressured ? now : previous.pressedAt, pressured, holds: canHeal(o), floor };
}

// Threat bearings are relative to the view. Only a walk straight back into a known pursuer
// counts as re-engagement. Side steps, unknown headings, climbing and digging remain available.
function walksIntoMob(action, o) {
	if (!['move_to', 'navigate_to', 'travel_to'].includes(action.actionType)) return false;
	const { x, y, z, yaw } = o.player, target = action.arguments ?? {};
	if (![x, z, yaw].every(Number.isFinite) || Math.abs(target.y - y) > 2) return false;
	// The server resolves heading travel from the player's position using absolute Minecraft yaw.
	let dx = target.x - x, dz = target.z - z;
	if (action.actionType === 'travel_to' && target.x === undefined && [target.yaw, target.distance].every(Number.isFinite)) {
		const angle = target.yaw * Math.PI / 180;
		dx = -Math.sin(angle) * target.distance;
		dz = Math.cos(angle) * target.distance;
	}
	const length = Math.hypot(dx, dz);
	if (!Number.isFinite(length) || length === 0) return false;
	return pursuers(o).some(row => {
		if (!Number.isFinite(row.bearing) || Math.abs(row.dy) > 2) return false;
		const angle = (yaw + row.bearing) * Math.PI / 180;
		const mx = -row.distance * Math.sin(angle), mz = row.distance * Math.cos(angle);
		if (Math.hypot(dx - mx, dz - mz) < Math.min(row.distance, 3)) return true;
		// A destination beyond the attacker can still charge through it. Only block
		// a direct collision, not a route passing to one side or heading away.
		const along = (dx * mx + dz * mz) / length;
		return along > 0 && along < length && Math.abs(dx * mz - dz * mx) / length < Math.min(1.5, row.distance / 2);
	});
}

export function retreatInterruption(episode, o, tool, now) {
	if (!episode.holds || now >= episode.until || now - episode.at > FRESH_MS || !liveRetreatSample(o) || bodyDanger(o)) return null;
	// A resource errand can yield the mod's sprint too. Keep food searches available
	// once it finishes, even if health is still low.
	const errand = sprinting(o) && !madeFromBag(tool) && ['find', 'obtain', 'gather'].includes(tool.kind);
	// Only the first step can yield the reflex now. Recheck each later step at dispatch.
	const action = tool.kind === 'sequence' ? tool.actions[0] : tool;
	const rangedHunt = action?.actionType === 'use_ranged' && action.arguments?.untilItem !== undefined;
	if (!errand && !rangedHunt && !(action && (['fight_target', 'fight_until'].includes(action.actionType) || walksIntoMob(action, o)))) return null;
	const advice = episode.pressured
		? 'Use flee_from or escape to reach cover. Shield or strike in reach if cornered. Eat once clear.'
		: carriedFoodToEat(o.player) ? 'Eat in cover now.' : 'Stay in cover while health regenerates.';
	return { state: 'INTERRUPTED', reasonCode: 'RETREAT_RECOVERY', executionStarted: false, physicalAttempted: false,
		message: `Stopped before dispatch at ${o.player.health} HP. ${advice} Check threats and footing again before returning at ${episode.floor}+ HP.` };
}
