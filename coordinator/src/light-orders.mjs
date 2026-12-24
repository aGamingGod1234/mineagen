// "Light this place up" and "light the way to the village": one do_step verb. Offered only with work.light on; the body
// (ServerLightController.java) goes over the ground, finds what no lamp lights and sets torches there.
import { getSwitch } from './switches.mjs';

export const LIGHT_VERB = 'light';
export const LIGHT_ACTION = 'light_area';
export const LIGHT_MAX_RADIUS = 24;
/** Appended to do_step's description of target. */
export const LIGHT_TARGET_HELP = ' light {at:[x,y,z],radius?} sets torches so no ground within radius (12; up to 24) stays dark and no mob spawns there; light {way:[x,y,z]} lights the way from you to there (carry torches: about one for 100 blocks of ground).';

const LIGHT_MS = 600_000;
const RADIUS = 12;

export const lightOffered = () => getSwitch('work.light').value;

/** The action arguments of a light target; `invalid` throws the caller's own error. */
export function lightOrder(target, invalid) {
	const { at, way, radius, timeoutMs = LIGHT_MS, ...extra } = target;
	if (Object.keys(extra).length > 0) invalid(`light takes at and radius, or way, and timeoutMs; not ${Object.keys(extra).join(', ')}`);
	if ((at === undefined) === (way === undefined)) invalid('light needs one of two: at (the middle of the place) or way (where the lit way leads), as [x,y,z]');
	if (way !== undefined && radius !== undefined) invalid('radius goes with at, not with way');
	const value = at ?? way, spot = Array.isArray(value) ? value : value && typeof value === 'object' ? [value.x, value.y, value.z] : [];
	if (spot.length !== 3 || !spot.every(Number.isFinite)) invalid('light takes a place as [x,y,z]');
	const [x, y, z] = spot.map(Math.floor);
	return way === undefined ? { x, y, z, radius: radius ?? RADIUS, timeoutMs } : { x, y, z, timeoutMs };
}
