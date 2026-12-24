// "Bring me my stuff, I died over there": one do_step verb. Offered only with players.fetchThings on; the body
// (ServerFetchController.java) goes to the place, picks up what lies there, brings it to the player and throws it to them.
import { getSwitch } from './switches.mjs';

export const FETCH_VERB = 'fetch';
export const FETCH_ACTION = 'fetch_things';
/** Appended to do_step's description of target. */
export const FETCH_TARGET_HELP = ' fetch {player,at:[x,y,z]} goes where a player died or left their things, picks up all it sees there and hands it to them (things vanish five minutes after somebody comes near: go at once).';

const FETCH_MS = 600_000;

export const fetchOffered = () => getSwitch('players.fetchThings').value;

/** The action arguments of a fetch target; `invalid` throws the caller's own error. */
export function fetchOrder(target, invalid) {
	const { player, at, timeoutMs = FETCH_MS, ...extra } = target;
	if (Object.keys(extra).length > 0) invalid(`fetch takes player, at and timeoutMs; not ${Object.keys(extra).join(', ')}`);
	if (typeof player !== 'string' || player.trim().length === 0) invalid('fetch needs player: the name or uuid of whose things they are');
	const spot = Array.isArray(at) ? at : at && typeof at === 'object' ? [at.x, at.y, at.z] : [];
	if (spot.length !== 3 || !spot.every(Number.isFinite)) invalid('fetch needs at: the place where the things lie, as [x,y,z]');
	const [x, y, z] = spot.map(Math.floor);
	return { targetSelector: player.trim(), x, y, z, timeoutMs };
}
