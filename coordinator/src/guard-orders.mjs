// "Guard me" and "guard this place": one do_step verb. Offered only with players.guard on; the body
// (ServerGuardController.java) stays beside the player or at the place, meets what comes for them and goes back.
import { getSwitch } from './switches.mjs';

export const GUARD_VERB = 'guard';
export const GUARD_ACTION = 'guard';
/** Appended to do_step's description of target. */
export const GUARD_TARGET_HELP = ' guard {player} stays beside a player and fights the mobs that come for them; guard {at:[x,y,z]} does it for a place (needs a sword or axe; until cancelled or timeoutMs).';

const GUARD_MS = 600_000;

export const guardOffered = () => getSwitch('players.guard').value;

/** The action arguments of a guard target; `invalid` throws the caller's own error. */
export function guardOrder(target, invalid) {
	const { player, at, timeoutMs = GUARD_MS, ...extra } = target;
	if (Object.keys(extra).length > 0) invalid(`guard takes player or at, and timeoutMs; not ${Object.keys(extra).join(', ')}`);
	if ((player === undefined) === (at === undefined)) invalid('guard needs one of two: player (the name or uuid of whom to guard) or at (a place as [x,y,z])');
	if (at !== undefined) {
		const spot = Array.isArray(at) ? at : at && typeof at === 'object' ? [at.x, at.y, at.z] : [];
		if (spot.length !== 3 || !spot.every(Number.isFinite)) invalid('at is a place as [x,y,z]');
		const [x, y, z] = spot.map(Math.floor);
		return { x, y, z, timeoutMs };
	}
	if (typeof player !== 'string' || player.trim().length === 0) invalid('player is the name or uuid of whom to guard');
	return { targetSelector: player.trim(), timeoutMs };
}
