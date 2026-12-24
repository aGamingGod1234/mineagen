// "Dig a hole here", "tear that down", "flatten this": one do_step verb for a box of blocks. Offered only with work.clear
// on; the body (ServerClearController.java) digs from the top down, climbs where its arm is too short and comes out again.
import { getSwitch } from './switches.mjs';

export const CLEAR_VERB = 'clear';
export const CLEAR_ACTION = 'clear_box';
export const CLEAR_MAX_SIDE = 32;
export const CLEAR_MAX_CELLS = 4096;
/** Appended to do_step's description of target. */
export const CLEAR_TARGET_HELP = ' clear {from:[x,y,z],to:[x,y,z],only?:[block ids]} takes away every block in that box, top first, and climbs out: a hole, a wall, a hut, a hill to flatten (sides up to 32; only: just those blocks).';

const CLEAR_MS = 600_000;

export const clearOffered = () => getSwitch('work.clear').value;

const corner = (value) => {
	const at = Array.isArray(value) ? value : value && typeof value === 'object' ? [value.x, value.y, value.z] : [];
	return at.length === 3 && at.every(Number.isFinite) ? at.map(Math.floor) : null;
};

/** What is wrong with the box between two corners, or null. */
export function boxProblem([x, y, z], [toX, toY, toZ]) {
	const sides = [Math.abs(toX - x) + 1, Math.abs(toY - y) + 1, Math.abs(toZ - z) + 1];
	if (sides.some(side => side > CLEAR_MAX_SIDE) || sides[0] * sides[1] * sides[2] > CLEAR_MAX_CELLS)
		return `the box is ${sides.join('x')}: at most ${CLEAR_MAX_SIDE} a side and ${CLEAR_MAX_CELLS} blocks in one order; clear it in parts, the highest first`;
	return null;
}

/** The action arguments of a clear target; `invalid` throws the caller's own error. */
export function clearOrder(target, invalid) {
	const { from, to, only, timeoutMs = CLEAR_MS, ...extra } = target;
	if (Object.keys(extra).length > 0) invalid(`clear takes from, to, only, timeoutMs; not ${Object.keys(extra).join(', ')}`);
	const a = corner(from), b = corner(to);
	if (!a || !b) invalid('clear needs from and to: two opposite corners of the box as [x,y,z], both included');
	const problem = boxProblem(a, b);
	if (problem) invalid(problem);
	if (only !== undefined && (!Array.isArray(only) || only.length === 0 || only.some(id => typeof id !== 'string' || id.trim().length === 0))) invalid('only is a list of block ids; leave it out to take everything');
	const ids = only?.map(id => id.trim().toLowerCase().replaceAll(' ', '_')).map(id => id.includes(':') ? id : `minecraft:${id}`);
	return { x: a[0], y: a[1], z: a[2], toX: b[0], toY: b[1], toZ: b[2], ...(ids === undefined ? {} : { only: ids }), timeoutMs };
}
